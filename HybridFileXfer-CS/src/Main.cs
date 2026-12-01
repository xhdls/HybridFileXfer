// 程序入口：参数解析、自动搜索、ADB 连接、电脑服务端模式 REPL。
// 端口自 Java Main.java，并吸收 start.exe 启动器的"断开不关窗"体验：
// 无参数双击运行时，会话结束后回到重新搜索提示，输入 exit 或关窗才退出。
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Threading;

namespace HybridFileXferCs
{
    static class MainProgram
    {
        /** --no-clipsync：禁用内置剪贴板同步（改用独立托盘程序时加此参数） */
        public static bool NoClipSync = false;

        private class ConsoleConnectCallback : ConnectServerCallback
        {
            public override void OnConnectingControlChannel(string address, int port)
            {
                Strings.Printf("connecting_control_channel", address);
            }

            public override void OnVersionMismatch(int localVersion, int remoteVersion)
            {
                Strings.Printf("version_mismatch", localVersion, remoteVersion);
            }

            public override void OnConnectControlFailed()
            {
                Strings.Printf("connect_control_failed");
            }

            public override void OnConnectingTransferChannel(string name, IPAddress inetAddress, IPAddress bindAddress)
            {
                Strings.Printf("connecting_transfer_channel", name, inetAddress.ToString(),
                    bindAddress == null ? "null" : bindAddress.ToString());
            }

            public override void OnConnectTransferChannelFailed(string name, IPAddress inetAddress, Exception e)
            {
                Strings.Printf("connect_transfer_failed", name, inetAddress.ToString(), e.ToString());
            }

            public override void OnOOM(int createdBuffers, int requiredBuffers, long maxMemoryMB, string osArch)
            {
                Strings.Printf("out_of_memory", createdBuffers, requiredBuffers, maxMemoryMB);
                if (osArch != null && !osArch.Contains("64"))
                {
                    Strings.Printf("java_32bit_warning");
                }
            }

            public override void OnRemoteOOM()
            {
                Strings.Printf("remote_out_of_memory");
            }

            public override void OnConnectSuccess(List<string> channelNames, List<string> failedChannelNames)
            {
                if (failedChannelNames.Count == 0)
                {
                    Strings.Printf("connect_success");
                }
                else if (channelNames.Count == 0)
                {
                    Strings.Printf("all_transfer_channels_failed", string.Join(", ", failedChannelNames.ToArray()));
                }
                else
                {
                    Strings.Printf("connect_partial_success",
                        string.Join(", ", channelNames.ToArray()),
                        string.Join(", ", failedChannelNames.ToArray()));
                }
            }
        }

        private class ConsoleClientCallback : ClientCallBack
        {
            public override void OnReceiving() { Strings.Printf("receiving_files"); }
            public override void OnSending() { Strings.Printf("sending_files"); }
            public override void OnExit() { Strings.Printf("client_exit"); }

            public override void OnChannelComplete(string iName, long traffic, long time)
            {
                Strings.Printf("channel_complete", iName, time == 0 ? "∞" : HfxUtils.FormatSpeed(traffic / time * 1000));
            }

            public override void OnChannelError(string iName, int errorType, string message)
            {
                switch (errorType)
                {
                    case TransferFileCallback.ERROR_TYPE_EXCEPTION:
                        Strings.Printf("channel_error_exception", iName, message);
                        break;
                    case TransferFileCallback.ERROR_TYPE_INTERRUPT:
                        Strings.Printf("channel_error_interrupt", iName);
                        break;
                    case TransferFileCallback.ERROR_TYPE_READ_ERROR:
                        Strings.Printf("channel_error_read", iName);
                        break;
                    case TransferFileCallback.ERROR_TYPE_WRITE_ERROR:
                        Strings.Printf("channel_error_write", iName);
                        break;
                }
            }

            public override void OnReadFileError(string message) { Strings.Printf("file_read_error", message); }
            public override void OnWriteFileError(string message) { Strings.Printf("file_write_error", message); }

            public override void OnComplete(bool isUpload, long traffic, long time)
            {
                long t = time <= 0 ? 1 : time; // 计时粒度内完成的快速传输，避免除零
                if (isUpload)
                {
                    Strings.Printf("upload_complete", HfxUtils.FormatSpeed(traffic / t * 1000),
                        HfxUtils.FormatTime(time), HfxUtils.FormatFileSize(traffic));
                }
                else
                {
                    Strings.Printf("download_complete", HfxUtils.FormatSpeed(traffic / t * 1000),
                        HfxUtils.FormatTime(time), HfxUtils.FormatFileSize(traffic));
                }
            }

            public override void OnIncomplete() { Strings.Printf("transfer_failed"); }
        }

