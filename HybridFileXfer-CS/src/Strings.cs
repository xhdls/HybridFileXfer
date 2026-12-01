// 消息文案（端口自 messages_zh_CN.properties / messages_en.properties）。
// 占位符沿用 Java String.format 风格的 %s / %d。
using System;
using System.Collections.Generic;
using System.Globalization;

namespace HybridFileXferCs
{
    static class Strings
    {
        private static readonly Dictionary<string, string> Current;

        private static bool IsChineseUi()
        {
            try
            {
                CultureInfo c = CultureInfo.CurrentUICulture;
                return c != null && c.Name != null && c.Name.Length >= 2
                    && c.Name.Substring(0, 2) == "zh";
            }
            catch (Exception) { return false; }
        }

        static Strings()
        {
            Current = IsChineseUi() ? BuildZh() : BuildEn();
        }

        private static string Raw(string key)
        {
            string v;
            if (Current.TryGetValue(key, out v)) return v;
            return key;
        }

        public static string Get(string key) { return Raw(key); }

        public static string Get(string key, params object[] args)
        {
            return Format(Raw(key), args);
        }

        public static void Printf(string key) { Console.WriteLine(Raw(key)); }

        public static void Printf(string key, params object[] args)
        {
            Console.WriteLine(Format(Raw(key), args));
        }

        // 极简 %s/%d/%% 替换（保持与 Java properties 文案一致）
        private static string Format(string fmt, object[] args)
        {
            if (args == null || args.Length == 0) return fmt;
            var sb = new System.Text.StringBuilder();
            int ai = 0;
            for (int i = 0; i < fmt.Length; i++)
            {
                char c = fmt[i];
                if (c == '%' && i + 1 < fmt.Length)
                {
                    char n = fmt[i + 1];
                    if (n == 's' || n == 'd')
                    {
                        sb.Append(ai < args.Length ? (args[ai] == null ? "null" : args[ai].ToString()) : "");
                        ai++; i++;
                        continue;
                    }
                    if (n == '%') { i++; }
                }
                sb.Append(c);
            }
            return sb.ToString();
        }

