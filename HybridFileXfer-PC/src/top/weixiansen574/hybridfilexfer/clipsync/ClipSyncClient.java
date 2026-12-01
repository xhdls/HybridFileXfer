package top.weixiansen574.hybridfilexfer.clipsync;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 剪贴板同步电脑端（并入自 ClipSync 的后台守护线程版），协议 v2 全双工。
 *
 * v2：连接建立后双向同步——
 * - 读线程：接收手机推来的内容 → 写入本机剪贴板（原有单向能力保留）；
 * - 轮询线程：监听电脑剪贴板变化 → 带 origin 推送给手机（新增"电脑 → 手机"）。
 * 两端共享 lastText/lastImageHash 状态，收到并写入的内容不会被再次推回，
 * 配合 origin 防回环标识，杜绝回声循环。
 *
 * 连接方式（3.1.1 起）：不再后台盲连重试。手机端通过快传控制通道发送
 * CLIP_SYNC_NOTIFY 指令，电脑收到"已开启"才由 HFXClient 调用 startBackground
 * 去连接手机 5940 端口；收到"已关闭"调用 stopBackground 立即断开。
 * 守护线程，不会阻止程序退出。
 */
public class ClipSyncClient {
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final long POLL_INTERVAL_MS = 500;

    private static volatile SocketChannel currentSocket;
    private static volatile boolean stopRequested = false;
    private static final Object sendLock = new Object();

    /** 本机唯一标识（主机名 + 随机串），随每条消息发送，供对端防回环 */
    private static final String ownId;
    static {
        String host;
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (Throwable t) {
            host = "PC";
        }
        ownId = host + "-" + Integer.toHexString((int) (Math.random() * 0xFFFF));
    }

    /** 最近一次推送给手机的内容（防回环：与收到的内容区分） */
    private static volatile String lastSentText;
    private static volatile int lastSentImageHash;
    /** 最近一次从手机收到并写入本机剪贴板的内容（防回环：轮询到它时跳过） */
    private static volatile String lastIncomingText;
    private static volatile int lastIncomingImageHash;

    /** 收到"已开启"通知：先清理旧连接，再建立一条全新的剪贴板通道 */
    public static synchronized void startBackground(String host) {
        stopInternal();
        stopRequested = false;
        Thread t = new Thread(() -> {
            try {
                runSession(host, Protocol.PORT);
            } catch (IOException | RuntimeException e) {
                if (!stopRequested) {
                    System.out.println("[剪贴板同步] 未能连接手机 5940 端口（手机端可能未开启剪贴板同步）");
                }
            } finally {
                if (!stopRequested) {
                    System.out.println("[剪贴板同步] 已停止，等待手机端重新开启剪贴板同步...");
                }
            }
        }, "ClipSync-Client");
        t.setDaemon(true);
        t.start();
    }

    /** 收到"已关闭"通知：立即断开剪贴板通道 */
    public static synchronized void stopBackground() {
        stopInternal();
        System.out.println("[剪贴板同步] 已按手机端通知关闭");
    }

    private static void stopInternal() {
        stopRequested = true;
        SocketChannel sc = currentSocket;
        if (sc != null) {
            try {
                sc.close();
            } catch (IOException ignored) {
            }
            currentSocket = null;
        }
    }

