package top.weixiansen574.hybridfilexfer.droidcore;

import android.os.RemoteException;

import top.weixiansen574.hybridfilexfer.aidl.IIOService;

/**
 * 通过 {@link IoServiceProvider} 调用存储服务的统一包装。
 *
 * 传输过程中 :IOService 进程被系统回收是常态（它没有前台组件，优先级低），
 * 每次调用都重新取 binder，并在 RemoteException（binder 刚死）时
 * 强制重绑后重试一次，让"传到一半存储进程被回收"不再直接失败。
 */
class IoServiceCall {

    interface Action<T> {
        T run(IIOService ioService) throws RemoteException;
    }

    static <T> T invoke(IoServiceProvider provider, Action<T> action) throws Exception {
        IIOService svc = provider.requireIoService();
        try {
            return action.run(svc);
        } catch (RemoteException e) {
            // 调用瞬间进程才被杀：重绑拿到新进程后重试一次
            IIOService fresh = provider.forceRecover();
            if (fresh == null) {
                throw e;
            }
            return action.run(fresh);
        }
    }
}
