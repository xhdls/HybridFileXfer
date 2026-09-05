package top.weixiansen574.hybridfilexfer.clipsync;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.TextUtils;

import top.weixiansen574.hybridfilexfer.droidcore.HFXServer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 前台服务：后台保持 TCP 服务端 + 监听剪贴板变化并同步（协议 v2 全双工）。
 *
 * v2 同步网络：
 * - 入站：任何设备（电脑/另一台手机）连接本机 5940，建立全双工通道；
 * - 出站：本机主动连接保存的"对端设备"（另一台手机），断线自动重连；
 * - 本机剪贴板变化 → 广播给所有连接（带本机 origin）；
 * - 收到内容 → 写本机剪贴板 + 转发给其它连接（保留原 origin，防回环）。
 *
 * Android 10+ 仅前台应用/前台服务可读取剪贴板；前台服务满足此条件。
 */
public class ClipSyncService extends Service {

    /** 是否正在运行（供 Activity 简单判断按钮状态） */
    public static volatile boolean isRunningInstance = false;

    /** 当前状态文案（供 Activity 轮询刷新界面显示） */
    public static volatile String statusText = "未启动";

    /** 设置存储名与「自动同步」键（主界面开关写入，服务读取） */
    public static final String PREFS = "settings";
    public static final String PREF_AUTO_SYNC = "auto_sync";
    public static final String PREF_ENABLED = "clip_sync_enabled";
    /** 已保存的对端设备 IP（逗号分隔），服务启动时自动重连 */
    private static final String PREF_PEERS = "peer_ips";

    /** 当前运行的服务实例（供剪贴板历史页面手动推送时调用） */
    private static volatile ClipSyncService instance;

    private int lastPollHash = 0;

    public static final String ACTION_START = "top.clipsync.action.START";
    public static final String ACTION_STOP = "top.clipsync.action.STOP";

    private static final String CHANNEL_ID = "clipsync_sync";
    private static final int NOTIFICATION_ID = 1;

    private ClipSyncServer server;
    private DiscoveryServer discoveryServer;
    private ClipboardManager clipboardManager;
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private String lastText;
    private int lastImageHash;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 网络发送专用后台线程（Android 禁止主线程网络 I/O） */
    private final android.os.HandlerThread sendThread =
            new android.os.HandlerThread("ClipSync-Send");
    private android.os.Handler sendHandler;

    /** v2：出站连接（本机主动连的对端设备），key=IP */
    private final Map<String, ClipSyncClient> peerClients = new ConcurrentHashMap<>();
    /** v2：本机唯一标识（设备名 + 随机串），用于防回环 */
    private static volatile String ownId;