    private static void runSession(String host, int port) throws IOException {
        SocketChannel sc = SocketChannel.open();
        currentSocket = sc;
        try {
            sc.configureBlocking(false);
            sc.connect(new InetSocketAddress(host, port));
            if (!sc.finishConnect()) {
                long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
                while (!sc.finishConnect()) {
                    if (System.currentTimeMillis() > deadline) {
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

            // 1) 握手：CLIPSYNC_CLIENT 头 + 版本号（大端 + UTF-8，与手机端一致）
            channel.write(Protocol.CLIENT_HEADER.getBytes(StandardCharsets.UTF_8));
            channel.writeInt(Protocol.VERSION_CODE);

            // 2) 回执：版本是否匹配 + 设备名
            if (!channel.readBoolean()) {
                int remoteVer = channel.readInt();
                System.err.println("[剪贴板同步] 协议版本不一致: 电脑端=" + Protocol.VERSION_CODE
                        + " 手机端=" + remoteVer + "，请两端同时升级");
                return;
            }
            String deviceName = channel.readUTF();
            System.out.println("[剪贴板同步] 已连接: " + deviceName
                    + "，电脑与手机剪贴板将双向同步（复制任一端，另一端可粘贴）");

            // 3) 启动电脑剪贴板监听线程（电脑 → 手机方向）
            Thread pollThread = new Thread(() -> pollLoop(channel), "ClipSync-Poll");
            pollThread.setDaemon(true);
            pollThread.start();

            // 4) 读循环（手机 → 电脑方向）
            try {
                commandLoop(channel);
            } catch (IOException e) {
                if (!stopRequested) {
                    System.out.println("[剪贴板同步] 连接断开: " + e.getMessage());
                }
            }
        } finally {
            try {
                sc.close();
            } catch (IOException ignored) {
            }
            if (currentSocket == sc) {
                currentSocket = null;
            }
        }
    }

    /** 轮询电脑剪贴板，内容变化则推送给手机（防回环：跳过自己刚写入的内容） */
    private static void pollLoop(DataByteChannel channel) {
        while (!stopRequested) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (stopRequested || currentSocket == null || !currentSocket.isOpen()) {
                return;
            }
            try {
                pollClipboard(channel);
            } catch (IOException e) {
                return;
            }
        }
    }

    private static void pollClipboard(DataByteChannel channel) throws IOException {
        String text = ClipboardReader.readText();
        if (text != null && !text.isEmpty()) {
            if (!text.equals(lastSentText) && !text.equals(lastIncomingText)) {
                int bytes = text.getBytes(StandardCharsets.UTF_8).length;
                if (bytes > DataByteChannel.MAX_UTF_BYTES) {
                    // 超长文本 writeUTF 会抛异常导致轮询线程静默退出；先拦截并清晰提示，连接保持
                    lastSentText = text; // 记住本次内容，避免每 500ms 重复刷屏提示
                    lastSentImageHash = 0;
                    System.out.println("[剪贴板同步] 电脑剪贴板文本过长（" + text.length() + " 字符 / " + (bytes / 1024)
                            + " KB），超过单条上限 " + DataByteChannel.MAX_UTF_BYTES
                            + " 字节（约 2 万汉字），本次未同步。请精简或分段后重新复制。");
                    return;
                }
                lastSentText = text;
                lastSentImageHash = 0;
                synchronized (sendLock) {
                    channel.writeShort(Protocol.CLIP_TEXT);
                    channel.writeUTF(ownId);
                    channel.writeUTF(text);
                }
                System.out.println("[已同步文本到手机] (" + text.length() + " char) "
                        + preview(text));
            }
            return;
        }

        byte[] img = ClipboardReader.readImage();
        if (img != null && img.length > 0) {
            int h = Arrays.hashCode(img);
            if (h != lastSentImageHash && h != lastIncomingImageHash) {
                lastSentImageHash = h;
                lastSentText = null;
                synchronized (sendLock) {
                    channel.writeShort(Protocol.CLIP_IMAGE);
                    channel.writeUTF(ownId);
                    channel.writeUTF("image/png");
                    channel.writeInt(img.length);
                    channel.write(img);
                }
                System.out.println("[已同步图片到手机] " + (img.length / 1024) + " KB");
            }
        }
    }

    private static void commandLoop(DataByteChannel channel) throws IOException {
        while (true) {
            short command = channel.readShort();
            switch (command) {
                case Protocol.CLIP_TEXT: {
                    String origin = channel.readUTF();
                    String text = channel.readUTF();
                    // 记录为"本机刚收到并写入"，轮询检测到该内容时不再推回
                    lastIncomingText = text;
                    lastIncomingImageHash = 0;
                    ClipboardWriter.setText(text);
                    break;
                }
                case Protocol.CLIP_IMAGE: {
                    String origin = channel.readUTF();
                    String mime = channel.readUTF();
                    int length = channel.readInt();
                    if (length <= 0 || length > 64 * 1024 * 1024) {
                        System.err.println("[剪贴板同步] 图片长度越界: " + length);
                        break;
                    }
                    byte[] bytes = new byte[length];
                    channel.readFully(bytes);
                    lastIncomingImageHash = Arrays.hashCode(bytes);
                    lastIncomingText = null;
                    ClipboardWriter.setImage(bytes, mime);
                    break;
                }
                case Protocol.PING:
                    // 心跳，无需处理
                    break;
                case Protocol.SHUTDOWN:
                    return;
                default:
                    System.err.println("[剪贴板同步] 未知命令 " + command + "，重连以重新同步");
                    return;
            }
        }
    }

    private static String preview(String text) {
        String one = text.replace('\n', ' ').replace('\r', ' ').trim();
        return one.length() > 40 ? one.substring(0, 40) + "…" : one;
    }
}
