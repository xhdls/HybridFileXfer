// 目录抽象：路径规范化 + 跨系统（Unix/Windows）传输路径生成。
// 端口自 Java top.weixiansen574.hybridfilexfer.core.bean.Directory。
using System;
using System.Collections.Generic;
using System.Text.RegularExpressions;

namespace HybridFileXferCs
{
    class FxDirectory
    {
        public const int FILE_SYSTEM_UNIX = 0;
        public const int FILE_SYSTEM_WINDOWS = 1;

        public readonly string Path;
        public readonly int FileSystem;

        public FxDirectory(string path, int fileSystem)
        {
            FileSystem = fileSystem;
            Path = NormalizePath(path, fileSystem);
        }

        private static string NormalizePath(string path, int fileSystem)
        {
            if (string.IsNullOrEmpty(path)) return "/";
            if (path == "/") return "/";
            string separator = (fileSystem == FILE_SYSTEM_UNIX) ? "/" : "\\";

            if (fileSystem == FILE_SYSTEM_WINDOWS)
            {
                path = path.Replace("/", separator);
                // Windows 盘符形如 "C:" 时补上分隔符
                if (Regex.IsMatch(path, "^[A-Za-z]:$")) path += separator;
            }

            // 保证非根目录路径以分隔符结尾
            if (path != separator && !path.EndsWith(separator, StringComparison.Ordinal))
            {
                path += separator;
            }
            return path;
        }

        public FxDirectory Parent()
        {
            if (FileSystem == FILE_SYSTEM_UNIX)
            {
                if (Path == "/") return null;
                string trimmed = Path.Substring(0, Path.Length - 1);
                int idx = trimmed.LastIndexOf('/');
                string parentPath = (idx <= 0) ? "/" : trimmed.Substring(0, idx + 1);
                return new FxDirectory(parentPath, FileSystem);
            }
            else
            {
                if (Path == "/") return null;
                string norm = Path.Substring(0, Path.Length - 1);
                int idx = norm.LastIndexOf('\\');
                if (idx <= 2) return new FxDirectory("/", FileSystem); // 盘符目录 "C:\" 的上级为 "/"
                return new FxDirectory(norm.Substring(0, idx + 1), FileSystem);
            }
        }

        public FxDirectory Append(string child)
        {
            if (string.IsNullOrEmpty(child)) return this;
            while (child.StartsWith("/") || child.StartsWith("\\"))
            {
                child = child.Substring(1);
            }
            return new FxDirectory(Path + child, FileSystem);
        }

        /*
         * 生成传输到远程系统后的文件绝对路径。
         * Linux 文件名允许 : * ? " < > | 等字符（如“2025-2-8 17:20:09.jpg”），
         * 传输时统一替换为下划线 _，即使两端都是 Linux 也替换，保证兼容 ExFat。
         */
        public string GenerateTransferPath(string file, FxDirectory remote)
        {
            string localSep = (FileSystem == FILE_SYSTEM_UNIX) ? "/" : "\\";
            string remoteSep = (remote.FileSystem == FILE_SYSTEM_UNIX) ? "/" : "\\";

            string normalizedFile = (FileSystem == FILE_SYSTEM_UNIX)
                ? file
                : file.Replace("/", localSep);

            string localFolder = Path; // 已规范化且以分隔符结尾
            string relativePath;
            if (normalizedFile.StartsWith(localFolder, StringComparison.Ordinal))
            {
                relativePath = normalizedFile.Substring(localFolder.Length);
            }
            else if (normalizedFile.StartsWith(localSep, StringComparison.Ordinal))
            {
                relativePath = normalizedFile.Substring(1);
            }
            else
            {
                relativePath = normalizedFile;
            }

            string[] segments = relativePath.Split(new[] { localSep }, StringSplitOptions.None);
            List<string> sanitized = new List<string>();
            foreach (string seg in segments)
            {
                if (seg.Length == 0) continue;
                sanitized.Add(Regex.Replace(seg, "[\\\\:*?\"<>|]", "_"));
            }
            string sanitizedRelative = string.Join(remoteSep, sanitized.ToArray());

            return sanitizedRelative.Length == 0 ? remote.Path : remote.Path + sanitizedRelative;
        }

        public static int GetCurrentFileSystem()
        {
            return (System.IO.Path.DirectorySeparatorChar == '\\')
                ? FILE_SYSTEM_WINDOWS : FILE_SYSTEM_UNIX;
        }

        public override string ToString()
        {
            return "FxDirectory{path=" + Path + ", fileSystem="
                + (FileSystem == FILE_SYSTEM_UNIX ? "UNIX" : "WINDOWS") + "}";
        }
    }
}
