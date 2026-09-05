package top.weixiansen574.hybridfilexfer.core.callback;

public interface PcServerCallback {
    void onBindFailed(int port);

    void onStatedServer();

    void onAccepted(String name);

    void onAcceptFailed(String name);

    void onConnectSuccess(int connectedCount, int failedCount);

    void onError(Throwable th);
}
