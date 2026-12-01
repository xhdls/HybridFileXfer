package top.weixiansen574.async;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;


public abstract class BackstageTask<T extends BackstageTask.BaseEventHandler> implements Runnable{
    private final T uiHandler;
    private boolean executed = false;
    private boolean isComplete = false;
    public BackstageTask(T uiHandler) {
        this.uiHandler = uiHandler;
    }

    protected abstract void onStart(T eventHandlerProxy) throws Throwable;

    protected void onError(Throwable th){}

    protected void onComplete(){}

    @SuppressWarnings("unchecked")
    @Override
    public void run() {
        List<Class<?>> interfaces = new LinkedList<>();
        Class<?> clazz = uiHandler.getClass();
        while (clazz != null && clazz != Object.class) {
            interfaces.addAll(Arrays.asList(clazz.getInterfaces()));
            clazz = clazz.getSuperclass();
        }
        T proxyInstance = (T) Proxy.newProxyInstance(uiHandler.getClass().getClassLoader(),
                interfaces.toArray(new Class[0]),
                new EvProxyHandler(uiHandler));
        try {
            onStart(proxyInstance);
            onComplete();
            TaskManger.postOnUiThread(uiHandler::onComplete);
            isComplete = true;
        } catch (Throwable e) {
            e.printStackTrace();
            onError(e);
            // onError 的回调不能让主线程抛异常：连接长时间闲置后第一次 IO 失败
            // （控制通道被网络静默断开 / IOService 进程被系统回收）是预期内的失败，
            // 必须交给具体 handler 展示，默认实现是空操作而不是抛异常
            TaskManger.postOnUiThread(() -> {
                try {
                    uiHandler.onError(e);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            });
        }
    }


    public synchronized void execute() {
        if (executed){
            throw new RuntimeException("Task has been executed");
        }
        executed = true;
        TaskManger.start(this);
    }

    public boolean isExecuted() {
        return executed;
    }

    public boolean isComplete() {
        return isComplete;
    }

    public static class EvProxyHandler implements InvocationHandler {
        Object evHandler;

        public EvProxyHandler(Object evHandler) {
            this.evHandler = evHandler;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class){
                return method.invoke(proxy,args);
            }
            TaskManger.postOnUiThread(() -> {
                try {
                    method.invoke(evHandler,args);
                } catch (IllegalAccessException | InvocationTargetException e) {
                    // handler 内部的异常只记录不重抛：在这里抛出等于在主线程
                    // 抛未捕获异常，会把整个应用杀掉（Activity 销毁后回调
                    // 操作已失效的 Dialog/View 是最常见的触发场景）
                    e.printStackTrace();
                }
            });
            return null;
        }
    }

    public interface BaseEventHandler{
        default void onError(Throwable th) {
            // 默认空实现：此方法在主线程执行，抛异常会直接杀死进程。
            // 需要 UI 反馈的 handler 自行重写。
        }

        default void onComplete() {
        }
    }

}

