package top.weixiansen574.hybridfilexfer.listadapter;

import android.app.Activity;
import android.os.Environment;
import android.os.RemoteException;
import android.view.View;
import android.widget.Toast;

import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.List;

import top.weixiansen574.hybridfilexfer.Config;
import top.weixiansen574.hybridfilexfer.R;
import top.weixiansen574.hybridfilexfer.aidl.IIOService;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.droidcore.HFXServer;
import top.weixiansen574.hybridfilexfer.droidcore.IoServiceManager;

public class LocalFileSelectAdapter extends FileSelectAdapter {
    public LocalFileSelectAdapter(Activity context, View loadingView, RecyclerView recyclerView, LinearLayoutManager
            linearLayoutManager, Toolbar fileSelectToolbar, View.OnTouchListener onTouchListener, HFXServer server) {
        super(context, loadingView, recyclerView, linearLayoutManager, fileSelectToolbar, onTouchListener, server);
    }

    @Override
    public List<RemoteFile> listFiles(String path) throws RemoteException {
        return server.listLocalFiles(path);
    }

    @Override
    protected void handleListException(Throwable th) {
        // 本地文件 IO 走独立 :IOService 进程的 binder，长连接期间该进程可能被系统回收
        // （或 Shizuku 掉线）。此时必须退出加载遮罩并提示，不能静默吞掉导致界面卡死
        th.printStackTrace();
        cancelLoading();
        Toast.makeText(context, R.string.ben_di_wen_jian_lie_bu_shi_bai, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected String getDefaultDir(HFXServer server) {
        //return "/storage/emulated/0/";
        //改用方法获取内置存储目录，部分安卓设备的内部可能不是/storage/emulated/0/，导致读取目录失败
        String path = Environment.getExternalStorageDirectory().getAbsolutePath();
        System.out.println("ExternalStorageDirectory:"+path);
        return path;
    }

    @Override
    protected int getFileSystem(HFXServer server) {
        return Directory.getCurrentFileSystem();
    }

    @Override
    protected String getSavedDir() {
        return Config.getInstance(context).getLastLocalDir();
    }

    @Override
    public void saveCurrentDir(String path) {
        Config.getInstance(context).setLastLocalDir(path);
    }

    @Override
    protected void clearSavedDir() {
        Config.getInstance(context).clearLastLocalDir();
    }


    @Override
    public boolean deleteFile(String file) throws RemoteException {
        return server.deleteLocalFile(file);
    }

    @Override
    public void mkdir(String parent, String child) {
        try {
            if (server.createLocalDir(parent, child)) {
                Toast.makeText(context, R.string.chuang_jian_cheng_gong, Toast.LENGTH_SHORT).show();
                refresh();
            } else {
                Toast.makeText(context, R.string.chuang_jian_shi_bai, Toast.LENGTH_SHORT).show();
            }
        } catch (RemoteException e) {
            // :IOService 进程被回收时 binder 调用会抛 DeadObjectException。
            // 主线程不能阻塞做重绑（会 ANR），改为提示 + 后台自动恢复，恢复成功后自动重试一次
            e.printStackTrace();
            Toast.makeText(context, R.string.cun_chu_fu_wu_hui_shou_zhong, Toast.LENGTH_SHORT).show();
            retryMkdirAfterRecovery(parent, child);
        }
    }

    /** 存储服务被回收后：后台重绑，成功后自动重试创建目录 */
    private void retryMkdirAfterRecovery(String parent, String child) {
        IoServiceManager mgr = IoServiceManager.peekInstance();
        if (mgr == null) {
            Toast.makeText(context, R.string.ben_di_wen_jian_lie_bu_shi_bai, Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            IIOService binder = mgr.ensureAlive();
            if (binder == null) {
                postMkdirResult(false, false);
                return;
            }
            try {
                postMkdirResult(server.createLocalDir(parent, child), true);
            } catch (RemoteException e) {
                e.printStackTrace();
                postMkdirResult(false, true);
            }
        }, "MkdirRetry").start();
    }

    private void postMkdirResult(boolean ok, boolean recovered) {
        context.runOnUiThread(() -> {
            if (ok) {
                Toast.makeText(context, R.string.chuang_jian_cheng_gong, Toast.LENGTH_SHORT).show();
                refresh();
            } else if (recovered) {
                Toast.makeText(context, R.string.chuang_jian_shi_bai, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(context, R.string.ben_di_wen_jian_lie_bu_shi_bai, Toast.LENGTH_SHORT).show();
            }
        });
    }
}
