package com.example.clonespace.stub;

import android.app.Application;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;

import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.hook.VirtualInstrumentation;
import com.example.clonespace.log.SandboxLog;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sandbox proxy Service spanning processes :p0..:p9.
 * Handles both virtualized clone Services and lightweight process pre-warming (10s self-kill if unused).
 */
public abstract class StubService extends Service {
    private static final String TAG = "StubService";
    private static final long PREWARM_TIMEOUT_MS = 10_000L;
    private static final Set<String> globalActiveServiceKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final Handler prewarmHandler = new Handler(Looper.getMainLooper());
    private static Runnable pendingPrewarmKill;
    private final Map<String, Service> activeVirtualServices = new HashMap<>();

    public static boolean hasActiveServices() {
        return !globalActiveServiceKeys.isEmpty();
    }

    public static synchronized void cancelPrewarmKill() {
        if (pendingPrewarmKill != null) {
            prewarmHandler.removeCallbacks(pendingPrewarmKill);
            pendingPrewarmKill = null;
        }
    }

    private synchronized void schedulePrewarmSelfKill() {
        cancelPrewarmKill();
        final long scheduledGen = VirtualInstrumentation.getActivityLifecycleGeneration();
        pendingPrewarmKill = () -> {
            if (scheduledGen == VirtualInstrumentation.getActivityLifecycleGeneration()
                    && !hasActiveServices()
                    && !VirtualInstrumentation.hasAnyActiveActivities()) {
                SandboxLog.i(TAG, "Prewarmed sandbox process unused for 10s; exiting pid=" + Process.myPid());
                stopSelf();
                Process.killProcess(Process.myPid());
            }
        };
        prewarmHandler.postDelayed(pendingPrewarmKill, PREWARM_TIMEOUT_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        if (intent.getBooleanExtra(StubRouter.EXTRA_PREWARM, false)) {
            if (!VirtualInstrumentation.hasAnyActiveActivities() && !hasActiveServices()) {
                schedulePrewarmSelfKill();
            }
            return START_NOT_STICKY;
        }
        if (!intent.hasExtra(StubRouter.EXTRA_CLONE_ID)) {
            return START_NOT_STICKY;
        }
        cancelPrewarmKill();
        try {
            Service target = resolveOrCreateVirtualService(intent);
            Intent realIntent = intent.getParcelableExtra(StubRouter.EXTRA_TARGET_INTENT);
            if (target != null) {
                return target.onStartCommand(realIntent != null ? realIntent : intent, flags, startId);
            }
        } catch (Throwable t) {
            SandboxLog.e(TAG, "onStartCommand proxy error", t);
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        if (intent == null || !intent.hasExtra(StubRouter.EXTRA_CLONE_ID)) {
            return null;
        }
        cancelPrewarmKill();
        try {
            Service target = resolveOrCreateVirtualService(intent);
            Intent realIntent = intent.getParcelableExtra(StubRouter.EXTRA_TARGET_INTENT);
            if (target != null) {
                return target.onBind(realIntent != null ? realIntent : intent);
            }
        } catch (Throwable t) {
            SandboxLog.e(TAG, "onBind proxy error", t);
        }
        return null;
    }

    @Override
    public void onDestroy() {
        for (Map.Entry<String, Service> entry : activeVirtualServices.entrySet()) {
            globalActiveServiceKeys.remove(entry.getKey());
            try {
                entry.getValue().onDestroy();
            } catch (Throwable ignored) {
            }
        }
        activeVirtualServices.clear();
        VirtualInstrumentation.scheduleIdleKillIfEmpty(getApplicationContext());
        super.onDestroy();
    }

    private Service resolveOrCreateVirtualService(Intent intent) throws Exception {
        String cloneId = intent.getStringExtra(StubRouter.EXTRA_CLONE_ID);
        String targetClass = intent.getStringExtra(StubRouter.EXTRA_VIRTUAL_CLASS);
        if (cloneId == null || targetClass == null) return null;

        String key = cloneId + ":" + targetClass;
        Service existing = activeVirtualServices.get(key);
        if (existing != null) return existing;

        cancelPrewarmKill();
        VirtualInstrumentation.cancelPendingIdleKill();
        VirtualAppRuntime runtime = VirtualAppRuntime.ensureLoaded(this, cloneId);
        Class<?> cls = runtime.getClassLoader().loadClass(targetClass);
        Service vService = (Service) ReflectHelper.newInstance(cls);

        try {
            Method attach = Service.class.getDeclaredMethod(
                    "attach",
                    Context.class,
                    Class.forName("android.app.ActivityThread"),
                    String.class,
                    IBinder.class,
                    Application.class,
                    Object.class
            );
            attach.setAccessible(true);
            attach.invoke(vService, runtime.getVirtualContext(), null, targetClass, null,
                    runtime.getVirtualApplication(), null);
        } catch (Throwable t) {
            Method attachBase = android.content.ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
            attachBase.setAccessible(true);
            attachBase.invoke(vService, runtime.getVirtualContext());
        }

        vService.onCreate();
        activeVirtualServices.put(key, vService);
        globalActiveServiceKeys.add(key);
        SandboxLog.i(TAG, "Started virtual service: " + targetClass);
        return vService;
    }

    public void promoteForeground(int id, String label) {
        CompatUtils.startForegroundSafe(this, id, label, "Running in CloneSpace sandbox");
    }

    public static final class P0 extends StubService {}
    public static final class P1 extends StubService {}
    public static final class P2 extends StubService {}
    public static final class P3 extends StubService {}
    public static final class P4 extends StubService {}
    public static final class P5 extends StubService {}
    public static final class P6 extends StubService {}
    public static final class P7 extends StubService {}
    public static final class P8 extends StubService {}
    public static final class P9 extends StubService {}
}
