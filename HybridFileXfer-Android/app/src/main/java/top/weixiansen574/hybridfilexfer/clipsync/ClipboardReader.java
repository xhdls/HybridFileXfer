package top.weixiansen574.hybridfilexfer.clipsync;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 从 Android 剪贴板中读取内容，转成协议可传输的字节。
 */
public class ClipboardReader {

    /** 读取文本；无文本返回 null。 */
    public static String readText(Context ctx) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                return null;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return null;
            }
            // 优先文本
            CharSequence cs = clip.getItemAt(0).coerceToText(ctx);
            if (!TextUtils.isEmpty(cs)) {
                return cs.toString();
            }
        } catch (Throwable ignored) {
            // MIUI 可能在读取受保护剪贴板时抛 SecurityException，忽略并返回 null
        }
        return null;
    }

    /**
     * 读取图片，转成 PNG 字节。返回 null 表示剪贴板无图片。
     */
    public static byte[] readImage(Context ctx) {
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) {
                return null;
            }
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) {
                return null;
            }
            ClipDescription desc = clip.getDescription();
            if (desc == null) {
                return null;
            }
            // 支持常见的三种图片剪贴板来源：
            // 1) image/*  2) 带 Intent 的文本（部分分享菜单）3) 纯文本 Uri（极少见）
            boolean hasImage = false;
            for (int i = 0; i < desc.getMimeTypeCount(); i++) {
                String m = desc.getMimeType(i);
                if (m != null && (m.startsWith("image/")
                        || m.equals(ClipDescription.MIMETYPE_TEXT_INTENT))) {
                    hasImage = true;
                    break;
                }
            }
            if (!hasImage) {
                return null;
            }

            Uri uri = clip.getItemAt(0).getUri();
            if (uri == null) {
                // 某些应用会把图片放进 Intent
                android.content.Intent intent = clip.getItemAt(0).getIntent();
                if (intent != null) {
                    uri = intent.getData();
                }
            }
            if (uri == null) {
                return null;
            }

            try (InputStream is = ctx.getContentResolver().openInputStream(uri);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                if (is == null) {
                    return null;
                }
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 64 * 1024 * 1024) {
                        return null; // 图片过大
                    }
                }
                byte[] raw = bos.toByteArray();
                return ensurePng(raw);
            }
        } catch (Throwable ignored) {
            // MIUI 可能在读取受保护剪贴板或 Uri 时抛异常，忽略
        }
        return null;
    }

    /** 尝试保证输出为 PNG；解码失败则返回原始字节（按原 mime 传输）。 */
    private static byte[] ensurePng(byte[] raw) {
        try {
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) {
                return raw; // 已是 PNG 或其它，直接传输原数据
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos);
            bmp.recycle();
            return bos.toByteArray();
        } catch (Throwable ignored) {
            return raw; // 解码失败就传原始字节
        }
    }

    /** 根据剪贴板内容决定 mime（客户端据此给图片写扩展名）。 */
    public static String imageMime(Context ctx) {
        return "image/png";
    }
}