        private static Dictionary<string, string> BuildZh()
        {
            Dictionary<string, string> m = new Dictionary<string, string>();
            m["adb_forward_succeed"] = "USB_ADB : 5740 端口转发成功！";
            // 文案里保留 %s/%d 占位符，由 Format 统一替换
            m["connecting_control_channel"] = "正在连接控制通道：%s";
            m["version_mismatch"] = "协议版本不一致，你的版本：%d，对方版本：%d";
            m["connect_control_failed"] = "控制通道连接到手机失败，请检查手机的服务端是否启动？";
            m["connecting_transfer_channel"] = "正在连接 网卡名：%s 远程地址：%s 绑定地址：%s";
            m["connect_transfer_failed"] = "传输通道连接失败，已跳过该通道（稍后统一汇总）。网卡名：%s 地址：%s 异常信息：%s";
            m["out_of_memory"] = "内存不足，创建缓冲区块失败！成功创建%d块，需要%d块。当前最大可用内存：%dMB";
            m["java_32bit_warning"] = "检测到 32 位进程，内存受限，建议使用 64 位程序";
            m["remote_out_of_memory"] = "连接失败，手机端内存不足，请按照手机端的提示操作";
            m["connect_success"] = "连接完毕";
            m["receiving_files"] = "正在接收文件……";
            m["sending_files"] = "正在发送文件……";
            m["client_exit"] = "收到停止指令，客户端已正常关闭！";
            m["channel_complete"] = "%s 传输完毕！平均速度：%s";
            m["channel_error_exception"] = "%s 传输时发生异常：%s";
            m["channel_error_interrupt"] = "%s 因其他通道发生了错误，传输已中断";
            m["channel_error_read"] = "%s 读取文件时出错";
            m["channel_error_write"] = "%s 写入文件时出错";
            m["file_read_error"] = "读取文件时发生错误：%s";
            m["file_write_error"] = "写入文件时发生错误：%s";
            m["upload_complete"] = "文件发送完毕 平均速度：%s 耗时：%s 传输量：%s";
            m["download_complete"] = "文件接收完毕 平均速度：%s 耗时：%s 传输量：%s";
            m["transfer_failed"] = "传输失败";
            m["control_chanel_null"] = "控制通道连接方式未指定";
            m["unknown_option"] = "未知选项：%s";
            m["invalid_argument"] = "无效参数格式：%s";
            m["see_help"] = "尝试执行 'HybridFileXfer --help' 获取更多信息";
            m["version"] = "多轨快传(HybridFileXfer) 电脑端 C# 版 2026-09-13 —— 协议 302（与手机端 v3.3.3 互通）";
            m["help_pages"] =
                "Usage: HybridFileXfer [OPTION]...\n" +
                "  \t使用多 I/O 通道（如 USB 和 WiFi）加速从手机到电脑的文件传输。\n\n" +
                "Mandatory arguments:\n" +
                "  -c, --connect=ADDRESS\t指定连接方式:\n" +
                "  \t\t\t\tadb      = 使用 ADB 连接\n" +
                "  \t\t\t\tIP_ADDR  = 使用网络直连 (如 192.168.1.114)\n" +
                "  -s, --device=ID\t\t指定 USB 设备 ID\n" +
                "  -d, --dir=DIRECTORY\t\t设置电脑接收目录 (默认: /)\n\n" +
                "Other options:\n" +
                "  -a, --auto\t\t\t自动搜索局域网设备并连接\n" +
                "  \t--server\t\t电脑服务端模式（等待手机/电脑连接）\n" +
                "  \t--no-clipsync\t\t禁用内置剪贴板同步（改用独立托盘程序时加此参数）\n" +
                "  -h, --help\t\t\t显示此帮助信息\n" +
                "  -v, --version\t\t\t显示版本信息\n\n" +
                "Examples:\n\tHybridFileXfer -a\n" +
                "\tHybridFileXfer -c adb\n" +
                "\tHybridFileXfer -c adb -s 2dd16815 -d C:\\Users\\Downloads\n" +
                "\tHybridFileXfer -c 192.168.1.114 -d D:\\Transfer\\Files\n\n" +
                "Report bugs to: <https://github.com/weixiansen574/HybridFileXfer/issues>";
            m["connect_partial_success"] = "连接完成，但部分传输通道未连接。已连接通道：%s；未连接通道：%s";
            m["all_transfer_channels_failed"] = "所有传输通道均连接失败，本次连接没有可用传输通道。失败通道：%s";
            m["discover_no_device"] = "未在局域网中发现任何 HybridFileXfer 设备";
            m["discover_found"] = "发现 %d 台设备：";
            m["discover_choose"] = "请输入要连接的设备编号 (1-%d): ";
            m["invalid_choice"] = "选择无效";
            m["discover_connect_failed"] = "连接失败：%s";
            return m;
        }

