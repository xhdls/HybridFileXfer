package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class DiscoveryClient {
    public static final int DISCOVERY_PORT = 5741;
    private static final byte[] REQUEST =
            ("HFXC_DISCOVER|VER=" + HFXService.VERSION_CODE).getBytes(StandardCharsets.UTF_8);

    public static List<DiscoveredServer> discover(int timeoutMs) throws IOException {
        List<DiscoveredServer> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(timeoutMs);

            // 向全局广播和每个网卡的子网广播发送发现包
            sendBroadcast(socket, "255.255.255.255");
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis != null) {
                while (nis.hasMoreElements()) {
                    NetworkInterface ni = nis.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) {
                        continue;
                    }
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        if (ia.getBroadcast() == null) {
                            continue;
                        }
                        sendBroadcast(socket, ia.getBroadcast().getHostAddress());
                    }
                }
            }

            // 很多手机热点会屏蔽广播包，这里再直接向子网内的每个 IP 单播探测，
            // 保证电脑/手机和平板同网段时也能发现对方。
            sendSubnetUnicastScan(socket);

            long end = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < end) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    break;
                }
                String msg = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                if (!msg.startsWith("HFXC_RESP|")) {
                    continue;
                }
                DiscoveredServer server = parseResponse(msg);
                if (server != null) {
                    String key = String.join(",", server.ips) + "#" + server.port;
                    if (seen.add(key)) {
                        result.add(server);
                    }
                }
            }
        }
        return result;
    }


    private static void sendSubnetUnicastScan(DatagramSocket socket) throws IOException {
        Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
        if (nis == null) {
            return;
        }
        while (nis.hasMoreElements()) {
            NetworkInterface ni = nis.nextElement();
            if (!ni.isUp() || ni.isLoopback()) {
                continue;
            }
            for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                InetAddress addr = ia.getAddress();
                if (!(addr instanceof Inet4Address)) {
                    continue;
                }
                int prefix = ia.getNetworkPrefixLength();
                // 只扫描常用的 /24 网段；/16 太大不适合快速搜索
                if (prefix < 24) {
                    continue;
                }
                int ip = ipv4ToInt((Inet4Address) addr);
                int mask = prefix == 32 ? -1 : (0xFFFFFFFF << (32 - prefix));
                int network = ip & mask;
                int broadcast = network | (~mask);
                byte[] b4 = new byte[]{(byte) (ip >>> 24), (byte) (ip >>> 16), (byte) (ip >>> 8), (byte) ip};
                for (int host = 1; host < 255; host++) {
                    int target = network + host;
                    if (target == broadcast || target == ip) {
                        continue;
                    }
                    byte[] bytes = new byte[]{(byte) (target >>> 24), (byte) (target >>> 16), (byte) (target >>> 8), (byte) target};
                    sendBroadcast(socket, InetAddress.getByAddress(bytes).getHostAddress());
                }
            }
        }
    }

    private static int ipv4ToInt(Inet4Address addr) {
        byte[] b = addr.getAddress();
        return ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
    }

    private static void sendBroadcast(DatagramSocket socket, String address) throws IOException {
        try {
            DatagramPacket packet = new DatagramPacket(
                    REQUEST, REQUEST.length,
                    InetAddress.getByName(address), DISCOVERY_PORT);
            socket.send(packet);
        } catch (IOException ignored) {
            // 某些网段不可用，跳过
        }
    }

    private static DiscoveredServer parseResponse(String msg) {
        try {
            String[] parts = msg.split("\\|");
            String ver = valueOf(parts, "VER");
            if (!Integer.toString(HFXService.VERSION_CODE).equals(ver)) {
                return null;
            }
            String name = valueOf(parts, "NAME");
            String platform = valueOf(parts, "PLAT");
            String ipsStr = valueOf(parts, "IPS");
            int port = Integer.parseInt(valueOf(parts, "PORT"));
            List<String> ips = new ArrayList<>();
            if (!ipsStr.isEmpty()) {
                for (String ip : ipsStr.split(",")) {
                    if (!ip.trim().isEmpty()) {
                        ips.add(ip.trim());
                    }
                }
            }
            if (ips.isEmpty()) {
                return null;
            }
            return new DiscoveredServer(name, platform, ips, port);
        } catch (Exception e) {
            return null;
        }
    }

    private static String valueOf(String[] parts, String key) {
        for (String part : parts) {
            if (part.startsWith(key + "=")) {
                return part.substring(key.length() + 1);
            }
        }
        return "";
    }
}
