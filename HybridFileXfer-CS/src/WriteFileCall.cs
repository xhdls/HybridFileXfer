// 写入端：按 (fileIndex, blockIndex) 归并各通道送来的分块并落盘。
// 端口自 core/WriteFileCall.java（含“同名文件存在时先删后建目录”的兼容行为）。
using System;
using System.Collections.Generic;
using System.IO;
using System.Threading;

namespace HybridFileXferCs
{
    abstract class WriteFileCall
    {
        private readonly BufferPool buffers;
        private readonly bool[] channelFinished;
        private readonly List<LinkedList<FileBlock>> dequeArray;
        private readonly object sync = new object();
        private bool canceled = false;

        protected WriteFileCall(BufferPool buffers, int dequeCount)
        {
            this.buffers = buffers;
            channelFinished = new bool[dequeCount];
            dequeArray = new List<LinkedList<FileBlock>>(dequeCount);
            for (int i = 0; i < dequeCount; i++)
            {
                dequeArray.Add(new LinkedList<FileBlock>());
            }
        }

        public void Run()
        {
            try
            {
                FileBlock block = TakeBlock();
                FileBlock lastBlock = null;
                FileStream lastChannel = null;
                long cursor = 0;

                while (block != null)
                {
                    if (block.IsDirectory)
                    {
                        TryMkdirs(block.Path);
                        SetLastModified(block.Path, block.LastModified);
                        block = TakeBlock();
                        continue;
                    }
                    // 创建文件的父目录，保证后续文件能够创建
                    CreateParentDirIfNotExists(block.Path);

                    FileStream channel;
                    if (lastBlock == null || lastBlock.Path != block.Path)
                    {
                        if (lastChannel != null)
                        {
                            CloseCurrent(lastChannel);
                            SetLastModified(lastBlock.Path, lastBlock.LastModified);
                        }
                        channel = CreateAndOpenFile(block.Path, block.TotalSize);
                        cursor = 0;
                    }
                    else
                    {
                        channel = lastChannel;
                    }

                    // 指针不一致时 seek
                    if (cursor != block.StartPosition)
                    {
                        cursor = block.StartPosition;
                        channel.Position = cursor;
                    }

                    byte[] data = block.Data;
                    channel.Write(data, 0, block.Length);
                    cursor += block.Length;
                    // 回收缓冲区块
                    buffers.Add(data);
                    lastBlock = block;
                    lastChannel = channel;
                    block = TakeBlock();
                }
                if (lastBlock != null)
                {
                    CloseCurrent(lastChannel);
                    SetLastModified(lastBlock.Path, lastBlock.LastModified);
                }
            }
            catch (Exception)
            {
                // 写入端任何异常都要取消并回收队列中的缓冲区，避免接收线程饿死
                Cancel();
                throw;
            }
        }

        private void CloseCurrent(FileStream stream)
        {
            if (stream != null)
            {
                try { stream.Close(); } catch (IOException) { }
            }
        }

        /** 接收线程从池里取空缓冲区用于装数据 */
        public byte[] GetBuffer()
        {
            return buffers.Take();
        }

        /** 标记某条通道已结束 */
        public void FinishChannel(int tIndex)
        {
            lock (sync)
            {
                channelFinished[tIndex] = true;
                Monitor.PulseAll(sync);
            }
        }

        public void Cancel()
        {
            lock (sync)
            {
                // 幂等保护（P5）：多通道会各自收到 END_OF_* 哨兵、都会调到这里。
                // 没有这行的话，同一个 byte[] 会被重复放回共享缓冲池，
                // 之后同一会话的下一次传输可能有两个通道拿到同一个数组同时写 → 落盘内容错乱。
                if (canceled) return;
                canceled = true;
                // 回收未写入硬盘的块的缓冲区
                foreach (LinkedList<FileBlock> deque in dequeArray)
                {
                    foreach (FileBlock fileBlock in deque)
                    {
                        if (fileBlock.Data != null)
                        {
                            buffers.Add(fileBlock.Data);
                        }
                    }
                    // 回收过的块从队列摘掉，避免后续再被遍历到
                    deque.Clear();
                }
                Monitor.PulseAll(sync);
            }
        }

        public void PutBlock(FileBlock block, int tIndex)
        {
            lock (sync)
            {
                dequeArray[tIndex].AddLast(block);
                Monitor.PulseAll(sync);
            }
        }

        private FileBlock TakeBlock()
        {
            lock (sync)
            {
                while (true)
                {
                    FileBlock block = TryTakeBlockInternal();
                    if (block != null) return block;

                    if (canceled || (AllChannelsFinished() && AllQueuesEmpty()))
                    {
                        return null;
                    }
                    Monitor.Wait(sync);
                }
            }
        }

        private FileBlock TryTakeBlockInternal()
        {
            FileBlock minHead = null;
            int mdqIndex = -1;

            for (int i = 0; i < dequeArray.Count; i++)
            {
                LinkedList<FileBlock> deque = dequeArray[i];
                if (deque.Count > 0)
                {
                    FileBlock head = deque.First.Value;
                    if (minHead == null || head.CompareTo(minHead) < 0)
                    {
                        minHead = head;
                        mdqIndex = i;
                    }
                }
            }
            if (minHead != null)
            {
                dequeArray[mdqIndex].RemoveFirst();
            }
            return minHead;
        }

        private bool AllChannelsFinished()
        {
            foreach (bool finished in channelFinished)
            {
                if (!finished) return false;
            }
            return true;
        }

        private bool AllQueuesEmpty()
        {
            foreach (LinkedList<FileBlock> deque in dequeArray)
            {
                if (deque.Count > 0) return false;
            }
            return true;
        }

        private void SetLastModified(string file, long time)
        {
            if (!SetFileLastModified(file, time))
            {
                Console.WriteLine("Warning! file cannot set last modified:" + file);
            }
        }

        protected abstract void CreateParentDirIfNotExists(string path);
        protected abstract void TryMkdirs(string path);
        protected abstract FileStream CreateAndOpenFile(string path, long length);
        protected abstract bool SetFileLastModified(string path, long time);
    }
}
