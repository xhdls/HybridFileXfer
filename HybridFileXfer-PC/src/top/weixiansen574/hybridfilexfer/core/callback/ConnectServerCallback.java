package top.weixiansen574.hybridfilexfer.core.callback;

import java.net.InetAddress;
import java.util.List;

public interface ConnectServerCallback {
    void onConnectingControlChannel(String address, int port);

    void onVersionMismatch(int localVersion, int remoteVersion);

    void onConnectControlFailed();

    void onConnectingTransferChannel(
            String name,
            InetAddress inetAddress,
            InetAddress bindAddress);

    void onConnectTransferChannelFailed(String name, InetAddress inetAddress, Exception e);

    void onOOM(
            int createdBuffers,
            int requiredBuffers,
            long maxMemoryMB,
            String osArch);

    void onRemoteOOM();

    void onConnectSuccess(List<String> channelNames);

    /**
     * 部分传输通道连接失败时的回调（不影响整体连接）。
     * 连接成功的通道见 channelNames，连接失败的通道见 failedChannelNames。
     * 默认空实现是为了兼容只处理 onConnectSuccess(List) 的旧调用方。
     */
    default void onConnectSuccess(List<String> channelNames, List<String> failedChannelNames) {
    }
}
