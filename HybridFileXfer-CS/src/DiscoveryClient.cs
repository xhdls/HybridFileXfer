// UDP 自动发现客户端（端口 5741）。端口自 core/DiscoveryClient.java：
// 全局广播 + 子网广播 + /24 子网逐 IP 单播探测（手机热点屏蔽广播时的兜底）。
using System;
using System.Collections.Generic;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;

namespace HybridFileXferCs
{
    static class DiscoveryClient
    {
        public const int DISCOVERY_PORT = 5741;

        private static byte[] BuildRequest()
        {
            return Encoding.UTF8.GetBytes("HFXC_DISCOVER|VER=" + HfxProtocol.VERSION_CODE);
        }

        public static List<DiscoveredServer> Discover(int timeoutMs)
        {
            List<DiscoveredServer> result = new List<DiscoveredServer>();
            Dictionary<string, bool> seen = new Dictionary<string, bool>();
            byte[] request = BuildRequest();

            Socket udp = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            try
            {
                udp.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.Broadcast, true);
                udp.ReceiveTimeout = timeoutMs;

                // 向全局广播和每个网卡的子网广播发送发现包
                SendBroadcast(udp, request, "255.255.255.255");
                foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    foreach (UnicastIPAddressInformation ia in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ia.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                        byte[] ipBytes = ia.Address.GetAddressBytes();
                        if (ipBytes.Length != 4) continue;
                        int prefix = (int)ia.PrefixLength;
                        uint ip = ToUint(ipBytes);
                        uint mask = prefix >= 32 ? 0xFFFFFFFFu : 0xFFFFFFFFu << (32 - prefix);
                        uint network = ip & mask;
                        // 子网广播（/31 以上无广播地址）
                        if (prefix < 31)
                        {
                            uint broadcast = network | (~mask);
                            SendBroadcast(udp, request, new IPAddress(ToBytes(broadcast)).ToString());
                        }
                    }
                }

                // 很多手机热点会屏蔽广播包，这里再直接向子网内的每个 IP 单播探测，
                // 保证电脑/手机和平板同网段时也能发现对方。
                SendSubnetUnicastScan(udp, request);

                // 用单调时钟（P7）：Environment.TickCount 是 32 位有符号毫秒，
                // 这里 `TickCount + timeoutMs` 会按 int 相加再拓宽，跨回绕点会溢出成负数，
                // 导致 while 一次都不进 → 自动搜索瞬间返回"未找到设备"
                long end = HfxUtils.NowMs() + timeoutMs;
                byte[] buf = new byte[2048];
                while (HfxUtils.NowMs() < end)
                {
                    try
                    {
                        int len = udp.Receive(buf);
                        string msg = Encoding.UTF8.GetString(buf, 0, len);
                        if (!msg.StartsWith("HFXC_RESP|")) continue;
                        DiscoveredServer server = ParseResponse(msg);
                        if (server != null)
                        {
                            string key = string.Join(",", server.Ips.ToArray()) + "#" + server.Port;
                            if (!seen.ContainsKey(key))
                            {
                                seen[key] = true;
                                result.Add(server);
                            }
                        }
                    }
                    catch (SocketException e)
                    {
                        if (e.SocketErrorCode == SocketError.TimedOut) break;
                        throw;
                    }
                }
            }
            finally
            {
                try { udp.Close(); } catch (Exception) { }
            }
            return result;
        }

        private static void SendSubnetUnicastScan(Socket udp, byte[] request)
        {
            foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (UnicastIPAddressInformation ia in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ia.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    byte[] ipBytes = ia.Address.GetAddressBytes();
                    if (ipBytes.Length != 4) continue;
                    int prefix = (int)ia.PrefixLength;
                    // 只扫描常用的 /24 网段；/16 太大不适合快速搜索
                    if (prefix < 24) continue;
                    uint ip = ToUint(ipBytes);
                    uint mask = prefix >= 32 ? 0xFFFFFFFFu : 0xFFFFFFFFu << (32 - prefix);
                    uint network = ip & mask;
                    uint broadcast = network | (~mask);
                    for (uint host = 1; host < 255; host++)
                    {
                        uint target = network + host;
                        if (target == broadcast || target == ip) continue;
                        SendBroadcast(udp, request, new IPAddress(ToBytes(target)).ToString());
                    }
                }
            }
        }

        private static void SendBroadcast(Socket udp, byte[] request, string address)
        {
            try
            {
                udp.SendTo(request, new IPEndPoint(IPAddress.Parse(address), DISCOVERY_PORT));
            }
            catch (Exception)
            {
                // 某些网段不可用，跳过
            }
        }

        private static DiscoveredServer ParseResponse(string msg)
        {
            try
            {
                string[] parts = msg.Split('|');
                string ver = ValueOf(parts, "VER");
                if (ver != HfxProtocol.VERSION_CODE.ToString()) return null;
                string name = ValueOf(parts, "NAME");
                string platform = ValueOf(parts, "PLAT");
                string ipsStr = ValueOf(parts, "IPS");
                int port = int.Parse(ValueOf(parts, "PORT"));
                List<string> ips = new List<string>();
                if (ipsStr.Length > 0)
                {
                    foreach (string ip in ipsStr.Split(','))
                    {
                        if (ip.Trim().Length > 0) ips.Add(ip.Trim());
                    }
                }
                if (ips.Count == 0) return null;
                return new DiscoveredServer(name, platform, ips, port);
            }
            catch (Exception)
            {
                return null;
            }
        }

        private static string ValueOf(string[] parts, string key)
        {
            foreach (string part in parts)
            {
                if (part.StartsWith(key + "=")) return part.Substring(key.Length + 1);
            }
            return "";
        }

        private static uint ToUint(byte[] b)
        {
            return ((uint)b[0] << 24) | ((uint)b[1] << 16) | ((uint)b[2] << 8) | b[3];
        }

        private static byte[] ToBytes(uint v)
        {
            return new byte[] { (byte)(v >> 24), (byte)(v >> 16), (byte)(v >> 8), (byte)v };
        }
    }
}