        private class ConsoleTransferCallback : TransferFileCallback
        {
            public override void OnFileUploading(string iName, string path, long targetSize, long totalSize)
            {
                Console.WriteLine("[上传] " + iName + " " + path + " "
                    + HfxUtils.FormatFileSize(targetSize) + "/" + HfxUtils.FormatFileSize(totalSize));
            }

            public override void OnFileDownloading(string iName, string path, long targetSize, long totalSize)
            {
                Console.WriteLine("[下载] " + iName + " " + path + " "
                    + HfxUtils.FormatFileSize(targetSize) + "/" + HfxUtils.FormatFileSize(totalSize));
            }

            public override void OnChannelComplete(string iName, long traffic, long time)
            {
                Console.WriteLine("[通道完成] " + iName + " 平均 "
                    + (time == 0 ? "∞" : HfxUtils.FormatSpeed(traffic / time * 1000)));
            }

            public override void OnChannelError(string iName, int errorType, string message)
            {
                Console.WriteLine("[通道错误] " + iName + " " + errorType + " " + message);
            }

            public override void OnReadFileError(string message) { Console.WriteLine("[读取错误] " + message); }
            public override void OnWriteFileError(string message) { Console.WriteLine("[写入错误] " + message); }

            public override void OnComplete(bool isUpload, long traffic, long time)
            {
                long t = time <= 0 ? 1 : time;
                Console.WriteLine((isUpload ? "[发送完成] " : "[接收完成] ")
                    + HfxUtils.FormatSpeed(traffic / t * 1000) + " "
                    + HfxUtils.FormatTime(time) + " " + HfxUtils.FormatFileSize(traffic));
            }

            public override void OnIncomplete() { Console.WriteLine("[传输未完成]"); }
        }

        private static void Main(string[] args)
        {
            AppDomain.CurrentDomain.UnhandledException += delegate(object s, UnhandledExceptionEventArgs e)
            {
                try
                {
                    Console.Error.WriteLine("[HFX 未处理异常] " + e.ExceptionObject);
                }
                catch (Exception inner)
                {
                    try { Console.Error.WriteLine("[HFX 未处理异常] ToString 也失败: " + inner.Message); }
                    catch (Exception) { }
                }
            };

            // 控制台场景切到 UTF-8 代码页；重定向场景 .NET Framework 不吃
            // OutputEncoding，需手动以 UTF-8 重建标准流，保证中文不乱码
            try { Console.OutputEncoding = Encoding.UTF8; } catch (Exception) { }
            try { Console.InputEncoding = Encoding.UTF8; } catch (Exception) { }
            try
            {
                if (Console.IsOutputRedirected)
                {
                    Console.SetOut(new StreamWriter(Console.OpenStandardOutput(), new UTF8Encoding(false)) { AutoFlush = true });
                }
                if (Console.IsErrorRedirected)
                {
                    Console.SetError(new StreamWriter(Console.OpenStandardError(), new UTF8Encoding(false)) { AutoFlush = true });
                }
                if (Console.IsInputRedirected)
                {
                    Console.SetIn(new StreamReader(Console.OpenStandardInput(), Encoding.UTF8));
                }
            }
            catch (Exception) { }

            Dictionary<string, string> paramMap = new Dictionary<string, string>();
            ParseArguments(paramMap, args);

            // 打印版本号
            if (paramMap.ContainsKey("-v"))
            {
                Strings.Printf("version");
                return;
            }

            // 打印帮助
            if (paramMap.ContainsKey("-h"))
            {
                Strings.Printf("help_pages");
                return;
            }

            if (paramMap.ContainsKey("--no-clipsync"))
            {
                NoClipSync = true;
            }

            // 无参数（直接双击 exe / 裸启动）：进入交互模式（自动搜索 → 连接 → 断开后回到搜索）
            // 注意 --no-clipsync 是纯开关，单独用它时也应进菜单，而不是打印帮助就退出（P8）
            bool onlyFlags = true;
            foreach (KeyValuePair<string, string> kv in paramMap)
            {
                if (kv.Key != "--no-clipsync") { onlyFlags = false; break; }
            }
            if (onlyFlags)
            {
                InteractiveLoop();
                return;
            }

            // 自动搜索模式
            if (paramMap.ContainsKey("-a"))
            {
                try { AutoConnect("/"); }
                catch (IOException e) { Console.Error.WriteLine("连接已断开：" + e.Message); }
                return;
            }

            // 电脑服务端模式（支持电脑连电脑）
            if (paramMap.ContainsKey("--server"))
            {
                StartServerMode();
                return;
            }

            // 解析命令行参数
            string connect = null;
            paramMap.TryGetValue("-c", out connect);
            string homeDir = null;
            paramMap.TryGetValue("-d", out homeDir);
            string device = null;
            paramMap.TryGetValue("-s", out device);

            // 指定默认目录
            if (homeDir == null) homeDir = "/";

            // 未指定连接方式时显示 help
            if (connect == null || connect.Length == 0)
            {
                Console.Error.WriteLine(Strings.Get("control_chanel_null"));
                Strings.Printf("see_help");
                return;
            }

            if (connect == "adb")
            {
                RunAdbSession(device, homeDir);
                return;
            }
            RunClientSession(connect, 5740, homeDir);
        }

