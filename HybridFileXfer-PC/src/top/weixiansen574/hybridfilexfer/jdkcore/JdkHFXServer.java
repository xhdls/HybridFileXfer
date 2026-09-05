package top.weixiansen574.hybridfilexfer.jdkcore;

import top.weixiansen574.hybridfilexfer.core.ControllerIdentifiers;
import top.weixiansen574.hybridfilexfer.core.FileBlock;
import top.weixiansen574.hybridfilexfer.core.HFXService;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.TransferConnection;
import top.weixiansen574.hybridfilexfer.core.Utils;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.PcServerCallback;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.nio.DataByteChannel;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingDeque;

/**
 * 电脑端作为服务端，兼容手机端/电脑端客户端连接。
 */
public class JdkHFXServer extends HFXService {
    private ServerSocketChannel serverSocketChannel;
    private int remoteFileSystem;
    private String remoteHomeDir;

    public void startServer(int port, List<ServerNetInterface> interfaceList,
                            int localBufferCount, int remoteBufferCount,
                            PcServerCallback callback) throws IOException {
        try {
            serverSocketChannel = ServerSocketChannel.open().bind(new InetSocketAddress(port));
        } catch (IOException e) {
            callback.onBindFailed(port);
            return;
        }
        callback.onStatedServer();

        DataByteChannel ctChannel;
        List<TransferConnection> connections;
        int failedCount = 0;

        conn:
        while (true) {
            ctChannel = new DataByteChannel(serverSocketChannel.accept());
            byte[] headerBytes = HFXService.CLIENT_HEADER.getBytes(StandardCharsets.UTF_8);
            byte[] header = new byte[headerBytes.length];
            ctChannel.readFully(header);
            if (!Arrays.equals(headerBytes, header)) {
                ctChannel.writeBytes("protocol error\n");
                ctChannel.close();
                continue;
            }
            int versionCode = ctChannel.readInt();
            if (versionCode != HFXService.VERSION_CODE) {
                ctChannel.writeBoolean(false);
                ctChannel.writeInt(HFXService.VERSION_CODE);
                ctChannel.close();
                continue;
            }
            ctChannel.writeBoolean(true);
            ctChannel.writeInt(interfaceList.size());
            for (ServerNetInterface netInterface : interfaceList) {
                byte[] address = netInterface.address.getAddress();
                ctChannel.writeUTF(netInterface.name);
                ctChannel.writeByte(address.length);
                ctChannel.write(address);
                if (netInterface.clientBindAddress == null) {
                    ctChannel.writeByte(0);
                } else {
                    byte[] bAddress = netInterface.clientBindAddress.getAddress();
                    ctChannel.writeByte(bAddress.length);
                    ctChannel.write(bAddress);
                }
            }

            connections = new ArrayList<>(interfaceList.size());
            failedCount = 0;
            for (int i = 0; i < interfaceList.size(); i++) {
                boolean succeed = ctChannel.readBoolean();
                String name = ctChannel.readUTF();
                if (succeed) {
                    connections.add(new TransferConnection(name, new DataByteChannel(serverSocketChannel.accept())));
                    ctChannel.writeBoolean(true);
                    callback.onAccepted(name);
                } else {
                    failedCount++;
                    callback.onAcceptFailed(name);
                }
            }
            if (connections.isEmpty()) {
                ctChannel.close();
                continue conn;
            }
            break;
        }

        ctChannel.writeInt(remoteBufferCount);
        if (!ctChannel.readBoolean()) {
            callback.onError(new IOException("Client out of memory / refused buffers"));
            serverSocketChannel.close();
            return;
        }
        for (int i = 0; i < localBufferCount; i++) {
            ByteBuffer buffer = ByteBuffer.allocateDirect(FileBlock.BLOCK_SIZE);
            if (buffer != null) {
                buffers.add(buffer);
            } else {
                freeBuffers();
                ctChannel.writeBoolean(false);
                serverSocketChannel.close();
                callback.onError(new IOException("Server memory error while allocating buffers"));
                return;
            }
        }
        ctChannel.writeBoolean(true);
        this.remoteFileSystem = ctChannel.readInt();
        this.remoteHomeDir = ctChannel.readUTF();
        this.ctChannel = ctChannel;
        this.connections = connections;
        callback.onConnectSuccess(connections.size(), failedCount);
    }

