// 内存状态 P/Invoke（仅用于内存不足时的提示信息）。
using System;
using System.Runtime.InteropServices;

namespace HybridFileXferCs
{
    static class NativeMemory
    {
        [StructLayout(LayoutKind.Sequential)]
        public struct MemoryStatus
        {
            public uint dwLength;
            public uint dwMemoryLoad;
            public ulong ullTotalPhys;
            public ulong ullAvailPhys;
            public ulong ullTotalPageFile;
            public ulong ullAvailPageFile;
            public ulong ullTotalVirtual;
            public ulong ullAvailVirtual;
            public ulong ullAvailExtendedVirtual;
        }

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GlobalMemoryStatusEx(ref MemoryStatus lpBuffer);

        public static bool TryGetMemoryStatus(out MemoryStatus status)
        {
            status = new MemoryStatus();
            status.dwLength = (uint)Marshal.SizeOf(typeof(MemoryStatus));
            try
            {
                return GlobalMemoryStatusEx(ref status);
            }
            catch (Exception)
            {
                return false;
            }
        }
    }
}
