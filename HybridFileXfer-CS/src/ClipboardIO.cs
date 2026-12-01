// Windows 剪贴板读写：必须在 STA 线程调用（Windows 剪贴板的硬性要求）。
// 移植自 Java clipsync/ClipboardReader.java + ClipboardWriter.java，
// 写图片不再借道 PowerShell（WinForms 剪贴板可直接设置，已在 spike 验证）。
using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace HybridFileXferCs
{
    static class ClipboardIO
    {
        /**
         * 剪贴板序号：Windows 每次剪贴板内容变化都会 +1。
         * 用它做「变了没有」的廉价判断，避免每 500ms 都去读/解码剪贴板内容
         * （尤其是图片：编码一次 PNG 要几十上百毫秒）。失败时返回 0。
         */
        [DllImport("user32.dll")]
        private static extern uint GetClipboardSequenceNumber();

        public static uint GetSequenceNumber()
        {
            try { return GetClipboardSequenceNumber(); }
            catch (Exception) { return 0; }
        }

        /** 读取文本；无文本返回 null。 */
        public static string ReadText()
        {
            try
            {
                if (!Clipboard.ContainsText()) return null;
                string t = Clipboard.GetText();
                return t.Length == 0 ? null : t;
            }
            catch (Exception) { return null; }
        }

        /** 读取图片并编码为 PNG；无图片返回 null。 */
        public static byte[] ReadImagePng()
        {
            try
            {
                IDataObject data = Clipboard.GetDataObject();
                if (data == null) return null;
                // 部分程序直接放 PNG 原始格式，优先取（无损）
                if (data.GetDataPresent("PNG"))
                {
                    MemoryStream raw = data.GetData("PNG") as MemoryStream;
                    if (raw != null) return raw.ToArray();
                }
                if (!data.GetDataPresent(DataFormats.Bitmap)) return null;
                System.Drawing.Bitmap bmp = data.GetData(DataFormats.Bitmap) as System.Drawing.Bitmap;
                if (bmp == null) return null;
                using (MemoryStream ms = new MemoryStream())
                {
                    bmp.Save(ms, System.Drawing.Imaging.ImageFormat.Png);
                    return ms.ToArray();
                }
            }
            catch (Exception) { return null; }
        }

        public static void SetText(string text)
        {
            // Clipboard.SetText("") 会抛 ArgumentException，且错误信息会误导成"剪贴板被占用"
            if (string.IsNullOrEmpty(text))
            {
                Console.Error.WriteLine("[文本写入失败] 收到空文本，忽略");
                return;
            }
            for (int i = 0; i < 5; i++)
            {
                try { Clipboard.SetText(text); return; }
                catch (Exception) { Thread.Sleep(50); } // 剪贴板被占用，重试
            }
            Console.Error.WriteLine("[文本写入失败] 剪贴板被其他程序持续占用");
        }

        /** 写入图片（PNG/JPEG 编码数据均可） */
        public static void SetImage(byte[] bytes)
        {
            if (bytes == null || bytes.Length == 0)
            {
                Console.Error.WriteLine("[图片写入失败] 收到空数据，忽略");
                return;
            }
            for (int i = 0; i < 5; i++)
            {
                try
                {
                    using (MemoryStream ms = new MemoryStream(bytes))
                    using (System.Drawing.Image img = System.Drawing.Image.FromStream(ms))
                    {
                        Clipboard.SetImage(img);
                    }
                    return;
                }
                catch (Exception) { Thread.Sleep(50); }
            }
            Console.Error.WriteLine("[图片写入失败] 剪贴板被其他程序持续占用");
        }
    }
}
