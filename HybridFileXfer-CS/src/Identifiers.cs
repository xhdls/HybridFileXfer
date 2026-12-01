// 协议常量，与手机端（Java/Android）共享定义，修改必须两端同步。
namespace HybridFileXferCs
{
    static class HfxProtocol
    {
        public const string CLIENT_HEADER = "HFXC";
        public const int VERSION_CODE = 302;
    }

    // 控制通道指令（手机 → 电脑）
    static class ControllerIdentifiers
    {
        public const short SHUTDOWN = 0;
        public const short LIST_FILES = 1;
        public const short DELETE_FILE = 2;
        public const short MKDIR = 3;
        public const short REQUEST_RECEIVE = 10;
        public const short REQUEST_SEND = 11;
        /** 手机→电脑：剪贴板同步开关状态通知，载荷 boolean（true=已开启）。302 协议新增 */
        public const short CLIP_SYNC_NOTIFY = 20;
    }

    // 传输通道块标识
    static class TransferIdentifiers
    {
        public const short END_POINT = -1;
        public const short FILE = 0;
        public const short FOLDER = 1;
        public const short FILE_SLICE = 2;
        public const short EOF = 3;
        public const short END_OF_INTERRUPTED = 4;
        public const short END_OF_READ_ERROR = 5;
        public const short END_OF_WRITE_ERROR = 6;
    }
}
