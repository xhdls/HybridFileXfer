package top.weixiansen574.hybridfilexfer.clipsync;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 剪贴板历史记录（内存存储，App 进程存活期间有效）。
 *
 * 同步服务运行时，每次读到新的剪贴板内容都会先记录到这里，
 * 「剪贴板」页面可查看并按需手动推送到电脑，
 * 与「自动同步」开关无关（关闭自动同步也照样记录）。
 */
public class ClipHistory {

    public static final int TYPE_TEXT = 0;
    public static final int TYPE_IMAGE = 1;

    /** 最多保留条数，超出丢最旧 */
    private static final int MAX_ITEMS = 50;
    /** 单条图片超过 8MB 不入历史（避免占用过多内存） */
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;

    public static class Entry {
        public final int type;
        public final String text;   // TYPE_TEXT 时有效
        public final byte[] image;  // TYPE_IMAGE 时有效（PNG/JPEG 字节）
        public final String mime;   // TYPE_IMAGE 时有效（如 image/png、image/jpeg）
        public final long time;

        Entry(int type, String text, byte[] image, String mime, long time) {
            this.type = type;
            this.text = text;
            this.image = image;
            this.mime = mime;
            this.time = time;
        }

        /** 列表用单行预览 */
        public String preview() {
            if (type == TYPE_TEXT) {
                String oneLine = text.replace("\r", " ").replace("\n", " ").trim();
                return oneLine.length() > 100 ? oneLine.substring(0, 100) + "…" : oneLine;
            }
            return "[图片] " + sizeText();
        }

        public String sizeText() {
            if (type == TYPE_TEXT) {
                return text.length() + " 字";
            }
            return (image == null ? 0 : image.length / 1024) + " KB";
        }
    }

    private static final List<Entry> items = new ArrayList<>();

    public static void addText(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        add(new Entry(TYPE_TEXT, text, null, null, System.currentTimeMillis()));
    }

    public static void addImage(byte[] png) {
        addImage(png, "image/png");
    }

    public static void addImage(byte[] data, String mime) {
        if (data == null || data.length == 0 || data.length > MAX_IMAGE_BYTES) {
            return;
        }
        String safeMime = (mime != null && !mime.isEmpty()) ? mime : "image/png";
        add(new Entry(TYPE_IMAGE, null, data, safeMime, System.currentTimeMillis()));
    }

    private static void add(Entry e) {
        synchronized (items) {
            // 系统回调可能对同一内容连发多次，与最近一条相同则不重复记录
            if (!items.isEmpty() && sameAs(items.get(items.size() - 1), e)) {
                return;
            }
            items.add(e);
            if (items.size() > MAX_ITEMS) {
                items.subList(0, items.size() - MAX_ITEMS).clear();
            }
        }
    }

    private static boolean sameAs(Entry a, Entry b) {
        if (a.type != b.type) {
            return false;
        }
        if (a.type == TYPE_TEXT) {
            return a.text != null && a.text.equals(b.text);
        }
        return a.image != null && b.image != null && Arrays.equals(a.image, b.image);
    }

    /** 返回副本列表，供界面使用，避免并发修改 */
    public static List<Entry> snapshot() {
        synchronized (items) {
            return new ArrayList<>(items);
        }
    }

    public static int count() {
        synchronized (items) {
            return items.size();
        }
    }

    /** 按引用删除一条（界面拿到的是 snapshot 里的同一对象） */
    public static void remove(Entry e) {
        synchronized (items) {
            items.remove(e);
        }
    }

    public static void clear() {
        synchronized (items) {
            items.clear();
        }
    }
}
