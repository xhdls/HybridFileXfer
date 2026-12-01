package top.weixiansen574.hybridfilexfer.droidcore;

import android.os.RemoteException;

import top.weixiansen574.hybridfilexfer.aidl.IIOService;

/**
 * 提供"当前可用的 IOService binder"。
 *
 * 传输过程中 :IOService 进程随时可能被系统（尤其 MIUI/HyperOS）回收，
 * 所以每次本地文件 IO 之前都通过本接口取一次 binder，
 * 而不是在构造时缓存一个可能随时失效的引用——缓存死 binder 会导致
 * "剪贴板还正常，但传输一用就报文件访问失败"。
 */
public interface IoServiceProvider {

    /**
     * 取当前可用的 binder。若已失效，内部会先尝试自动重绑恢复；
     * 恢复不成功才抛异常（调用方据此提示用户）。
     * 注意：恢复过程会阻塞，只能在后台线程调用。
     */
    IIOService requireIoService() throws RemoteException;

    /**
     * 无视当前 binder 是否存活，强制重新绑定一次（用于"调用瞬间进程才被杀"的重试）。
     * 仅可在后台线程调用；失败返回 null。
     */
    IIOService forceRecover();
}
