package top.weixiansen574.hybridfilexfer;

import android.content.Context;
import android.content.SharedPreferences;

public class Config {
    public static final int MODE_NORMAL = 0;
    public static final int MODE_ROOT = 1;
    private static Config instance;
    SharedPreferences preferences;

    public Config(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    public static synchronized Config getInstance(Context context) {
        if (instance == null){
            instance = new Config(context.getApplicationContext().getSharedPreferences("config",Context.MODE_PRIVATE));
        }
        return instance;
    }

    public int getMode(){
        return preferences.getInt("mode",MODE_NORMAL);
    }

    public void setMode(int mode){
        preferences.edit().putInt("mode",mode).apply();
    }

    public int getServerPort() {
        return 5740;
    }

    public int getLocalBufferCount() {
        return preferences.getInt("local_buffer_count",256);
    }

    public void setLocalBufferCount(int count){
        preferences.edit().putInt("local_buffer_count",count).apply();
    }

    public int getRemoteBufferCount() {
        return preferences.getInt("remote_buffer_count",512);
    }

    public void setRemoteBufferCount(int count){
        preferences.edit().putInt("remote_buffer_count",count).apply();
    }

    public void setClientIOMode(int mode){
        preferences.edit().putInt("client_io_mode",mode).apply();
    }

    public int getClientIOMode(){
        return preferences.getInt("client_io_mode", MODE_NORMAL);
    }

    public void setConnectServerControllerIp(String ip){
        preferences.edit().putString("connect_server_controller_ip",ip).apply();
    }

    public String getConnectServerControllerIp(){
        return preferences.getString("connect_server_controller_ip","");
    }

    public String getLastLocalDir() {
        return preferences.getString("last_local_dir", null);
    }

    public void setLastLocalDir(String dir) {
        preferences.edit().putString("last_local_dir", dir).apply();
    }

    public void clearLastLocalDir() {
        preferences.edit().remove("last_local_dir").apply();
    }

    private static String remoteDirKey(int fileSystem) {
        return fileSystem == top.weixiansen574.hybridfilexfer.core.bean.Directory.FILE_SYSTEM_WINDOWS
                ? "last_remote_dir_win"
                : "last_remote_dir_unix";
    }

    public String getLastRemoteDir(int fileSystem) {
        return preferences.getString(remoteDirKey(fileSystem), null);
    }

    public void setLastRemoteDir(int fileSystem, String dir) {
        preferences.edit().putString(remoteDirKey(fileSystem), dir).apply();
    }

    public void clearLastRemoteDir(int fileSystem) {
        preferences.edit().remove(remoteDirKey(fileSystem)).apply();
    }
}
