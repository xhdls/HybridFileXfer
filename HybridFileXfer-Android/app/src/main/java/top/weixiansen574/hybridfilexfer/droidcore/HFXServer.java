package top.weixiansen574.hybridfilexfer.droidcore;

import android.os.RemoteException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingDeque;

import top.weixiansen574.async.BackstageTask;
import top.weixiansen574.hybridfilexfer.NativeMemory;
import top.weixiansen574.hybridfilexfer.aidl.IIOService;
import top.weixiansen574.hybridfilexfer.aidl.ParcelableRemoteFile;
import top.weixiansen574.hybridfilexfer.core.ControllerIdentifiers;
import top.weixiansen574.hybridfilexfer.core.FileBlock;
import top.weixiansen574.hybridfilexfer.core.HFXService;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.ReceiveFileCall;
import top.weixiansen574.hybridfilexfer.core.SendFileCall;
import top.weixiansen574.hybridfilexfer.core.SpeedMonitorThread;
import top.weixiansen574.hybridfilexfer.core.TransferConnection;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.droidcore.callback.StartServerCallback;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.nio.DataByteChannel;

public class HFXServer extends HFXService implements IoServiceProvider {
    public static HFXServer instance;
    protected IIOService ioService;
    protected ServerSocketChannel serverSocketChannel;
    protected int remoteFileSystem;
    protected String remoteHomeDir;

    /** 是否有文件传输正在进行（传输走 IOService binder，解绑服务前必须等它结束） */
    private static volatile boolean transferInProgress = false;

    /** binder 失效提示（自动恢复也失败时才抛给用户看） */
    private static final String ERR_IO_SERVICE_LOST =
            "存储服务已被系统回收，自动恢复失败（请退出传输界面后重新启动服务器）";

    public HFXServer(IIOService ioService) {
        this.ioService = ioService;
    }

    /**
     * 更新 IOService binder。:IOService 进程被系统回收后自动重启、或闲置解绑后
     * 重新绑定时，用新 binder 替换旧的死 binder，避免后续文件 IO 全部失败。
     */
    public void setIoService(IIOService ioService) {
        this.ioService = ioService;
    }

    /** 当前 IOService binder 是否存活（进程被杀后 binder 会死，继续调用只会抛异常） */
    public boolean isIoServiceAlive() {
        return ioService != null && ioService.asBinder().isBinderAlive();
    }

    /**
     * 取一个可用的 binder，必要时自动重绑恢复（会阻塞，只能在后台线程调用）。
     * 传输链路里所有本地文件 IO 都走这里，:IOService 被回收后可以自愈。
     */
    @Override
    public IIOService requireIoService() throws RemoteException {
        IIOService svc = ioService;
        if (svc != null && svc.asBinder().isBinderAlive()) {
            return svc;
        }
        IIOService fresh = recoverIoService();
        if (fresh == null) {
            throw new RemoteException(ERR_IO_SERVICE_LOST);
        }
        return fresh;
    }

    /** 强制重绑一次（用于"调用瞬间进程才被杀"的重试）；失败返回 null */
    @Override
    public IIOService forceRecover() {
        return recoverIoService();
    }

    private IIOService recoverIoService() {
        IoServiceManager mgr = IoServiceManager.peekInstance();
        IIOService fresh = mgr != null ? mgr.ensureAlive() : null;
        if (fresh != null) {
            ioService = fresh;
        }
        return fresh;
    }

    public static boolean isTransferInProgress() {
        return transferInProgress;
    }

    @Override
    protected boolean sendFiles(List<RemoteFile> fileList, Directory localDir, Directory remoteDir, TransferFileCallback callback) throws IOException {
        transferInProgress = true;
        try {
            // 预检：读本地文件要用的存储服务先确认可用（被回收则先自动重绑），
            // 避免传到一半才因为 binder 死了整批失败
            try {
                requireIoService();
            } catch (RemoteException e) {
                throw new IOException(ERR_IO_SERVICE_LOST);
            }
            return super.sendFiles(fileList, localDir, remoteDir, callback);
        } finally {
            transferInProgress = false;
        }
    }

    @Override
    protected boolean receiveFiles(TransferFileCallback callback) throws IOException {
        transferInProgress = true;
        try {
            try {
                requireIoService();
            } catch (RemoteException e) {
                throw new IOException(ERR_IO_SERVICE_LOST);
            }
            return super.receiveFiles(callback);
        } finally {
            transferInProgress = false;
        }
    }

