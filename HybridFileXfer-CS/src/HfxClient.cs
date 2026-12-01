// 客户端实现：控制通道握手 + 多传输通道建立 + 指令循环。
// 合并了 Java 的 core/HFXClient.java 与 jdkcore/JdkHFXClient.java / JdkWriteFileCall.java。
using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Threading;

namespace HybridFileXferCs
{
    class HfxClient : HfxService
    {
        private readonly string serverControllerAddress;
        private readonly int serverPort;
        private readonly string homeDir;
        private volatile bool isRun = true;

        public HfxClient(string serverControllerAddress, int serverPort, string homeDir)
        {
            this.serverControllerAddress = serverControllerAddress;
            this.serverPort = serverPort;
            this.homeDir = homeDir;
        }

        /** 一次握手最多允许多少条通道；超出说明对面发来的是畸形/异常数据 */
        private const int MAX_CHANNELS = 64;
        /** 单端缓冲区块数上限（每块 1MB） */
        private const int MAX_BUFFER_COUNT = 4096;

        /**
         * 连接对端。整个流程（含握手之后的通道协商）都必须被兜住：
         * 以前只有最前面的"控制连接 + 版本握手"在 try 里，之后从 ReadInt(ipCount)
         * 到方法结尾全是裸的——对端在握手后掉线会抛 EndOfStreamException 一路冒到
         * Main，而 AppDomain.UnhandledException 只打印一行、拦不住进程退出（P3）。
         */
        public bool Connect(ConnectServerCallback callback)
        {
            try
            {
                return ConnectInternal(callback);
            }
            catch (IOException)
            {
                AbortConnect();
                callback.OnConnectControlFailed();
                return false;
            }
            catch (SocketException)
            {
                AbortConnect();
                callback.OnConnectControlFailed();
                return false;
            }
            catch (Exception e)
            {
                // 畸形数据导致的越界、OOM、非法 IP 长度等，一律按"连接失败"处理，
                // 不能让未处理异常把整个程序带走
                Console.Error.WriteLine("[连接失败] " + e);
                AbortConnect();
                callback.OnConnectControlFailed();
                return false;
            }
        }

        /** 连接失败时的统一收尾：关掉控制通道并释放已建立的传输通道（P15） */
        private void AbortConnect()
        {
            if (connections != null)
            {
                foreach (TransferConnection connection in connections)
                {
                    try { connection.Close(); } catch (IOException) { } catch (SocketException) { }
                }
                connections.Clear();
            }
            if (ctChannel != null)
            {
                ctChannel.Close();
                ctChannel = null;
            }
        }

