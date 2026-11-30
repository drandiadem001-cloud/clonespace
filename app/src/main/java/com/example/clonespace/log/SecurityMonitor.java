package com.example.clonespace.log;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.Settings;

import com.example.R;
import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.engine.NativeEngine;
import com.example.clonespace.engine.RootBridge;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualProcessTracker;
import com.example.clonespace.engine.hook.AccountManagerHook;
import com.example.clonespace.engine.hook.ActivityManagerHook;
import com.example.clonespace.engine.hook.ActivityThreadHook;
import com.example.clonespace.engine.hook.AppOpsManagerHook;
import com.example.clonespace.engine.hook.ContentServiceHook;
import com.example.clonespace.engine.hook.ProxyInvocationUtils;
import com.example.clonespace.engine.hook.SystemServiceBinderHook;
import com.example.clonespace.engine.hook.VirtualInstrumentation;
import com.example.clonespace.engine.hook.WindowManagerHook;
import com.example.clonespace.ui.ErrorReportActivity;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deep Security & Microscopic Error Watchdog operating across BOTH host and :p0..:p9 processes.
 * - Guards Thread.UncaughtExceptionHandler integrity so clone SDKs (Unity/Chromium/Crashlytics/Garena)
 *   cannot silently overwrite CloneSpace's crash interceptor.
 * - Bridges C++ fault_monitor (native signals + redirected POSIX/dlopen errors) into ErrorReporter.
 * - Monitors main-thread stalls (ANR watchdog), memory/native heap pressure, hook integrity,
 *   WebView/SSL/console faults, micro-level clone API call anomalies, and minor anomalies in real time.
 * - Persists live per-process diagnostic snapshots for deep inspection from the unified Error Center.
 */
public final class SecurityMonitor {
    private static final String TAG = "SecurityMonitor";
    private static final String PREFS_SECURITY = "clonespace_security";
    private static final String KEY_DEEP_AUDIT = "deep_audit_enabled";
    private static final String KEY_LIVE_NOTIFY = "live_notify_enabled";

    private static final String SNAPSHOT_PREFIX = "sec_snapshot_";
    private static final String SNAPSHOT_SUFFIX = ".json";
    private static final String CHANNEL_ID = "clonespace_security_monitor";
    private static final int NOTIFICATION_ID = 4100;

    private static final long TICK_INTERVAL_MS = 1800L;
    private static final long ANR_THRESHOLD_MS = 3800L;
    private static final long ANR_COOLDOWN_MS = 15_000L;
    private static final long MEMORY_COOLDOWN_MS = 30_000L;
    private static final long SNAPSHOT_INTERVAL_MS = 8000L;
    private static final long NOTIFY_COALESCE_MS = 400L;

    private static volatile boolean started = false;
    private static volatile Context appContext;
    private static final AtomicInteger resumedActivities = new AtomicInteger(0);
    private static final AtomicBoolean mainPingPending = new AtomicBoolean(false);
    private static final AtomicLong mainPingSentAtMs = new AtomicLong(0L);
    private static volatile long lastAnrReportedMs = 0L;
    private static volatile long lastLowMemReportedMs = 0L;
    private static volatile long lastSnapshotMs = 0L;
    private static volatile long lastCrashGuardLogMs = 0L;
    private static volatile long lastNotifyMs = 0L;
    private static final Object CRASH_GUARD_LOCK = new Object();
    private static volatile Thread.UncaughtExceptionHandler ourCrashWrapper = null;
    private static final ThreadLocal<Set<Thread.UncaughtExceptionHandler>> ACTIVE_CRASH_GUARDS =
            new ThreadLocal<>();

    private static final ThreadLocal<Boolean> IN_MONITOR = new ThreadLocal<>();
    private static final ExecutorService NOTIFY_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CloneSpace-SecNotify");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private SecurityMonitor() {}

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    public static void initAndStart(Context context) {
        if (context == null) return;
        Context ctx = context.getApplicationContext();
        appContext = ctx != null ? ctx : context;

        initNativeFaultBridge(appContext);
        ensureCrashHandlerGuard();

        if (started) return;
        synchronized (SecurityMonitor.class) {
            if (started) return;
            started = true;
            registerAppCallbacks(appContext);
            startWatchdogLoop(appContext);
            writeProcessSnapshot(appContext);
        }
    }

