package top.weixiansen574.hybridfilexfer.droidcore;

import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.List;
import java.util.concurrent.LinkedBlockingDeque;

import top.weixiansen574.hybridfilexfer.aidl.IIOService;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;

/**
 * 读取本地文件（发送给对端）。
 *
 * 注意：这里持有的是 IoServiceProvider 而不是 binder——传输可能持续很久，
 * :IOService 进程随时会被系统回收，每次取文件都重新拿一次 binder，
 * 并在 binder 刚死亡时自动重绑重试，避免整批传输因为一次回收而失败。
 */
public class DroidReadFileCall extends ReadFileCall {
    private final IoServiceProvider provider;

    private ParcelFileDescriptor pfd;
    private FileInputStream fileInputStream;
    private FileChannel channel;

    public DroidReadFileCall(IoServiceProvider provider, LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files, Directory localDir, Directory remoteDir, int operateThreadCount) {
        super(buffers, files, localDir, remoteDir, operateThreadCount);
        this.provider = provider;
    }

    @Override
    protected boolean fileExists(String path) throws Exception {
        return IoServiceCall.invoke(provider, svc -> svc.fileExists(path));
    }

    @Override
    protected List<RemoteFile> listFiles(String path) throws Exception {
        // 目录是分块从服务进程取回的，分块 id 与进程绑定：必须整段用同一个 binder，
        // 中途失效就整体重做，不能跨进程混用
        IIOService svc = provider.requireIoService();
        try {
            return HFXServer.listLocalFiles(svc, path);
        } catch (RemoteException e) {
            IIOService fresh = provider.forceRecover();
            if (fresh == null) {
                throw e;
            }
            return HFXServer.listLocalFiles(fresh, path);
        }
    }

    @Override
    protected FileChannel openFile(String path) throws Exception {
        pfd = IoServiceCall.invoke(provider, svc -> svc.openReadableFile(path));
        if (pfd == null) {
            // 原实现直接 NPE，这里给出能看懂的失败原因
            throw new IOException("无法打开文件（存储服务返回空文件描述符）: " + path);
        }
        fileInputStream = new FileInputStream(pfd.getFileDescriptor());
        channel = fileInputStream.getChannel();
        return channel;
    }

    @Override
    protected void closeFile() throws Exception {
        if (channel != null) {
            channel.close();
            channel = null;
        }
        if (fileInputStream != null) {
            fileInputStream.close();
            fileInputStream = null;
        }
        if (pfd != null) {
            pfd.close();
            pfd = null;
        }
    }

}
