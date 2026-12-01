package top.weixiansen574.hybridfilexfer.clipsync;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileOutputStream;

/**
 * 把同步到的内容写入 Android 系统剪贴板（协议 v2 反向同步用）。
 * 文本直接 setPrimaryClip；图片先落盘到缓存目录，再以 FileProvider
 * content:// Uri 放入剪贴板（避免 7.0+ 裸 file:// 的跨应用限制）。
 */
public class ClipboardWriter {

    /** 写入文本 */
    public static void writeText(Context ctx, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("clipsync", text));
        } catch (Throwable ignored) {
        }
    }

    /** 写入图片（png 字节） */
    public static void writeImage(Context ctx, byte[] png) {
        writeImage(ctx, png, "image/png");
    }

    /** 写入图片（支持 PNG/JPEG 字节，按 mime 决定缓存文件扩展名） */
    public static void writeImage(Context ctx, byte[] data, String mime) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                return;
            }
            Uri uri = saveImageToCache(ctx, data, mime);
            if (uri == null) {
                return;
            }
            ClipData clip = ClipData.newUri(ctx.getContentResolver(), "clipsync_image", uri);
            cm.setPrimaryClip(clip);
        } catch (Throwable ignored) {
        }
    }

    /** 把图片字节保存到缓存目录并返回 FileProvider Uri */
    private static Uri saveImageToCache(Context ctx, byte[] data, String mime) {
        File dir = new File(ctx.getCacheDir(), "clipsync");
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        String ext = (mime != null && (mime.contains("jpeg") || mime.contains("jpg"))) ? "jpg" : "png";
        File file = new File(dir, "clip_" + System.currentTimeMillis() + "." + ext);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
            fos.flush();
        } catch (Exception e) {
            return null;
        }
        return FileProvider.getUriForFile(ctx,
                ctx.getPackageName() + ".fileprovider", file);
    }

    /** 预览用：解码图片（供状态显示判断，失败返回 null） */
    static Bitmap decodePreview(byte[] png) {
        try {
            return BitmapFactory.decodeByteArray(png, 0, png.length);
        } catch (Throwable t) {
            return null;
        }
    }
}
