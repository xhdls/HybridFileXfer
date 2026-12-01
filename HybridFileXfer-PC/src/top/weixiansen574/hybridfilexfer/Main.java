/**
 * This program is free software: redistribute it and/or modify it under GPLv3+.
 * See <https://www.gnu.org/licenses/> for full license details.
 */
package top.weixiansen574.hybridfilexfer;

import top.weixiansen574.hybridfilexfer.clipsync.ClipSyncClient;
import top.weixiansen574.hybridfilexfer.core.DiscoveredServer;
import top.weixiansen574.hybridfilexfer.core.DiscoveryClient;
import top.weixiansen574.hybridfilexfer.core.DiscoveryServer;
import top.weixiansen574.hybridfilexfer.core.Utils;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.bean.TrafficInfo;
import top.weixiansen574.hybridfilexfer.core.callback.ClientCallBack;
import top.weixiansen574.hybridfilexfer.core.callback.ConnectServerCallback;
import top.weixiansen574.hybridfilexfer.core.callback.PcServerCallback;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.hybridfilexfer.jdkcore.JdkHFXClient;
import top.weixiansen574.hybridfilexfer.jdkcore.JdkHFXServer;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class Main {
    private static final ConnectServerCallback connectServerCallback = new ConnectServerCallback() {
        @Override
        public void onConnectingControlChannel(String address, int port) {
            Strings.printf("connecting_control_channel", address);
        }

        @Override
        public void onVersionMismatch(int localVersion, int remoteVersion) {
            Strings.printf("version_mismatch", localVersion, remoteVersion);
        }

        @Override
        public void onConnectControlFailed() {
            Strings.printf("connect_control_failed");
        }

        @Override
        public void onConnectingTransferChannel(String name, InetAddress inetAddress, InetAddress bindAddress) {
            Strings.printf("connecting_transfer_channel", name, inetAddress.getHostAddress(),
                    bindAddress == null ? "null" : bindAddress.getHostAddress());
        }

        @Override
        public void onConnectTransferChannelFailed(String name, InetAddress inetAddress, Exception e) {
            Strings.printf("connect_transfer_failed", name, inetAddress.getHostAddress(), e.toString());
        }

        @Override
        public void onOOM(int createdBuffers, int requiredBuffers, long maxMemoryMB, String osArch) {
            Strings.printf("out_of_memory", createdBuffers, requiredBuffers, maxMemoryMB);
            if (osArch != null && !osArch.contains("64")) {
                Strings.printf("java_32bit_warning");
            }
        }

        @Override
        public void onRemoteOOM() {
            Strings.printf("remote_out_of_memory");
        }

        @Override
        public void onConnectSuccess(List<String> channelNames) {
            Strings.printf("connect_success");
        }

        @Override
        public void onConnectSuccess(List<String> channelNames, List<String> failedChannelNames) {
            if (channelNames.isEmpty()) {
                Strings.printf("all_transfer_channels_failed", String.join(", ", failedChannelNames));
            } else {
                Strings.printf("connect_partial_success",
                        String.join(", ", channelNames),
                        String.join(", ", failedChannelNames));
            }
        }
    };

    private static final ClientCallBack clientCallBack = new ClientCallBack() {
        @Override
        public void onReceiving() {
            Strings.printf("receiving_files");
        }

        @Override
        public void onSending() {
            Strings.printf("sending_files");
        }

        @Override
        public void onExit() {
            Strings.printf("client_exit");
        }

        @Override
        public void onFileUploading(String iName, String path, long targetSize, long totalSize) {

        }

        @Override
        public void onFileDownloading(String iName, String path, long targetSize, long totalSize) {

        }

        @Override
        public void onSpeedInfo(List<TrafficInfo> trafficInfoList) {

        }

        @Override
        public void onChannelComplete(String iName, long traffic, long time) {
            Strings.printf("channel_complete", iName, time == 0 ? "∞" : Utils.formatSpeed(traffic / time * 1000));
        }

        @Override
        public void onChannelError(String iName, int errorType, String message) {
            switch (errorType) {
                case TransferFileCallback.ERROR_TYPE_EXCEPTION:
                    Strings.printf("channel_error_exception", iName, message);
                    break;
                case TransferFileCallback.ERROR_TYPE_INTERRUPT:
                    Strings.printf("channel_error_interrupt", iName);
                    break;
                case TransferFileCallback.ERROR_TYPE_READ_ERROR:
                    Strings.printf("channel_error_read", iName);
                    break;
                case TransferFileCallback.ERROR_TYPE_WRITE_ERROR:
                    Strings.printf("channel_error_write", iName);
                    break;
            }
        }

        @Override
        public void onReadFileError(String message) {
            Strings.printf("file_read_error", message);
        }

        @Override
        public void onWriteFileError(String message) {
            Strings.printf("file_write_error", message);
        }

        @Override
        public void onComplete(boolean isUpload, long traffic, long time) {
            if (isUpload) {
                Strings.printf("upload_complete", Utils.formatSpeed(traffic / time * 1000), Utils.formatTime(time), Utils.formatFileSize(traffic));
            } else {
                Strings.printf("download_complete", Utils.formatSpeed(traffic / time * 1000), Utils.formatTime(time), Utils.formatFileSize(traffic));
            }
        }

        @Override
        public void onIncomplete() {
            Strings.printf("transfer_failed");
        }
    };

    /**主函数*/
    public static void main(String[] args) throws Exception {
        Map<String, String> paramMap = new HashMap<>();
        parseArguments(paramMap, args);

        // 打印版本号
        if (paramMap.containsKey("-v")) {
            Strings.printf("version");
            return;
        }

        // 打印帮助
        if (paramMap.containsKey("-h")) {
            Strings.printf("help_pages");
            return;
        }

        // 无参数（直接双击 exe / 裸启动）：自动搜索并连接，与 start.exe 的
        // "直接回车 = 自动搜索" 默认行为保持一致，保证免 Java 包双击即用
        if (paramMap.isEmpty()) {
            autoConnect();
            return;
        }

        // 自动搜索模式
        if (paramMap.containsKey("-a")) {
            autoConnect();
            return;
        }

        // 电脑服务端模式（支持电脑连电脑）
        if (paramMap.containsKey("--server")) {
            startServerMode();
            return;
        }

        // 解析命令行参数
        final String connect = paramMap.get("-c");
        String homeDir = paramMap.get("-d");  //因为会修改为默认位置，所以不可以设置为不可变变量
        final String device = paramMap.get("-s");

        // 指定默认目录
        if (homeDir == null) {
            homeDir = "/";
        }

        // 未指定连接方式时显示 help Page
        if (connect == null || connect.isEmpty()) {
            System.err.println(Strings.get("control_chanel_null"));
            Strings.printf("see_help");
            return;
        }

        // 设置服务器地址
        final String serverAddress;
        if (connect.equals("adb")) {
            if (executeAdbForwardCommand(5740, device)) {
                System.out.println(Strings.get("adb_forward_succeed"));
                // 剪贴板同步通道（端口 5940）；手机端未开启同步时会在后台静默重试
                executeAdbForwardCommand(5940, device);
                serverAddress = "127.0.0.1";
            } else {
                return;
            }
        } else {
            serverAddress = connect;
        }

        JdkHFXClient hfxClient = new JdkHFXClient(serverAddress, 5740, homeDir);
        if (hfxClient.connect(connectServerCallback)) {
            // 剪贴板同步不再自动连接：等手机端通过控制通道发来"已开启"通知后再连
            try {
                hfxClient.start(clientCallBack);
            } catch (Exception e) {
                System.err.println("连接已断开：" + e);
            } finally {
                // 会话结束（手机断开/用户退出），一并停掉剪贴板同步
                ClipSyncClient.stopBackground();
            }
        }
    }


    /**自动搜索局域网中的服务器，单台直接连接，多台让用户选择。*/
    private static void autoConnect() throws Exception {
        System.out.println("正在搜索局域网中的 HybridFileXfer 设备...");
        List<DiscoveredServer> servers = DiscoveryClient.discover(2500);
        if (servers.isEmpty()) {
            System.err.println(Strings.get("discover_no_device"));
            return;
        }
        System.out.println(Strings.get("discover_found", servers.size()));
        for (int i = 0; i < servers.size(); i++) {
            System.out.println("  [" + (i + 1) + "] " + servers.get(i));
        }
        DiscoveredServer target = servers.get(0);
        if (servers.size() > 1) {
            System.out.print(Strings.get("discover_choose"));
            BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
            String line = br.readLine();
            try {
                int idx = Integer.parseInt(line.trim()) - 1;
                if (idx >= 0 && idx < servers.size()) {
                    target = servers.get(idx);
                } else {
                    System.err.println(Strings.get("invalid_choice"));
                    return;
                }
            } catch (Exception e) {
                System.err.println(Strings.get("invalid_choice"));
                return;
            }
        }
        connectToDiscoveredServer(target, "/");
    }

    private static void connectToDiscoveredServer(DiscoveredServer server, String homeDir) throws Exception {
        for (String ip : server.ips) {
            System.out.println(Strings.get("connecting_control_channel", ip));
            JdkHFXClient client = new JdkHFXClient(ip, server.port, homeDir);
            if (client.connect(connectServerCallback)) {
                // 剪贴板同步不再自动连接：等手机端通过控制通道发来"已开启"通知后再连
                try {
                    client.start(clientCallBack);
                } catch (Exception e) {
                    System.err.println("连接已断开：" + e);
                } finally {
                    // 会话结束（手机断开/用户退出），一并停掉剪贴板同步
                    ClipSyncClient.stopBackground();
                }
                return;
            }
        }
        System.err.println(Strings.get("discover_connect_failed", server.toString()));
    }

    /**启动电脑服务端模式，等待手机/电脑客户端连接。*/
    private static void startServerMode() throws Exception {
        List<ServerNetInterface> interfaces = getLocalInterfaces();
        if (interfaces.isEmpty()) {
            System.err.println("未找到可用的本机网络接口，无法作为服务端。");
            return;
        }
        JdkHFXServer server = new JdkHFXServer();
        DiscoveryServer discovery = new DiscoveryServer(
                System.getProperty("user.name", "PC") + "-HybridFileXfer",
                "pc", 5740);
        discovery.start();
        System.out.println("已启动自动发现服务 (UDP 5741)。");
        PcServerCallback callback = new PcServerCallback() {
            @Override public void onBindFailed(int port) { System.err.println("端口 " + port + " 绑定失败"); }
            @Override public void onStatedServer() { System.out.println("电脑服务端已启动，等待连接 : " + 5740); }
            @Override public void onAccepted(String name) { System.out.println("已连接通道：" + name); }
            @Override public void onAcceptFailed(String name) { System.out.println("通道连接失败：" + name); }
            @Override public void onConnectSuccess(int connected, int failed) {
                System.out.println("连接完成，已连接通道数：" + connected + "，失败：" + failed);
                System.out.println("输入 help 查看可用命令。");
                serverRepl(server);
            }
            @Override public void onError(Throwable th) { th.printStackTrace(); }
        };
        try {
            server.startServer(5740, interfaces, 16, 16, callback);
        } finally {
            discovery.stop();
            server.close();
        }
    }

    private static void serverRepl(JdkHFXServer server) {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        while (true) {
            System.out.print("server> ");
            try {
                String line = br.readLine();
                if (line == null) break;
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\s+");
                String cmd = parts[0].toLowerCase();
                if (cmd.equals("exit") || cmd.equals("quit")) break;
                if (cmd.equals("help")) {
                    System.out.println("  ls [path]     列出本机文件");
                    System.out.println("  rls [path]    列出远程客户端文件");
                    System.out.println("  send <path>   发送本机文件/目录到远端");
                    System.out.println("  get <path>    从远端拉取文件/目录");
                    System.out.println("  exit          断开连接并退出");
                    continue;
                }
                if (cmd.equals("ls")) {
                    String path = parts.length > 1 ? parts[1] : System.getProperty("user.dir");
                    List<RemoteFile> files = server.listLocalFiles(path);
                    printRemoteFiles(files);
                } else if (cmd.equals("rls")) {
                    String path = parts.length > 1 ? parts[1] : "/";
                    List<RemoteFile> files = server.listClientFiles(path);
                    printRemoteFiles(files);
                } else if (cmd.equals("send")) {
                    if (parts.length < 2) { System.out.println("用法: send <path>"); continue; }
                    File file = new File(parts[1]);
                    if (!file.exists()) { System.out.println("文件不存在: " + file); continue; }
                    List<RemoteFile> files = new ArrayList<>();
                    if (file.isDirectory()) {
                        files.add(new RemoteFile(file));
                    } else {
                        files.add(new RemoteFile(file));
                    }
                    Directory localDir = new Directory(
                            file.isDirectory() ? file.getPath() : file.getParent(),
                            Directory.getCurrentFileSystem());
                    Directory remoteDir = new Directory(server.getRemoteHomeDir(), server.getRemoteFileSystem());
                    server.sendFilesToRemote(files, localDir, remoteDir, new ConsoleTransferCallback());
                } else if (cmd.equals("get")) {
                    if (parts.length < 2) { System.out.println("用法: get <remote-path>"); continue; }
                    List<RemoteFile> files = new ArrayList<>();
                    files.add(new RemoteFile(parts[1], parts[1], 0, 0, false));
                    File target = new File(Paths.get(System.getProperty("user.dir"), "received").toString());
                    target.mkdirs();
                    Directory localDir = new Directory(new File(parts[1]).getParent(), server.getRemoteFileSystem());
                    Directory remoteDir = new Directory(target.getPath(), Directory.getCurrentFileSystem());
                    server.sendFilesToShelf(files, localDir, remoteDir, new ConsoleTransferCallback());
                } else {
                    System.out.println("未知命令：" + cmd + "，输入 help 查看帮助");
                }
            } catch (IOException e) {
                e.printStackTrace();
                break;
            }
        }
    }

    private static void printRemoteFiles(List<RemoteFile> files) {
        if (files == null) { System.out.println("(无法读取目录)"); return; }
        for (RemoteFile f : files) {
            System.out.println((f.isDirectory() ? "[D] " : "    ") + f.getName() + "  " + f.getPath());
        }
    }

    private static List<ServerNetInterface> getLocalInterfaces() throws IOException {
        List<ServerNetInterface> list = new ArrayList<>();
        Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
        while (nis != null && nis.hasMoreElements()) {
            NetworkInterface ni = nis.nextElement();
            if (!ni.isUp() || ni.isLoopback()) continue;
            Enumeration<InetAddress> addrs = ni.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress addr = addrs.nextElement();
                if (addr.getAddress().length == 4) {
                    list.add(new ServerNetInterface(ni.getName() + ":" + addr.getHostAddress(), addr, null));
                }
            }
        }
        return list;
    }

    private static class ConsoleTransferCallback implements TransferFileCallback {
        @Override public void onFileUploading(String iName, String path, long targetSize, long totalSize) {
            System.out.println("[上传] " + iName + " " + path + " " + Utils.formatFileSize(targetSize) + "/" + Utils.formatFileSize(totalSize));
        }
        @Override public void onFileDownloading(String iName, String path, long targetSize, long totalSize) {
            System.out.println("[下载] " + iName + " " + path + " " + Utils.formatFileSize(targetSize) + "/" + Utils.formatFileSize(totalSize));
        }
        @Override public void onSpeedInfo(List<TrafficInfo> trafficInfoList) { }
        @Override public void onChannelComplete(String iName, long traffic, long time) {
            System.out.println("[通道完成] " + iName + " 平均 " + (time == 0 ? "∞" : Utils.formatSpeed(traffic / time * 1000)));
        }
        @Override public void onChannelError(String iName, int errorType, String message) {
            System.out.println("[通道错误] " + iName + " " + errorType + " " + message);
        }
        @Override public void onReadFileError(String message) { System.out.println("[读取错误] " + message); }
        @Override public void onWriteFileError(String message) { System.out.println("[写入错误] " + message); }
        @Override public void onComplete(boolean isUpload, long traffic, long time) {
            System.out.println((isUpload ? "[发送完成] " : "[接收完成] ") + Utils.formatSpeed(traffic / time * 1000) + " " + Utils.formatTime(time) + " " + Utils.formatFileSize(traffic));
        }
        @Override public void onIncomplete() { System.out.println("[传输未完成]"); }
    }

    /**
     * 将所有命令行标签转化为 String 键值对
     * @param paramMap 参数键值对
     * @param args 所有命令行参数
     * @author nlsdt 2025-7-15
     */
    private static void parseArguments(Map<String, String> paramMap, String[] args) {
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];

            if (arg.startsWith("-")) {


                String value = null;
                String key = arg;

                // 有等号拆为键值对
                if (arg.contains("=")) {
                    final int eqPos = arg.indexOf('=');
                    if (eqPos < arg.length() - 1) {
                        value = arg.substring(eqPos + 1);
                    }
                    key = arg.substring(0, eqPos);
                }   // 无等号获取下一个参数为值，跳过下一个参数
                else if (i + 1 < args.length && !args[i + 1].startsWith("-")) {
                    value = args[i + 1];
                    i++;
                }

                // 长参数短参数转换

                switch (key){
                    case "--connect":       key = "-c"; break;
                    case "--switch-device": key = "-s"; break;
                    case "--dir":           key = "-d"; break;
                    case "--help":          key = "-h"; break;
                    case "--version":       key = "-v"; break;
                    case "--auto":          key = "-a"; break;
                    case "-c":
                    case "-s":
                    case "-d":
                    case "-h":
                    case "-v":
                    case "-a":
                    case "--server":
                        break;
                    default: // 非法参数处理
                        if (arg.startsWith("-")) {
                            Strings.printf("unknown_option", key);
                        } else {
                            Strings.printf("invalid_argument", key);
                        }
                        Strings.printf("see_help");
                        System.exit(1);
                }
                paramMap.put(key, value);
            }
        }
    }

    public static boolean executeAdbForwardCommand(int port, String device) {
        try {
            // 获取当前jar包所在的目录
            String jarDirectory = System.getProperty("user.dir");

            // 执行 adb version 命令来检查 adb 是否在环境变量中
            Process process = Runtime.getRuntime().exec("adb version");
            int exitCode = process.waitFor();

            // 如果 adb version 执行成功，则说明 adb 已在环境变量中
            String adbPath;
            if (exitCode == 0) {
                adbPath = "adb"; // 环境变量中找到adb
            } else {
                adbPath = "./adb"; // 如果没有找到adb，使用当前目录下的 adb
            }

            // 构建adb forward命令
            StringBuilder adbCommand = new StringBuilder();
            adbCommand.append(adbPath);

            if (device != null) {
                adbCommand.append(" -s ").append(device);
            }
            adbCommand.append(" forward tcp:");
            adbCommand.append(port);
            adbCommand.append(" tcp:");
            adbCommand.append(port);

            // 执行adb forward命令
            Process forwardProcess = Runtime.getRuntime().exec(adbCommand.toString(), null, new File(jarDirectory));
            BufferedReader errorReader = new BufferedReader(new InputStreamReader(forwardProcess.getErrorStream()));
            String l;
            while ((l = errorReader.readLine()) != null) {
                System.err.println(l);
            }

            // 读取adb forward命令执行的输出
            BufferedReader reader = new BufferedReader(new InputStreamReader(forwardProcess.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                System.out.println("adb:" + line);
            }

            // 等待命令执行完成
            int forwardExitCode = forwardProcess.waitFor();
            return forwardExitCode == 0;

        } catch (IOException | InterruptedException e) {
            e.printStackTrace();
            return false; // 执行失败
        }
    }

}
