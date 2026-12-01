// 发送线程：从读取队列取块并写入传输通道。端口自 core/SendFileCall.java。
using System;

namespace HybridFileXferCs
{
    class SendFileCall
    {
        private readonly ReadFileCall readFileCall;
        private readonly TransferConnection connection;
        private readonly TransferFileCallback callback;

        public SendFileCall(ReadFileCall readFileCall, TransferConnection connection,
                            TransferFileCallback callback)
        {
            this.readFileCall = readFileCall;
            this.connection = connection;
            this.callback = callback;
            connection.ResetTotalTrafficInfo();
        }

        public void Run()
        {
            FileBlock fileBlock = null;
            try
            {
                long startTime = HfxUtils.NowMs();
                while (true)
                {
                    fileBlock = readFileCall.TakeBlock();
                    // -1 为特殊哨兵块
                    if (fileBlock.FileIndex == -1)
                    {
                        if (fileBlock == FileBlock.EndPoint)
                        {
                            connection.Channel.WriteShort(TransferIdentifiers.EOF);
                            callback.OnChannelComplete(connection.IName,
                                connection.GetTotalTraffic().UploadTraffic,
                                HfxUtils.NowMs() - startTime);
                        }
                        else if (fileBlock == FileBlock.Interrupt)
                        {
                            connection.Channel.WriteShort(TransferIdentifiers.END_OF_INTERRUPTED);
                            callback.OnChannelError(connection.IName, TransferFileCallback.ERROR_TYPE_INTERRUPT, null);
                        }
                        else if (fileBlock == FileBlock.ReadError)
                        {
                            connection.Channel.WriteShort(TransferIdentifiers.END_OF_READ_ERROR);
                            callback.OnChannelError(connection.IName, TransferFileCallback.ERROR_TYPE_READ_ERROR, null);
                        }
                        else if (fileBlock == FileBlock.WriteError)
                        {
                            connection.Channel.WriteShort(TransferIdentifiers.END_OF_WRITE_ERROR);
                            callback.OnChannelError(connection.IName, TransferFileCallback.ERROR_TYPE_WRITE_ERROR, null);
                        }
                        break;
                    }
                    connection.Channel.WriteShort(fileBlock.IsFile ? TransferIdentifiers.FILE
                                                                   : TransferIdentifiers.FOLDER);
                    connection.Channel.WriteInt(fileBlock.FileIndex);
                    connection.Channel.WriteUTF(fileBlock.Path);
                    connection.Channel.WriteLong(fileBlock.LastModified);
                    if (!fileBlock.IsFile) continue;
                    connection.Channel.WriteLong(fileBlock.TotalSize);
                    connection.Channel.WriteInt(fileBlock.Index);
                    connection.Channel.WriteInt(fileBlock.Length);

                    callback.OnFileUploading(connection.IName, fileBlock.Path,
                        fileBlock.StartPosition + fileBlock.Length, fileBlock.TotalSize);

                    connection.Channel.Write(fileBlock.Data, 0, fileBlock.Length);
                    readFileCall.RecycleBuffer(fileBlock.Data);
                    connection.AddUploadedBytes(fileBlock.Length);
                }
            }
            catch (Exception e)
            {
                // 发生异常时通知其他传输通道停止传输
                if (fileBlock != null && fileBlock.Data != null)
                {
                    // 回收分块缓冲区，否则这块缓冲区就丢了
                    readFileCall.RecycleBuffer(fileBlock.Data);
                }
                readFileCall.ShutdownByConnectionBreak();
                callback.OnChannelError(connection.IName, TransferFileCallback.ERROR_TYPE_EXCEPTION, e.ToString());
                throw;
            }
        }
    }
}