        /** 完整 ADB 连接流程：forward 5740/5940 → 连接本机代理端口。失败时直接返回 */
        private static void RunAdbSession(string device, string homeDir)
        {
            if (!ExecuteAdbForwardCommand(5740, device))
            {
                return;
            }
            Strings.Printf("adb_forward_succeed");
            // 剪贴板同步通道（端口 5940）；手机端未开启同步时后台静默重试
            ExecuteAdbForwardCommand(5940, device);
            RunClientSession("127.0.0.1", 5740, homeDir);
        }

        /** 建立一次客户端会话；结束（手机断开/用户退出）时一并停掉剪贴板同步 */
        private static void RunClientSession(string address, int port, string homeDir)
        {
            HfxClient hfxClient = new HfxClient(address, port, homeDir);
            if (hfxClient.Connect(new ConsoleConnectCallback()))
            {
                // 剪贴板同步由控制通道 CLIP_SYNC_NOTIFY 通知驱动（见 HfxClient）
                try
                {
                    hfxClient.Start(new ConsoleClientCallback());
                }
                catch (IOException e)
                {
                    Console.Error.WriteLine("连接已断开：" + e.Message);
                }
                finally
                {
                    ClipSyncClient.StopBackground();
                }
            }
        }

        /**
         * 无参数交互模式（双击运行）：菜单驱动。
         * 与旧 start.exe 体验一致：回车=自动搜索，1=手动 IP，2=ADB，3=服务端；
         * 会话结束（对端断开/exit）后回到菜单，输入 exit 或关窗才真正退出。
         */
        private static void InteractiveLoop()
        {
            while (true)
            {
                Console.WriteLine();
                Console.WriteLine("==========================================");
                Console.WriteLine(" HybridFileXfer 电脑端（协议 302）");
                Console.WriteLine("==========================================");
                Console.WriteLine("直接回车 = 自动搜索设备并连接");
                Console.WriteLine("  1 = 手动输入 IP 连接（手机/电脑均可）");
                Console.WriteLine("  2 = USB 数据线连接（ADB）");
                Console.WriteLine("  3 = 电脑服务端模式（等待手机/其他电脑连接）");
                Console.WriteLine("  4 = 退出");
                Console.Write("请选择: ");
                string line = Console.ReadLine();
                if (line == null) return;
                line = line.Trim();
                string lower = line.ToLowerInvariant();
                if (lower == "4" || lower == "exit" || lower == "quit" || lower == "q") return;

                try
                {
                    if (line.Length == 0)
                    {
                        AutoConnect("/");
                    }
                    else if (line == "1")
                    {
                        string remembered = ReadDeviceConfig()[0];
                        Console.Write("输入对方 IP"
                            + (remembered.Length > 0 ? "（直接回车 = " + remembered + "）" : "")
                            + "：");
                        string ip = Console.ReadLine();
                        if (ip == null) continue;
                        ip = ip.Trim();
                        if (ip.Length == 0) ip = remembered;
                        if (ip.Length == 0)
                        {
                            Console.WriteLine("未输入 IP");
                            continue;
                        }
                        WriteDeviceConfig(ip, null);
                        RunClientSession(ip, 5740, "/");
                    }
                    else if (line == "2")
                    {
                        string remembered = ReadDeviceConfig()[1];
                        Console.Write("USB 设备 ID（多台设备时填写，直接回车"
                            + (remembered.Length > 0 ? " = " + remembered : " = 自动识别")
                            + "）：");
                        string dev = Console.ReadLine();
                        if (dev == null) continue;
                        dev = dev.Trim();
                        if (dev.Length == 0) dev = remembered;
                        if (dev.Length > 0) WriteDeviceConfig(null, dev);
                        RunAdbSession(dev.Length > 0 ? dev : null, "/");
                    }
                    else if (line == "3")
                    {
                        StartServerMode();
                    }
                    else
                    {
                        Console.WriteLine("无效选项：" + line);
                    }
                }
                catch (IOException e)
                {
                    Console.Error.WriteLine("连接已断开：" + e.Message);
                }
                catch (Exception e)
                {
                    Console.Error.WriteLine("出错了：" + e.Message);
                }
                finally
                {
                    ClipSyncClient.StopBackground();
                }
            }
        }

