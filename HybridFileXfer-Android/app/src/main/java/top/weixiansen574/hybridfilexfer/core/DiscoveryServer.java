package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

public class DiscoveryServer {
    public static final int DISCOVERY_PORT = 5741;
    private final String name;
    private final String platform;
    private final int serverPort;
    private DatagramSocket socket;
    private Thread thread;
    private volatile boolean running;

    public DiscoveryServer(String name, String platform, int serverPort) {
        this.name = name;
        this.platform = platform;
        this.serverPort = serverPort;
    }

    public synchronized void start() throws SocketException {
        if (running) {
            return;
        }
        running = true;
        socket = new DatagramSocket(null);
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(DISCOVERY_PORT));
        thread = new Thread(this::loop, "HFX-DiscoveryServer");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) {
            socket.close();
        }
    }

    private void loop() {
        byte[] buf = new byte[512];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                String request = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                if (request.startsWith("HFXC_DISCOVER|")) {
                    String response = buildResponse();
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    DatagramPacket resp = new DatagramPacket(bytes, bytes.length, packet.getAddress(), packet.getPort());
                    socket.send(resp);
                }
            } catch (IOException e) {
                if (running) {
                    // 临时错误继续监听
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    private String buildResponse() {
        List<String> ips = getIPv4Addresses();
        StringBuilder sb = new StringBuilder();
        sb.append("HFXC_RESP|VER=").append(HFXService.VERSION_CODE)
                .append("|NAME=").append(name.replace('|', '_'))
                .append("|PLAT=").append(platform.replace('|', '_'))
                .append("|IPS=").append(String.join(",", ips))
                .append("|PORT=").append(serverPort);
        return sb.toString();
    }

    private List<String> getIPv4Addresses() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis != null) {
                while (nis.hasMoreElements()) {
                    NetworkInterface ni = nis.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) {
                        continue;
                    }
                    Enumeration<InetAddress> addresses = ni.getInetAddresses();
                    while (addresses.hasMoreElements()) {
                        InetAddress addr = addresses.nextElement();
                        if (addr instanceof java.net.Inet4Address) {
                            ips.add(addr.getHostAddress());
                        }
                    }
                }
            }
        } catch (SocketException ignored) {
        }
        return ips;
    }
}
