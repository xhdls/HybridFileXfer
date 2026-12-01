package top.weixiansen574.hybridfilexfer.clipsync;

import android.os.Build;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ClipSync TCP 服务端（运行在手机上），协议 v2 全双工。
 *
 * 与参考项目 HybridFileXfer 相同：手机为服务端、电脑/另一台手机为客户端，
 * 控制通道握手 = CLIPSYNC_CLIENT 头 + 版本号，之后连接即全双工：
 * 服务端可推送到客户端（原单向），也能接收客户端推来的内容（v2 新增，
 * 即"电脑剪贴板 → 手机"与"手机 ↔ 手机"）。
 *
 * 支持多个客户端同时在线：每个客户端一条 ClipSyncConnection + 独立读线程。
 * 上层（ClipSyncService）通过 Listener 收到数据后统一处理"写本机剪贴板 + 转发"。
 */
public class ClipSyncServer {

    public interface Listener {
        void onClientConnected(String clientName);
        void onClientDisconnected(String clientName);
        void onError(String message);
        /** 收到任意客户端推来的数据（v2 全双工） */
        void onData(ClipSyncConnection conn, short type, String origin,
                    String text, byte[] image, String mime);
    }

    private final Object lock = new Object();
    private ServerSocketChannel serverChannel;
    private final List<ClipSyncConnection> connections = new CopyOnWriteArrayList<>();
    private Thread acceptThread;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Listener listener;

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void start() throws IOException {
        synchronized (lock) {
            if (running.get()) {
                return;
            }
            serverChannel = ServerSocketChannel.open();
            serverChannel.configureBlocking(true);
            serverChannel.bind(new InetSocketAddress(Protocol.PORT));
            running.set(true);
        }
        acceptThread = new Thread(this::acceptLoop, "ClipSync-Accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        running.set(false);
        synchronized (lock) {
            closeQuietly(serverChannel);
            serverChannel = null;
        }
        for (ClipSyncConnection conn : connections) {
            conn.close();
        }
        connections.clear();
        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /** 当前在线客户端数量 */
    public int getConnectionCount() {
        return connections.size();
    }

    /** 当前在线的客户端连接快照（供上层广播/转发） */
    public List<ClipSyncConnection> getConnections() {
        return connections;
    }

    public int getPort() {
        synchronized (lock) {
            try {
                return serverChannel == null ? Protocol.PORT :
                        ((InetSocketAddress) serverChannel.getLocalAddress()).getPort();
            } catch (IOException e) {
                return Protocol.PORT;
            }
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            SocketChannel socket = null;
            try {
                ServerSocketChannel ss;
                synchronized (lock) {
                    ss = serverChannel;
                }
                if (ss == null) {
                    return;
                }
                socket = ss.accept();
                socket.configureBlocking(true);
                // 握手放到独立线程：防止某个客户端不发送握手数据时阻塞 accept 循环
                final SocketChannel accepted = socket;
                new Thread(() -> handleClient(accepted), "ClipSync-Handshake").start();
            } catch (IOException e) {
                if (running.get()) {
                    notifyError("连接异常: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(SocketChannel socket) {
        String clientIp = "";
        try {
            clientIp = socket.socket().getInetAddress().getHostAddress();
        } catch (Throwable ignored) {
        }
        try {
            DataByteChannel handshake = new DataByteChannel(socket);

            byte[] expected = Protocol.CLIENT_HEADER.getBytes(StandardCharsets.UTF_8);
            byte[] header = new byte[expected.length];
            handshake.readFully(header);
            if (!java.util.Arrays.equals(expected, header)) {
                handshake.writeBytes("protocol error\n");
                handshake.close();
                return;
            }

            int remoteVersion = handshake.readInt();

            if (remoteVersion != Protocol.VERSION_CODE) {
                handshake.writeBoolean(false);
                handshake.writeInt(Protocol.VERSION_CODE);
                handshake.close();
                return;
            }

            handshake.writeBoolean(true);
            String deviceName = Build.MODEL == null ? "Android" : Build.MODEL;
            handshake.writeUTF(deviceName);

            // 握手完成：接入统一的全双工连接管理
            ClipSyncConnection conn = new ClipSyncConnection(socket, clientIp, new ClipSyncConnection.Listener() {
                @Override
                public void onData(ClipSyncConnection c, short type, String origin,
                                   String text, byte[] image, String mime) {
                    if (listener != null) {
                        listener.onData(c, type, origin, text, image, mime);
                    }
                }

                @Override
                public void onClosed(ClipSyncConnection c) {
                    connections.remove(c);
                    notifyDisconnected(c.getPeerName());
                }
            });
            connections.add(conn);
            conn.startReadLoop();
            // 握手协议中客户端不上报自己的名字（deviceName 是本机名，不能当作客户端名显示），
            // 对端身份以 IP 展示，与 onClientDisconnected(getPeerName()→IP) 保持一致
            notifyConnected(clientIp.isEmpty() ? "未知设备" : clientIp);
        } catch (IOException e) {
            closeQuietly(socket);
        }
    }

    private void notifyConnected(String name) {
        if (listener != null) {
            listener.onClientConnected(name);
        }
    }

    private void notifyDisconnected(String name) {
        if (listener != null) {
            listener.onClientDisconnected(name);
        }
    }

    private void notifyError(String msg) {
        if (listener != null) {
            listener.onError(msg);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    public static List<String> getLocalIpv4Addresses() {
        List<String> ips = new java.util.ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof java.net.Inet4Address && !addr.isLoopbackAddress()) {
                        ips.add(addr.getHostAddress());
                    }
                }
            }
        } catch (SocketException ignored) {
        }
        return ips;
    }
}