    public static void refreshNativeContext(Context context, String clonePkg) {
        if (context == null) return;
        Context ctx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        initNativeFaultBridge(ctx, clonePkg);
        writeProcessSnapshot(ctx);
    }

    private static void initNativeFaultBridge(Context ctx) {
        initNativeFaultBridge(ctx, SandboxLog.getActiveClonePackage());
    }

    private static void initNativeFaultBridge(Context ctx, String clonePkg) {
        try {
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;
            if (!filesDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                filesDir.mkdirs();
            }
            String procLabel = resolveProcLabel(ctx);
            String suffix = procLabel.replaceAll("[^a-zA-Z0-9._-]", "");
            if (suffix.isEmpty()) suffix = "main";
            File crashLog = new File(filesDir, "errors_native_" + suffix + ".log");
            NativeEngine.initFaultMonitor(
                    crashLog.getAbsolutePath(),
                    procLabel,
                    !isEmpty(clonePkg) ? clonePkg : "-");
        } catch (Throwable ignored) {
        }
    }

    public static boolean isDeepAuditEnabled(Context context) {
        if (context == null) return true;
        try {
            return context.getApplicationContext()
                    .getSharedPreferences(PREFS_SECURITY, Context.MODE_PRIVATE)
                    .getBoolean(KEY_DEEP_AUDIT, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void setDeepAuditEnabled(Context context, boolean enabled) {
        if (context == null) return;
        try {
            context.getApplicationContext()
                    .getSharedPreferences(PREFS_SECURITY, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_DEEP_AUDIT, enabled)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    public static boolean isLiveNotificationEnabled(Context context) {
        if (context == null) return true;
        try {
            return context.getApplicationContext()
                    .getSharedPreferences(PREFS_SECURITY, Context.MODE_PRIVATE)
                    .getBoolean(KEY_LIVE_NOTIFY, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static void setLiveNotificationEnabled(Context context, boolean enabled) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            appCtx.getSharedPreferences(PREFS_SECURITY, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_LIVE_NOTIFY, enabled)
                    .apply();
            if (!enabled) {
                cancelLiveNotification(appCtx);
            }
        } catch (Throwable ignored) {
        }
    }

    public static final class CrashGuardBridge implements Thread.UncaughtExceptionHandler {
        private final Thread.UncaughtExceptionHandler primary;
        private final Thread.UncaughtExceptionHandler thirdParty;

        CrashGuardBridge(
                Thread.UncaughtExceptionHandler primary,
                Thread.UncaughtExceptionHandler thirdParty) {
            this.primary = primary;
            this.thirdParty = thirdParty;
        }

        public Thread.UncaughtExceptionHandler getPrimary() {
            return primary;
        }

        public Thread.UncaughtExceptionHandler getThirdParty() {
            return thirdParty;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable ex) {
            if (SandboxLog.tryHandleRecoverableBackgroundCrash(thread, ex)) {
                return;
            }
            Set<Thread.UncaughtExceptionHandler> visited = ACTIVE_CRASH_GUARDS.get();
            boolean createdSet = false;
            if (visited == null) {
                visited = Collections.newSetFromMap(new IdentityHashMap<>());
                ACTIVE_CRASH_GUARDS.set(visited);
                createdSet = true;
            }
            if (!visited.add(this)) {
                return;
            }
            try {
                if (primary != null && (primary instanceof CrashGuardBridge || visited.add(primary))) {
                    try {
                        primary.uncaughtException(thread, ex);
                    } catch (Throwable ignored) {
                    }
                }
                if (thirdParty != null && thirdParty != primary
                        && (thirdParty instanceof CrashGuardBridge || visited.add(thirdParty))) {
                    try {
                        thirdParty.uncaughtException(thread, ex);
                    } catch (Throwable ignored) {
                    }
                }
            } finally {
                if (createdSet) {
                    ACTIVE_CRASH_GUARDS.remove();
                }
            }
        }
    }

    /**
     * Ensures CloneSpace's crash wrapper remains at the top of Thread.defaultUncaughtExceptionHandler
     * even if Unity, Chromium, Firebase Crashlytics, or another clone SDK replaces it at runtime.
     */
    public static void ensureCrashHandlerGuard() {
        try {
            synchronized (CRASH_GUARD_LOCK) {
                final Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
                if (current == null || current == ourCrashWrapper) {
                    return;
                }
                if (ourCrashWrapper == null) {
                    CrashGuardBridge rootBridge = new CrashGuardBridge(current, null);
                    ourCrashWrapper = rootBridge;
                    Thread.setDefaultUncaughtExceptionHandler(rootBridge);
                    return;
                }
                final Thread.UncaughtExceptionHandler thirdParty = current;
                final Thread.UncaughtExceptionHandler primary = ourCrashWrapper;
                CrashGuardBridge bridge = new CrashGuardBridge(primary, thirdParty);
                ourCrashWrapper = bridge;
                Thread.setDefaultUncaughtExceptionHandler(bridge);

                long now = System.currentTimeMillis();
                if (now - lastCrashGuardLogMs > 60_000L) {
                    lastCrashGuardLogMs = now;
                    SandboxLog.i(TAG, "Re-wrapped clone SDK UncaughtExceptionHandler ("
                            + thirdParty.getClass().getName() + ") seamlessly.");
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void resetCrashHandlerGuardForTest(Thread.UncaughtExceptionHandler restoreHandler) {
        synchronized (CRASH_GUARD_LOCK) {
            ourCrashWrapper = null;
            lastCrashGuardLogMs = 0L;
            Thread.setDefaultUncaughtExceptionHandler(restoreHandler);
        }
    }

    private static void registerAppCallbacks(Context ctx) {
        if (!(ctx instanceof Application)) return;
        Application app = (Application) ctx;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                ensureCrashHandlerGuard();
            }

            @Override
            public void onActivityStarted(Activity activity) {}

            @Override
            public void onActivityResumed(Activity activity) {
                resumedActivities.incrementAndGet();
                ensureCrashHandlerGuard();
            }

            @Override
            public void onActivityPaused(Activity activity) {
                resumedActivities.updateAndGet(v -> Math.max(0, v - 1));
            }

            @Override
            public void onActivityStopped(Activity activity) {}

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

            @Override
            public void onActivityDestroyed(Activity activity) {}
        });

        app.registerComponentCallbacks(new ComponentCallbacks2() {
            @Override
            public void onTrimMemory(int level) {
                if (level == TRIM_MEMORY_RUNNING_CRITICAL || level == TRIM_MEMORY_COMPLETE) {
                    reportMemoryPressure(app, "trimMemory=" + level);
                }
            }

            @Override
            public void onConfigurationChanged(Configuration newConfig) {}

            @Override
            public void onLowMemory() {
                reportMemoryPressure(app, "onLowMemory");
            }
        });
    }

    private static void startWatchdogLoop(Context ctx) {
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        Thread watcher = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(TICK_INTERVAL_MS);
                    ensureCrashHandlerGuard();
                    drainNativeFaultsToReporter(ctx);
                    checkAnrStall(ctx, mainHandler);
                    checkHeapPressure(ctx);
                    long now = System.currentTimeMillis();
                    if (now - lastSnapshotMs >= SNAPSHOT_INTERVAL_MS) {
                        lastSnapshotMs = now;
                        writeProcessSnapshot(ctx);
                    }
                } catch (InterruptedException ignored) {
                    return;
                } catch (Throwable ignored) {
                }
            }
        }, "CloneSpace-SecWatch");
        watcher.setDaemon(true);
        watcher.setPriority(Thread.MIN_PRIORITY);
        watcher.start();
    }

    private static void checkAnrStall(Context ctx, Handler mainHandler) {
        if (resumedActivities.get() <= 0 || !isDeepAuditEnabled(ctx)) {
            mainPingPending.set(false);
            return;
        }
        long now = System.currentTimeMillis();
        if (mainPingPending.get()) {
            long stalledMs = now - mainPingSentAtMs.get();
            if (stalledMs >= ANR_THRESHOLD_MS && (now - lastAnrReportedMs) >= ANR_COOLDOWN_MS) {
                lastAnrReportedMs = now;
                StringBuilder trace = new StringBuilder();
                trace.append("Main thread stalled for ").append(stalledMs).append(" ms\n");
                try {
                    Thread mainThread = Looper.getMainLooper().getThread();
                    for (StackTraceElement ste : mainThread.getStackTrace()) {
                        trace.append("  at ").append(ste).append('\n');
                    }
                } catch (Throwable ignored) {
                }
                recordMinorAnomaly(
                        ctx,
                        ErrorReporter.SEVERITY_ERROR,
                        "ANR_WATCHDOG",
                        "UI_FREEZE",
                        trace.toString().trim(),
                        null);
            }
            return;
        }
        mainPingPending.set(true);
        mainPingSentAtMs.set(now);
        mainHandler.post(() -> mainPingPending.set(false));
    }

    private static void checkHeapPressure(Context ctx) {
        if (!isDeepAuditEnabled(ctx)) return;
        Runtime rt = Runtime.getRuntime();
        long max = rt.maxMemory();
        if (max <= 0L) return;
        long used = rt.totalMemory() - rt.freeMemory();
        if ((used * 100L) / max >= 93L) {
            reportMemoryPressure(ctx, "javaHeap=" + (used / (1024L * 1024L)) + "/" + (max / (1024L * 1024L)) + "MB");
        }
    }

    private static void reportMemoryPressure(Context ctx, String trigger) {
        long now = System.currentTimeMillis();
        if (now - lastLowMemReportedMs < MEMORY_COOLDOWN_MS) return;
        lastLowMemReportedMs = now;
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));
        long nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L);
        String msg = "High memory pressure (" + trigger + ") java=" + usedMb + "/" + maxMb
                + "MB native=" + nativeMb + "MB fdCount=" + countOpenFds();
        recordMinorAnomaly(ctx, ErrorReporter.SEVERITY_WARN, "MEMORY", "LOW_MEMORY", msg, null);
    }

