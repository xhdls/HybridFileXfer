package top.weixiansen574.hybridfilexfer.clipsync;

import java.io.IOException;
import java.nio.channels.SocketChannel;

/**
 * 一条全双工剪贴板连接（服务端接受 或 客户端发起 后统一由本类管理）。
 *
 * 协议 v2：
 * - 读线程：接收 CLIP_TEXT / CLIP_IMAGE → 回调 Listener（由上层写本机剪贴板 + 转发）
 * - 发送：sendText / sendImage，内部 sendLock 串行化，
 *   避免"读线程转发"与"本机剪贴板广播"两个线程并发写同一 SocketChannel 造成字节交错。
 * - 每条消息载荷带 writeUTF(origin) 来源设备标识，供上层防回环。
 */
public class ClipSyncConnection {

    /** 数据到达与连接关闭的回调（在上层 Service 中统一处理写剪贴板 + 转发） */
    public interface Listener {
        void onData(ClipSyncConnection conn, short type, String origin,
                    String text, byte[] image, String mime);
        void onClosed(ClipSyncConnection conn);
    }

    private static final int MAX_IMAGE = 64 * 1024 * 1024;

    private final SocketChannel socket;
    private final DataByteChannel channel;
    private final Object sendLock = new Object();
    private final Listener listener;
    private final String remoteHost;
    private volatile String peerName;
    private volatile boolean closed = false;
    private volatile boolean running = true;
    private Thread readThread;

    public ClipSyncConnection(SocketChannel socket, String remoteHost, Listener listener) throws IOException {
        this.socket = socket;
        this.channel = new DataByteChannel(socket);
        this.remoteHost = remoteHost;
        this.listener = listener;
    }

    /** 启动读线程（握手完成后调用） */
    public void startReadLoop() {
        readThread = new Thread(this::readLoop, "ClipSync-Read-" + remoteHost);
        readThread.setDaemon(true);
        readThread.start();
    }

    public boolean isOpen() {
        return !closed && socket.isOpen();
    }

    public String getRemoteHost() {
        return remoteHost;
    }

    public void setPeerName(String peerName) {
        this.peerName = peerName;
    }

    /** 对端设备名（客户端模式=服务端握手返回的设备名；服务端模式=客户端 IP） */
    public String getPeerName() {
        return peerName != null ? peerName : remoteHost;
    }

    /** 发送文本（全双工，任意方向）。失败自动断开；文本超长则跳过发送、保持连接，由上层提示用户。 */
    public boolean sendText(String origin, String text) {
        synchronized (sendLock) {
            try {
                if (text != null && ClipSyncService.utf8Length(text) > DataByteChannel.MAX_UTF_BYTES) {
                    // 超长不写也不断开：writeUTF 会因超过 65535 字节抛异常导致整个连接被误判为断线
                    return false;
                }
                channel.writeShort(Protocol.CLIP_TEXT);
                channel.writeUTF(origin);
                channel.writeUTF(text);
                return true;
            } catch (IOException e) {
                close();
                return false;
            }
        }
    }

    /** 发送图片（全双工，任意方向）。失败自动断开。 */
    public boolean sendImage(String origin, byte[] png, String mime) {
        synchronized (sendLock) {
            try {
                channel.writeShort(Protocol.CLIP_IMAGE);
                channel.writeUTF(origin);
                channel.writeUTF(mime);
                channel.writeInt(png.length);
                channel.write(png);
                return true;
            } catch (IOException e) {
                close();
                return false;
            }
        }
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        running = false;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        if (listener != null) {
            listener.onClosed(this);
        }
    }

    private void readLoop() {
        try {
            while (running && socket.isOpen()) {
                short cmd;
                try {
                    cmd = channel.readShort();
                } catch (IOException e) {
                    break;
                }
                switch (cmd) {
                    case Protocol.CLIP_TEXT: {
                        String origin = channel.readUTF();
                        String text = channel.readUTF();
                        if (listener != null) {
                            listener.onData(this, cmd, origin, text, null, null);
                        }
                        break;
                    }
                    case Protocol.CLIP_IMAGE: {
                        String origin = channel.readUTF();
                        String mime = channel.readUTF();
                        int len = channel.readInt();
                        if (len <= 0 || len > MAX_IMAGE) {
                            break;
                        }
                        byte[] bytes = new byte[len];
                        channel.readFully(bytes);
                        if (listener != null) {
                            listener.onData(this, cmd, origin, null, bytes, mime);
                        }
                        break;
                    }
                    case Protocol.PING:
                        break;
                    case Protocol.SHUTDOWN:
                        close();
                        return;
                    default:
                        close();
                        return;
                }
            }
        } catch (IOException e) {
            // 连接断开，静默
        } finally {
            close();
        }
    }
}
