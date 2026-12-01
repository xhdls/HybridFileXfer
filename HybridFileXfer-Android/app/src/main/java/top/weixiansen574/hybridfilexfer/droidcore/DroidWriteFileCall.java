package top.weixiansen574.hybridfilexfer.droidcore;

import android.os.ParcelFileDescriptor;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.LinkedBlockingDeque;

import top.weixiansen574.hybridfilexfer.core.WriteFileCall;

/**
 * 写入本地文件（接收对端发来的文件）。
 *
 * 与 DroidReadFileCall 同理：持有 IoServiceProvider 而不是 binder，
 * :IOService 进程被回收时自动重绑重试，不中断整批传输。
 */
public class DroidWriteFileCall extends WriteFileCall {
    private final IoServiceProvider provider;
    private ParcelFileDescriptor pfd;
    private FileOutputStream fileOutputStream;
    private FileChannel channel;

    public DroidWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount, IoServiceProvider provider) {
        super(buffers, dequeCount);
        this.provider = provider;
    }

    @Override
    protected void createParentDirIfNotExists(String path) throws Exception {
        String exception = IoServiceCall.invoke(provider, svc -> svc.createParentDirIfNotExists(path));
        if (exception != null) {
            throw new IOException(exception);
        }
    }

    @Override
    protected void tryMkdirs(String path) throws Exception {
        String exception = IoServiceCall.invoke(provider, svc -> svc.tryMkdirs(path));
        if (exception != null) {
            throw new IOException(exception);
        }
    }

    @Override
    protected FileChannel createAndOpenFile(String path, long length) throws Exception {
        pfd = IoServiceCall.invoke(provider, svc -> svc.createAndOpenWriteableFile(path, length));
        if (pfd == null) {
            throw new IOException("无法创建文件（存储服务返回空文件描述符）: " + path);
        }
        fileOutputStream = new FileOutputStream(pfd.getFileDescriptor());
        channel = fileOutputStream.getChannel();
        return channel;
    }

    @Override
    protected void closeFile() throws Exception {
        if (channel != null) {
            channel.close();
            channel = null;
        }
        if (fileOutputStream != null) {
            fileOutputStream.close();
            fileOutputStream = null;
        }
        if (pfd != null) {
            pfd.close();
            pfd = null;
        }
    }

    @Override
    protected boolean setFileLastModified(String path, long time) throws Exception {
        return IoServiceCall.invoke(provider, svc -> svc.setFileLastModified(path, time));
    }
}
