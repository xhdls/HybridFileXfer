// UDP 自动发现服务端（端口 5741）。端口自 core/DiscoveryServer.java。
using System;
using System.Collections.Generic;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace HybridFileXferCs
{
    class DiscoveryServer
    {
        public const int DISCOVERY_PORT = 5741;

        private readonly string name;
        private readonly string platform;
        private readonly int serverPort;
        private Socket socket;
        private volatile bool running;

        public DiscoveryServer(string name, string platform, int serverPort)
        {
            this.name = name;
            this.platform = platform;
            this.serverPort = serverPort;
        }

        public void Start()
        {
            if (running) return;
            socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            socket.Bind(new IPEndPoint(IPAddress.Any, DISCOVERY_PORT));
            running = true;
            Thread thread = new Thread(Loop);
            thread.IsBackground = true;
            thread.Name = "HFX-DiscoveryServer";
            thread.Start();
        }

        public void Stop()
        {
            running = false;
            if (socket != null)
            {
                try { socket.Close(); } catch (Exception) { }
            }
        }

        private void Loop()
        {
            byte[] buf = new byte[512];
            EndPoint remote = new IPEndPoint(IPAddress.Any, 0);
            while (running)
            {
                try
                {
                    int len = socket.ReceiveFrom(buf, ref remote);
                    string request = Encoding.UTF8.GetString(buf, 0, len);
                    if (request.StartsWith("HFXC_DISCOVER|"))
                    {
                        string response = BuildResponse();
                        byte[] bytes = Encoding.UTF8.GetBytes(response);
                        socket.SendTo(bytes, remote);
                    }
                }
                catch (ObjectDisposedException) { return; }
                catch (SocketException)
                {
                    if (running) Thread.Sleep(100); // 临时错误继续监听
                }
            }
        }

        private string BuildResponse()
        {
            List<string> ips = GetIPv4Addresses();
            StringBuilder sb = new StringBuilder();
            sb.Append("HFXC_RESP|VER=").Append(HfxProtocol.VERSION_CODE)
              .Append("|NAME=").Append(name != null ? name.Replace('|', '_') : "")
              .Append("|PLAT=").Append(platform != null ? platform.Replace('|', '_') : "")
              .Append("|IPS=").Append(string.Join(",", ips.ToArray()))
              .Append("|PORT=").Append(serverPort);
            return sb.ToString();
        }

        private static List<string> GetIPv4Addresses()
        {
            List<string> ips = new List<string>();
            try
            {
                foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    foreach (UnicastIPAddressInformation addr in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (addr.Address.AddressFamily == AddressFamily.InterNetwork)
                        {
                            ips.Add(addr.Address.ToString());
                        }
                    }
                }
            }
            catch (Exception) { }
            return ips;
        }
    }
}