        private bool ConnectInternal(ConnectServerCallback callback)
        {
            callback.OnConnectingControlChannel(serverControllerAddress, serverPort);
            Socket sock = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            try
            {
                sock.Connect(serverControllerAddress, serverPort);
            }
            catch (Exception)
            {
                // 连接没建立成功也要把 socket 关掉，否则句柄会泄漏（P15）
                try { sock.Close(); } catch (IOException) { } catch (SocketException) { }
                throw;
            }
            ctChannel = new DataByteChannel(sock);

            byte[] header = System.Text.Encoding.UTF8.GetBytes(HfxProtocol.CLIENT_HEADER);
            ctChannel.Write(header);
            ctChannel.WriteInt(HfxProtocol.VERSION_CODE);
            if (!ctChannel.ReadBoolean())
            {
                callback.OnVersionMismatch(HfxProtocol.VERSION_CODE, ctChannel.ReadInt());
                ctChannel.Close();
                ctChannel = null;
                return false;
            }

            int ipCount = ctChannel.ReadInt();
            // 大小来自对端，先校验再分配（P10）：负数/超大值以前会抛未处理异常
            if (ipCount <= 0 || ipCount > MAX_CHANNELS)
            {
                Console.Error.WriteLine("[连接失败] 对端报告的通道数非法: " + ipCount);
                AbortConnect();
                return false;
            }
            string[] names = new string[ipCount];
            IPAddress[] addresses = new IPAddress[ipCount];
            IPAddress[] bindAddresses = new IPAddress[ipCount];

            for (int i = 0; i < ipCount; i++)
            {
                names[i] = ctChannel.ReadUTF();
                byte[] address = new byte[ctChannel.ReadByte()];
                ctChannel.ReadFully(address, 0, address.Length);
                addresses[i] = new IPAddress(address);
                byte l46 = ctChannel.ReadByte();
                bindAddresses[i] = l46 != 0
                    ? new IPAddress(ReadBytes(ctChannel, l46))
                    : null;
            }
            connections = new List<TransferConnection>(ipCount);
            List<string> failedChannelNames = new List<string>();
            for (int i = 0; i < ipCount; i++)
            {
                string name = names[i];
                IPAddress inetAddress = addresses[i];
                IPAddress bindAddress = bindAddresses[i];
                callback.OnConnectingTransferChannel(name, inetAddress, bindAddress);

                bool connected = false;
                Socket socketChannel = null;
                try
                {
                    socketChannel = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
                    if (bindAddress != null)
                    {
                        socketChannel.Bind(new IPEndPoint(bindAddress, 0));
                    }
                    socketChannel.Connect(inetAddress, serverPort);
                    connections.Add(new TransferConnection(name, new DataByteChannel(socketChannel)));
                    connected = true;
                }
                catch (Exception e)
                {
                    if (socketChannel != null)
                    {
                        try { socketChannel.Close(); } catch (IOException) { } catch (SocketException) { }
                    }
                    callback.OnConnectTransferChannelFailed(name, inetAddress, e);
                }
                // 无论成功失败，都向服务端报告该通道的连接结果，保证协议同步。
                // 失败时服务端不会写回确认，只有成功时才写回 true。
                ctChannel.WriteBoolean(connected);
                ctChannel.WriteUTF(name);
                if (connected)
                {
                    ctChannel.ReadBoolean();
                }
                else
                {
                    failedChannelNames.Add(name);
                }
            }
            // 如果一条传输通道都没连上，宣告后结束，避免进入传输流程后死锁
            if (connections.Count == 0)
            {
                callback.OnConnectSuccess(new List<string>(), failedChannelNames);
                AbortConnect();
                return false;
            }

            // 初始化缓冲区块
            int bufferCount = ctChannel.ReadInt();
            // 同样先校验再分配（P10）
            if (bufferCount < 0 || bufferCount > MAX_BUFFER_COUNT)
            {
                Console.Error.WriteLine("[连接失败] 对端要求的缓冲区块数非法: " + bufferCount);
                AbortConnect();
                return false;
            }
            for (int i = 0; i < bufferCount; i++)
            {
                try
                {
                    buffers.Add(new byte[FileBlock.BLOCK_SIZE]);
                }
                catch (OutOfMemoryException)
                {
                    string arch = Environment.Is64BitProcess ? "x64" : "x86";
                    long availableMemoryMB = GetAvailableMemoryMB();
                    buffers.Clear();
                    callback.OnOOM(i, bufferCount, availableMemoryMB, arch);
                    // 先把"我这边没内存"告诉对端，再收尾，否则对端会一直等（P15）
                    try { ctChannel.WriteBoolean(false); } catch (IOException) { } catch (SocketException) { }
                    AbortConnect();
                    return false;
                }
            }
            ctChannel.WriteBoolean(true);
            if (!ctChannel.ReadBoolean())
            {
                callback.OnRemoteOOM();
                AbortConnect();
                return false;
            }

            // 返回文件系统信息与主路径给对方
            ctChannel.WriteInt(FxDirectory.GetCurrentFileSystem());
            ctChannel.WriteUTF(homeDir);

            List<string> channelNames = new List<string>(connections.Count);
            foreach (TransferConnection connection in connections)
            {
                channelNames.Add(connection.IName);
            }
            callback.OnConnectSuccess(channelNames, failedChannelNames);
            return true;
        }

        private static byte[] ReadBytes(DataByteChannel ch, int len)
        {
            byte[] b = new byte[len];
            ch.ReadFully(b, 0, len);
            return b;
        }

        private static long GetAvailableMemoryMB()
        {
            try
            {
                NativeMemory.MemoryStatus ms;
                if (NativeMemory.TryGetMemoryStatus(out ms))
                {
                    return (long)(ms.ullAvailPhys / (1024 * 1024));
                }
            }
            catch (Exception) { }
            return 0;
        }

