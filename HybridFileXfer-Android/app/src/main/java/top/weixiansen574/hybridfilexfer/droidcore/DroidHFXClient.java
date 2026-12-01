package top.weixiansen574.hybridfilexfer.droidcore;

import android.app.ActivityManager;
import android.content.Context;
import android.os.RemoteException;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.LinkedBlockingDeque;

import top.weixiansen574.hybridfilexfer.NativeMemory;
import top.weixiansen574.hybridfilexfer.aidl.IIOService;
import top.weixiansen574.hybridfilexfer.core.HFXClient;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;

public class DroidHFXClient extends HFXClient {
    private final IIOService iioService;
    private final Context context;

    /**
     * 客户端模式（手机连电脑）下存储服务由 ClientActivity 自己绑定并随界面生命周期解绑，
     * 这里不做自动重绑，只保证 binder 失效时给出明确异常而不是崩在调用处。
     * 服务端模式（电脑连手机）的自动恢复见 HFXServer。
     */
    private final IoServiceProvider ioProvider = new IoServiceProvider() {
        @Override
        public IIOService requireIoService() throws RemoteException {
            IIOService svc = iioService;
            if (svc == null || !svc.asBinder().isBinderAlive()) {
                throw new RemoteException(ERR_IO_SERVICE_LOST_CLIENT);
            }
            return svc;
        }

        @Override
        public IIOService forceRecover() {
            return null;
        }
    };

    static final String ERR_IO_SERVICE_LOST_CLIENT =
            "存储服务已被系统回收（请退出本页后重新连接）";

    public DroidHFXClient(String serverControllerAddress, int serverPort, String homeDir, IIOService iioService, Context context) {
        super(serverControllerAddress, serverPort, homeDir);
        this.iioService = iioService;
        this.context = context;
    }

    @Override
    public ByteBuffer createBuffer(int size) {
        return NativeMemory.allocateLargeBuffer(size);
    }

    @Override
    public long getAvailableMemoryMB() {
        ActivityManager activityManager = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(memoryInfo);

        long totalMemory = memoryInfo.totalMem;

        long availableMemory = memoryInfo.availMem;

        long totalMemoryMB = totalMemory / (1024 * 1024);
        long availableMemoryMB = availableMemory / (1024 * 1024);

        return (long) (availableMemoryMB - (totalMemoryMB * 0.05));
    }

    @Override
    protected boolean deleteLocalFile(String path) throws Exception {
        return iioService.deleteFile(path);
    }

    @Override
    protected boolean mkdir(String parent, String child) throws Exception {
        return iioService.appendAndMkdirs(parent,child);
    }

    @Override
    protected List<RemoteFile> listFiles(String path) throws Exception {
        return HFXServer.listLocalFiles(iioService,path);
    }

    @Override
    protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
        return new DroidWriteFileCall(buffers, dequeCount, ioProvider);
    }

    @Override
    protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files, Directory localDir, Directory remoteDir, int operateThreadCount) {
        return new DroidReadFileCall(ioProvider, buffers, files, localDir, remoteDir, operateThreadCount);
    }

    public void freeBuffers(){
        for (ByteBuffer buffer : buffers) {
            NativeMemory.freeBuffer(buffer);
        }
        buffers.clear();
    }
}
