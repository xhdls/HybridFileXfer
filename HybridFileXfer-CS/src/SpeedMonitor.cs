// 传输速度监视线程：每秒采样一次各通道流量并回调。端口自 core/SpeedMonitorThread.java。
using System;
using System.Collections.Generic;
using System.Threading;

namespace HybridFileXferCs
{
    class SpeedMonitor
    {
        private volatile bool running = true;
        private readonly List<TransferConnection> connections;
        private readonly TransferFileCallback callback;
        private readonly Thread thread;

        public SpeedMonitor(List<TransferConnection> connections, TransferFileCallback callback)
        {
            this.connections = connections;
            this.callback = callback;
            thread = new Thread(Run);
            thread.IsBackground = true;
            thread.Name = "SpeedMonitor";
        }

        public void Start() { thread.Start(); }

        public void Cancel()
        {
            running = false;
            try { thread.Interrupt(); } catch (Exception) { }
        }

        private void Run()
        {
            while (running)
            {
                try { Thread.Sleep(1000); }
                catch (ThreadInterruptedException) { break; }
                List<TrafficInfo> trafficInfoList = new List<TrafficInfo>();
                lock (connections)
                {
                    foreach (TransferConnection channel in connections)
                    {
                        trafficInfoList.Add(channel.ResetCurrentTrafficInfo());
                    }
                }
                callback.OnSpeedInfo(trafficInfoList);
            }
        }
    }
}
