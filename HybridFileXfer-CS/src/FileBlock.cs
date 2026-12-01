// 文件分块。Data 为原始字节数组，Length 为有效字节数（等价于 Java ByteBuffer.position）。
// END_POINT / INTERRUPT / READ_ERROR / WRITE_ERROR 为四个单例哨兵块（fileIndex == -1），
// 上层用引用相等（==）判断。
using System;

namespace HybridFileXferCs
{
    class FileBlock : IComparable<FileBlock>
    {
        public const int BLOCK_SIZE = 1024 * 1024; // 1MB

        public readonly bool IsFile;
        public readonly int FileIndex;
        public readonly string Path;
        public readonly long LastModified;
        public readonly long TotalSize;
        public readonly int Index;
        public readonly byte[] Data;

        /** 有效字节数（发送前由接收方填充） */
        public int Length;

        public FileBlock(bool isFile, int fileIndex, string path, long lastModified,
                         long totalSize, int index, byte[] data)
        {
            IsFile = isFile; FileIndex = fileIndex; Path = path;
            LastModified = lastModified; TotalSize = totalSize;
            Index = index; Data = data;
        }

        public long StartPosition
        {
            get { return BLOCK_SIZE * ((long)Index); }
        }

        public bool IsDirectory { get { return !IsFile; } }

        public int CompareTo(FileBlock other)
        {
            if (FileIndex != other.FileIndex)
                return FileIndex.CompareTo(other.FileIndex);
            return Index.CompareTo(other.Index);
        }

        // ---- 哨兵块（fileIndex == -1，仅引用比较） ----
        public static readonly FileBlock EndPoint = new FileBlock(true, -1, "END_POINT", 0, 0, -1, null);
        public static readonly FileBlock Interrupt = new FileBlock(true, -1, "INTERRUPT", 0, 0, -1, null);
        public static readonly FileBlock ReadError = new FileBlock(true, -1, "READ_ERROR", 0, 0, -1, null);
        public static readonly FileBlock WriteError = new FileBlock(true, -1, "WRITE_ERROR", 0, 0, -1, null);
    }
}
