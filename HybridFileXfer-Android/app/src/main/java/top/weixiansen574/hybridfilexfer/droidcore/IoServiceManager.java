package top.weixiansen574.hybridfilexfer.droidcore;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import top.weixiansen574.hybridfilexfer.IOService;
import top.weixiansen574.hybridfilexfer.aidl.IIOService;

/**
 * :IOService（存储进程）绑定 + "被系统回收后自动恢复" 的统一管理者。
 *
 * 原来绑定逻辑挂在 MainActivity 上，问题是：
 * 1) MainActivity 被系统销毁后（但 TransferActivity 还活着）就没人能重绑了；
 * 2) 进程被杀后只是被动等 onServiceConnected，等不到就提示"请重启服务器"。
 *
 * 现在改为：绑定由本单例持有（用 ApplicationContext，与 Activity 生命周期解耦），
 * 任何一次本地文件 IO 发现 binder 失效，都会强制重绑并拿到全新的进程与 binder，
 * 恢复过程对上层透明（上层重试一次即可成功）。同时保留"闲置 N 分钟解绑"，
 * 避免长期挂一个后台进程被系统回收时留下死 binder。
 */
public class IoServiceManager {

    /** 新的 binder 就绪 / 断开（均在主线程回调） */
    public interface ConnectionListener {
        void onIoServiceConnected(IIOService ioService);

        void onIoServiceDisconnected();
    }

    /** 自动恢复时等待新 binder 的最长时间：绑定本地服务通常几百毫秒 */
    public static final long RECOVER_TIMEOUT_MS = 6000;
    /** 进传输页时的兜底等待：超时也放行，由具体 IO 报错，避免界面一直转圈 */
    private static final long READY_TIMEOUT_MS = 4000;

    private static volatile IoServiceManager instance;
    private static volatile Context appContext;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object bindLock = new Object();
    /** 等待 binder 就绪的回调（进传输页时用），主线程访问 */
    private final List<Runnable> pendingReady = new ArrayList<>();

    private volatile IIOService binder;
    /** 是否已向系统登记了绑定关系（unbind 后置 false） */
    private volatile boolean bindingRegistered = false;
    private volatile boolean shizukuMode = false;
    private volatile CountDownLatch bindLatch;
    private volatile ConnectionListener listener;
    private volatile long idleUnbindDelayMs = 5L * 60 * 1000;

    private final Runnable readyTimeoutRunnable = this::drainPendingReady;

    private final Runnable idleUnbindRunnable = new Runnable() {
        @Override
        public void run() {
            if (HFXServer.isTransferInProgress()) {
                // 传输进行中不能切断存储服务，顺延一个周期再检查
                mainHandler.postDelayed(this, idleUnbindDelayMs);
                return;
            }
            unbind();
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            IIOService svc = IIOService.Stub.asInterface(service);
            binder = svc;
            bindingRegistered = true;
            // 让正在进行的传输也换上新 binder（旧的已死）
            HFXServer srv = HFXServer.instance;
            if (srv != null) {
                srv.setIoService(svc);
            }
            ConnectionListener l = listener;
            if (l != null) {
                l.onIoServiceConnected(svc);
            }
            releaseBindWaiters();
            drainPendingReady();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            // 进程被回收：登记关系还在，系统通常会自动重启服务并再次回调 onServiceConnected；
            // 这里先把 binder 置空，让后续 IO 走"自动重绑"分支
            binder = null;
            ConnectionListener l = listener;
            if (l != null) {
                l.onIoServiceDisconnected();
            }
        }

        @Override
        public void onBindingDied(ComponentName name) {
            binder = null;
            bindingRegistered = false;
            // 绑定在系统层面彻底失效，不会自动重连：立即发起重绑，
            // 让正在等待的恢复请求能等到新 binder，否则它们只会白等超时、
            // 由下一次文件 IO 才触发恢复
            startBind();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            binder = null;
            bindingRegistered = false;
            releaseBindWaiters();
            drainPendingReady();
        }
    };