    public void startServer(int port, List<ServerNetInterface> interfaceList, int localBufferCount, int remoteBufferCount, StartServerCallback callback) throws IOException {
        ServerSocketChannel serverSocketChannel;
        try {
            serverSocketChannel = ServerSocketChannel.open().bind(new InetSocketAddress(port));
        } catch (IOException e) {
            callback.onBindFailed(port);
            return;
        }
        this.serverSocketChannel = serverSocketChannel;
        callback.onStatedServer();
        //控制通道
        DataByteChannel ctChannel;
        //传输通道
        List<TransferConnection> connections;
        int failedCount = 0;
        //第一此accept的为控制通道
        conn:
        while (true) {
            //协议判断
            ctChannel = new DataByteChannel(serverSocketChannel.accept());
            byte[] headerBytes = HFXServer.CLIENT_HEADER.getBytes(StandardCharsets.UTF_8);
            byte[] header = new byte[headerBytes.length];
            ctChannel.readFully(header);
            if (!Arrays.equals(headerBytes, header)) {
                ctChannel.writeBytes("protocol error\n");
                ctChannel.close();
                continue;
            }
            //版本判断
            int versionCode = ctChannel.readInt();
            if (versionCode != HFXServer.VERSION_CODE) {
                //返回当前服务端版本信息
                ctChannel.writeBoolean(false);//版本未正确匹配
                ctChannel.writeInt(HFXServer.VERSION_CODE);
                ctChannel.close();
                continue;
            }
            ctChannel.writeBoolean(true);//版本正确匹配
            ctChannel.writeInt(interfaceList.size());//网卡IP数量
            for (ServerNetInterface netInterface : interfaceList) {
                byte[] address = netInterface.address.getAddress();
                ctChannel.writeUTF(netInterface.name);//网卡名称
                ctChannel.writeByte(address.length);//地址长度（IPv4：4与IPv6：16）
                ctChannel.write(address);//地址
                if (netInterface.clientBindAddress == null) {
                    ctChannel.writeByte(0);//地址长度（null:0）
                } else {
                    byte[] bAddress = netInterface.clientBindAddress.getAddress();
                    ctChannel.writeByte(bAddress.length);//地址长度（IPv4：4与IPv6：16）
                    ctChannel.write(bAddress);//地址
                }
            }
            //连接传输通道
            connections = new ArrayList<>(interfaceList.size());
            failedCount = 0;
            for (int i = 0; i < interfaceList.size(); i++) {
                //对方连接通道是否成功
                boolean succeed = ctChannel.readBoolean();
                //对方所连接通道的名称（由控制器通道发送名称）
                String name = ctChannel.readUTF();
                if (succeed) {
                    //accept通道
                    connections.add(new TransferConnection(name, new DataByteChannel(serverSocketChannel.accept())));
                    ctChannel.writeBoolean(true);
                    callback.onAccepted(name);
                } else {
                    // 该通道未连上：不终止本次连接，跳过并记录失败即可。
                    // 注意失败时不再写回确认，客户端失败分支也不会读取确认，双方保持同步。
                    failedCount++;
                    callback.onAcceptFailed(name);
                }
            }
            // 一条传输通道都没连上时，关闭本次控制通道并回到 accept 循环，
            // 让电脑端可以重新发起连接。
            if (connections.isEmpty()) {
                ctChannel.close();
                continue conn;
            }
            break;
        }

        LinkedBlockingDeque<ByteBuffer> buffers = this.buffers;
        //告知对方创建的缓冲区块数量
        ctChannel.writeInt(remoteBufferCount);
        if (!ctChannel.readBoolean()) {
            callback.onPcOOM();
            serverSocketChannel.close();
            return;
        }
        //创建缓冲区块
        for (int i = 0; i < localBufferCount; i++) {
            ByteBuffer buffer = NativeMemory.allocateLargeBuffer(FileBlock.BLOCK_SIZE);
            if (buffer != null) {
                buffers.add(buffer);
            } else {
                //释放缓冲区块内存
                for (ByteBuffer buff : buffers) {
                    NativeMemory.freeBuffer(buff);
                }
                buffers.clear();
                ctChannel.writeBoolean(false);
                serverSocketChannel.close();
                callback.onMeOOM(i, localBufferCount);
                return;
            }
        }
        ctChannel.writeBoolean(true);
        //读取对方文件系统信息
        this.remoteFileSystem = ctChannel.readInt();
        //读取对方设定的主目录
        this.remoteHomeDir = ctChannel.readUTF();
        this.ctChannel = ctChannel;
        this.connections = connections;
        callback.onConnectSuccess(connections.size(), failedCount);
    }