        /** 记忆文件与旧 start.exe 同路径同格式（hybridfilexfer_device.ini），升级后原有记忆仍可用 */
        private static string DeviceConfigPath()
        {
            return Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "hybridfilexfer_device.ini");
        }

        /** 返回 { wireless_ip, device_id }；文件缺失/损坏时返回空串 */
        private static string[] ReadDeviceConfig()
        {
            string ip = "";
            string dev = "";
            try
            {
                string path = DeviceConfigPath();
                if (File.Exists(path))
                {
                    foreach (string raw in File.ReadAllLines(path, Encoding.UTF8))
                    {
                        string l = raw.Trim();
                        if (l.StartsWith("wireless_ip=", StringComparison.OrdinalIgnoreCase))
                        {
                            ip = l.Substring(12).Trim();
                        }
                        else if (l.StartsWith("device_id=", StringComparison.OrdinalIgnoreCase))
                        {
                            dev = l.Substring(10).Trim();
                        }
                    }
                }
            }
            catch (Exception) { }
            return new string[] { ip, dev };
        }

        /** 传 null 的字段保持原值不动 */
        private static void WriteDeviceConfig(string ip, string dev)
        {
            try
            {
                string[] cur = ReadDeviceConfig();
                if (ip == null) ip = cur[0];
                if (dev == null) dev = cur[1];
                File.WriteAllLines(DeviceConfigPath(),
                    new string[] { "wireless_ip=" + ip, "device_id=" + dev }, Encoding.UTF8);
            }
            catch (Exception) { }
        }

        /** 自动搜索局域网中的服务器，单台直接连接，多台让用户选择。 */
        private static void AutoConnect(string homeDir)
        {
            Console.WriteLine("正在搜索局域网中的 HybridFileXfer 设备...");
            List<DiscoveredServer> servers = DiscoveryClient.Discover(2500);
            if (servers.Count == 0)
            {
                Console.Error.WriteLine(Strings.Get("discover_no_device"));
                return;
            }
            Strings.Printf("discover_found", servers.Count);
            for (int i = 0; i < servers.Count; i++)
            {
                Console.WriteLine("  [" + (i + 1) + "] " + servers[i]);
            }
            DiscoveredServer target = servers[0];
            if (servers.Count > 1)
            {
                Console.Write(Strings.Get("discover_choose", servers.Count));
                string line = Console.ReadLine();
                int idx;
                if (line == null || !int.TryParse(line.Trim(), out idx)
                    || idx < 1 || idx > servers.Count)
                {
                    Console.Error.WriteLine(Strings.Get("invalid_choice"));
                    return;
                }
                target = servers[idx - 1];
            }
            ConnectToDiscoveredServer(target, homeDir);
        }

        private static void ConnectToDiscoveredServer(DiscoveredServer server, string homeDir)
        {
            foreach (string ip in server.Ips)
            {
                Strings.Printf("connecting_control_channel", ip);
                HfxClient client = new HfxClient(ip, server.Port, homeDir);
                if (client.Connect(new ConsoleConnectCallback()))
                {
                    if (server.Platform == "pc")
                    {
                        Console.WriteLine("对端是电脑端（主控）。传输命令（ls/rls/send/get 等）"
                            + "请在对端电脑的窗口中操作，本窗口保持待机即可；"
                            + "若要本机做主控，请在另一台电脑运行 --server 后用 -c 连接。");
                    }
                    try
                    {
                        client.Start(new ConsoleClientCallback());
                    }
                    catch (IOException e)
                    {
                        Console.Error.WriteLine("连接已断开：" + e.Message);
                    }
                    finally
                    {
                        ClipSyncClient.StopBackground();
                    }
                    return;
                }
            }
            Console.Error.WriteLine(Strings.Get("discover_connect_failed", server.ToString()));
        }

        /** 启动电脑服务端模式，等待手机/电脑客户端连接。 */
        private static void StartServerMode()
        {
            List<ServerNetInterface> interfaces = GetLocalInterfaces();
            if (interfaces.Count == 0)
            {
                Console.Error.WriteLine("未找到可用的本机网络接口，无法作为服务端。");
                return;
            }
            HfxServer server = new HfxServer();
            string userName = Environment.UserName;
            if (string.IsNullOrEmpty(userName)) userName = "PC";
            DiscoveryServer discovery = new DiscoveryServer(userName + "-HybridFileXfer", "pc", 5740);
            discovery.Start();
            Console.WriteLine("已启动自动发现服务 (UDP 5741)。");

            PcServerCallback callback = new ConsoleServerCallback(server);
            try
            {
                server.StartServer(5740, interfaces, 16, 16, callback);
            }
            finally
            {
                discovery.Stop();
                server.Close();
            }
        }