    private IoServiceManager() {
    }

    /** 取得单例并记录 ApplicationContext（任何组件都可以调用，越早越好） */
    public static IoServiceManager get(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
        }
        if (instance == null) {
            synchronized (IoServiceManager.class) {
                if (instance == null) {
                    instance = new IoServiceManager();
                }
            }
        }
        return instance;
    }

    /** 不初始化，仅取已有单例（没有则返回 null） */
    public static IoServiceManager peekInstance() {
        return instance;
    }

    /** 便利方法：当前 binder 是否可用 */
    public static boolean isIoServiceAliveNow() {
        IoServiceManager mgr = instance;
        return mgr != null && mgr.isAlive();
    }

    public void setListener(ConnectionListener listener) {
        this.listener = listener;
    }

    /**
     * 注销回调：仅当当前 listener 仍是传入实例时才清空。
     * Activity 重建时新实例 onCreate 先注册、旧实例 onDestroy 后执行，
     * 直接置空会把新注册的 listener 误清掉。
     */
    public void clearListener(ConnectionListener listener) {
        if (this.listener == listener) {
            this.listener = null;
        }
    }

    /** 当前 binder 是否可用 */
    public boolean isAlive() {
        IIOService b = binder;
        return b != null && b.asBinder().isBinderAlive();
    }

    /** 当前 binder（可能已死或为 null），仅用于展示/判断，不要直接做 IO */
    public IIOService peek() {
        return binder;
    }

    public boolean isBound() {
        return bindingRegistered;
    }

    /** 使用 Shizuku（root/ADB）身份启动存储服务；模式变化时会先解绑，下次绑定时生效 */
    public void setShizukuMode(boolean shizuku) {
        if (this.shizukuMode != shizuku) {
            this.shizukuMode = shizuku;
            if (bindingRegistered) {
                unbind();
            }
        }
    }

    // ==================== 绑定 / 解绑 ====================

    /** 异步确保已绑定（不阻塞） */
    public void requestBind() {
        mainHandler.removeCallbacks(idleUnbindRunnable);
        if (isAlive()) {
            return;
        }
        startBind();
    }

    /**
     * 确保绑定就绪后回调 onReady（主线程执行）。binder 存活时立即回调；
     * 否则发起绑定并等待连接成功，或 READY_TIMEOUT_MS 超时后放行。
     */
    public void requestBindThen(Runnable onReady) {
        mainHandler.removeCallbacks(idleUnbindRunnable);
        if (isAlive()) {
            if (onReady != null) {
                onReady.run();
            }
            return;
        }
        if (onReady != null) {
            pendingReady.add(onReady);
            mainHandler.removeCallbacks(readyTimeoutRunnable);
            mainHandler.postDelayed(readyTimeoutRunnable, READY_TIMEOUT_MS);
        }
        startBind();
    }

    /** 阻塞等待一个可用的 binder；失败返回 null。只能在后台线程调用 */
    public IIOService ensureAlive() {
        return rebindBlocking(false, RECOVER_TIMEOUT_MS);
    }

    /** 强制重绑（无视当前 binder 存活状态）；失败返回 null。只能在后台线程调用 */
    public IIOService forceRecover() {
        return rebindBlocking(true, RECOVER_TIMEOUT_MS);
    }

    /**
     * 重绑核心：并发的恢复请求合并到同一次绑定上，避免多个线程把服务反复解绑重绑。
     */
    private IIOService rebindBlocking(boolean force, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // latch 由主线程回调 countDown，主线程调用会自锁到超时（近似 ANR）
            throw new IllegalStateException(
                    "rebindBlocking 会阻塞等待主线程回调，禁止在主线程调用");
        }
        IIOService cur = binder;
        if (!force && cur != null && cur.asBinder().isBinderAlive()) {
            return cur;
        }

        CountDownLatch latch;
        boolean needBind = false;
        synchronized (bindLock) {
            cur = binder;
            if (!force && cur != null && cur.asBinder().isBinderAlive()) {
                return cur;
            }
            if (bindLatch != null) {
                // 已有一次重绑在进行：等同一个结果
                latch = bindLatch;
            } else {
                latch = new CountDownLatch(1);
                bindLatch = latch;
                needBind = true;
            }
        }

        if (needBind) {
            startBind();
        }

        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        synchronized (bindLock) {
            if (bindLatch == latch) {
                bindLatch = null;
            }
        }

        IIOService b = binder;
        return (b != null && b.asBinder().isBinderAlive()) ? b : null;
    }

    /** 发起一次（重新）绑定：先注销旧登记，确保拿到的是全新进程与 binder */
    private void startBind() {
        final Context ctx = appContext;
        if (ctx == null) {
            releaseBindWaiters();
            return;
        }
        mainHandler.post(() -> {
            try {
                if (bindingRegistered) {
                    try {
                        unbindInternal(ctx);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                    bindingRegistered = false;
                    binder = null;
                }
                boolean ok;
                if (shizukuMode) {
                    ok = bindShizuku(ctx);
                } else {
                    Intent intent = new Intent(ctx, IOService.class);
                    ok = ctx.bindService(intent, connection, Context.BIND_AUTO_CREATE);
                }
                bindingRegistered = ok;
                if (!ok) {
                    // 绑定请求被系统拒绝：立即放行等待者，交给调用方报错，不要卡到超时
                    releaseBindWaiters();
                    drainPendingReady();
                }
            } catch (Throwable t) {
                t.printStackTrace();
                releaseBindWaiters();
                drainPendingReady();
            }
        });
    }

    private boolean bindShizuku(Context ctx) {
        try {
            Shizuku.bindUserService(IOService.getUserServiceArgs(ctx), connection);
            return true;
        } catch (Throwable t) {
            // Shizuku 掉线 / 未授权：拿不到存储服务，交由上层提示
            t.printStackTrace();
            return false;
        }
    }

    private void unbindInternal(Context ctx) {
        if (shizukuMode) {
            Shizuku.unbindUserService(IOService.getUserServiceArgs(ctx), connection, true);
        } else {
            ctx.unbindService(connection);
        }
    }

    /** 解绑（幂等）：闲置计时器一并取消 */
    public void unbind() {
        mainHandler.removeCallbacks(idleUnbindRunnable);
        final Context ctx = appContext;
        if (!bindingRegistered || ctx == null) {
            bindingRegistered = false;
            binder = null;
            return;
        }
        bindingRegistered = false;
        binder = null;
        mainHandler.post(() -> {
            try {
                unbindInternal(ctx);
            } catch (Exception e) {
                // 绑定关系已被系统随进程销毁强制注销等场景：目标状态已达成，忽略
                e.printStackTrace();
            }
        });
    }

    /** 取消闲置解绑计时（进入传输页时调用） */
    public void cancelIdleUnbind() {
        mainHandler.removeCallbacks(idleUnbindRunnable);
    }

    /** 调度闲置解绑：delay 之后若没有传输在进行就解绑 */
    public void scheduleIdleUnbind(long delayMs) {
        idleUnbindDelayMs = delayMs;
        mainHandler.removeCallbacks(idleUnbindRunnable);
        mainHandler.postDelayed(idleUnbindRunnable, delayMs);
    }

    private void releaseBindWaiters() {
        CountDownLatch latch = bindLatch;
        if (latch != null) {
            latch.countDown();
        }
    }

    private void drainPendingReady() {
        mainHandler.removeCallbacks(readyTimeoutRunnable);
        if (pendingReady.isEmpty()) {
            return;
        }
        List<Runnable> ready = new ArrayList<>(pendingReady);
        pendingReady.clear();
        for (Runnable r : ready) {
            r.run();
        }
    }
}
