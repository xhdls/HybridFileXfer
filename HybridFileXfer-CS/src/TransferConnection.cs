// 传输连接：一条通道的流量统计与关闭。端口自 core/TransferConnection.java。
using System;

namespace HybridFileXferCs
{
    class TransferConnection
    {
        private readonly object sync = new object();
        private TrafficInfo currentTraffic;
        private TrafficInfo totalTraffic;

        public readonly string IName;
        public readonly DataByteChannel Channel;

        public TransferConnection(string iName, DataByteChannel channel)
        {
            IName = iName; Channel = channel;
            currentTraffic = new TrafficInfo(iName);
            totalTraffic = new TrafficInfo(iName);
        }

        public void AddUploadedBytes(long byteCount)
        {
            lock (sync)
            {
                currentTraffic.UploadTraffic += byteCount;
                totalTraffic.UploadTraffic += byteCount;
            }
        }

        public void AddDownloadedBytes(long byteCount)
        {
            lock (sync)
            {
                currentTraffic.DownloadTraffic += byteCount;
                totalTraffic.DownloadTraffic += byteCount;
            }
        }

        public TrafficInfo ResetCurrentTrafficInfo()
        {
            lock (sync)
            {
                TrafficInfo info = currentTraffic;
                currentTraffic = new TrafficInfo(IName);
                return info;
            }
        }

        public TrafficInfo ResetTotalTrafficInfo()
        {
            lock (sync)
            {
                TrafficInfo info = totalTraffic;
                totalTraffic = new TrafficInfo(IName);
                return info;
            }
        }

        public TrafficInfo GetTotalTraffic()
        {
            lock (sync) { return totalTraffic; }
        }

        public void Close()
        {
            Channel.Close();
        }
    }
}
