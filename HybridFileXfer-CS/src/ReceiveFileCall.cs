// 接收线程：从传输通道读块并交给写入端归并落盘。端口自 core/ReceiveFileCall.java。
using System;
using System.IO;

namespace HybridFileXferCs
{
    class ReceiveFileCall
    {
        private readonly WriteFileCall writeFileCall;
        private readonly int tIndex;
        private readonly TransferConnection connection;
        private readonly TransferFileCallback callback;
        private readonly string iName;

        public ReceiveFileCall(int tIndex, TransferConnection connection,
                               WriteFileCall writeFileCall, TransferFileCallback callback)
        {
            this.writeFileCall = writeFileCall;
            this.tIndex = tIndex;
            this.connection = connection;
            this.callback = callback;
            iName = connection.IName;
            connection.ResetTotalTrafficInfo();
        }

        public void Run()
        {
            long startTime = HfxUtils.NowMs();
            try
            {
                while (true)
                {
                    short header = connection.Channel.ReadShort();
                    switch (header)
                    {
                        case TransferIdentifiers.FOLDER:
                            {
                                int fileIndex = connection.Channel.ReadInt();
                                string path = connection.Channel.ReadUTF();
                                long lastModified = connection.Channel.ReadLong();
                                writeFileCall.PutBlock(new FileBlock(false, fileIndex, path, lastModified, 0, 0, null), tIndex);
                                break;
                            }
                        case TransferIdentifiers.FILE:
                            {
                                int fileIndex = connection.Channel.ReadInt();
                                string path = connection.Channel.ReadUTF();
                                long lastModified = connection.Channel.ReadLong();
                                long totalSize = connection.Channel.ReadLong();
                                int index = connection.Channel.ReadInt();
                                int length = connection.Channel.ReadInt();
                                callback.OnFileDownloading(iName, path,
                                    index * (long)FileBlock.BLOCK_SIZE + length, totalSize);
                                byte[] buffer = writeFileCall.GetBuffer();
                                connection.Channel.ReadFully(buffer, 0, length);
                                connection.AddDownloadedBytes(length);
                                FileBlock block = new FileBlock(true, fileIndex, path, lastModified,
                                    totalSize, index, buffer);
                                block.Length = length;
                                writeFileCall.PutBlock(block, tIndex);
                                break;
                            }
                        case TransferIdentifiers.EOF:
                            writeFileCall.FinishChannel(tIndex);
                            callback.OnChannelComplete(iName,
                                connection.GetTotalTraffic().DownloadTraffic,
                                HfxUtils.NowMs() - startTime);
                            return;
                        case TransferIdentifiers.END_OF_INTERRUPTED:
                            writeFileCall.Cancel();
                            callback.OnChannelError(iName, TransferFileCallback.ERROR_TYPE_INTERRUPT, null);
                            return;
                        case TransferIdentifiers.END_OF_READ_ERROR:
                            writeFileCall.Cancel();
                            callback.OnChannelError(iName, TransferFileCallback.ERROR_TYPE_READ_ERROR, null);
                            return;
                        case TransferIdentifiers.END_OF_WRITE_ERROR:
                            writeFileCall.Cancel();
                            callback.OnChannelError(iName, TransferFileCallback.ERROR_TYPE_WRITE_ERROR, null);
                            return;
                    }
                }
            }
            catch (IOException e)
            {
                writeFileCall.FinishChannel(tIndex);
                callback.OnChannelError(iName, TransferFileCallback.ERROR_TYPE_EXCEPTION, e.ToString());
                throw;
            }
        }
    }
}