    public void closeServerSocket() {
        if (serverSocketChannel != null) {
            try {
                serverSocketChannel.close();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    /**
     * 把剪贴板同步开关状态推送给已连接的电脑（302 协议 CLIP_SYNC_NOTIFY）。
     * 电脑收到 true 才会连接 5940 端口，收到 false 立即断开；
     * 未连接电脑（instance/控制通道为空）时静默忽略。
     * 由剪贴板同步服务（ClipSyncService）调用。
     *
     * 注意：调用方可能在主线程（UI 回调 / Service 生命周期），
     * 实际的网络写入必须放到后台线程，否则触发 NetworkOnMainThreadException。
     */
    public static void notifyClipSyncState(final boolean on) {
        final HFXServer server = instance;
        if (server == null || server.ctChannel == null) {
            return;
        }
        final DataByteChannel channel = server.ctChannel;
        CLIP_NOTIFY_EXECUTOR.execute(() -> {
            // 传输期间整条控制通道都被传输协议占用，此时插播通知会把双方的字节流打乱
            // （传输中断 / 目录列不出来）。传输结束后再发，最多等 60 秒；
            // 仍没结束说明是超长传输，本次放弃——开关状态在下次变化时会重新通知。
            for (int i = 0; i < 60 && transferInProgress; i++) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            try {
                synchronized (channel) {
                    // 拿到锁后再确认一次：传输可能刚在这两句之间开始（它先置位再抢同一把锁），
                    // 此时插播通知会落在接收/发送请求帧后面，把对端的传输握手读乱
                    if (transferInProgress) {
                        return;
                    }
                    channel.writeShort(ControllerIdentifiers.CLIP_SYNC_NOTIFY);
                    channel.writeBoolean(on);
                }
            } catch (IOException ignored) {
                // 电脑已断开，忽略
            }
        });
    }

    /** 剪贴板通知专用写线程（单线程串行化，守护线程不阻止进程退出） */
    private static final java.util.concurrent.ExecutorService CLIP_NOTIFY_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "ClipSync-Notify");
                t.setDaemon(true);
                return t;
            });

    public void disconnect(BackstageTask.BaseEventHandler callback) {
        new DisconnectTask(callback, this).execute();
    }

    public int getRemoteFileSystem() {
        return remoteFileSystem;
    }

    public String getRemoteHomeDir() {
        return remoteHomeDir;
    }

    public void sendFilesToRemote(List<RemoteFile> files, Directory localDir, Directory remoteDir, TransferFileCallback callback) throws IOException {
        // 先置位再写请求帧（同一把锁内），保证剪贴板通知不会插在请求帧和传输握手之间
        transferInProgress = true;
        try {
            synchronized (ctChannel) {
                ctChannel.writeShort(ControllerIdentifiers.REQUEST_RECEIVE);//请求对方接收
            }
            sendFiles(files,localDir,remoteDir,callback);
        } finally {
            transferInProgress = false;
        }
    }

    public void sendFilesToShelf(List<RemoteFile> files, Directory localDir, Directory remoteDir, TransferFileCallback callback) throws IOException {
        transferInProgress = true;
        try {
            synchronized (ctChannel) {
                ctChannel.writeShort(ControllerIdentifiers.REQUEST_SEND);
                ctChannel.writeInt(files.size());
                for (RemoteFile file : files) {
                    ctChannel.writeUTF(file.getPath());
                }
                ctChannel.writeUTF(localDir.path);
                ctChannel.writeInt(localDir.fileSystem);
                ctChannel.writeUTF(remoteDir.path);
            }
            receiveFiles(callback);
        } finally {
            transferInProgress = false;
        }
    }

    /**
     * 列出本地目录（后台线程调用）。:IOService 被回收时自动重绑并整体重做一次：
     * 文件列表是分块从服务进程取回的，分块 id 与进程绑定，必须整段重查。
     */
    public List<RemoteFile> listLocalFiles(String path) throws RemoteException {
        try {
            return listLocalFiles(requireIoService(), path);
        } catch (RemoteException e) {
            IIOService fresh = forceRecover();
            if (fresh == null) {
                throw e;
            }
            return listLocalFiles(fresh, path);
        }
    }

    public boolean deleteLocalFile(String file) throws RemoteException {
        try {
            return requireIoService().deleteFile(file);
        } catch (RemoteException e) {
            // 调用瞬间进程才被杀：重绑后重试一次
            IIOService fresh = forceRecover();
            if (fresh == null) {
                throw e;
            }
            return fresh.deleteFile(file);
        }
    }

    /**
     * 新建目录。可能在主线程被调用（点击「新建文件夹」），所以这里不做阻塞式恢复：
     * binder 已死就立刻失败，由界面触发后台自动恢复并提示用户重试，避免 ANR。
     */
    public boolean createLocalDir(String parent, String child) throws RemoteException {
        IIOService svc = ioService;
        if (svc == null || !svc.asBinder().isBinderAlive()) {
            throw new RemoteException(ERR_IO_SERVICE_LOST);
        }
        return svc.appendAndMkdirs(parent, child);
    }

