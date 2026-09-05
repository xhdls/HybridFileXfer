package top.weixiansen574.hybridfilexfer.clipsync;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

/**
 * 剪贴板同步出站连接（v2）：手机主动连接另一台手机（或支持同一协议的电脑），
 * 连接建立后与入站连接一样是全双工 ClipSyncConnection。
 *
 * 用途：手机 B 输入手机 A 的 IP 后连接 A 的 5940，实现"手机 ↔ 手机"互相同步；
 * 也可用于连接其它平台实现了 CLIPSYNC_CLIENT 协议的设备。
 *
 * 断线后由 ClipSyncService 负责定时重连（本类只负责建立/断开一次连接）。
 */
public class ClipSyncClient {

    public interface Listener {
        void onConnected(ClipSyncClient client, String peerName);
        void onDisconnected(ClipSyncClient client);
        void onData(ClipSyncClient client, ClipSyncConnection conn, short type,
                    String origin, String text, byte[] image, String mime);
    }

    private static final int CONNECT_TIMEOUT_MS = 5000;

    private final String host;
    private final int port;
    private final Listener listener;
    private volatile ClipSyncConnection conn;
    private volatile boolean stopRequested = false;
    private Thread connectThread;

    public ClipSyncClient(String host, int port, Listener listener) {
        this.host = host;
        this.port = port;
        this.listener = listener;
    }

    public String getHost() {
        return host;
    }

    public boolean isConnected() {
        ClipSyncConnection c = conn;
        return c != null && c.isOpen();
    }

    /** 当前连接对象（供上层判断消息来源/转发时跳过） */
    public ClipSyncConnection getConnection() {
        return conn;
    }

    /** 异步发起连接（网络 I/O 放独立线程，避免主线程 NetworkOnMainThreadException） */
    public synchronized void connect() {
        if (connectThread != null && connectThread.isAlive()) {
            return;
        }
        stopRequested = false;
        connectThread = new Thread(this::runConnect, "ClipSync-Connect-" + host);
        connectThread.setDaemon(true);
        connectThread.start();
    }

    public void disconnect() {
        stopRequested = true;
        ClipSyncConnection c = conn;
        conn = null;
        if (c != null) {
            c.close();
        }
    }

    public boolean sendText(String origin, String text) {
        ClipSyncConnection c = conn;
        return c != null && c.sendText(origin, text);
    }

    public boolean sendImage(String origin, byte[] png, String mime) {
        ClipSyncConnection c = conn;
        return c != null && c.sendImage(origin, png, mime);
    }

    private void runConnect() {
        SocketChannel sc = null;
        try {
            sc = SocketChannel.open();
            sc.configureBlocking(false);
            sc.connect(new InetSocketAddress(host, port));
            if (!sc.finishConnect()) {
                long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
                while (!sc.finishConnect()) {
                    if (stopRequested || System.currentTimeMillis() > deadline) {
                        throw new IOException("connect timeout");
                    }
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        throw new IOException("interrupted");
                    }
                }
            }
            sc.configureBlocking(true);
            DataByteChannel channel = new DataByteChannel(sc);

            // 握手：CLIPSYNC_CLIENT 头 + 版本号（与电脑端一致）
            channel.write(Protocol.CLIENT_HEADER.getBytes(StandardCharsets.UTF_8));
            channel.writeInt(Protocol.VERSION_CODE);

            if (!channel.readBoolean()) {
                int remoteVer = channel.readInt();
                System.err.println("[剪贴板同步] 协议版本不一致: 本机=" + Protocol.VERSION_CODE
                        + " 对端=" + remoteVer + "，请两端同时升级");
                return;
            }
            String deviceName = channel.readUTF();

            if (stopRequested) {
                sc.close();
                return;
            }

            ClipSyncConnection c = new ClipSyncConnection(sc, host, new ClipSyncConnection.Listener() {
                @Override
                public void onData(ClipSyncConnection conn0, short type, String origin,
                                   String text, byte[] image, String mime) {
                    if (listener != null) {
                        listener.onData(ClipSyncClient.this, conn0, type, origin, text, image, mime);
                    }
                }

                @Override
                public void onClosed(ClipSyncConnection conn0) {
                    synchronized (ClipSyncClient.this) {
                        if (conn == conn0) {
                            conn = null;
                        }
                    }
                    if (listener != null) {
                        listener.onDisconnected(ClipSyncClient.this);
                    }
                }
            });
            c.setPeerName(deviceName);
            conn = c;
            c.startReadLoop();
            if (listener != null) {
                listener.onConnected(this, deviceName);
            }
        } catch (IOException | RuntimeException e) {
            if (!stopRequested) {
                if (listener != null) {
                    listener.onDisconnected(this);
                }
            }
            if (sc != null) {
                try {
                    sc.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
