package top.weixiansen574.hybridfilexfer.clipsync;

import android.os.Build;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * UDP 自动发现服务（参考 HybridFileXfer 的 DiscoveryServer）。
 * 监听 DISCOVERY_PORT，收到 "CLIPSYNC_DISCOVER|" 请求时回 "CLIPSYNC_RESP|..."。
 * 服务端运行在手机上，供电脑端 DiscoveryClient 自动搜索 IP。
 */
public class DiscoveryServer {
    public static final int DISCOVERY_PORT = 5941;
    private DatagramSocket socket;
    private Thread thread;
    private volatile boolean running;

    public synchronized void start() {
        if (running) {
            return;
        }
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.setBroadcast(true);
            socket.bind(new java.net.InetSocketAddress(DISCOVERY_PORT));
        } catch (SocketException e) {
            return;
        }
        running = true;
        thread = new Thread(this::loop, "ClipSync-Discovery");
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        if (socket != null) {
            socket.close();
            socket = null;
        }
    }

    private void loop() {
        byte[] buf = new byte[512];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                String request = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                if (request.startsWith("CLIPSYNC_DISCOVER|")) {
                    String response = buildResponse();
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    DatagramPacket resp = new DatagramPacket(bytes, bytes.length,
                            packet.getAddress(), packet.getPort());
                    socket.send(resp);
                }
            } catch (IOException e) {
                if (running) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    private String buildResponse() {
        List<String> ips = getIPv4Addresses();
        String name = Build.MODEL == null ? "Android" : Build.MODEL;
        return "CLIPSYNC_RESP|VER=" + Protocol.VERSION_CODE
                + "|NAME=" + name.replace('|', '_')
                + "|PLAT=android"
                + "|IPS=" + String.join(",", ips)
                + "|PORT=" + Protocol.PORT;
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
                    Enumeration<InetAddress> addrs = ni.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress addr = addrs.nextElement();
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