    /** 后台自动恢复存储服务（不阻塞，供主线程失败后调用） */
    public void requestIoServiceRecovery() {
        IoServiceManager mgr = IoServiceManager.peekInstance();
        if (mgr != null) {
            mgr.requestBind();
        }
    }

    public List<RemoteFile> listClientFiles(String path) throws IOException {
        // 锁住控制通道：剪贴板状态通知由 CLIP_NOTIFY_EXECUTOR 线程写同一条通道，
        // 两个线程同时写会让字节流交错，双方一起错位（列目录卡死/传输失败）
        synchronized (ctChannel) {
            ctChannel.writeShort(ControllerIdentifiers.LIST_FILES);
            ctChannel.writeUTF(path);
            int listSize = ctChannel.readInt();
            if (listSize == -1) {
                return null;
            }
            ArrayList<RemoteFile> remoteFiles = new ArrayList<>(listSize);
            //| name       | path       | lastModified | size    | isDirectory |
            //| ---------- | ---------- | ------------ | ------- | ----------- |
            //| String:UTF | String:UTF | long:8b      | long:8b | boolean     |
            for (int i = 0; i < listSize; i++) {
                RemoteFile remoteFile = new RemoteFile(
                        ctChannel.readUTF(),//name
                        ctChannel.readUTF(),//path
                        ctChannel.readLong(),//lastModified
                        ctChannel.readLong(),//size
                        ctChannel.readBoolean()//isDirectory
                );
                remoteFiles.add(remoteFile);
            }
            return remoteFiles;
        }
    }

    public boolean deleteRemoteFile(String file) throws IOException {
        synchronized (ctChannel) {
            ctChannel.writeShort(ControllerIdentifiers.DELETE_FILE);
            ctChannel.writeUTF(file);
            return ctChannel.readBoolean();
        }
    }

    public boolean createRemoteDir(String parent, String child) throws IOException {
        synchronized (ctChannel) {
            ctChannel.writeShort(ControllerIdentifiers.MKDIR);
            ctChannel.writeUTF(parent);
            ctChannel.writeUTF(child);
            return ctChannel.readBoolean();
        }
    }

    public static List<RemoteFile> listLocalFiles(IIOService ioService, String path) throws RemoteException {
        int[] chunkIds = ioService.listFiles(path);
        if (chunkIds == null) {
            return null;
        }
        ArrayList<RemoteFile> remoteFiles = new ArrayList<>();
        for (int chunkId : chunkIds) {
            List<ParcelableRemoteFile> slice = ioService.getAndRemoveFileListSlice(chunkId);
            if (slice == null) {
                // 两次调用之间服务进程被回收/重启：分块数据已丢失。
                // 这里不能当作空目录放过去（会显示不完整、甚至清空界面），
                // 直接抛异常让上层重绑后整段重查
                throw new RemoteException("文件列表读取中断（存储服务已重启）");
            }
            remoteFiles.addAll(slice);
        }
        return remoteFiles;
    }

    public List<String> getConnectionListINames() {
        List<String> names = new ArrayList<>(connections.size());
        for (TransferConnection connection : connections) {
            names.add(connection.iName);
        }
        return names;
    }

    public void disconnect(){
        //释放缓冲区块内存
        for (ByteBuffer buffer : buffers) {
            NativeMemory.freeBuffer(buffer);
        }
        buffers.clear();
        if (serverSocketChannel != null) {
            if (ctChannel != null) {
                try {
                    //通知断开连接
                    ctChannel.writeShort(ControllerIdentifiers.SHUTDOWN);
                } catch (IOException ignored) {
                }
            }
            try {
                serverSocketChannel.close();
            } catch (IOException ignored) {
            }
        }
        //关闭所有用于传输的连接
        if (connections != null) {
            for (TransferConnection connection : connections) {
                try {
                    connection.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    public void close(){
        //释放并清理缓冲区块
        for (ByteBuffer buffer : buffers) {
            NativeMemory.freeBuffer(buffer);
        }
        buffers.clear();
        //关闭serverSocket，释放端口绑定，不用管其他accept的Socket
        if (serverSocketChannel != null) {
            try {
                serverSocketChannel.close();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    @Override
    protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
        // 传 provider 而不是 binder：传输途中 :IOService 被回收也能换上新 binder 继续
        return new DroidWriteFileCall(buffers, dequeCount, this);
    }

    @Override
    protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files, Directory localDir, Directory remoteDir, int operateThreadCount) {
        return new DroidReadFileCall(this, buffers, files, localDir, remoteDir, operateThreadCount);
    }
}
