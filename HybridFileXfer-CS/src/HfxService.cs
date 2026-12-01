// 传输编排基类：sendFiles / receiveFiles 的多线程调度。端口自 core/HFXService.java。
// Java 的 FutureTask+Thread 在此用后台线程 + 异常槽位等价实现。
using System;
using System.Collections.Generic;
using System.IO;
using System.Threading;

namespace HybridFileXferCs
{
    abstract class HfxService
    {
        protected readonly BufferPool buffers = new BufferPool();
        protected DataByteChannel ctChannel;
        protected List<TransferConnection> connections;

        protected HfxService() { }

        /** 后台线程包装：捕获异常供主线程事后检查（等价 FutureTask.get() 抛出 cause） */
        private class TaskSlot
        {
            public Exception Error;
            public Thread Thread;
        }

        private static TaskSlot StartThread(string name, Action body)
        {
            TaskSlot slot = new TaskSlot();
            Thread t = new Thread(delegate()
            {
                try { body(); }
                catch (ThreadInterruptedException) { }
                catch (Exception e) { slot.Error = e; }
            });
            t.IsBackground = true;
            t.Name = name;
            t.Start();
            slot.Thread = t;
            return slot;
        }

        private static string Describe(Exception e)
        {
            Exception cause = e;
            return cause.GetType().Name + ": " + cause.Message;
        }

        /**
         * 带总超时的等待（P4）。用于异常路径收尾：只等、不抛。
         * 用总超时而不是"每个线程各等 N 秒"，避免通道多时叠加成大段卡顿。
         */
        private static void JoinQuietly(List<TaskSlot> tasks, int totalTimeoutMs)
        {
            long deadline = HfxUtils.NowMs() + totalTimeoutMs;
            foreach (TaskSlot task in tasks)
            {
                int remain = (int)(deadline - HfxUtils.NowMs());
                if (remain <= 0) return;
                try { task.Thread.Join(remain); }
                catch (ThreadStateException) { }
                catch (ThreadInterruptedException) { }
            }
        }

        /**
         * 发送文件：读取线程切块 → 多通道并发上传 → 控制通道同步握手。
         * 返回值语义与 Java 一致：false = 连接已断开；true = 会话继续。
         */
        protected bool SendFiles(List<RemoteFile> fileList, FxDirectory localDir,
                                 FxDirectory remoteDir, TransferFileCallback callback)
        {
            ReadFileCall readFileCall = CreateReadFileCall(buffers, fileList, localDir, remoteDir, connections.Count);
            TaskSlot readFileTask = StartThread("FileRead", readFileCall.Run);
            // 另开一个线程读取传输流量信息，1 秒一次
            SpeedMonitor speedMonitor = new SpeedMonitor(connections, callback);
            speedMonitor.Start();
            long startTime = HfxUtils.NowMs();

            List<TaskSlot> transferTasks = new List<TaskSlot>(connections.Count);
            foreach (TransferConnection connection in connections)
            {
                SendFileCall call = new SendFileCall(readFileCall, connection, callback);
                transferTasks.Add(StartThread("UL_" + connection.IName, call.Run));
            }

            // 其中一条通道断掉，可能控制器通道也一起跟着断了
            bool complete;
            try
            {
                // 等待对方接收成功或写入硬盘时发生 IO 错误
                complete = ctChannel.ReadBoolean();
            }
            catch (IOException)
            {
                speedMonitor.Cancel();
                callback.OnIncomplete();
                return false;
            }
            speedMonitor.Cancel();

            if (!complete)
            {
                string errMsg = ctChannel.ReadUTF();
                callback.OnWriteFileError(errMsg);
                readFileCall.ShutdownByWriteError();
                // 等残留线程收工再返回（P4）：不 join 的话，它们在下一次传输开始后
                // 可能仍在往同一批通道写数据，污染后续传输。带总超时，异常情况下不会卡死。
                JoinQuietly(transferTasks, 2000);
                List<TaskSlot> readOnly = new List<TaskSlot>(1);
                readOnly.Add(readFileTask);
                JoinQuietly(readOnly, 1000);
                return true;
            }

            foreach (TaskSlot transferTask in transferTasks)
            {
                transferTask.Thread.Join();
                if (transferTask.Error != null)
                {
                    callback.OnIncomplete();
                    return false;
                }
            }

            long totalUploadTraffic = 0;
            foreach (TransferConnection connection in connections)
            {
                totalUploadTraffic += connection.ResetTotalTrafficInfo().UploadTraffic;
            }

            readFileTask.Thread.Join();
            if (readFileTask.Error != null)
            {
                string ex = Describe(readFileTask.Error);
                ctChannel.WriteBoolean(false);
                ctChannel.WriteUTF(ex);
                callback.OnReadFileError(ex);
                return true;
            }
            ctChannel.WriteBoolean(true);

            callback.OnComplete(true, totalUploadTraffic, HfxUtils.NowMs() - startTime);
            return true;
        }

        /**
         * 接收文件：多通道并发下载 → 单写线程归并落盘 → 控制通道同步握手。
         */
        protected bool ReceiveFiles(TransferFileCallback callback)
        {
            WriteFileCall writeFileCall = CreateWriteFileCall(buffers, connections.Count);
            long startTime = HfxUtils.NowMs();

            SpeedMonitor speedMonitor = new SpeedMonitor(connections, callback);
            speedMonitor.Start();

            List<TaskSlot> transferTasks = new List<TaskSlot>(connections.Count);
            for (int i = 0; i < connections.Count; i++)
            {
                TransferConnection connection = connections[i];
                ReceiveFileCall call = new ReceiveFileCall(i, connection, writeFileCall, callback);
                transferTasks.Add(StartThread("DL_" + connection.IName, call.Run));
            }
            TaskSlot writeFileTask = StartThread("FileWrite", writeFileCall.Run);
            writeFileTask.Thread.Join();
            if (writeFileTask.Error != null)
            {
                speedMonitor.Cancel();
                ctChannel.WriteBoolean(false);
                string ex = Describe(writeFileTask.Error);
                ctChannel.WriteUTF(ex);
                callback.OnWriteFileError(ex);
                return true;
            }

            foreach (TaskSlot task in transferTasks)
            {
                task.Thread.Join();
                if (task.Error != null)
                {
                    speedMonitor.Cancel();
                    // 此时没有连同控制器通道一起断掉，要通知对方：写线程没问题
                    ctChannel.WriteBoolean(true);
                    callback.OnIncomplete();
                    return false;
                }
            }
            speedMonitor.Cancel();
            ctChannel.WriteBoolean(true);
            if (ctChannel.ReadBoolean())
            {
                long totalDownloadTraffic = 0;
                foreach (TransferConnection connection in connections)
                {
                    totalDownloadTraffic += connection.ResetTotalTrafficInfo().DownloadTraffic;
                }
                callback.OnComplete(false, totalDownloadTraffic, HfxUtils.NowMs() - startTime);
            }
            else
            {
                callback.OnReadFileError(ctChannel.ReadUTF());
            }
            return true;
        }

        protected abstract WriteFileCall CreateWriteFileCall(BufferPool buffers, int dequeCount);
        protected abstract ReadFileCall CreateReadFileCall(BufferPool buffers, List<RemoteFile> files,
            FxDirectory localDir, FxDirectory remoteDir, int operateThreadCount);
    }
}
