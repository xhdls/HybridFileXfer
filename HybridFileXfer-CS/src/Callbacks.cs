// 回调接口（端口自 core/callback/*）。与 Java 一致，UI/控制台通过实现回调获得进度。
using System;
using System.Collections.Generic;
using System.Net;

namespace HybridFileXferCs
{
    class TransferFileCallback
    {
        public const int ERROR_TYPE_EXCEPTION = 1;
        public const int ERROR_TYPE_INTERRUPT = 2;
        public const int ERROR_TYPE_READ_ERROR = 3;
        public const int ERROR_TYPE_WRITE_ERROR = 4;

        public virtual void OnFileUploading(string iName, string path, long targetSize, long totalSize) { }
        public virtual void OnFileDownloading(string iName, string path, long targetSize, long totalSize) { }
        public virtual void OnSpeedInfo(List<TrafficInfo> trafficInfoList) { }
        public virtual void OnChannelComplete(string iName, long traffic, long time) { }
        public virtual void OnChannelError(string iName, int errorType, string message) { }
        public virtual void OnReadFileError(string message) { }
        public virtual void OnWriteFileError(string message) { }
        public virtual void OnComplete(bool isUpload, long traffic, long time) { }
        public virtual void OnIncomplete() { }
    }

    class ClientCallBack : TransferFileCallback
    {
        public virtual void OnReceiving() { }
        public virtual void OnSending() { }
        public virtual void OnExit() { }
    }

    class ConnectServerCallback
    {
        public virtual void OnConnectingControlChannel(string address, int port) { }
        public virtual void OnVersionMismatch(int localVersion, int remoteVersion) { }
        public virtual void OnConnectControlFailed() { }
        public virtual void OnConnectingTransferChannel(string name, IPAddress inetAddress, IPAddress bindAddress) { }
        public virtual void OnConnectTransferChannelFailed(string name, IPAddress inetAddress, Exception e) { }
        public virtual void OnOOM(int createdBuffers, int requiredBuffers, long maxMemoryMB, string osArch) { }
        public virtual void OnRemoteOOM() { }
        public virtual void OnConnectSuccess(List<string> channelNames, List<string> failedChannelNames) { }
    }

    class PcServerCallback
    {
        public virtual void OnBindFailed(int port) { }
        public virtual void OnStatedServer() { }
        public virtual void OnAccepted(string name) { }
        public virtual void OnAcceptFailed(string name) { }
        public virtual void OnConnectSuccess(int connectedCount, int failedCount) { }
        public virtual void OnError(Exception th) { }
    }
}
