package top.weixiansen574.hybridfilexfer.clipsync;

import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.ClipboardOwner;
import java.awt.datatransfer.StringSelection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

/**
 * 把剪贴板内容写入 Windows 剪贴板。
 * 文本走 Java AWT（桌面应用可直接写）；图片走 PowerShell
 * （Java AWT 拿不到其他程序捕获的屏幕图像，PowerShell 更通用可靠）。
 */
public class ClipboardWriter {

    /** 拥有剪贴板内容，避免进程退出前内容被系统回收 */
    private static final ClipboardOwner OWNER = (clipboard, contents) -> {};

    /** 写入文本 */
    public static void setText(String text) {
        try {
            Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
            clipboard.setContents(new StringSelection(text), OWNER);
            System.out.println("[已同步文本] (" + text.length() + " char) " + preview(text));
        } catch (Throwable t) {
            System.err.println("[文本写入失败] " + t.getMessage() + " (系统无图形界面/AWT 不可用)");
        }
    }

    /** 写入图片。bytes 为 PNG/JPEG 等编码数据。 */
    public static void setImage(byte[] bytes, String mime) {
        try {
            String ext = "png";
            if (mime != null && mime.contains("jpeg")) {
                ext = "jpg";
            }
            Path tmp = Paths.get(System.getProperty("java.io.tmpdir"),
                    "clipsync_" + UUID.randomUUID() + "." + ext);
            Files.write(tmp, bytes);
            try {
                setImageViaPowerShell(tmp.toString());
                System.out.println("[已同步图片] " + (bytes.length / 1024) + " KB (" + ext + ")");
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (Throwable t) {
            System.err.println("[图片写入失败] " + t.getMessage());
        }
    }

    private static String preview(String text) {
        String one = text.replace('\n', ' ').replace('\r', ' ').trim();
        return one.length() > 40 ? one.substring(0, 40) + "…" : one;
    }

    private static void setImageViaPowerShell(String imagePath) throws Exception {
        String ps =
                "Add-Type -AssemblyName System.Windows.Forms; " +
                "$img = [System.Drawing.Image]::FromFile('" + imagePath.replace("\\", "\\\\").replace("'", "''") + "'); " +
                "[System.Windows.Forms.Clipboard]::SetImage($img); " +
                "$img.Dispose()";
        runPowerShell(new String[]{"-NoProfile", "-STA", "-Command", ps});
    }

    private static void runPowerShell(String[] args) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("powershell.exe");
        java.util.List<String> full = new java.util.ArrayList<>();
        full.add("powershell.exe");
        for (String a : args) {
            full.add(a);
        }
        pb.command(full);
        Process p = pb.start();
        // 防止阻塞
        p.getInputStream().readAllBytes();
        p.getErrorStream().readAllBytes();
        int code = p.waitFor();
        if (code != 0) {
            throw new RuntimeException("powershell exit " + code);
        }
    }
}
