package top.weixiansen574.hybridfilexfer.clipsync;

import javax.imageio.ImageIO;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

/**
 * 读取 Windows 剪贴板内容，转成协议可传输的字节（v2：电脑 → 手机方向）。
 * 文本走 AWT stringFlavor；图片走 AWT imageFlavor 并编码为 PNG。
 * 任何读取失败（无图形界面 / 剪贴板被占用 / 无对应类型）均返回 null。
 */
public class ClipboardReader {

    /** 读取文本；无文本返回 null。 */
    public static String readText() {
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            if (!clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) {
                return null;
            }
            Object data = clipboard.getData(DataFlavor.stringFlavor);
            if (data == null) {
                return null;
            }
            String s = data.toString();
            return s.isEmpty() ? null : s;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 读取图片，编码为 PNG 字节；无图片返回 null。 */
    public static byte[] readImage() {
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            if (!clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) {
                return null;
            }
            Object data = clipboard.getData(DataFlavor.imageFlavor);
            if (!(data instanceof BufferedImage)) {
                return null;
            }
            BufferedImage img = (BufferedImage) data;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (!ImageIO.write(img, "png", bos)) {
                return null;
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }
}