        public void Start(ClientCallBack transferFileCallback)
        {
            while (isRun)
            {
                short id = ctChannel.ReadShort(); // 断线时抛 IOException 结束会话
                switch (id)
                {
                    case ControllerIdentifiers.LIST_FILES:
                        HandleListFiles();
                        break;
                    case ControllerIdentifiers.DELETE_FILE:
                        HandleDeleteFile();
                        break;
                    case ControllerIdentifiers.MKDIR:
                        HandleMkdir();
                        break;
                    case ControllerIdentifiers.REQUEST_RECEIVE:
                        HandleReceiveFiles(transferFileCallback);
                        break;
                    case ControllerIdentifiers.REQUEST_SEND:
                        HandleSendFiles(transferFileCallback);
                        break;
                    case ControllerIdentifiers.SHUTDOWN:
                        HandleShutdown(transferFileCallback);
                        break;
                    case ControllerIdentifiers.CLIP_SYNC_NOTIFY:
                        HandleClipSyncNotify();
                        break;
                }
            }
        }

        /**
         * 手机端剪贴板同步开关状态通知（302 协议）。
         * 手机主导连接：开启时本程序连手机 5940 建立双向同步；关闭时立即断开。
         * --no-clipsync 时仅消费通知（此时由独立托盘程序负责剪贴板同步）。
         */
        private void HandleClipSyncNotify()
        {
            bool enabled = ctChannel.ReadBoolean();
            if (MainProgram.NoClipSync)
            {
                return;
            }
            if (enabled)
            {
                ClipSyncClient.StartBackground(serverControllerAddress);
            }
            else
            {
                ClipSyncClient.StopBackground();
            }
        }

        private void HandleDeleteFile()
        {
            ctChannel.WriteBoolean(DeleteLocalFile(ctChannel.ReadUTF()));
        }

        private static bool DeleteLocalFile(string path)
        {
            try
            {
                if (File.Exists(path))
                {
                    File.Delete(path);
                    return true;
                }
                if (Directory.Exists(path))
                {
                    Directory.Delete(path, true);
                    return true;
                }
                Console.WriteLine("文件或目录不存在: " + path);
                return false;
            }
            catch (Exception)
            {
                return false;
            }
        }

        private void HandleMkdir()
        {
            string parent = ctChannel.ReadUTF();
            string child = ctChannel.ReadUTF();
            bool ok;
            try
            {
                Directory.CreateDirectory(System.IO.Path.Combine(parent, child));
                ok = true;
            }
            catch (Exception) { ok = false; }
            ctChannel.WriteBoolean(ok);
        }

        private void HandleShutdown(ClientCallBack callBack)
        {
            isRun = false;
            ctChannel.Close();
            if (connections != null)
            {
                foreach (TransferConnection transferConnection in connections)
                {
                    transferConnection.Close();
                }
            }
            ClipSyncClient.StopBackground();
            callBack.OnExit();
        }

        private void HandleListFiles()
        {
            string path = ctChannel.ReadUTF();
            if (path != "/")
            {
                List<RemoteFile> files = HfxUtils.ListRemoteFiles(path);
                if (files != null)
                {
                    ctChannel.WriteInt(files.Count);
                    foreach (RemoteFile file in files)
                    {
                        WriteFile(file);
                    }
                }
                else
                {
                    ctChannel.WriteInt(-1);
                }
            }
            else
            {
                // Windows 的根目录是盘符列表（C:\、D:\……），而不是单一的 "/"
                DriveInfo[] roots = DriveInfo.GetDrives();
                ctChannel.WriteInt(roots.Length);
                foreach (DriveInfo drive in roots)
                {
                    if (!drive.IsReady)
                    {
                        // 光驱/空读卡器等不可用盘符也按根目录返回，避免手机端索引错位
                        ctChannel.WriteUTF(drive.Name);
                        ctChannel.WriteUTF(drive.Name);
                        ctChannel.WriteLong(0);
                        ctChannel.WriteLong(0);
                        ctChannel.WriteBoolean(true);
                        continue;
                    }
                    string rootPath = drive.Name;
                    ctChannel.WriteUTF(rootPath); // 不用名字，否则显示空白
                    ctChannel.WriteUTF(rootPath);
                    long lm = 0;
                    try { lm = ((DateTimeOffset)Directory.GetLastWriteTimeUtc(rootPath)).ToUnixTimeMilliseconds(); }
                    catch (Exception) { }
                    ctChannel.WriteLong(lm);
                    ctChannel.WriteLong(0);
                    ctChannel.WriteBoolean(true);
                }
            }
            // 协议：| name:UTF | path:UTF | lastModified:8b | size:8b | isDirectory:1b |
        }

