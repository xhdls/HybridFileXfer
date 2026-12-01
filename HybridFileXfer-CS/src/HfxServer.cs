// 电脑服务端模式：兼容手机端/电脑端客户端连接。端口自 jdkcore/JdkHFXServer.java。
using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;

namespace HybridFileXferCs
{
    class HfxServer : HfxService
    {
        private Socket serverSocket;
        private int remoteFileSystem;
        private string remoteHomeDir;

        public void StartServer(int port, List<ServerNetInterface> interfaceList,
                                int localBufferCount, int remoteBufferCount,
                                PcServerCallback callback)
        {
            try
            {
                serverSocket = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
                serverSocket.Bind(new IPEndPoint(IPAddress.Any, port));
                serverSocket.Listen(16);
            }
            catch (Exception e)
            {
                callback.OnBindFailed(port);
                Console.Error.WriteLine(e);
                return;
            }
            callback.OnStatedServer();

            DataByteChannel ctl;
            List<TransferConnection> conns;
            int failedCount;

            while (true)
            {
                ctl = new DataByteChannel(serverSocket.Accept());
                byte[] headerBytes = Encoding.UTF8.GetBytes(HfxProtocol.CLIENT_HEADER);
                byte[] header = new byte[headerBytes.Length];
                try
                {
                    ctl.ReadFully(header, 0, header.Length);
                }
                catch (IOException)
                {
                    ctl.Close();
                    continue;
                }
                if (!BytesEqual(headerBytes, header))
                {
                    try { ctl.WriteUTF("protocol error\n"); } catch (IOException) { }
                    ctl.Close();
                    continue;
                }
                int versionCode = ctl.ReadInt();
                if (versionCode != HfxProtocol.VERSION_CODE)
                {
                    ctl.WriteBoolean(false);
                    ctl.WriteInt(HfxProtocol.VERSION_CODE);
                    ctl.Close();
                    continue;
                }
                ctl.WriteBoolean(true);
                ctl.WriteInt(interfaceList.Count);
                foreach (ServerNetInterface netInterface in interfaceList)
                {
                    byte[] address = netInterface.Address.GetAddressBytes();
                    ctl.WriteUTF(netInterface.Name);
                    ctl.WriteByte((byte)address.Length);
                    ctl.Write(address);
                    if (netInterface.ClientBindAddress == null)
                    {
                        ctl.WriteByte(0);
                    }
                    else
                    {
                        byte[] bAddress = netInterface.ClientBindAddress.GetAddressBytes();
                        ctl.WriteByte((byte)bAddress.Length);
                        ctl.Write(bAddress);
                    }
                }

                conns = new List<TransferConnection>(interfaceList.Count);
                failedCount = 0;
                for (int i = 0; i < interfaceList.Count; i++)
                {
                    bool succeed = ctl.ReadBoolean();
                    string name = ctl.ReadUTF();
                    if (succeed)
                    {
                        conns.Add(new TransferConnection(name, new DataByteChannel(serverSocket.Accept())));
                        ctl.WriteBoolean(true);
                        callback.OnAccepted(name);
                    }
                    else
                    {
                        failedCount++;
                        callback.OnAcceptFailed(name);
                    }
                }
                if (conns.Count == 0)
                {
                    ctl.Close();
                    continue; // 等待下一个客户端
                }
                break;
            }

            ctl.WriteInt(remoteBufferCount);
            if (!ctl.ReadBoolean())
            {
                callback.OnError(new IOException("Client out of memory / refused buffers"));
                CloseListener();
                return;
            }
            for (int i = 0; i < localBufferCount; i++)
            {
                try
                {
                    buffers.Add(new byte[FileBlock.BLOCK_SIZE]);
                }
                catch (OutOfMemoryException)
                {
                    buffers.Clear();
                    ctl.WriteBoolean(false);
                    CloseListener();
                    callback.OnError(new IOException("Server memory error while allocating buffers"));
                    return;
                }
            }
            ctl.WriteBoolean(true);
            remoteFileSystem = ctl.ReadInt();
            remoteHomeDir = ctl.ReadUTF();
            ctChannel = ctl;
            connections = conns;
            callback.OnConnectSuccess(conns.Count, failedCount);
        }

        private static bool BytesEqual(byte[] a, byte[] b)
        {
            if (a.Length != b.Length) return false;
            for (int i = 0; i < a.Length; i++)
            {
                if (a[i] != b[i]) return false;
            }
            return true;
        }

        private void CloseListener()
        {
            if (serverSocket != null)
            {
                try { serverSocket.Close(); } catch (IOException) { } catch (SocketException) { }
            }
        }

        public void Close()
        {
            buffers.Clear();
            CloseListener();
            if (connections != null)
            {
                foreach (TransferConnection connection in connections)
                {
                    try { connection.Close(); } catch (IOException) { } catch (SocketException) { }
                }
            }
        }

        public int GetRemoteFileSystem() { return remoteFileSystem; }
        public string GetRemoteHomeDir() { return remoteHomeDir; }

        public List<RemoteFile> ListLocalFiles(string path)
        {
            return HfxUtils.ListRemoteFiles(path);
        }

        public List<RemoteFile> ListClientFiles(string path)
        {
            ctChannel.WriteShort(ControllerIdentifiers.LIST_FILES);
            ctChannel.WriteUTF(path);
            int listSize = ctChannel.ReadInt();
            if (listSize == -1) return null;
            // 大小来自对端，先校验再分配（P10）
            if (listSize < 0 || listSize > 1000000)
            {
                throw new IOException("对端返回的目录项数非法: " + listSize);
            }
            List<RemoteFile> remoteFiles = new List<RemoteFile>(listSize);
            for (int i = 0; i < listSize; i++)
            {
                remoteFiles.Add(new RemoteFile(
                    ctChannel.ReadUTF(),
                    ctChannel.ReadUTF(),
                    ctChannel.ReadLong(),
                    ctChannel.ReadLong(),
                    ctChannel.ReadBoolean()));
            }
            return remoteFiles;
        }

        public bool DeleteRemoteFile(string file)
        {
            ctChannel.WriteShort(ControllerIdentifiers.DELETE_FILE);
            ctChannel.WriteUTF(file);
            return ctChannel.ReadBoolean();
        }

        public bool CreateRemoteDir(string parent, string child)
        {
            ctChannel.WriteShort(ControllerIdentifiers.MKDIR);
            ctChannel.WriteUTF(parent);
            ctChannel.WriteUTF(child);
            return ctChannel.ReadBoolean();
        }

        /** 电脑 → 客户端发送文件（客户端接收） */
        public void SendFilesToRemote(List<RemoteFile> files, FxDirectory localDir,
                                      FxDirectory remoteDir, TransferFileCallback callback)
        {
            ctChannel.WriteShort(ControllerIdentifiers.REQUEST_RECEIVE);
            SendFiles(files, localDir, remoteDir, callback);
        }

        /** 从客户端拉取文件（客户端发送，本端接收） */
        public void SendFilesToShelf(List<RemoteFile> files, FxDirectory localDir,
                                     FxDirectory remoteDir, TransferFileCallback callback)
        {
            ctChannel.WriteShort(ControllerIdentifiers.REQUEST_SEND);
            ctChannel.WriteInt(files.Count);
            foreach (RemoteFile file in files)
            {
                ctChannel.WriteUTF(file.Path);
            }
            ctChannel.WriteUTF(localDir.Path);
            ctChannel.WriteInt(localDir.FileSystem);
            ctChannel.WriteUTF(remoteDir.Path);
            ReceiveFiles(callback);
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
