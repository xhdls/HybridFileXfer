// 读取端：把待发送文件切成 1MB 分块放入阻塞队列，供各传输通道线程消费。
// 端口自 core/ReadFileCall.java（含 0 字节文件、目录块、错误哨兵语义）。
using System;
using System.Collections.Generic;
using System.IO;
using System.Threading;

namespace HybridFileXferCs
{
    abstract class ReadFileCall
    {
        private readonly BlockingDeque<FileBlock> deque = new BlockingDeque<FileBlock>();
        private readonly BufferPool buffers;
        private readonly List<RemoteFile> files;
        private readonly FxDirectory localDir;
        private readonly FxDirectory remoteDir;
        private readonly int operateThreadCount;
        private int fileIndex = -1;

        // 当前打开的文件
        private FileStream currentStream;

        protected ReadFileCall(BufferPool buffers, List<RemoteFile> files,
                               FxDirectory localDir, FxDirectory remoteDir, int operateThreadCount)
        {
            this.buffers = buffers;
            this.files = files;
            this.localDir = localDir;
            this.remoteDir = remoteDir;
            this.operateThreadCount = operateThreadCount;
        }

        public void Run()
        {
            try
            {
                foreach (RemoteFile file in files)
                {
                    if (!FileExists(file.Path)) continue;
                    ReadToDeque(file);
                    if (file.IsDirectory)
                    {
                        ListFilesAndRead(file);
                    }
                }
                for (int i = 0; i < operateThreadCount; i++)
                {
                    deque.Add(FileBlock.EndPoint);
                }
            }
            catch (ThreadInterruptedException)
            {
                // 被上层中断（写入端已报错）：等待通道自行取走哨兵或关闭
                throw;
            }
            catch (Exception)
            {
                // 读取错误：向每条通道投放 READ_ERROR 哨兵
                for (int i = 0; i < operateThreadCount; i++)
                {
                    deque.Add(FileBlock.ReadError);
                }
                // 用 throw 而不是 throw e：后者会把原始堆栈重置到这里，排查时看不到真正的出错位置（P12）
                throw;
            }
        }

        private void ListFilesAndRead(RemoteFile folder)
        {
            List<RemoteFile> children = ListFiles(folder.Path);
            if (children != null)
            {
                foreach (RemoteFile file in children)
                {
                    ReadToDeque(file);
                    if (file.IsDirectory)
                    {
                        ListFilesAndRead(file); // 递归遍历子文件夹
                    }
                }
            }
        }

        private void ReadToDeque(RemoteFile file)
        {
            fileIndex++;
            if (file.IsDirectory)
            {
                deque.Add(new FileBlock(false, fileIndex,
                    localDir.GenerateTransferPath(file.Path, remoteDir),
                    file.LastModified, 0, 0, null));
                return;
            }

            currentStream = OpenFile(file.Path);
            long length = currentStream.Length;
            long lastModified = file.LastModified;
            long remaining = length;
            if (length == 0)
            {
                byte[] buffer = buffers.Take();
                FileBlock block = new FileBlock(true, fileIndex,
                    localDir.GenerateTransferPath(file.Path, remoteDir),
                    lastModified, length, 0, buffer);
                block.Length = 0;
                deque.Add(block);
                CloseFile();
                return;
            }
            int i = 0;
            while (remaining > 0)
            {
                int blkSize = (int)Math.Min(remaining, FileBlock.BLOCK_SIZE);
                byte[] buffer = buffers.Take();
                int offset = 0;
                while (offset < blkSize)
                {
                    int n = currentStream.Read(buffer, offset, blkSize - offset);
                    if (n <= 0) throw new IOException("读取文件时流意外结束: " + file.Path);
                    offset += n;
                }
                FileBlock block = new FileBlock(true, fileIndex,
                    localDir.GenerateTransferPath(file.Path, remoteDir),
                    lastModified, length, i, buffer);
                block.Length = blkSize;
                deque.Add(block);
                remaining -= blkSize;
                i++;
            }
            CloseFile();
        }

        public void RecycleBuffer(byte[] buffer) { buffers.Add(buffer); }

        /** 阻塞取块；上层线程被强制结束时抛 ThreadInterruptedException */
        public FileBlock TakeBlock()
        {
            return deque.Take();
        }

        /** 当对方写入发生错误时 */
        public void ShutdownByWriteError()
        {
            RecycleAllBuffer();
            for (int i = 0; i < operateThreadCount; i++)
            {
                deque.AddFirst(FileBlock.WriteError);
            }
        }

        /** 当其中任意一条通道断开时 */
        public void ShutdownByConnectionBreak()
        {
            RecycleAllBuffer();
            for (int i = 0; i < operateThreadCount - 1; i++)
            {
                deque.AddFirst(FileBlock.Interrupt);
            }
        }

        private void RecycleAllBuffer()
        {
            foreach (FileBlock fileBlock in deque.Drain())
            {
                if (fileBlock.Data != null)
                {
                    RecycleBuffer(fileBlock.Data);
                }
            }
        }

        protected abstract bool FileExists(string path);
        protected abstract List<RemoteFile> ListFiles(string path);

        private FileStream OpenFile(string path)
        {
            currentStream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
            return currentStream;
        }

        private void CloseFile()
        {
            if (currentStream != null)
            {
                try { currentStream.Close(); } catch (IOException) { }
                currentStream = null;
            }
        }
    }
}