        private static void WriteFile(DataByteChannel ch, RemoteFile file)
        {
            ch.WriteUTF(file.Name);
            ch.WriteUTF(file.Path);
            ch.WriteLong(file.LastModified);
            ch.WriteLong(file.Size);
            ch.WriteBoolean(file.IsDirectory);
        }

        private void WriteFile(RemoteFile file)
        {
            WriteFile(ctChannel, file);
        }

        private void HandleReceiveFiles(ClientCallBack callBack)
        {
            callBack.OnReceiving();
            isRun = ReceiveFiles(callBack);
        }

        private void HandleSendFiles(ClientCallBack callBack)
        {
            int listSize = ctChannel.ReadInt();
            // 大小来自对端，先校验再分配（P10）
            if (listSize < 0 || listSize > 100000)
            {
                throw new IOException("请求发送的文件数非法: " + listSize);
            }
            List<RemoteFile> fileList = new List<RemoteFile>(listSize);
            for (int i = 0; i < listSize; i++)
            {
                fileList.Add(new RemoteFile(ctChannel.ReadUTF()));
            }
            FxDirectory remoteDir = new FxDirectory(ctChannel.ReadUTF(), ctChannel.ReadInt()); // 对方的 localDir
            FxDirectory localDir = new FxDirectory(ctChannel.ReadUTF(), FxDirectory.GetCurrentFileSystem());
            callBack.OnSending();
            isRun = SendFiles(fileList, localDir, remoteDir, callBack);
        }

        protected override WriteFileCall CreateWriteFileCall(BufferPool pool, int dequeCount)
        {
            return new PcWriteFileCall(pool, dequeCount);
        }

        protected override ReadFileCall CreateReadFileCall(BufferPool pool, List<RemoteFile> files,
            FxDirectory localDir, FxDirectory remoteDir, int operateThreadCount)
        {
            return new PcReadFileCall(pool, files, localDir, remoteDir, operateThreadCount);
        }

        // ---- 文件读写落地的具体实现（等价 JdkReadFileCall / JdkWriteFileCall） ----

        private class PcReadFileCall : ReadFileCall
        {
            public PcReadFileCall(BufferPool buffers, List<RemoteFile> files,
                                  FxDirectory localDir, FxDirectory remoteDir, int operateThreadCount)
                : base(buffers, files, localDir, remoteDir, operateThreadCount) { }

            protected override bool FileExists(string path)
            {
                return File.Exists(path) || Directory.Exists(path);
            }

            protected override List<RemoteFile> ListFiles(string path)
            {
                return HfxUtils.ListRemoteFiles(path);
            }
        }

        private class PcWriteFileCall : WriteFileCall
        {
            public PcWriteFileCall(BufferPool buffers, int dequeCount) : base(buffers, dequeCount) { }

            protected override void CreateParentDirIfNotExists(string path)
            {
                string parent = System.IO.Path.GetDirectoryName(path);
                // 根目录的情况
                if (string.IsNullOrEmpty(parent)) return;
                MkdirOrThrow(parent);
            }

            protected override void TryMkdirs(string path)
            {
                MkdirOrThrow(path);
            }

            protected override FileStream CreateAndOpenFile(string path, long length)
            {
                FileStream fs = new FileStream(path, FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.Read);
                fs.SetLength(length);
                return fs;
            }

            protected override bool SetFileLastModified(string path, long time)
            {
                try
                {
                    if (time <= 0) return false;
                    File.SetLastWriteTime(path, DateTimeOffset.FromUnixTimeMilliseconds(time).LocalDateTime);
                    return true;
                }
                catch (Exception)
                {
                    return false;
                }
            }

            // 与 Java 版一致：目标位置存在同名文件时，删除文件后再建目录
            private static void MkdirOrThrow(string path)
            {
                if (Directory.Exists(path)) return;
                if (File.Exists(path))
                {
                    File.Delete(path);
                }
                Directory.CreateDirectory(path);
            }
        }
    }
}