    @Override
    public void onCreate() {
        super.onCreate();
        server = new ClipSyncServer();
        clipboardManager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        sendThread.start();
        sendHandler = new android.os.Handler(sendThread.getLooper());
        instance = this;
        if (ownId == null) {
            String model = Build.MODEL == null ? "Android" : Build.MODEL;
            ownId = model + "-" + Integer.toHexString((int) (Math.random() * 0xFFFF));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;

        if (ACTION_STOP.equals(action)) {
            stopEverything();
            stopSelf();
            return START_NOT_STICKY;
        }

        isRunningInstance = true;
        statusText = "运行中，等待设备连接...";
        startForeground(NOTIFICATION_ID, buildNotification(statusText));
        ensureServer();
        ensureClipListener();
        connectAllPeers();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        instance = null;
        if (sendThread.isAlive()) {
            sendThread.quitSafely();
        }
        stopEverything();
        isRunningInstance = false;
        statusText = "已停止";
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureServer() {
        if (server.isRunning()) {
            return;
        }
        server.setListener(new ClipSyncServer.Listener() {
            @Override
            public void onClientConnected(String clientName) {
                statusText = "已连接: " + clientName + peerCountSuffix();
                updateNotification(statusText);
            }

            @Override
            public void onClientDisconnected(String clientName) {
                statusText = "等待设备连接..." + peerCountSuffix();
                updateNotification(statusText);
            }

            @Override
            public void onError(String message) {
                statusText = "错误: " + message;
                updateNotification(statusText);
            }

            @Override
            public void onData(ClipSyncConnection conn, short type, String origin,
                               String text, byte[] image, String mime) {
                handleIncomingData(conn, type, origin, text, image, mime);
            }
        });
        discoveryServer = new DiscoveryServer();
        discoveryServer.start();
        try {
            server.start();
            String ips = String.join(", ", ClipSyncServer.getLocalIpv4Addresses());
            statusText = "运行中 | IP: " + (ips.isEmpty() ? "未找到网卡" : ips) + peerCountSuffix();
            updateNotification(statusText);

            // 通知已连接的电脑：剪贴板同步已开启（电脑收到后才连接 5940）
            HFXServer.notifyClipSyncState(true);

            // 连接后立即推送当前剪贴板内容（实现"补发"效果）
            mainHandler.postDelayed(this::pushCurrentClip, 500);
        } catch (IOException e) {
            updateNotification("端口绑定失败: " + e.getMessage());
        }
    }

    private void ensureClipListener() {
        if (clipListener != null || clipboardManager == null) {
            return;
        }
        clipListener = () -> {
            // 系统回调可能多次触发，这里做一次轻量防抖
            statusText = "检测到剪贴板变化...";
            mainHandler.removeCallbacks(pushClipRunnable);
            mainHandler.postDelayed(pushClipRunnable, 200);
        };
        clipboardManager.addPrimaryClipChangedListener(clipListener);
        // MIUI/HyperOS 可能不触发监听回调，增加主动轮询兜底（前台服务读取剪贴板是允许的）
        mainHandler.post(pollClipRunnable);
    }

    private final Runnable pollClipRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRunningInstance) {
                return;
            }
            ClipboardManager cm =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                android.content.ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    android.content.ClipData.Item item = cd.getItemAt(0);
                    CharSequence cs = null;
                    try {
                        cs = item.coerceToText(ClipSyncService.this);
                    } catch (Throwable ignored) {
                    }
                    int currentHash;
                    if (cs != null) {
                        currentHash = cs.toString().hashCode() ^ cs.length();
                    } else if (item.getUri() != null) {
                        currentHash = item.getUri().hashCode();
                    } else {
                        currentHash = item.hashCode();
                    }
                    if (currentHash != lastPollHash) {
                        lastPollHash = currentHash;
                        mainHandler.removeCallbacks(pushClipRunnable);
                        mainHandler.postDelayed(pushClipRunnable, 100);
                    }
                }
            }
            mainHandler.postDelayed(this, 1000);
        }
    };

    private final Runnable pushClipRunnable = this::pushCurrentClip;

    /**
     * 本机剪贴板变化 → 广播给所有连接（v2）。
     * 若内容是自己刚从其它设备收到的（lastText/lastImageHash 已对齐），则跳过，
     * 避免把刚写入的同步内容再广播回去形成回环。
     */
    private void pushCurrentClip() {
        try {
        if (clipboardManager == null || !clipboardManager.hasPrimaryClip()) {
            return;
        }

        // 文本优先
        String text = ClipboardReader.readText(this);
        if (text == null || text.isEmpty()) {
            android.content.ClipData cd = clipboardManager.getPrimaryClip();
            if (cd != null && cd.getItemCount() > 0) {
                CharSequence cs = cd.getItemAt(0).coerceToText(this);
                if (!TextUtils.isEmpty(cs)) {
                    text = cs.toString();
                }
            }
        }
        if (text != null && !text.isEmpty()) {
            if (!text.equals(lastText)) {
                lastText = text;
                lastImageHash = 0;
                ClipHistory.addText(text);
                if (!autoSyncEnabled()) {
                    // 自动同步关闭时只记录历史，由用户在剪贴板页手动推送
                    statusText = "已记录到剪贴板历史（自动同步已关）";
                    updateNotification(statusText);
                    return;
                }
                final String toSend = text;
                sendHandler.post(() -> {
                    int sent = broadcastText(toSend);
                    statusText = "已同步文本 (" + toSend.length() + " 字符, " + sent + " 台设备)";
                    mainHandler.post(() -> updateNotification(statusText));
                });
            }
            return;
        }

        // 图片
        byte[] img = ClipboardReader.readImage(this);
        if (img != null && img.length > 0) {
            int hash = Arrays.hashCode(img);
            if (hash != lastImageHash) {
                lastImageHash = hash;
                lastText = null;
                ClipHistory.addImage(img);
                if (!autoSyncEnabled()) {
                    statusText = "已记录到剪贴板历史（自动同步已关）";
                    updateNotification(statusText);
                    return;
                }
                final byte[] toSend = img;
                sendHandler.post(() -> {
                    int sent = broadcastImage(toSend, "image/png");
                    statusText = "已同步图片 (" + (toSend.length / 1024) + " KB, " + sent + " 台设备)";
                    mainHandler.post(() -> updateNotification(statusText));
                });
            }
        }
        } catch (Throwable t) {
            // 剪贴板读取/发送任何异常都不能让前台服务崩溃
            statusText = "剪贴板处理异常（已忽略）: " + t.getClass().getSimpleName();
            updateNotification(statusText);
        }
    }

    /**
     * 收到其它设备推来的内容（v2）：
     * 1) origin 是本机 → 自己消息绕圈回来了，丢弃（防回环）；
     * 2) 写本机剪贴板（并让 lastText/lastImageHash 对齐，防止本机监听再广播）；
     * 3) 转发给其它连接（保留原 origin，逐跳传播且不会无限循环）。
     */
    private void handleIncomingData(ClipSyncConnection from, short type, String origin,
                                    String text, byte[] image, String mime) {
        if (origin == null || origin.equals(ownId)) {
            return; // 防回环：丢弃自己的消息
        }
        try {
            if (type == Protocol.CLIP_TEXT && text != null) {
                lastText = text;
                lastImageHash = 0;
                ClipHistory.addText(text);
                mainHandler.post(() -> ClipboardWriter.writeText(this, text));
                forwardToOthers(from, Protocol.CLIP_TEXT, origin, text, null, null);
            } else if (type == Protocol.CLIP_IMAGE && image != null) {
                lastImageHash = Arrays.hashCode(image);
                lastText = null;
                ClipHistory.addImage(image);
                mainHandler.post(() -> ClipboardWriter.writeImage(this, image));
                forwardToOthers(from, Protocol.CLIP_IMAGE, origin, null, image, mime);
            }
        } catch (Throwable t) {
            statusText = "同步内容处理异常: " + t.getClass().getSimpleName();
            updateNotification(statusText);
        }
    }

    /** 广播文本给所有连接，返回成功发送数 */
    private int broadcastText(String text) {
        int sent = 0;
        for (ClipSyncConnection c : server.getConnections()) {
            if (c.sendText(ownId, text)) {
                sent++;
            }
        }
        for (ClipSyncClient cl : peerClients.values()) {
            if (cl.sendText(ownId, text)) {
                sent++;
            }
        }
        return sent;
    }

    /** 广播图片给所有连接，返回成功发送数 */
    private int broadcastImage(byte[] png, String mime) {
        int sent = 0;
        for (ClipSyncConnection c : server.getConnections()) {
            if (c.sendImage(ownId, png, mime)) {
                sent++;
            }
        }
        for (ClipSyncClient cl : peerClients.values()) {
            if (cl.sendImage(ownId, png, mime)) {
                sent++;
            }
        }
        return sent;
    }

    /** 转发给"除来源连接外"的所有连接（保留原 origin，实现设备间传播） */
    private void forwardToOthers(ClipSyncConnection from, short type, String origin,
                                 String text, byte[] image, String mime) {
        if (type == Protocol.CLIP_TEXT) {
            for (ClipSyncConnection c : server.getConnections()) {
                if (c != from) {
                    c.sendText(origin, text);
                }
            }
            for (ClipSyncClient cl : peerClients.values()) {
                if (cl.getConnection() != from) {
                    cl.sendText(origin, text);
                }
            }
        } else {
            for (ClipSyncConnection c : server.getConnections()) {
                if (c != from) {
                    c.sendImage(origin, image, mime);
                }
            }
            for (ClipSyncClient cl : peerClients.values()) {
                if (cl.getConnection() != from) {
                    cl.sendImage(origin, image, mime);
                }
            }
        }
    }

    // ==================== 对端设备管理（手机 ↔ 手机） ====================

    /** 添加一台对端设备并立即连接（IP 持久化，服务启动时自动重连） */
    public static void addPeer(String ip) {
        ClipSyncService svc = instance;
        if (svc == null || ip == null || ip.trim().isEmpty()) {
            return;
        }
        ip = ip.trim();
        svc.savePeer(ip);
        svc.connectPeer(ip);
    }

    /** 移除一台对端设备（断开并停止重连） */
    public static void removePeer(String ip) {
        ClipSyncService svc = instance;
        if (svc == null || ip == null) {
            return;
        }
        ip = ip.trim();
        ClipSyncClient cl = svc.peerClients.remove(ip);
        if (cl != null) {
            cl.disconnect();
        }
        List<String> peers = svc.getSavedPeers();
        peers.remove(ip);
        svc.getSharedPreferences(PREFS, MODE_PRIVATE)
                .edit().putString(PREF_PEERS, String.join(",", peers)).apply();
    }

    /** 已保存的对端设备 IP 列表 */
    public static List<String> getSavedPeers() {
        ClipSyncService svc = instance;
        return svc != null ? svc.readSavedPeers() : new ArrayList<>();
    }

    /** 当前已连接（在线）的对端设备，元素形如 "设备名(IP)" 或 "IP" */
    public static List<String> getConnectedPeers() {
        ClipSyncService svc = instance;
        List<String> out = new ArrayList<>();
        if (svc == null) {
            return out;
        }
        for (Map.Entry<String, ClipSyncClient> e : svc.peerClients.entrySet()) {
            ClipSyncClient cl = e.getValue();
            if (cl.isConnected()) {
                ClipSyncConnection c = cl.getConnection();
                String name = c != null ? c.getPeerName() : e.getKey();
                out.add(name + "(" + e.getKey() + ")");
            }
        }
        return out;
    }

    /** 当前全部在线设备数（入站 + 出站），供状态显示 */
    public static int getOnlineDeviceCount() {
        ClipSyncService svc = instance;
        if (svc == null) {
            return 0;
        }
        int n = svc.server.getConnectionCount();
        for (ClipSyncClient cl : svc.peerClients.values()) {
            if (cl.isConnected()) {
                n++;
            }
        }
        return n;
    }

    private List<String> readSavedPeers() {
        String raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_PEERS, "");
        List<String> out = new ArrayList<>();
        if (raw != null && !raw.isEmpty()) {
            for (String s : raw.split(",")) {
                if (s != null && !s.trim().isEmpty()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    private void savePeer(String ip) {
        List<String> peers = readSavedPeers();
        if (!peers.contains(ip)) {
            peers.add(ip);
            getSharedPreferences(PREFS, MODE_PRIVATE)
                    .edit().putString(PREF_PEERS, String.join(",", peers)).apply();
        }
    }

    /** 连接所有已保存对端（服务启动 / 手动添加时调用） */
    private void connectAllPeers() {
        for (String ip : readSavedPeers()) {
            connectPeer(ip);
        }
    }

    private void connectPeer(String ip) {
        if (peerClients.containsKey(ip)) {
            return;
        }
        ClipSyncClient client = new ClipSyncClient(ip, Protocol.PORT, new ClipSyncClient.Listener() {
            @Override
            public void onConnected(ClipSyncClient cl, String peerName) {
                statusText = "已连接设备 " + peerName + " (" + ip + ")" + peerCountSuffix();
                updateNotification(statusText);
            }

            @Override
            public void onDisconnected(ClipSyncClient cl) {
                statusText = "设备 " + ip + " 已断开，5 秒后重连..." + peerCountSuffix();
                updateNotification(statusText);
                // 断线自动重连（除非已被移除）
                mainHandler.postDelayed(() -> {
                    if (peerClients.containsKey(ip)) {
                        cl.connect();
                    }
                }, 5000);
            }

            @Override
            public void onData(ClipSyncClient cl, ClipSyncConnection conn, short type,
                               String origin, String text, byte[] image, String mime) {
                handleIncomingData(conn, type, origin, text, image, mime);
            }
        });
        peerClients.put(ip, client);
        client.connect();
    }

    private String peerCountSuffix() {
        int n = getOnlineDeviceCount();
        return n > 0 ? " | 已连接 " + n + " 台设备" : "";
    }

    /** 用户是否开启「自动同步」（默认开启；关闭后仅记录历史，手动推送不受影响） */
    private boolean autoSyncEnabled() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PREF_AUTO_SYNC, true);
    }

    /**
     * 手动把一条剪贴板历史推送到所有已连接设备（由剪贴板历史页面调用）。
     * 返回 false 表示同步服务未启动或没有任何设备在线。
     */
    public static boolean pushToDevices(ClipHistory.Entry e) {
        ClipSyncService svc = instance;
        if (svc == null || svc.server == null || !svc.server.isRunning()) {
            return false;
        }
        final android.os.Handler send = svc.sendHandler;
        final android.os.Handler main = svc.mainHandler;
        send.post(() -> {
            int sent = e.type == ClipHistory.TYPE_TEXT
                    ? svc.broadcastText(e.text)
                    : svc.broadcastImage(e.image, "image/png");
            statusText = sent > 0
                    ? (e.type == ClipHistory.TYPE_TEXT
                            ? "手动推送文本 (" + e.text.length() + " 字符, " + sent + " 台设备)"
                            : "手动推送图片 (" + (e.image.length / 1024) + " KB, " + sent + " 台设备)")
                    : "推送失败（没有设备在线？）";
            main.post(() -> {
                ClipSyncService cur = instance;
                if (cur != null) {
                    cur.updateNotification(statusText);
                }
            });
        });
        return true;
    }

    private void stopEverything() {
        mainHandler.removeCallbacks(pollClipRunnable);
        mainHandler.removeCallbacks(pushClipRunnable);
        if (clipboardManager != null && clipListener != null) {
            try {
                clipboardManager.removePrimaryClipChangedListener(clipListener);
            } catch (Exception ignored) {
            }
            clipListener = null;
        }
        if (server != null) {
            server.stop();
        }
        if (discoveryServer != null) {
            discoveryServer.stop();
            discoveryServer = null;
        }
        for (ClipSyncClient cl : peerClients.values()) {
            cl.disconnect();
        }
        peerClients.clear();
        // 通知已连接的电脑：剪贴板同步已关闭（电脑会立即断开 5940，不再后台重试）
        HFXServer.notifyClipSyncState(false);
        stopForeground(true);
    }

    private void updateNotification(String status) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(status));
        }
    }

    private Notification buildNotification(String status) {
        createChannelIfNeeded();

        Intent openIntent = new Intent(this, top.weixiansen574.hybridfilexfer.MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, ClipSyncService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(
                this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        builder.setContentTitle("ClipSync 剪贴板同步")
                .setContentText(status)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .addAction(0, "停止", stopPending);

        return builder.build();
    }

    private void createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "剪贴板同步", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }
}
