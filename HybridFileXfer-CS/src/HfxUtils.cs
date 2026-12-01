// 工具方法：文件列表、格式化。端口自 Java core/Utils.java。
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;

namespace HybridFileXferCs
{
    static class HfxUtils
    {
        public const string IllegalCharacters = "<>:\"/\\|?*";

        /**
         * 单调毫秒时钟（P6）。取代 Environment.TickCount——后者是 32 位有符号毫秒，
         * 系统连续开机约 24.86 天会翻负、49.7 天回绕；恰好跨回绕点完成一次传输时
         * "耗时"会算成负数，进而让 FormatTime 抛出 ArgumentException 把程序带崩。
         */
        public static long NowMs()
        {
            return (long)(Stopwatch.GetTimestamp() * 1000.0 / Stopwatch.Frequency);
        }

        public static void SortFiles(List<RemoteFile> fileList)
        {
            fileList.Sort(delegate(RemoteFile f1, RemoteFile f2)
            {
                if (f1.IsDirectory && !f2.IsDirectory) return -1;
                if (!f1.IsDirectory && f2.IsDirectory) return 1;
                return string.Compare(f1.Name, f2.Name, StringComparison.Ordinal);
            });
        }

        public static string FormatSpeed(long bytesPerSecond)
        {
            if (bytesPerSecond < 1024) return bytesPerSecond + "B/s";
            if (bytesPerSecond < 1024 * 1024)
                return string.Format(CultureInfo.CurrentCulture, "{0:F2}KB/s", bytesPerSecond / 1024.0);
            return string.Format(CultureInfo.CurrentCulture, "{0:F2}MB/s", bytesPerSecond / (1024.0 * 1024.0));
        }

        public static string FormatDateTime(long milliseconds)
        {
            DateTimeOffset dto = DateTimeOffset.FromUnixTimeMilliseconds(milliseconds).ToLocalTime();
            return dto.ToString("yy-MM-dd HH:mm", CultureInfo.CurrentCulture);
        }

        /** 格式化毫秒耗时：mm:ss 或 hh:mm:ss */
        public static string FormatTime(long milliseconds)
        {
            // 这里只是显示用，负数一律按 0 处理。
            // 以前是 throw ArgumentException —— 一旦上游把耗时算成负数（TickCount 回绕），
            // 异常会从回调冒到控制循环、没人接，直接崩掉整个程序（P6）。
            if (milliseconds < 0) milliseconds = 0;
            if (milliseconds < 1000) return milliseconds + "ms";

            long totalSeconds = milliseconds / 1000;
            long hours = totalSeconds / 3600;
            long minutes = (totalSeconds % 3600) / 60;
            long seconds = totalSeconds % 60;

            if (hours == 0)
                return string.Format(CultureInfo.InvariantCulture, "{0:D2}:{1:D2}", minutes, seconds);
            return string.Format(CultureInfo.InvariantCulture, "{0:D2}:{1:D2}:{2:D2}", hours, minutes, seconds);
        }

        public static string FormatFileSize(long size)
        {
            if (size < 1024) return size + "B";
            if (size < 1024 * 1024)
                return string.Format(CultureInfo.CurrentCulture, "{0:F2}KB", size / 1024.0);
            if (size < 1024L * 1024 * 1024)
                return string.Format(CultureInfo.CurrentCulture, "{0:F2}MB", size / (1024.0 * 1024.0));
            return string.Format(CultureInfo.CurrentCulture, "{0:F2}GB", size / (1024.0 * 1024.0 * 1024.0));
        }

        public static bool ContainsIllegalCharacters(string text)
        {
            foreach (char c in IllegalCharacters)
            {
                if (text.IndexOf(c) >= 0) return true;
            }
            return false;
        }

        /** 列目录；不是目录或读取失败返回 null（与 Java listFiles 返回 null 一致） */
        public static List<RemoteFile> ListRemoteFiles(string path)
        {
            string[] entries = null;
            try { entries = Directory.GetFileSystemEntries(path); }
            catch (Exception) { return null; }

            List<RemoteFile> files = new List<RemoteFile>(entries.Length);
            foreach (string entry in entries)
            {
                files.Add(new RemoteFile(entry));
            }
            return files;
        }
    }
}