        private class ConsoleServerCallback : PcServerCallback
        {
            private readonly HfxServer server;
            public ConsoleServerCallback(HfxServer server) { this.server = server; }

            public override void OnBindFailed(int port) { Console.Error.WriteLine("端口 " + port + " 绑定失败"); }
            public override void OnStatedServer() { Console.WriteLine("电脑服务端已启动，等待连接 : 5740"); }
            public override void OnAccepted(string name) { Console.WriteLine("已连接通道：" + name); }
            public override void OnAcceptFailed(string name) { Console.WriteLine("通道连接失败：" + name); }

            public override void OnConnectSuccess(int connected, int failed)
            {
                Console.WriteLine("连接完成，已连接通道数：" + connected + "，失败：" + failed);
                Console.WriteLine("输入 help 查看可用命令。");
                ServerRepl(server);
            }

            public override void OnError(Exception th)
            {
                Console.Error.WriteLine(th);
            }
        }

        /**
         * 电脑 ↔ 电脑 交互传输会话（sftp 风格）。
         * 本端（--server 主控端）可同时浏览双方文件系统，任意方向收发：
         *   本地：pwd / cd / ls           远端：rpwd / rcd / rls
         *   发送：send <名称>...（本地 → 远端当前目录，可多个，目录递归）
         *   拉取：get <名称>（远端当前目录 → 本地当前目录，路径可含空格）
         *   远端管理：rm / rmkdir
         * 协议限制：控制通道同一时刻只允许一端驱动（服务端角色），因此命令在本端执行、
         * 对端处于被控待机——这也是手机端连入时的既有语义，不破坏与手机的互通。
         */
        private static void ServerRepl(HfxServer server)
        {
            int remoteFs = server.GetRemoteFileSystem();
            int localFs = FxDirectory.GetCurrentFileSystem();
            string localCwd = new FxDirectory(Environment.CurrentDirectory, localFs).Path;
            string remoteCwd = new FxDirectory(server.GetRemoteHomeDir(), remoteFs).Path;
            Console.WriteLine("已进入电脑互传模式：本地 " + localCwd + "  远端 " + remoteCwd);
            Console.WriteLine("输入 help 查看命令。");

            while (true)
            {
                Console.Write("本地:" + localCwd + " 远端:" + remoteCwd + "> ");
                string line = Console.ReadLine();
                if (line == null) break;
                line = line.Trim();
                if (line.Length == 0) continue;
                string[] parts = line.Split(new[] { ' ', '\t' }, StringSplitOptions.RemoveEmptyEntries);
                string cmd = parts[0].ToLowerInvariant();
                // 除 send 外的路径命令取“整行余下部分”，支持含空格的路径
                string rest = line.Length > parts[0].Length ? line.Substring(parts[0].Length).Trim() : "";

                try
                {
                    bool connected = true;
                    if (cmd == "exit" || cmd == "quit" || cmd == "bye") break;
                    else if (cmd == "help") PrintReplHelp();
                    else if (cmd == "pwd") Console.WriteLine(localCwd);
                    else if (cmd == "rpwd") Console.WriteLine(remoteCwd);
                    else if (cmd == "cd") localCwd = CmdLocalCd(localCwd, rest);
                    else if (cmd == "ls") PrintFileList(server.ListLocalFiles(rest.Length > 0 ? ResolveLocalPath(localCwd, rest) : localCwd));
                    else if (cmd == "rcd") connected = CmdRemoteCd(server, remoteFs, ref remoteCwd, rest);
                    else if (cmd == "rls") connected = CmdRemoteLs(server, remoteCwd, remoteFs, rest);
                    else if (cmd == "send") connected = CmdSend(server, localCwd, remoteCwd, remoteFs, parts);
                    else if (cmd == "get") connected = CmdGet(server, localCwd, remoteCwd, remoteFs, rest);
                    else if (cmd == "rm") connected = CmdRemoteDelete(server, remoteCwd, remoteFs, rest);
                    else if (cmd == "rmkdir") connected = CmdRemoteMkdir(server, remoteCwd, rest);
                    else Console.WriteLine("未知命令：" + cmd + "，输入 help 查看帮助");
                    if (!connected)
                    {
                        Console.Error.WriteLine("连接已断开");
                        break;
                    }
                }
                catch (IOException e)
                {
                    Console.Error.WriteLine("连接已断开：" + e.Message);
                    break;
                }
            }
        }