    public void close() {
        freeBuffers();
        if (serverSocketChannel != null) {
            try {
                serverSocketChannel.close();
            } catch (IOException ignored) {
            }
        }
        if (connections != null) {
            for (TransferConnection connection : connections) {
                try {
                    connection.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    public int getRemoteFileSystem() {
        return remoteFileSystem;
    }

    public String getRemoteHomeDir() {
        return remoteHomeDir;
    }

    public List<RemoteFile> listLocalFiles(String path) {
        return Utils.listRemoteFiles(path);
    }

    public boolean deleteLocalFile(String path) {
        File file = new File(path);
        if (!file.exists()) {
            return false;
        }
        if (file.isDirectory()) {
            File[] files = file.listFiles();
            if (files != null) {
                for (File subFile : files) {
                    deleteLocalFile(subFile.getAbsolutePath());
                }
            }
        }
        return file.delete();
    }

    public boolean createLocalDir(String parent, String child) {
        return new File(parent, child).mkdirs();
    }

    public List<RemoteFile> listClientFiles(String path) throws IOException {
        ctChannel.writeShort(ControllerIdentifiers.LIST_FILES);
        ctChannel.writeUTF(path);
        int listSize = ctChannel.readInt();
        if (listSize == -1) {
            return null;
        }
        ArrayList<RemoteFile> remoteFiles = new ArrayList<>(listSize);
        for (int i = 0; i < listSize; i++) {
            remoteFiles.add(new RemoteFile(
                    ctChannel.readUTF(),
                    ctChannel.readUTF(),
                    ctChannel.readLong(),
                    ctChannel.readLong(),
                    ctChannel.readBoolean()));
        }
        return remoteFiles;
    }

    public boolean deleteRemoteFile(String file) throws IOException {
        ctChannel.writeShort(ControllerIdentifiers.DELETE_FILE);
        ctChannel.writeUTF(file);
        return ctChannel.readBoolean();
    }

    public boolean createRemoteDir(String parent, String child) throws IOException {
        ctChannel.writeShort(ControllerIdentifiers.MKDIR);
        ctChannel.writeUTF(parent);
        ctChannel.writeUTF(child);
        return ctChannel.readBoolean();
    }

    public void sendFilesToRemote(List<RemoteFile> files, Directory localDir, Directory remoteDir,
                                  TransferFileCallback callback) throws IOException {
        ctChannel.writeShort(ControllerIdentifiers.REQUEST_RECEIVE);
        sendFiles(files, localDir, remoteDir, callback);
    }

    public void sendFilesToShelf(List<RemoteFile> files, Directory localDir, Directory remoteDir,
                                 TransferFileCallback callback) throws IOException {
        ctChannel.writeShort(ControllerIdentifiers.REQUEST_SEND);
        ctChannel.writeInt(files.size());
        for (RemoteFile file : files) {
            ctChannel.writeUTF(file.getPath());
        }
        ctChannel.writeUTF(localDir.path);
        ctChannel.writeInt(localDir.fileSystem);
        ctChannel.writeUTF(remoteDir.path);
        receiveFiles(callback);
    }

    private void freeBuffers() {
        buffers.clear();
    }

    @Override
    protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
        return new JdkWriteFileCall(buffers, dequeCount);
    }

    @Override
    protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files,
                                              Directory localDir, Directory remoteDir, int operateThreadCount) {
        return new JdkReadFileCall(buffers, files, localDir, remoteDir, operateThreadCount);
    }
}