    private static void drainNativeFaultsToReporter(Context ctx) {
        String drained = NativeEngine.drainNativeFaults();
        if (isEmpty(drained)) return;
        String[] lines = drained.split("\n");
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String[] parts = t.split("\\|", 4);
            if (parts.length < 4) continue;
            String op = parts[1];
            String errNo = parts[2];
            String path = parts[3];
            if (path.contains("/data/misc/profiles/") || path.contains("/primary.prof")) {
                continue;
            }
            String sev = op.startsWith("dlopen") ? ErrorReporter.SEVERITY_ERROR : ErrorReporter.SEVERITY_WARN;
            String code = op.startsWith("dlopen") ? "NATIVE_DLOPEN" : "NATIVE_IO";
            String msg = "Native " + op + " failed errno=" + errNo + " path=" + path;
            recordMinorAnomaly(ctx, sev, "NATIVE", code, msg, null);
        }
    }

    public static void onHookWarning(String tag, String methodName, Throwable t) {
        Context ctx = appContext;
        if (ctx == null || !isDeepAuditEnabled(ctx)) return;
        String caller = extractCloneCallerOrigin();
        String msg = "Hook warning [" + tag + "] method=" + methodName
                + (!isEmpty(caller) ? (" caller=" + caller) : "");
        recordMinorAnomaly(
                ctx,
                ErrorReporter.SEVERITY_WARN,
                "HOOK_AUDIT",
                "HOOK_WARN",
                msg,
                t);
    }

    public static void onCallAnomaly(
            Context context,
            String category,
            String code,
            String targetApi,
            String detail,
            Throwable t) {
        Context ctx = context != null ? context : appContext;
        if (ctx == null || Boolean.TRUE.equals(IN_MONITOR.get()) || ErrorReporter.isReporterActiveOnThread()) {
            return;
        }
        if (!isDeepAuditEnabled(ctx)) return;
        IN_MONITOR.set(Boolean.TRUE);
        try {
            String caller = extractCloneCallerOrigin();
            StringBuilder msg = new StringBuilder();
            if (!isEmpty(targetApi)) {
                msg.append("[Target] ").append(targetApi).append('\n');
            }
            if (!isEmpty(caller)) {
                msg.append("[Caller] ").append(caller).append('\n');
            }
            if (!isEmpty(detail)) {
                msg.append(detail.trim());
            }
            String sev = (t instanceof SecurityException || (code != null && code.contains("DENIED")))
                    ? ErrorReporter.SEVERITY_WARN
                    : ErrorReporter.SEVERITY_WARN;
            ErrorReporter.recordAsyncDetailedError(
                    ctx,
                    sev,
                    !isEmpty(category) ? category : "CALL_AUDIT",
                    !isEmpty(code) ? code : "CALL_ANOMALY",
                    SandboxLog.getActiveClonePackage(),
                    SandboxLog.getActiveSlot(),
                    msg.toString().trim(),
                    !isEmpty(caller) ? ("caller=" + caller) : null,
                    t);
        } catch (Throwable ignored) {
        } finally {
            IN_MONITOR.remove();
        }
    }

    public static String extractCloneCallerOrigin() {
        try {
            StackTraceElement[] frames = Thread.currentThread().getStackTrace();
            if (frames == null) return "";
            for (StackTraceElement ste : frames) {
                if (ste == null) continue;
                String cls = ste.getClassName();
                if (cls == null) continue;
                if (cls.startsWith("java.lang.Thread")
                        || cls.startsWith("dalvik.system.")
                        || cls.startsWith("com.example.clonespace.")
                        || cls.startsWith("java.lang.reflect.")
                        || cls.startsWith("com.sun.proxy.")
                        || cls.startsWith("$Proxy")
                        || cls.startsWith("android.os.BinderProxy")
                        || cls.startsWith("android.app.ActivityManagerProxy")) {
                    continue;
                }
                return ste.toString();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static void onLogWarning(String tag, String message) {
        Context ctx = appContext;
        if (ctx == null || isEmpty(message) || !isDeepAuditEnabled(ctx)) return;
        if (TAG.equals(tag) || "ErrorReporter".equals(tag) || "FileIO".equals(tag)) return;
        String lower = message.toLowerCase(Locale.US);
        boolean interesting = lower.contains("failed")
                || lower.contains("exception")
                || lower.contains("error")
                || lower.contains("denied")
                || lower.contains("timeout")
                || lower.contains("crash")
                || lower.contains("refused")
                || lower.contains("unable")
                || lower.contains("deadobject")
                || lower.contains("corrupt")
                || lower.contains("incompatible")
                || lower.contains("security");
        if (!interesting) return;
        recordMinorAnomaly(
                ctx,
                ErrorReporter.SEVERITY_WARN,
                "RUNTIME",
                !isEmpty(tag) ? tag : "WARN",
                message,
                null);
    }

    public static void onWebViewAnomaly(Context ctx, String clonePkg, int slot, String code, String url, String detail) {
        Context targetCtx = ctx != null ? ctx : appContext;
        if (targetCtx == null) return;
        String sev = ("WEBVIEW_RENDER_GONE".equals(code) || "WEBVIEW_SSL".equals(code))
                ? ErrorReporter.SEVERITY_ERROR
                : ErrorReporter.SEVERITY_WARN;
        ErrorReporter.recordDetailedError(
                targetCtx,
                sev,
                "WEBVIEW",
                code,
                !isEmpty(clonePkg) ? clonePkg : SandboxLog.getActiveClonePackage(),
                slot >= 0 ? slot : SandboxLog.getActiveSlot(),
                detail + (isEmpty(url) ? "" : ("\nurl=" + url)),
                null,
                null,
                false);
    }

    public static void recordMinorAnomaly(
            Context context,
            String severity,
            String category,
            String code,
            String message,
            Throwable t) {
        Context ctx = context != null ? context : appContext;
        if (ctx == null || Boolean.TRUE.equals(IN_MONITOR.get()) || ErrorReporter.isReporterActiveOnThread()) {
            return;
        }
        IN_MONITOR.set(Boolean.TRUE);
        try {
            ErrorReporter.recordAsyncDetailedError(
                    ctx,
                    severity,
                    category,
                    code,
                    SandboxLog.getActiveClonePackage(),
                    SandboxLog.getActiveSlot(),
                    message,
                    null,
                    t);
        } catch (Throwable ignored) {
        } finally {
            IN_MONITOR.remove();
        }
    }

    public static void onErrorRecorded(Context ctx, ErrorReporter.ErrorEntry entry) {
        if (ctx == null || entry == null) return;
        if (ErrorReporter.SEVERITY_AUDIT.equals(entry.severity)) return;
        if (!isLiveNotificationEnabled(ctx)) return;
        if (ErrorReportActivity.isShowingInForeground()) return;
        if (ErrorReporter.wasRecentlyDismissed(ctx)) return;

        // Only surface silent shade alert for host background/sandbox errors when notification permission exists
        if (Build.VERSION.SDK_INT >= 33
                && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastNotifyMs < NOTIFY_COALESCE_MS) {
            return;
        }
        lastNotifyMs = now;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        final ErrorReporter.ErrorEntry captured = entry;
        try {
            NOTIFY_EXEC.execute(() -> postLiveNotificationAsync(appCtx, captured));
        } catch (Throwable ignored) {
        }
    }

    private static void postLiveNotificationAsync(Context ctx, ErrorReporter.ErrorEntry entry) {
        try {
            if (ErrorReportActivity.isShowingInForeground() || ErrorReporter.wasRecentlyDismissed(ctx)) {
                return;
            }
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
                if (ch == null) {
                    ch = new NotificationChannel(
                            CHANNEL_ID,
                            ctx.getString(R.string.security_monitor_channel_name),
                            NotificationManager.IMPORTANCE_LOW);
                    ch.setSound(null, null);
                    ch.enableVibration(false);
                    nm.createNotificationChannel(ch);
                }
            }
            Intent openIntent = new Intent(ctx, ErrorReportActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(ctx, 4100, openIntent, piFlags);

            int unseen = Math.max(1, ErrorReporter.getUnseenCount(ctx));
            String title = ctx.getString(R.string.security_notify_title, unseen);
            String sub = entry.severity + " • " + entry.code
                    + (!"-".equals(entry.clonePkg) ? (" (" + entry.clonePkg + ")") : "");

            Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(title)
                    .setContentText(sub)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true);
            nm.notify(NOTIFICATION_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    public static void cancelLiveNotification(Context ctx) {
        if (ctx == null) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIFICATION_ID);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void writeProcessSnapshot(Context ctx) {
        if (ctx == null) return;
        try {
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;
            String procLabel = resolveProcLabel(ctx);
            String suffix = procLabel.replaceAll("[^a-zA-Z0-9._-]", "");
            if (suffix.isEmpty()) suffix = "main";
            File snapFile = new File(filesDir, SNAPSHOT_PREFIX + suffix + SNAPSHOT_SUFFIX);

            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
            long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));
            long nativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L);

            JSONObject obj = new JSONObject();
            obj.put("proc", procLabel);
            obj.put("pid", Process.myPid());
            obj.put("ts", System.currentTimeMillis());
            obj.put("clonePkg", SandboxLog.getActiveClonePackage());
            obj.put("cloneId", SandboxLog.getActiveCloneId());
            obj.put("slot", SandboxLog.getActiveSlot());
            obj.put("javaHeapUsedMb", usedMb);
            obj.put("javaHeapMaxMb", maxMb);
            obj.put("nativeHeapMb", nativeMb);
            obj.put("threads", Thread.activeCount());
            obj.put("fds", countOpenFds());
            obj.put("nativeLoaded", NativeEngine.isNativeLoaded());
            obj.put("nativeConfigured", NativeEngine.isConfigured());
            obj.put("pltHooks", NativeEngine.getLastPatchedHookCount());
            obj.put("ioRules", NativeEngine.getRedirectRuleCountSafe());
            obj.put("hookMH", ActivityThreadHook.isInstalled());
            obj.put("hookInst", VirtualInstrumentation.isInstalled());
            obj.put("hookAMS", ActivityManagerHook.isAmsInstalled());
            obj.put("hookATM", ActivityManagerHook.isAtmInstalled());
            obj.put("hookAcct", AccountManagerHook.isInstalled());
            obj.put("hookOps", AppOpsManagerHook.isInstalled());
            obj.put("hookContent", ContentServiceHook.isInstalled());
            obj.put("hookWM", WindowManagerHook.isInstalled());
            obj.put("sysBinders", SystemServiceBinderHook.getHookedCount());

            try (FileOutputStream fos = new FileOutputStream(snapFile, false)) {
                fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    public static List<JSONObject> readAllProcessSnapshots(Context ctx) {
        List<JSONObject> list = new ArrayList<>();
        if (ctx == null) return list;
        try {
            File filesDir = ctx.getFilesDir();
            if (filesDir == null || !filesDir.exists()) return list;
            File[] files = filesDir.listFiles((dir, name) ->
                    name != null && name.startsWith(SNAPSHOT_PREFIX) && name.endsWith(SNAPSHOT_SUFFIX));
            if (files == null) return list;
            Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
            for (File f : files) {
                try {
                    String raw = readUtf8(f);
                    if (!raw.isEmpty()) {
                        list.add(new JSONObject(raw));
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    public static String buildSystemInspectReport(Context context) {
        if (context == null) return "";
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("=== HOST & SECURITY AUDIT ===\n");
            sb.append("Deep Audit Mode: ").append(isDeepAuditEnabled(context) ? "ON" : "OFF").append('\n');
            sb.append("Live Notifications: ").append(isLiveNotificationEnabled(context) ? "ON" : "OFF").append('\n');
            sb.append("Master Root: ").append(RootBridge.isMasterRootEnabled(context))
                    .append(" (virtual=").append(RootBridge.isVirtualRootMode(context)).append(")\n");
            sb.append("Storage Perms: {").append(SandboxLog.getStoragePermissionSummary(context)).append("}\n");
            boolean canDraw = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context);
            boolean notifOk = Build.VERSION.SDK_INT < 33
                    || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
            sb.append("Notifications Allowed: ").append(notifOk)
                    .append(" | Overlay Allowed: ").append(canDraw).append('\n');

            File dataRoot = context.getFilesDir();
            if (dataRoot != null) {
                long freeMb = dataRoot.getUsableSpace() / (1024L * 1024L);
                sb.append("Internal Free Space: ").append(freeMb).append(" MB\n");
            }

            sb.append("\n=== LIVE PROCESS & HOOK SNAPSHOTS ===\n");
            List<JSONObject> snaps = readAllProcessSnapshots(context);
            if (snaps.isEmpty()) {
                sb.append("No process snapshots recorded yet.\n");
            } else {
                SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.US);
                for (JSONObject s : snaps) {
                    long ts = s.optLong("ts", 0L);
                    String tStr = ts > 0 ? sdf.format(new Date(ts)) : "-";
                    sb.append(s.optString("proc", "?"))
                            .append(" pid=").append(s.optInt("pid", -1))
                            .append(" @").append(tStr)
                            .append(" clone=").append(s.optString("clonePkg", "-"))
                            .append(" heap=").append(s.optLong("javaHeapUsedMb", 0))
                            .append("/").append(s.optLong("javaHeapMaxMb", 0)).append("MB")
                            .append(" native=").append(s.optLong("nativeHeapMb", 0)).append("MB")
                            .append(" threads=").append(s.optInt("threads", 0))
                            .append(" fds=").append(s.optInt("fds", -1))
                            .append("\n  hooks={mH=").append(s.optBoolean("hookMH"))
                            .append(",inst=").append(s.optBoolean("hookInst"))
                            .append(",ams=").append(s.optBoolean("hookAMS"))
                            .append(",atm=").append(s.optBoolean("hookATM"))
                            .append(",wm=").append(s.optBoolean("hookWM"))
                            .append(",binders=").append(s.optInt("sysBinders"))
                            .append(",native=").append(s.optBoolean("nativeConfigured"))
                            .append(",plt=").append(s.optInt("pltHooks"))
                            .append(",rules=").append(s.optInt("ioRules"))
                            .append("}\n");
                }
            }

            sb.append("\n=== CLONED APPS HEALTH ===\n");
            List<VirtualAppInfo> clones = VirtualAppRepository.getInstance(context).getAllClones();
            if (clones.isEmpty()) {
                sb.append("No cloned apps installed.\n");
            } else {
                for (VirtualAppInfo c : clones) {
                    boolean running = VirtualProcessTracker.isSlotRunning(context, c.processSlot);
                    sb.append(c.appName).append(" (").append(c.packageName).append(")")
                            .append(" slot=:p").append(c.processSlot)
                            .append(" running=").append(running)
                            .append(" profile=").append(c.engineProfile)
                            .append(" launch=").append(c.launchActivity)
                            .append(" splits=").append(c.splitApkPaths != null ? c.splitApkPaths.size() : 0)
                            .append(" root=").append(c.rootEnabled)
                            .append('\n');
                }
            }
        } catch (Throwable t) {
            sb.append("Inspect error: ").append(t.getMessage()).append('\n');
        }
        return sb.toString();
    }

    private static int countOpenFds() {
        try {
            File fdDir = new File("/proc/self/fd");
            String[] list = fdDir.list();
            return list != null ? list.length : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String resolveProcLabel(Context context) {
        String proc = ProcessUtils.getCurrentProcessName(context);
        if (proc != null && !proc.isEmpty()) {
            int colon = proc.indexOf(':');
            if (colon >= 0 && colon + 1 < proc.length()) {
                return proc.substring(colon);
            }
            return "main";
        }
        return ProcessUtils.getShortProcessLabel();
    }

    private static String readUtf8(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }
}
