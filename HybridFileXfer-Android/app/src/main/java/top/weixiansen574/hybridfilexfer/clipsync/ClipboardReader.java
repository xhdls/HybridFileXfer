package top.weixiansen574.hybridfilexfer.clipsync;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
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

    /** 手动选图转码结果：可直接送协议发送与历史记录保存 */
    public static final class EncodedImage {
        public final byte[] data;
        public final String mime;
        public final int width;
        public final int height;

        EncodedImage(byte[] data, String mime, int width, int height) {
            this.data = data;
            this.mime = mime;
            this.width = width;
            this.height = height;
        }
    }

    private static final int MAX_DECODE_PIXELS = 12_000_000;
    private static final int MAX_SHORT_EDGE = 4096;
    private static final int MAX_LONG_EDGE = 8192;
    private static final int TARGET_MAX_IMAGE_BYTES = 6 * 1024 * 1024;

    /**
     * 从用户选择的图片 Uri 读取并编码为电脑剪贴板可直接写入的格式（PNG 优先，大图自动转 JPEG 控制体积）。
     * 会自动应用 EXIF 方向矫正（避免手机竖拍照片传到电脑后横过来）并对超大图片降采样防止 OOM。
     * 应在后台线程调用；读取或解码失败返回 null。
     */
    public static EncodedImage encodeImageFromUri(Context ctx, Uri uri) {
        if (ctx == null || uri == null) {
            return null;
        }
        ContentResolver cr = ctx.getContentResolver();
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream is = cr.openInputStream(uri)) {
            if (is == null) {
                return null;
            }
            BitmapFactory.decodeStream(is, null, bounds);
        } catch (Throwable t) {
            return null;
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }

        int orientation = readExifOrientation(cr, uri);
        int sample = computeSampleSize(bounds.outWidth, bounds.outHeight);

        Bitmap decoded = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            try (InputStream is = cr.openInputStream(uri)) {
                if (is == null) {
                    return null;
                }
                decoded = BitmapFactory.decodeStream(is, null, opts);
                break;
            } catch (OutOfMemoryError oom) {
                sample *= 2;
            } catch (Throwable t) {
                return null;
            }
        }
        if (decoded == null) {
            return null;
        }

        Bitmap oriented = applyExifOrientation(decoded, orientation);
        if (oriented != decoded) {
            decoded.recycle();
        }

        try {
            return compressForClipboard(oriented);
        } finally {
            oriented.recycle();
        }
    }

    private static int computeSampleSize(int width, int height) {
        int shortEdge = Math.min(width, height);
        int longEdge = Math.max(width, height);
        long pixels = (long) width * height;
        int sample = 1;
        while ((pixels / ((long) sample * sample)) > MAX_DECODE_PIXELS
                || shortEdge / sample > MAX_SHORT_EDGE
                || longEdge / sample > MAX_LONG_EDGE) {
            sample *= 2;
        }
        return sample;
    }

    private static int readExifOrientation(ContentResolver cr, Uri uri) {
        try (InputStream is = cr.openInputStream(uri)) {
            if (is == null) {
                return ExifInterface.ORIENTATION_NORMAL;
            }
            ExifInterface exif = new ExifInterface(is);
            return exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Throwable ignored) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static Bitmap applyExifOrientation(Bitmap src, int orientation) {
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90:
                matrix.postRotate(90);
                break;
            case ExifInterface.ORIENTATION_ROTATE_180:
                matrix.postRotate(180);
                break;
            case ExifInterface.ORIENTATION_ROTATE_270:
                matrix.postRotate(270);
                break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:
                matrix.preScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:
                matrix.preScale(1, -1);
                break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                matrix.postRotate(90);
                matrix.preScale(-1, 1);
                break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                matrix.postRotate(270);
                matrix.preScale(-1, 1);
                break;
            default:
                return src;
        }
        try {
            Bitmap rotated = Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), matrix, true);
            return rotated != null ? rotated : src;
        } catch (OutOfMemoryError oom) {
            return src;
        }
    }

    private static EncodedImage compressForClipboard(Bitmap bmp) {
        // 截图与含文字界面优先 PNG 无损；若体积超出阈值，自动改用高质量 JPEG 控制大小
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (bmp.compress(Bitmap.CompressFormat.PNG, 100, bos) && bos.size() <= TARGET_MAX_IMAGE_BYTES) {
            return new EncodedImage(bos.toByteArray(), "image/png", bmp.getWidth(), bmp.getHeight());
        }

        int[] qualities = {90, 80, 68};
        for (int q : qualities) {
            bos.reset();
            if (bmp.compress(Bitmap.CompressFormat.JPEG, q, bos) && bos.size() <= TARGET_MAX_IMAGE_BYTES) {
                return new EncodedImage(bos.toByteArray(), "image/jpeg", bmp.getWidth(), bmp.getHeight());
            }
        }

        // 极端超大分辨率图兜底缩放后再压一次 JPEG，确保可进入历史记录并快速传输
        Bitmap cur = bmp;
        try {
            for (int round = 0; round < 2; round++) {
                int nextW = Math.max(1, (int) (cur.getWidth() * 0.75f));
                int nextH = Math.max(1, (int) (cur.getHeight() * 0.75f));
                Bitmap scaled = Bitmap.createScaledBitmap(cur, nextW, nextH, true);
                if (cur != bmp) {
                    cur.recycle();
                }
                cur = scaled;
                bos.reset();
                if (cur.compress(Bitmap.CompressFormat.JPEG, 80, bos) && bos.size() <= TARGET_MAX_IMAGE_BYTES) {
                    return new EncodedImage(bos.toByteArray(), "image/jpeg", cur.getWidth(), cur.getHeight());
                }
            }
            return new EncodedImage(bos.toByteArray(), "image/jpeg", cur.getWidth(), cur.getHeight());
        } finally {
            if (cur != bmp) {
                cur.recycle();
            }
        }
    }
}