        private static void PrintReplHelp()
        {
            Console.WriteLine("  pwd / rpwd            显示本地 / 远端当前目录");
            Console.WriteLine("  cd <路径>             切换本地目录（相对或绝对）");
            Console.WriteLine("  rcd <路径>            切换远端目录（相对或绝对）");
            Console.WriteLine("  ls [路径]             列出本地目录");
            Console.WriteLine("  rls [路径]            列出远端目录");
            Console.WriteLine("  send <名称> [名称2..]  发送本地文件/目录到远端当前目录（目录递归，名称不含空格）");
            Console.WriteLine("  get <名称>            拉取远端当前目录的文件/目录到本地当前目录（路径可含空格）");
            Console.WriteLine("  rm <名称>             删除远端文件/目录（目录递归删除，慎用）");
            Console.WriteLine("  rmkdir <名称>         在远端当前目录下新建目录");
            Console.WriteLine("  exit                  断开连接并退出");
        }

        // ---------- 路径工具 ----------

        private static string ResolveLocalPath(string cwd, string arg)
        {
            arg = arg.Trim().Trim('"');
            if (arg.Length == 0) return cwd;
            if (Path.IsPathRooted(arg)) return Path.GetFullPath(arg);
            return Path.GetFullPath(Path.Combine(cwd, arg));
        }

        private static bool IsAbsoluteRemotePath(string p, int fs)
        {
            if (p.StartsWith("/") || p.StartsWith("\\")) return true;
            return fs == FxDirectory.FILE_SYSTEM_WINDOWS && p.Length >= 2 && p[1] == ':';
        }

        /** 远端路径解析：相对名拼到远端当前目录（cwd 已带尾分隔符），绝对路径按远端文件系统统一分隔符。不追加尾分隔符（可能指向文件）。 */
        private static string ResolveRemotePath(string cwd, string arg, int fs)
        {
            arg = arg.Trim().Trim('"');
            if (arg.Length == 0) return cwd;
            if (arg == "/" || arg == "\\")
            {
                return new FxDirectory("/", fs).Path; // 根：Windows 客户端会返回盘符列表
            }
            if (IsAbsoluteRemotePath(arg, fs))
            {
                string normalized = fs == FxDirectory.FILE_SYSTEM_WINDOWS ? arg.Replace("/", "\\") : arg;
                // 去掉尾部分隔符（P14）：原来只对相对路径去尾，绝对路径原样返回，
                // 于是 get /sdcard/DCIM/ 会算出空文件名，必然报"远端不存在"。
                // 根路径本身（"/"、"C:\"）保留分隔符；"/" 已在上面提前返回。
                if (fs == FxDirectory.FILE_SYSTEM_WINDOWS)
                {
                    while (normalized.Length > 3 && normalized.EndsWith("\\", StringComparison.Ordinal))
                    {
                        normalized = normalized.Substring(0, normalized.Length - 1);
                    }
                }
                else
                {
                    while (normalized.Length > 1 && normalized.EndsWith("/", StringComparison.Ordinal))
                    {
                        normalized = normalized.Substring(0, normalized.Length - 1);
                    }
                }
                return normalized;
            }
            while (arg.EndsWith("/") || arg.EndsWith("\\"))
            {
                arg = arg.Substring(0, arg.Length - 1);
            }
            if (arg.Length == 0) return cwd;
            return cwd + arg;
        }

        // ---------- 各命令实现 ----------

        private static string CmdLocalCd(string cwd, string arg)
        {
            if (arg.Length == 0)
            {
                Console.WriteLine(cwd);
                return cwd;
            }
            string target = ResolveLocalPath(cwd, arg);
            if (!Directory.Exists(target))
            {
                Console.WriteLine("目录不存在: " + target);
                return cwd;
            }
            return new FxDirectory(target, FxDirectory.GetCurrentFileSystem()).Path;
        }

        /** 切换远端目录：协议没有独立 cd，用 LIST_FILES 校验目标必须是可读目录 */
        private static bool CmdRemoteCd(HfxServer server, int remoteFs, ref string remoteCwd, string arg)
        {
            if (arg.Length == 0)
            {
                Console.WriteLine(remoteCwd);
                return true;
            }
            string candidate = new FxDirectory(ResolveRemotePath(remoteCwd, arg, remoteFs), remoteFs).Path;
            List<RemoteFile> entries = server.ListClientFiles(candidate);
            if (entries == null)
            {
                Console.WriteLine("无法读取远端目录（不存在或不是目录）: " + candidate);
                return true;
            }
            remoteCwd = candidate;
            return true;
        }

        private static bool CmdRemoteLs(HfxServer server, string remoteCwd, int remoteFs, string arg)
        {
            string path = arg.Length > 0 ? ResolveRemotePath(remoteCwd, arg, remoteFs) : remoteCwd;
            PrintFileList(server.ListClientFiles(path));
            return true;
        }