        private static Dictionary<string, string> BuildEn()
        {
            Dictionary<string, string> m = new Dictionary<string, string>();
            m["adb_forward_succeed"] = "USB_ADB: Port 5740 forwarding successful!";
            m["connecting_control_channel"] = "Connecting to control channel: %s";
            m["version_mismatch"] = "Protocol version mismatch. Your version: %d, Remote version: %d";
            m["connect_control_failed"] = "Failed to connect to the control channel. Please check if the mobile server is running.";
            m["connecting_transfer_channel"] = "Connecting... Network Interface: %s, Remote Address: %s, Bind Address: %s";
            m["connect_transfer_failed"] = "Transfer channel connection failed, channel skipped (summary will be printed at the end). Interface: %s, Address: %s, Error: %s";
            m["out_of_memory"] = "Out of memory! Failed to create buffer blocks. Created: %d, Required: %d. Max available memory: %dMB";
            m["java_32bit_warning"] = "Detected 32-bit process. Memory is limited. Consider using a 64-bit build.";
            m["remote_out_of_memory"] = "Connection failed. Insufficient memory on the mobile side. Please follow the mobile device instructions.";
            m["connect_success"] = "Connection complete.";
            m["receiving_files"] = "Receiving files...";
            m["sending_files"] = "Sending files...";
            m["client_exit"] = "Received stop command. Client has shut down successfully.";
            m["channel_complete"] = "%s transfer complete! Average speed: %s";
            m["channel_error_exception"] = "Exception occurred during %s transfer: %s";
            m["channel_error_interrupt"] = "%s transfer interrupted due to an error in another channel.";
            m["channel_error_read"] = "Read error while transferring %s";
            m["channel_error_write"] = "Write error while transferring %s";
            m["file_read_error"] = "Error reading file: %s";
            m["file_write_error"] = "Error writing file: %s";
            m["upload_complete"] = "File upload complete. Avg speed: %s, Time: %s, Data transferred: %s";
            m["download_complete"] = "File download complete. Avg speed: %s, Time: %s, Data transferred: %s";
            m["transfer_failed"] = "Transfer failed.";
            m["control_chanel_null"] = "Control channel connection method not specified";
            m["unknown_option"] = "Unknown option: %s";
            m["invalid_argument"] = "Invalid argument format: %s";
            m["see_help"] = "Try 'HybridFileXfer --help' for more information.";
            m["version"] = "HybridFileXfer PC edition (C#) 2026-09-13 -- protocol 302 (compatible with Android v3.3.3)";
            m["help_pages"] =
                "Usage: HybridFileXfer [OPTION]...\n" +
                "  \tAccelerate file transfer from phone to computer using multiple I/O channels (e.g. USB and WiFi).\n\n" +
                "Mandatory arguments:\n" +
                "  -c, --connect=ADDRESS\tSpecify connection method:\n" +
                "  \t\t\t\tadb      = Use ADB connection\n" +
                "  \t\t\t\tIP_ADDR  = Use direct network connection (e.g. 192.168.1.114)\n" +
                "  -s, --device=ID\t\tSpecify USB device ID\n" +
                "  -d, --dir=DIRECTORY\t\tSet target directory on computer (default: /)\n\n" +
                "Other options:\n" +
                "  -a, --auto\t\t\tDiscover LAN devices automatically and connect\n" +
                "  \t--server\t\tPC server mode (wait for phone/PC clients)\n" +
                "  \t--no-clipsync\t\tDisable built-in clipboard sync (use the standalone tray app instead)\n" +
                "  -h, --help\t\t\tDisplay this help message\n" +
                "  -v, --version\t\t\tDisplay version information\n\n" +
                "Examples:\n\tHybridFileXfer -a\n" +
                "\tHybridFileXfer -c adb\n" +
                "\tHybridFileXfer -c adb -s 2dd16815 -d C:\\Users\\Downloads\n" +
                "\tHybridFileXfer -c 192.168.1.114 -d D:\\Transfer\\Files\n\n" +
                "Report bugs to: <https://github.com/weixiansen574/HybridFileXfer/issues>";
            m["connect_partial_success"] = "Connection complete, but some transfer channels could not be connected. Connected: %s; Failed: %s";
            m["all_transfer_channels_failed"] = "All transfer channels failed to connect. No usable transfer channel. Failed: %s";
            m["discover_no_device"] = "No HybridFileXfer device found on the LAN";
            m["discover_found"] = "Found %d device(s):";
            m["discover_choose"] = "Please enter device number to connect (1-%d): ";
            m["invalid_choice"] = "Invalid selection";
            m["discover_connect_failed"] = "Connection failed: %s";
            return m;
        }
    }
}
