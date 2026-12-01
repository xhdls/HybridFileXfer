// 剪贴板同步电脑端（协议 v2 全双工）。端口自 clipsync/ClipSyncClient.java。
//
// 连接由手机端主导：手机开启剪贴板同步时经快传控制通道发来 CLIP_SYNC_NOTIFY，
// 本端才开始连接手机 5940 端口；收到"已关闭"立即断开。不做后台盲连重试。
//
// 全双工防回环：每条消息带 origin 设备标识；本端刚收到写入的内容不会被再次推回，
// 两端共享 lastSent/lastIncoming 状态，杜绝回声循环。
//
// 线程模型（Windows 剪贴板必须在 STA 线程访问）：
//   会话线程：连接 + 读循环（手机 → 电脑），把"写入剪贴板"操作投递给 STA 线程；
//   STA 线程：处理写入队列 + 轮询本机剪贴板（电脑 → 手机）+ 周期 PING。
//
// 会话隔离（2026-09-14 修复 P1/P2）：
//   所有每会话状态都收进 Session 对象，不再用静态字段。旧会话收尾只清自己那份，
//   不会再抹掉新会话的 Channel/Running；worker 的退出条件也只看自己 Session 的 Running，
//   重复开关不会再残留轮询线程。
using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace HybridFileXferCs
{
    static class ClipSyncClient
    {
        private const int CONNECT_TIMEOUT_MS = 5000;
        private const int POLL_INTERVAL_MS = 500;
        private const int PING_TICKS = 20; // 每 10 秒一个 PING，让 TCP 层尽早暴露断线

        // 剪贴板协议常量（与手机端 clipsync 一致）
        private const short CLIP_TEXT = 0;  // writeUTF(origin) + writeUTF(text)
        private const short CLIP_IMAGE = 1; // writeUTF(origin) + writeUTF(mime) + writeInt(len) + bytes
        private const short PING = 2;
        private const short SHUTDOWN = 3;
        private static readonly byte[] ClientHeader = Encoding.UTF8.GetBytes("CLIPSYNC_CLIENT");

        /** 一次剪贴板会话的全部可变状态。放进对象，会话之间互不干扰。 */
        private sealed class Session
        {
            public readonly int Id;
            public volatile Socket Socket;
            public volatile DataByteChannel Channel;
            /** 握手完成、可同步中（worker 的运行条件） */
            public volatile bool Running;
            /** 被显式停止过（用于抑制"连接断开"这类误导性提示） */
            public volatile bool Stopped;
            /** 最近一次推送的内容（防回环：与收到的内容区分） */
            public volatile string LastSentText;
            public volatile int LastSentImageHash;
            /** 最近一次从手机收到并写入本机剪贴板的内容（防回环：轮询到它时跳过） */
            public volatile string LastIncomingText;
            public volatile int LastIncomingImageHash;
            /** 上次处理过的剪贴板序号，用于避免每 500ms 重复读取/编码 */
            public volatile uint LastClipboardSeq;
            public readonly Queue<Action> ClipboardOps = new Queue<Action>();

            public Session(int id) { Id = id; }
        }

        private static readonly object sessionLock = new object();
        private static readonly object sendLock = new object();
        private static volatile Session current;
        private static int sessionSeq;

        // 本机唯一标识（主机名 + 随机串），随每条消息发送，供对端防回环
        private static readonly string ownId = BuildId();

        private static string BuildId()
        {
            string host = "PC";
            try { host = Dns.GetHostName(); } catch (Exception) { }
            return host + "-" + new Random().Next(0xFFFF).ToString("x");
        }

        private static int HashBytes(byte[] b)
        {
            int h = 17;
            for (int i = 0; i < b.Length; i++) h = h * 31 + b[i];
            return h;
        }

        private static string Preview(string text)
        {
            string one = text.Replace('\n', ' ').Replace('\r', ' ').Trim();
            return one.Length > 40 ? one.Substring(0, 40) + "…" : one;
        }

        /** 收到"已开启"通知：先清理旧连接，再建立一条全新的剪贴板通道 */
        public static void StartBackground(string host)
        {
            lock (sessionLock)
            {
                StopSession(current, false);
                Session s = new Session(++sessionSeq);
                current = s;
                Thread t = new Thread(delegate() { SessionEntry(s, host); });
                t.IsBackground = true;
                t.Name = "ClipSync-Session-" + s.Id;
                t.Start();
            }
        }

        /** 收到"已关闭"通知（或会话结束）：立即断开剪贴板通道 */
        public static void StopBackground()
        {
            lock (sessionLock)
            {
                StopSession(current, true);
            }
        }

        /**
         * 停掉指定会话。只清理这个会话自己的状态——
         * 若它已不是 current（外面已开了新会话），就不碰任何共享状态，
         * 避免旧会话收尾把新会话的 Channel/Running 抹掉导致"电脑→手机"静默失效。
         */
        private static void StopSession(Session s, bool verbose)
        {
            if (s == null) return;
            if (current == s) current = null;
            s.Stopped = true;
            s.Running = false;
            Socket sc = s.Socket;
            if (sc != null)
            {
                try { sc.Close(); } catch (IOException) { } catch (SocketException) { }
                s.Socket = null;
            }
            if (verbose)
            {
                Console.WriteLine("[剪贴板同步] 已按手机端通知关闭");
            }
        }

        private static void SessionEntry(Session s, string host)
        {
            try
            {
                RunSession(s, host, 5940);
            }
            catch (Exception)
            {
                // 不是被主动停止的才提示，避免"关闭后仍报连不上"的误导
                if (!s.Stopped)
                {
                    Console.WriteLine("[剪贴板同步] 未能连接手机 5940 端口（手机端可能未开启剪贴板同步）");
                }
            }
            finally
            {
                s.Running = false;
                if (current == s)
                {
                    Console.WriteLine("[剪贴板同步] 已停止，等待手机端重新开启剪贴板同步...");
                    lock (sessionLock) { if (current == s) current = null; }
                }
            }
        }

        private static void RunSession(Session s, string host, int port)
        {
            Socket sock = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            s.Socket = sock;
            DataByteChannel ch = null;
            try
            {
                IAsyncResult ar = sock.BeginConnect(host, port, null, null);
                if (!ar.AsyncWaitHandle.WaitOne(CONNECT_TIMEOUT_MS) || !sock.Connected)
                    throw new IOException("connect timeout");
                sock.EndConnect(ar);
                try { sock.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true); }
                catch (SocketException) { }

                ch = new DataByteChannel(sock);
                s.Channel = ch;

                // 1) 握手：CLIPSYNC_CLIENT 头 + 版本号（大端 + UTF-8，与手机端一致）
                ch.Write(ClientHeader);
                ch.WriteInt(2); // Protocol.VERSION_CODE (v2)

                // 2) 回执：版本是否匹配 + 设备名
                if (!ch.ReadBoolean())
                {
                    int remoteVer = ch.ReadInt();
                    Console.Error.WriteLine("[剪贴板同步] 协议版本不一致: 电脑端=2 手机端=" + remoteVer
                        + "，请两端同时升级");
                    return;
                }
                string deviceName = ch.ReadUTF();
                Console.WriteLine("[剪贴板同步] 已连接: " + deviceName
                    + "，电脑与手机剪贴板将双向同步（复制任一端，另一端可粘贴）");

                // 3) 启动 STA 剪贴板工作线程（电脑 → 手机方向）
                s.LastSentText = null; s.LastSentImageHash = 0;
                s.LastIncomingText = null; s.LastIncomingImageHash = 0;
                s.LastClipboardSeq = 0;
                s.Running = true;
                Thread worker = new Thread(delegate() { ClipboardWorker(s); });
                worker.SetApartmentState(ApartmentState.STA);
                worker.IsBackground = true;
                worker.Name = "ClipSync-Clipboard-" + s.Id;
                worker.Start();

                // 4) 读循环（手机 → 电脑方向）
                try
                {
                    CommandLoop(s, ch);
                }
                catch (IOException)
                {
                    if (s.Running && !s.Stopped) Console.WriteLine("[剪贴板同步] 连接断开");
                }
            }
            finally
            {
                // 只清自己的状态；绝不动 current / 不动别的会话
                s.Running = false;
                try { sock.Close(); } catch (IOException) { } catch (SocketException) { }
                if (s.Socket == sock) s.Socket = null;
                if (s.Channel == ch) s.Channel = null;
            }
        }

        // ==================== 手机 → 电脑方向（会话线程） ====================

        private static void CommandLoop(Session s, DataByteChannel ch)
        {
            while (true)
            {
                short command = ch.ReadShort();
                switch (command)
                {
                    case CLIP_TEXT:
                        {
                            ch.ReadUTF(); // origin（防回环标识，多端同步时使用）
                            string text = ch.ReadUTF();
                            // 记录为"本机刚收到并写入"，轮询检测到该内容时不再推回
                            s.LastIncomingText = text;
                            s.LastIncomingImageHash = 0;
                            EnqueueClipboard(s, delegate { ClipboardIO.SetText(text);
                                Console.WriteLine("[已同步文本] (" + text.Length + " char) " + Preview(text)); });
                            break;
                        }
                    case CLIP_IMAGE:
                        {
                            ch.ReadUTF(); // origin
                            string mime = ch.ReadUTF();
                            int length = ch.ReadInt();
                            if (length <= 0 || length > 64 * 1024 * 1024)
                            {
                                Console.Error.WriteLine("[剪贴板同步] 图片长度越界: " + length);
                                break;
                            }
                            byte[] bytes = new byte[length];
                            ch.ReadFully(bytes, 0, length);
                            s.LastIncomingImageHash = HashBytes(bytes);
                            s.LastIncomingText = null;
                            EnqueueClipboard(s, delegate { ClipboardIO.SetImage(bytes);
                                Console.WriteLine("[已同步图片] " + (bytes.Length / 1024) + " KB (" + mime + ")"); });
                            break;
                        }
                    case PING:
                        // 心跳，无需处理
                        break;
                    case SHUTDOWN:
                        return;
                    default:
                        Console.Error.WriteLine("[剪贴板同步] 未知命令 " + command + "，重连以重新同步");
                        return;
                }
            }
        }

        private static void EnqueueClipboard(Session s, Action op)
        {
            lock (s.ClipboardOps) { s.ClipboardOps.Enqueue(op); }
        }

        // ==================== 电脑 → 手机方向（STA 剪贴板线程） ====================

        private static void ClipboardWorker(Session s)
        {
            int pingTicks = 0;
            // 只看本会话自己的 Running：重复开关不会再残留旧线程（P2）
            while (s.Running)
            {
                try
                {
                    // 1) 处理"写入剪贴板"队列（手机 → 电脑的落点）
                    Action[] ops = null;
                    lock (s.ClipboardOps)
                    {
                        if (s.ClipboardOps.Count > 0)
                        {
                            ops = s.ClipboardOps.ToArray();
                            s.ClipboardOps.Clear();
                        }
                    }
                    if (ops != null)
                    {
                        foreach (Action op in ops) op();
                    }

                    // 2) 轮询本机剪贴板（电脑 → 手机）
                    DataByteChannel ch = s.Channel;
                    Socket sock = s.Socket;
                    if (ch != null && sock != null && sock.Connected)
                    {
                        PollClipboard(s, ch);

                        // 3) 周期 PING
                        if (++pingTicks >= PING_TICKS)
                        {
                            pingTicks = 0;
                            try
                            {
                                lock (sendLock) { ch.WriteShort(PING); }
                            }
                            catch (IOException) { return; }
                        }
                    }
                }
                catch (IOException) { return; }
                catch (ThreadInterruptedException) { return; }
                catch (Exception) { }
                if (!s.Running) return;
                Thread.Sleep(POLL_INTERVAL_MS);
            }
        }

        /** 轮询电脑剪贴板，内容变化则推送给手机（防回环：跳过自己刚写入的内容） */
        private static void PollClipboard(Session s, DataByteChannel ch)
        {
            // 先用剪贴板序号做一次便宜的"变了没有"判断（P11）。
            // 否则剪贴板里只要放着一张图，就会每 500ms 重新编码一次 PNG，持续吃满一个核。
            uint seq = ClipboardIO.GetSequenceNumber();
            if (seq != 0 && seq == s.LastClipboardSeq) return;
            s.LastClipboardSeq = seq;

            string text = ClipboardIO.ReadText();
            if (text != null && text.Length > 0)
            {
                if (!text.Equals(s.LastSentText) && !text.Equals(s.LastIncomingText))
                {
                    int bytes = Encoding.UTF8.GetByteCount(text);
                    if (bytes > DataByteChannel.MAX_UTF_BYTES)
                    {
                        // 超长文本 writeUTF 会抛异常导致轮询线程静默退出；先拦截并清晰提示，连接保持
                        s.LastSentText = text;
                        s.LastSentImageHash = 0;
                        Console.WriteLine("[剪贴板同步] 电脑剪贴板文本过长（" + text.Length + " 字符 / "
                            + (bytes / 1024) + " KB），超过单条上限 " + DataByteChannel.MAX_UTF_BYTES
                            + " 字节（约 2 万汉字），本次未同步。请精简或分段后重新复制。");
                        return;
                    }
                    s.LastSentText = text;
                    s.LastSentImageHash = 0;
                    lock (sendLock)
                    {
                        ch.WriteShort(CLIP_TEXT);
                        ch.WriteUTF(ownId);
                        ch.WriteUTF(text);
                    }
                    Console.WriteLine("[已同步文本到手机] (" + text.Length + " char) " + Preview(text));
                }
                return;
            }

            byte[] img = ClipboardIO.ReadImagePng();
            if (img != null && img.Length > 0)
            {
                int h = HashBytes(img);
                if (h != s.LastSentImageHash && h != s.LastIncomingImageHash)
                {
                    s.LastSentImageHash = h;
                    s.LastSentText = null;
                    lock (sendLock)
                    {
                        ch.WriteShort(CLIP_IMAGE);
                        ch.WriteUTF(ownId);
                        ch.WriteUTF("image/png");
                        ch.WriteInt(img.Length);
                        ch.Write(img);
                    }
                    Console.WriteLine("[已同步图片到手机] " + (img.Length / 1024) + " KB");
                }
            }
        }
    }
}