        /** send <名称>...：本地 → 远端当前目录。目录会连同自己的名字整体复制 */
        private static bool CmdSend(HfxServer server, string localCwd, string remoteCwd,
                                    int remoteFs, string[] parts)
        {
            if (parts.Length < 2)
            {
                Console.WriteLine("用法: send <名称> [名称2 ...]（相对本地当前目录，支持绝对路径）");
                return true;
            }
            for (int i = 1; i < parts.Length; i++)
            {
                string full = ResolveLocalPath(localCwd, parts[i]);
                bool isDir = Directory.Exists(full);
                if (!isDir && !File.Exists(full))
                {
                    Console.WriteLine("不存在: " + full);
                    continue;
                }
                string baseDir = Path.GetDirectoryName(full);
                if (string.IsNullOrEmpty(baseDir))
                {
                    Console.WriteLine("无法发送盘符根目录: " + full);
                    continue;
                }
                Console.WriteLine("[发送] " + full + " -> " + remoteCwd);
                List<RemoteFile> files = new List<RemoteFile>();
                files.Add(new RemoteFile(full));
                // 基准目录取父目录，保证目录连同名字整体落到远端当前目录下
                FxDirectory localDir = new FxDirectory(baseDir, FxDirectory.GetCurrentFileSystem());
                FxDirectory remoteDir = new FxDirectory(remoteCwd, remoteFs);
                server.SendFilesToRemote(files, localDir, remoteDir, new ConsoleTransferCallback());
            }
            return true;
        }

        /** get <名称>：远端当前目录 → 本地当前目录。先列远端父目录确认存在，再拉取 */
        private static bool CmdGet(HfxServer server, string localCwd, string remoteCwd, int remoteFs, string arg)
        {
            if (arg.Length == 0)
            {
                Console.WriteLine("用法: get <远端名称或路径>（相对远端当前目录，可含空格）");
                return true;
            }
            string fullPath = ResolveRemotePath(remoteCwd, arg, remoteFs);
            string parent = Path.GetDirectoryName(fullPath);
            if (string.IsNullOrEmpty(parent)) parent = "/";
            string want = Path.GetFileName(fullPath);
            if (string.IsNullOrEmpty(want)) want = fullPath;

            List<RemoteFile> entries = server.ListClientFiles(new FxDirectory(parent, remoteFs).Path);
            RemoteFile match = null;
            if (entries != null)
            {
                foreach (RemoteFile f in entries)
                {
                    if (f.Name == want
                        || (remoteFs == FxDirectory.FILE_SYSTEM_WINDOWS
                            && string.Compare(f.Name, want, StringComparison.OrdinalIgnoreCase) == 0))
                    {
                        match = f;
                        break;
                    }
                }
            }
            if (match == null)
            {
                Console.WriteLine("远端不存在: " + fullPath);
                return true;
            }
            Console.WriteLine("[接收] " + fullPath + " -> " + localCwd);
            List<RemoteFile> files = new List<RemoteFile>();
            files.Add(match);
            // 线序约定：第一个目录 = 接收端目的地，第二个目录 = 发送端（对端）上的源基准目录
            FxDirectory localDir = new FxDirectory(localCwd, FxDirectory.GetCurrentFileSystem());
            FxDirectory remoteDir = new FxDirectory(parent, remoteFs);
            server.SendFilesToShelf(files, localDir, remoteDir, new ConsoleTransferCallback());
            return true;
        }

        private static bool CmdRemoteDelete(HfxServer server, string remoteCwd, int remoteFs, string arg)
        {
            if (arg.Length == 0)
            {
                Console.WriteLine("用法: rm <远端名称或路径>（目录会递归删除，慎用）");
                return true;
            }
            string full = ResolveRemotePath(remoteCwd, arg, remoteFs);
            Console.WriteLine(server.DeleteRemoteFile(full) ? ("已删除: " + full) : ("删除失败: " + full));
            return true;
        }

        private static bool CmdRemoteMkdir(HfxServer server, string remoteCwd, string arg)
        {
            if (arg.Length == 0)
            {
                Console.WriteLine("用法: rmkdir <名称>");
                return true;
            }
            string name = arg.Trim().Trim('"');
            Console.WriteLine(server.CreateRemoteDir(remoteCwd, name)
                ? ("已创建目录: " + remoteCwd + name)
                : ("创建目录失败: " + remoteCwd + name));
            return true;
        }

