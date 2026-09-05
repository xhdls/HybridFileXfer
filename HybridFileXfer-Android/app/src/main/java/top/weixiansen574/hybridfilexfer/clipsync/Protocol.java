package top.weixiansen574.hybridfilexfer.clipsync;

/**
 * 协议常量，与电脑端 ClipSync-PC 保持一致。
 * 注意：此文件由两端共享协议定义，修改时必须两端同步。
 *
 * v2 变更：连接升级为全双工（电脑/手机之间任意方向互推剪贴板），
 * 每条 CLIP_TEXT / CLIP_IMAGE 载荷前增加 writeUTF(origin) 来源设备标识，
 * 接收方用 origin 判断是否是自己发出的消息（防回环）。
 */
public class Protocol {
    public static final int VERSION_CODE = 2;
    public static final String CLIENT_HEADER = "CLIPSYNC_CLIENT";
    public static final int PORT = 5940;

    public static final short CLIP_TEXT = 0;   // writeUTF(origin) + writeUTF(text)
    public static final short CLIP_IMAGE = 1;  // writeUTF(origin) + writeUTF(mime) + writeInt(len) + write(bytes)
    public static final short PING = 2;
    public static final short SHUTDOWN = 3;
}