        private static void PrintFileList(List<RemoteFile> files)
        {
            if (files == null) { Console.WriteLine("(无法读取目录)"); return; }
            foreach (RemoteFile f in files)
            {
                if (f.IsDirectory)
                {
                    bool endsWithSep = f.Name.EndsWith("/") || f.Name.EndsWith("\\");
                    Console.WriteLine("[D] " + f.Name + (endsWithSep ? "" : "/"));
                }
                else
                {
                    Console.WriteLine("    " + f.Name + "  " + HfxUtils.FormatFileSize(f.Size));
                }
            }
        }

        private static List<ServerNetInterface> GetLocalInterfaces()
        {
            List<ServerNetInterface> list = new List<ServerNetInterface>();
            foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (UnicastIPAddressInformation addr in ni.GetIPProperties().UnicastAddresses)
                {
                    if (addr.Address.AddressFamily == AddressFamily.InterNetwork)
                    {
                        list.Add(new ServerNetInterface(ni.Name + ":" + addr.Address.ToString(),
                            addr.Address, null));
                    }
                }
            }
            return list;
        }

        /** 需要取值的选项（长参形式一并列出）。其余都是纯开关，不应吞掉后一个参数（P9）。 */
        private static bool TakesValue(string key)
        {
            return key == "-c" || key == "--connect"
                || key == "-s" || key == "--switch-device"
                || key == "-d" || key == "--dir";
        }

        private static void ParseArguments(Dictionary<string, string> paramMap, string[] args)
        {
            for (int i = 0; i < args.Length; i++)
            {
                string arg = args[i];
                if (!arg.StartsWith("-")) continue;

                string value = null;
                string key = arg;

                // 有等号拆为键值对
                if (arg.IndexOf('=') >= 0)
                {
                    int eqPos = arg.IndexOf('=');
                    if (eqPos < arg.Length - 1) value = arg.Substring(eqPos + 1);
                    key = arg.Substring(0, eqPos);
                }
                // 只有"需要取值"的选项才吃掉下一个参数（P9）。
                // 以前任何以 - 开头的参数都会吃下一个，导致 --no-clipsync / --server / -a
                // 这类纯开关把它们后面的参数悄悄吞掉。
                else if (TakesValue(arg) && i + 1 < args.Length && !args[i + 1].StartsWith("-"))
                {
                    value = args[i + 1];
                    i++;
                }

                // 长参数短参数转换
                switch (key)
                {
                    case "--connect": key = "-c"; break;
                    case "--switch-device": key = "-s"; break;
                    case "--dir": key = "-d"; break;
                    case "--help": key = "-h"; break;
                    case "--version": key = "-v"; break;
                    case "--auto": key = "-a"; break;
                    case "-c":
                    case "-s":
                    case "-d":
                    case "-h":
                    case "-v":
                    case "-a":
                    case "--server":
                    case "--no-clipsync":
                        break;
                    default:
                        Strings.Printf("unknown_option", key);
                        Strings.Printf("see_help");
                        Environment.Exit(1);
                        break;
                }
                paramMap[key] = value;
            }
        }

        private static bool ExecuteAdbForwardCommand(int port, string device)
        {
            try
            {
                // 优先使用环境变量中的 adb，其次当前目录下的 adb.exe
                string adbPath = TryRunAdbVersion("adb") ? "adb"
                    : (TryRunAdbVersion(".\\adb") ? ".\\adb" : null);
                if (adbPath == null)
                {
                    Console.Error.WriteLine("未找到 adb，请安装 Android 平台工具或将 adb.exe 放到程序目录。");
                    return false;
                }

                StringBuilder adbCommand = new StringBuilder();
                if (device != null)
                {
                    adbCommand.Append("-s ").Append(device).Append(' ');
                }
                adbCommand.Append("forward tcp:").Append(port);
                adbCommand.Append(" tcp:").Append(port);

                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = adbPath;
                psi.Arguments = adbCommand.ToString();
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;

                using (Process forwardProcess = Process.Start(psi))
                {
                    string err = forwardProcess.StandardError.ReadToEnd();
                    if (err.Length > 0) Console.Error.WriteLine(err.TrimEnd());
                    string output = forwardProcess.StandardOutput.ReadToEnd();
                    if (output.Length > 0) Console.WriteLine("adb:" + output.TrimEnd());
                    forwardProcess.WaitForExit();
                    return forwardProcess.ExitCode == 0;
                }
            }
            catch (Exception)
            {
                return false; // 执行失败
            }
        }

        private static bool TryRunAdbVersion(string adbPath)
        {
            try
            {
                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = adbPath;
                psi.Arguments = "version";
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;
                using (Process p = Process.Start(psi))
                {
                    p.StandardOutput.ReadToEnd();
                    p.StandardError.ReadToEnd();
                    p.WaitForExit();
                    return p.ExitCode == 0;
                }
            }
            catch (Exception)
            {
                return false;
            }
        }
    }
}
