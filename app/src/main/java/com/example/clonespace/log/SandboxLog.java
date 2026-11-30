package com.example.clonespace.log;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Environment;
import android.os.Looper;
import android.system.ErrnoException;
import android.util.Log;

import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.hook.ProxyInvocationUtils;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.lang.reflect.UndeclaredThrowableException;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe, multi-process shared engine log persisted under /data/data/<host>/virtual/logs/engine.log.
 * - Flushes after every line so cross-process writes (:p0..:p9 -> main LogActivity) are immediately visible.
 * - Logs full cause chains ("Cause #N"), including UndeclaredThrowableException.getUndeclaredThrowable().
 * - Logs FileNotFoundException/IOException/SecurityException diagnostics with path, operation, storage permissions, and SDK_INT.
 * - Installs Thread.setDefaultUncaughtExceptionHandler in BOTH main and sandbox processes, flushing synchronously
 *   into ErrorReporter before dying.
 * - Reads ActivityManager.getHistoricalProcessExitReasons on Android 11+ at every launch.
 */
public final class SandboxLog {
    private static final String TAG = "CloneSpace";
    private static final int MAX_LOG_BYTES = 512 * 1024;
    private static final String PREFS_LOGS = "clonespace_logs";
    private static final String KEY_LAST_EXIT_TS = "last_exit_reason_ts";
    private static final String KEY_LAUNCH_START_MS = "launch_start_ms";
    private static final String KEY_LAUNCH_CLONE_ID = "launch_clone_id";
    private static final String KEY_LAUNCH_SLOT = "launch_slot";
    private static final String KEY_CRASH_CLONE_ID = "crash_clone_id";
    private static final String KEY_CRASH_TS = "crash_ts";
    private static final String KEY_CRASH_REASON = "crash_reason";
    private static final Pattern ABS_PATH_PATTERN = Pattern.compile("(/[^\\s:;,()\"'<>|\\[\\]]+)");
    private static final ThreadLocal<Boolean> IN_ERR_TEE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_STORAGE_SUMMARY = new ThreadLocal<>();
    private static final ConcurrentHashMap<String, Long> FILE_MISS_THROTTLE = new ConcurrentHashMap<>();
    private static final long READ_MISS_THROTTLE_MS = 30_000L;
    private static final String[] TRACKED_SDK_PREFIXES = {
            "com.garena", "com.facebook", "com.google.android.gms", "com.twitter"
    };

    private static volatile File logFile;
    private static volatile Context appContext;
    private static volatile String activeCloneId = "";
    private static volatile String activeClonePackage = "";
    private static volatile int activeSlot = -1;
    private static volatile String currentProcessLabel = "host";
    private static volatile boolean crashHandlerInstalled = false;
    private static volatile boolean errTeeInstalled = false;
    private static final Object LOCK = new Object();
    private static final int MAX_ASYNC_QUEUE = 512;
    private static final LinkedBlockingQueue<String> ASYNC_QUEUE = new LinkedBlockingQueue<>(MAX_ASYNC_QUEUE);
    private static final ThreadLocal<SimpleDateFormat> TIME_FORMAT = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        }
    };
    private static volatile boolean writerStarted = false;

    private SandboxLog() {}

    public static void init(Context context) {
        if (context == null) return;
        try {
            Context ctx = context.getApplicationContext();
            appContext = ctx != null ? ctx : context;
            File baseDir = appContext.getFilesDir();
            if (baseDir == null) return;
            File parent = baseDir.getParentFile();
            if (parent == null) parent = baseDir;
            File dir = new File(parent, "virtual/logs");
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            logFile = new File(dir, "engine.log");
            String proc = ProcessUtils.getCurrentProcessName(appContext);
            if (proc != null && !proc.isEmpty()) {
                currentProcessLabel = proc;
            } else {
                currentProcessLabel = ProcessUtils.getShortProcessLabel();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void setActiveCloneContext(String cloneId, String pkg, int slot) {
        activeCloneId = cloneId != null ? cloneId : "";
        activeClonePackage = pkg != null ? pkg : "";
        activeSlot = slot;
    }

    public static void setActiveClonePackage(String pkg) {
        activeClonePackage = pkg != null ? pkg : "";
    }

    public static String getActiveClonePackage() {
        return activeClonePackage;
    }

    public static String getActiveCloneId() {
        return activeCloneId;
    }

    public static int getActiveSlot() {
        return activeSlot;
    }

    public static boolean isRecoverableBackgroundGmsException(Thread thread, Throwable ex) {
        if (thread == null || ex == null) return false;
        String threadName = thread.getName();
        if ("main".equals(threadName)) return false;
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null && thread == mainLooper.getThread()) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        if (com.example.clonespace.engine.hook.GmsBinderProxy.isPackageVerificationSecurityException(ex)) {
            return true;
        }
        if (threadName != null && ("DG".equals(threadName) || threadName.contains("DroidGuard"))) {
            Throwable cur = ProxyInvocationUtils.unwrapUndeclared(ex);
            int depth = 0;
            while (cur != null && depth < 16) {
                if (cur instanceof SecurityException) {
                    return true;
                }
                cur = cur.getCause();
                depth++;
            }
        }
        return false;
    }

    public static boolean tryHandleRecoverableBackgroundCrash(Thread thread, Throwable ex) {
        boolean isSandbox = appContext != null && ProcessUtils.isSandboxProcess(appContext);
        if (isSandbox && isRecoverableBackgroundGmsException(thread, ex)) {
            String tName = thread != null ? thread.getName() : "unknown";
            Throwable root = ProxyInvocationUtils.unwrapUndeclared(ex);
            w("SandboxLog", "Suppressed recoverable background GMS/DG exception thread=" + tName
                    + " clone=" + activeClonePackage + " slot=:p" + activeSlot
                    + " err=" + (root != null ? safeMsg(root.getMessage()) : ""));
            return true;
        }
        return false;
    }

    public static void installCrashHandler(Context context) {
        try {
            init(context);
            if (!errTeeInstalled) {
                installSystemErrDiagnosticTee();
            }
            if (!crashHandlerInstalled) {
                final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
                Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
                    if (tryHandleRecoverableBackgroundCrash(thread, ex)) {
                        return;
                    }
                    boolean isSandbox = appContext != null && ProcessUtils.isSandboxProcess(appContext);
                    try {
                        logFileExceptionChainIfPresent(appContext, "UncaughtCrash", ex);
                        logSdkExceptionIfPresent("UncaughtCrash", ex);
                        String threadName = thread != null ? thread.getName() : "unknown";
                        String msg = "FATAL UNCAUGHT EXCEPTION thread=" + threadName
                                + " | " + getDeviceEnvironmentSummary()
                                + "\n" + formatThrowableChain(ex);
                        try {
                            Log.e(TAG, msg);
                        } catch (Throwable ignored) {
                        }
                        append("F", "UncaughtCrash", msg);

                        Throwable root = ProxyInvocationUtils.unwrapUndeclared(ex);
                        String exSimple = root != null ? root.getClass().getSimpleName() : "Uncaught";
                        String exMsg = root != null ? safeMsg(root.getMessage()) : "";
                        String reasonSummary = "CLONE_CRASH " + exSimple + (exMsg.isEmpty() ? "" : ": " + exMsg);

                        if (isSandbox) {
                            recordSandboxCrashMarker(appContext, activeCloneId, reasonSummary);
                            VirtualAppRuntime rt = VirtualAppRuntime.getActive();
                            VirtualAppInfo info = rt != null ? rt.getAppInfo() : null;
                            if (info == null && !activeCloneId.isEmpty()) {
                                info = VirtualAppRepository.getInstance(appContext).getCloneById(activeCloneId);
                            }
                            boolean canSilentFallback = info != null
                                    && !EngineFlags.forClone(info).isCompat()
                                    && isWithinEarlyLaunchWindow(appContext, activeCloneId, 5_000L)
                                    && !ErrorReporter.shouldIgnoreError("CLONE_CRASH", reasonSummary, ex);
                            if (canSilentFallback) {
                                ErrorReporter.savePendingStandardError(
                                        appContext, info.cloneId, info.packageName, info.processSlot,
                                        "CLONE_CRASH", msg, ex);
                            } else {
                                ErrorReporter.flushPendingStandardErrorIfPresent(appContext, activeCloneId, false);
                                ErrorReporter.recordError(
                                        appContext, "CLONE_CRASH", activeClonePackage, activeSlot, msg, ex, true);
                            }
                        } else {
                            ErrorReporter.recordError(
                                    appContext, "HOST_CRASH", null, -1, msg, ex, true);
                        }
                    } catch (Throwable ignored) {
                    }
                    if (previous != null) {
                        previous.uncaughtException(thread, ex);
                    }
                });
                crashHandlerInstalled = true;
                i("SandboxLog", "Installed uncaught exception handler in proc=" + currentProcessLabel);
            }
            SecurityMonitor.ensureCrashHandlerGuard();
        } catch (Throwable ignored) {
        }
    }

    private static void installSystemErrDiagnosticTee() {
        try {
            final PrintStream origErr = System.err;
            if (origErr == null) return;
            errTeeInstalled = true;
            final java.util.concurrent.ScheduledExecutorService flushExec =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "CloneSpace-ErrTee");
                        t.setDaemon(true);
                        return t;
                    });
            PrintStream tee = new PrintStream(new java.io.OutputStream() {
                private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
                private final Object traceLock = new Object();
                private final StringBuilder traceBuf = new StringBuilder();
                private int traceLines = 0;
                private java.util.concurrent.ScheduledFuture<?> pendingFlush;

                @Override
                public void write(int b) {
                    origErr.write(b);
                    if (Boolean.TRUE.equals(IN_ERR_TEE.get())) return;
                    String flushed = null;
                    synchronized (lineBuf) {
                        if (b == '\n') {
                            flushed = consumeLineLocked();
                        } else if (lineBuf.size() < 4096) {
                            lineBuf.write(b);
                        }
                    }
                    if (flushed != null) {
                        logTeeLineIfDiagnostic(flushed);
                    }
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    origErr.write(b, off, len);
                    if (Boolean.TRUE.equals(IN_ERR_TEE.get()) || b == null) return;
                    List<String> lines = null;
                    synchronized (lineBuf) {
                        for (int i = off; i < off + len; i++) {
                            byte ch = b[i];
                            if (ch == '\n') {
                                String line = consumeLineLocked();
                                if (line != null) {
                                    if (lines == null) lines = new ArrayList<>(2);
                                    lines.add(line);
                                }
                            } else if (lineBuf.size() < 4096) {
                                lineBuf.write(ch);
                            }
                        }
                    }
                    if (lines != null) {
                        for (String line : lines) {
                            logTeeLineIfDiagnostic(line);
                        }
                    }
                }

                @Override
                public void flush() {
                    origErr.flush();
                }

                private String consumeLineLocked() {
                    if (lineBuf.size() == 0) return null;
                    String line = new String(lineBuf.toByteArray(), StandardCharsets.UTF_8);
                    lineBuf.reset();
                    return line;
                }

                private boolean isStackContinuation(String trimmed) {
                    return trimmed.startsWith("at ")
                            || trimmed.startsWith("Caused by:")
                            || trimmed.startsWith("Suppressed:")
                            || (trimmed.startsWith("... ") && trimmed.endsWith(" more"));
                }

                private boolean isErrAnomalyTrigger(String line) {
                    if (line.contains("MiuiMultiWindowUtils")
                            || line.contains("/data/misc/profiles/")
                            || line.contains("/primary.prof")
                            || (line.contains("No value for ") && line.contains("org.json.JSONException"))) {
                        return false;
                    }
                    return line.contains("FileNotFoundException")
                            || line.contains("IOException")
                            || line.contains("SecurityException")
                            || line.contains("EACCES")
                            || line.contains("ENOENT")
                            || line.contains("Exception")
                            || line.contains("Error:")
                            || line.contains("FATAL")
                            || line.contains("JNI DETECTED ERROR")
                            || line.contains("FORTIFY")
                            || line.contains("Abort message")
                            || line.contains("StrictMode")
                            || line.contains("VerifyError")
                            || line.contains("NoClassDefFoundError")
                            || line.contains("UnsatisfiedLinkError")
                            || line.contains("OutOfMemoryError")
                            || line.contains("DeadObjectException")
                            || line.contains("TransactionTooLargeException")
                            || line.contains("SQLiteException")
                            || line.contains("Resources$NotFoundException");
                }

                private void flushTraceLocked(boolean scheduleNext) {
                    if (pendingFlush != null) {
                        pendingFlush.cancel(false);
                        pendingFlush = null;
                    }
                    String completed = null;
                    if (traceBuf.length() > 0 && !scheduleNext) {
                        completed = traceBuf.toString().trim();
                        traceBuf.setLength(0);
                        traceLines = 0;
                    }
                    if (completed != null && !completed.isEmpty() && appContext != null
                            && SecurityMonitor.isDeepAuditEnabled(appContext)) {
                        final String reportText = completed;
                        flushExec.execute(() -> {
                            IN_ERR_TEE.set(Boolean.TRUE);
                            try {
                                String sev = (reportText.contains("FATAL") || reportText.contains("OutOfMemoryError")
                                        || reportText.contains("JNI DETECTED ERROR") || reportText.contains("Abort message"))
                                        ? ErrorReporter.SEVERITY_ERROR
                                        : ErrorReporter.SEVERITY_WARN;
                                SecurityMonitor.recordMinorAnomaly(
                                        appContext, sev, "SYSTEM_ERR", "SYSTEM_ERR", reportText, null);
                            } finally {
                                IN_ERR_TEE.remove();
                            }
                        });
                    }
                }

                private void logTeeLineIfDiagnostic(String line) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) return;

                    if ((line.contains("FileNotFoundException")
                            || line.contains("IOException")
                            || line.contains("SecurityException")
                            || line.contains("EACCES")
                            || line.contains("ENOENT"))
                            && !line.contains("/data/misc/profiles/")
                            && !line.contains("/primary.prof")) {
                        IN_ERR_TEE.set(Boolean.TRUE);
                        try {
                            String path = extractPathFromMessage(line);
                            String op = inferOperationFromText(line);
                            append("W", "FileIO",
                                    "FILE_IO_LOG op=" + op
                                            + " path=" + (path != null ? path : "<unspecified>")
                                            + " sdk=" + Build.VERSION.SDK_INT
                                            + " storagePerms={" + getStoragePermissionSummary(appContext) + "}"
                                            + " line=" + trimmed);
                        } finally {
                            IN_ERR_TEE.remove();
                        }
                    }

                    boolean trigger = isErrAnomalyTrigger(line);
                    boolean cont = isStackContinuation(trimmed);
                    synchronized (traceLock) {
                        if (cont && traceLines > 0) {
                            if (traceLines < 24) {
                                traceBuf.append('\n').append("  ").append(trimmed);
                                traceLines++;
                            }
                            if (traceLines >= 24) {
                                flushTraceLocked(false);
                            } else {
                                if (pendingFlush != null) pendingFlush.cancel(false);
                                pendingFlush = flushExec.schedule(() -> {
                                    synchronized (traceLock) {
                                        flushTraceLocked(false);
                                    }
                                }, 260, TimeUnit.MILLISECONDS);
                            }
                            return;
                        }
                        if (traceLines > 0) {
                            flushTraceLocked(false);
                        }
                        if (trigger) {
                            traceBuf.append(trimmed);
                            traceLines = 1;
                            if (pendingFlush != null) pendingFlush.cancel(false);
                            pendingFlush = flushExec.schedule(() -> {
                                synchronized (traceLock) {
                                    flushTraceLocked(false);
                                }
                            }, 260, TimeUnit.MILLISECONDS);
                        }
                    }
                }
            }, true);
            System.setErr(tee);
        } catch (Throwable ignored) {
        }
    }

    public static void logPreviousProcessExitReasons(Context context) {
        logHistoricalExitReasonsAtLaunch(context, "", -1);
    }

    public static void logHistoricalExitReasonsAtLaunch(Context context, String clonePkg, int slot) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        init(context);
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            String hostPkg = context.getPackageName();
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(hostPkg, 0, 15);
            if (exits == null || exits.isEmpty()) {
                i("ExitReason", "Historical exit reasons for " + hostPkg + ": none recorded");
                return;
            }

            SharedPreferences prefs = context.getSharedPreferences(PREFS_LOGS, Context.MODE_PRIVATE);
            long lastSeenTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L);
            long newestTs = lastSeenTs;
            String targetProc = slot >= 0 ? (hostPkg + ":p" + slot) : null;
            ApplicationExitInfo latestForSlot = null;
            int newCount = 0;

            for (ApplicationExitInfo exit : exits) {
                if (exit == null) continue;
                String proc = exit.getProcessName();
                if (latestForSlot == null && (targetProc == null || targetProc.equals(proc))) {
                    latestForSlot = exit;
                }
                long ts = exit.getTimestamp();
                if (ts <= lastSeenTs) continue;
                if (ts > newestTs) newestTs = ts;
                newCount++;
                logSingleExitInfo("new", clonePkg, exit);
            }
            if (newCount == 0 && latestForSlot != null) {
                logSingleExitInfo("latest", clonePkg, latestForSlot);
            }
            if (newestTs > lastSeenTs) {
                prefs.edit().putLong(KEY_LAST_EXIT_TS, newestTs).apply();
            }
        } catch (Throwable t) {
            w("ExitReason", "Failed reading historical exit reasons: " + t.getMessage());
        }
    }

    private static void logSingleExitInfo(String kind, String clonePkg, ApplicationExitInfo exit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || exit == null) return;
        int reason = exit.getReason();
        int status = exit.getStatus();
        String proc = exit.getProcessName();
        String desc = exit.getDescription();
        String reasonName = exitReasonName(reason);
        String entry = "Process exit (" + kind + "): proc=" + proc
                + (clonePkg != null && !clonePkg.isEmpty() ? " clone=" + clonePkg : "")
                + " pid=" + exit.getPid()
                + " reason=" + reasonName + "(" + reason + ")"
                + " status=" + status
                + " importance=" + exit.getImportance()
                + " ts=" + exit.getTimestamp()
                + (desc != null && !desc.isEmpty() ? " desc=" + desc : "");
        boolean abnormal = reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                || reason == ApplicationExitInfo.REASON_CRASH
                || reason == ApplicationExitInfo.REASON_ANR
                || reason == ApplicationExitInfo.REASON_SIGNALED
                || reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                || reason == ApplicationExitInfo.REASON_LOW_MEMORY
                || reason == ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE;
        if (abnormal) {
            w("ExitReason", entry);
            if ("new".equals(kind) && appContext != null) {
                int slotFromProc = ProcessUtils.extractSandboxSlot(proc);
                String sev = (reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                        || reason == ApplicationExitInfo.REASON_CRASH
                        || reason == ApplicationExitInfo.REASON_ANR
                        || reason == ApplicationExitInfo.REASON_SIGNALED
                        || reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE)
                        ? ErrorReporter.SEVERITY_CRITICAL
                        : ErrorReporter.SEVERITY_ERROR;
                ErrorReporter.recordDetailedError(
                        appContext,
                        sev,
                        "EXIT_REASON",
                        "EXIT_" + reasonName,
                        clonePkg,
                        slotFromProc,
                        entry,
                        "exitPid=" + exit.getPid() + " status=" + status + " importance=" + exit.getImportance(),
                        null,
                        false);
            }
        } else {
            i("ExitReason", entry);
        }
    }

    private static String exitReasonName(int reason) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return String.valueOf(reason);
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_ANR: return "ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "INIT_FAILURE";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERM_CHANGE";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "EXCESSIVE_RESOURCE";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCY_DIED";
            case ApplicationExitInfo.REASON_OTHER: return "OTHER";
            default: return "UNKNOWN";
        }
    }

    public static void logFileIoDiagnostic(Context context, String operation, String path, Throwable t) {
        Context ctx = context != null ? context : appContext;
        String resolvedPath = path;
        if ((resolvedPath == null || resolvedPath.isEmpty()) && t != null) {
            resolvedPath = extractPathFromThrowable(t);
        }
        String op = (operation != null && !operation.isEmpty())
                ? operation
                : inferOperationFromThrowable(t);
        boolean isRoutineReadMiss = (t instanceof FileNotFoundException)
                && ("read".equals(op) || "read_miss".equals(op));
        if (isRoutineReadMiss) {
            String key = op + "|" + (resolvedPath != null ? resolvedPath : "<unknown>");
            long now = System.currentTimeMillis();
            Long prev = FILE_MISS_THROTTLE.get(key);
            if (prev != null && (now - prev) < READ_MISS_THROTTLE_MS) {
                return;
            }
            if (FILE_MISS_THROTTLE.size() > 256) {
                FILE_MISS_THROTTLE.clear();
            }
            FILE_MISS_THROTTLE.put(key, now);
            String msg = "FILE_IO_DIAG op=" + op
                    + " path=" + (resolvedPath != null ? resolvedPath : "<unknown>")
                    + " sdk=" + Build.VERSION.SDK_INT
                    + (t != null ? " exception=" + t.getClass().getName() + " msg=\"" + t.getMessage() + "\"" : "");
            try {
                Log.w(TAG, "[FileIO] " + msg);
            } catch (Throwable ignored) {
            }
            append("W", "FileIO", msg);
            return;
        }
        String msg = "FILE_IO_DIAG op=" + op
                + " path=" + (resolvedPath != null ? resolvedPath : "<unknown>")
                + " sdk=" + Build.VERSION.SDK_INT
                + " storagePerms={" + getStoragePermissionSummary(ctx) + "}"
                + (t != null ? " exception=" + t.getClass().getName() + " msg=\"" + t.getMessage() + "\"" : "");
        try {
            Log.w(TAG, "[FileIO] " + msg);
        } catch (Throwable ignored) {
        }
        append("W", "FileIO", msg);
        if (ctx != null && !op.startsWith("UncaughtCrash:")) {
            SecurityMonitor.onCallAnomaly(
                    ctx,
                    "FILE_IO",
                    "FILE_IO_FAIL",
                    op + " " + (resolvedPath != null ? resolvedPath : "<unknown>"),
                    msg,
                    t);
        }
    }

    public static void logFileExceptionChainIfPresent(Context context, String source, Throwable t) {
        if (t == null) return;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = t;
        int depth = 0;
        while (cur != null && visited.add(cur) && depth++ < 32) {
            if (cur instanceof FileNotFoundException
                    || cur instanceof IOException
                    || cur instanceof SecurityException
                    || cur instanceof ErrnoException) {
                String path = extractPathFromThrowable(t);
                String op = inferOperationFromThrowable(t);
                logFileIoDiagnostic(context, source + ":" + op, path, cur);
                return;
            }
            cur = cur.getCause();
        }
    }

    public static String extractPathFromThrowable(Throwable t) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = t;
        int depth = 0;
        while (cur != null && visited.add(cur) && depth++ < 32) {
            String p = extractPathFromMessage(cur.getMessage());
            if (p != null) return p;
            cur = cur.getCause();
        }
        return null;
    }

    public static String extractPathFromMessage(String message) {
        if (message == null || message.isEmpty()) return null;
        Matcher m = ABS_PATH_PATTERN.matcher(message);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }

    private static String inferOperationFromThrowable(Throwable t) {
        if (t == null) return "unknown";
        StringBuilder sb = new StringBuilder();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = t;
        int depth = 0;
        while (cur != null && visited.add(cur) && depth++ < 16) {
            if (cur.getMessage() != null) sb.append(cur.getMessage()).append(' ');
            for (StackTraceElement ste : cur.getStackTrace()) {
                sb.append(ste.getMethodName()).append(' ');
            }
            cur = cur.getCause();
        }
        return inferOperationFromText(sb.toString());
    }

    private static String inferOperationFromText(String text) {
        if (text == null) return "unknown";
        String lower = text.toLowerCase(Locale.US);
        if (lower.contains("openfileoutput") || lower.contains("fileoutputstream")
                || lower.contains("o_wronly") || lower.contains("o_rdwr")
                || lower.contains("write")) {
            return "write";
        }
        if (lower.contains("mkdir") || lower.contains("createnewfile")
                || lower.contains("openorcreatedatabase") || lower.contains("o_creat")
                || lower.contains("create")) {
            return "create";
        }
        if (lower.contains("openfileinput") || lower.contains("fileinputstream")
                || lower.contains("o_rdonly") || lower.contains("read")) {
            return "read";
        }
        return "unknown";
    }

    public static String getStoragePermissionSummary(Context context) {
        if (context == null) return "ctx=null";
        if (Boolean.TRUE.equals(IN_STORAGE_SUMMARY.get())) {
            return "reentrant";
        }
        IN_STORAGE_SUMMARY.set(Boolean.TRUE);
        try {
            Context hostCtx = com.example.clonespace.perm.VirtualPermissionManager.unwrapHostContext(context);
            if (hostCtx == null) hostCtx = context;
            StringBuilder sb = new StringBuilder();
            boolean readExt = checkHostPermissionQuick(hostCtx, Manifest.permission.READ_EXTERNAL_STORAGE);
            boolean writeExt = checkHostPermissionQuick(hostCtx, Manifest.permission.WRITE_EXTERNAL_STORAGE);
            sb.append("READ_EXT=").append(readExt).append(",WRITE_EXT=").append(writeExt);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                sb.append(",ALL_FILES=").append(
                        com.example.clonespace.perm.VirtualPermissionManager.isAllFilesAccessGranted());
            }
            if (Build.VERSION.SDK_INT >= 33) {
                boolean img = checkHostPermissionQuick(hostCtx, "android.permission.READ_MEDIA_IMAGES");
                boolean vid = checkHostPermissionQuick(hostCtx, "android.permission.READ_MEDIA_VIDEO");
                boolean aud = checkHostPermissionQuick(hostCtx, "android.permission.READ_MEDIA_AUDIO");
                sb.append(",MEDIA_IMG=").append(img).append(",MEDIA_VID=").append(vid).append(",MEDIA_AUD=").append(aud);
            }
            if (Build.VERSION.SDK_INT >= 34) {
                boolean partial = checkHostPermissionQuick(hostCtx, "android.permission.READ_MEDIA_VISUAL_USER_SELECTED");
                sb.append(",MEDIA_PARTIAL=").append(partial);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "unavailable";
        } finally {
            IN_STORAGE_SUMMARY.remove();
        }
    }

    private static boolean checkHostPermissionQuick(Context hostCtx, String permission) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            return com.example.clonespace.perm.VirtualPermissionManager
                    .checkHostSelfPermissionRaw(hostCtx, permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void logSdkExceptionIfPresent(String source, Throwable t) {
        if (t == null) return;
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = t;
        int depth = 0;
        String matchedPrefix = null;
        while (cur != null && visited.add(cur) && depth++ < 24 && matchedPrefix == null) {
            String msg = cur.getMessage();
            if (msg != null) {
                for (String p : TRACKED_SDK_PREFIXES) {
                    if (msg.contains(p)) {
                        matchedPrefix = p;
                        break;
                    }
                }
            }
            if (matchedPrefix == null) {
                for (StackTraceElement ste : cur.getStackTrace()) {
                    String cls = ste.getClassName();
                    for (String p : TRACKED_SDK_PREFIXES) {
                        if (cls.contains(p)) {
                            matchedPrefix = p;
                            break;
                        }
                    }
                    if (matchedPrefix != null) break;
                }
            }
            cur = cur.getCause();
        }
        if (matchedPrefix != null) {
            String entry = "SDK_EX sdk=" + matchedPrefix
                    + " source=" + source
                    + " clone=" + activeClonePackage
                    + " slot=:p" + activeSlot
                    + "\n" + formatThrowableChain(t);
            Log.e(TAG, "[SDK_EX] " + entry);
            append("E", "SDK_EX", entry);
        }
    }

    public static void logIntentTrace(String clonePkg, int slot, android.content.Intent intent, String branch, String resultCode) {
        String action = intent != null ? String.valueOf(intent.getAction()) : "null";
        String data = (intent != null && intent.getData() != null) ? intent.getData().toString() : "null";
        String type = intent != null ? String.valueOf(intent.getType()) : "null";
        String pkg = intent != null ? String.valueOf(intent.getPackage()) : "null";
        String comp = (intent != null && intent.getComponent() != null)
                ? intent.getComponent().flattenToShortString() : "null";
        int flags = intent != null ? intent.getFlags() : 0;
        String msg = "INTENT_TRACE clone=" + clonePkg
                + " slot=:p" + slot
                + " action=" + action
                + " data=" + data
                + " type=" + type
                + " pkg=" + pkg
                + " comp=" + comp
                + " flags=0x" + Integer.toHexString(flags)
                + " branch=" + branch
                + (resultCode != null ? " resultCode=" + resultCode : "");
        i("IntentTrace", msg);
    }

    public static void logLaunchPhase(String cloneId, int launchNum, String phase, long elapsedMs, String detail) {
        String msg = "LAUNCH #" + launchNum + " for " + cloneId
                + " phase=" + phase
                + " elapsedMs=" + elapsedMs
                + (detail != null && !detail.isEmpty() ? " " + detail : "");
        i("LaunchTiming", msg);
    }

    public static boolean isWithinEarlyLaunchWindow(Context context, String cloneId, long windowMs) {
        if (context == null || cloneId == null || cloneId.isEmpty()) return false;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_LOGS, Context.MODE_PRIVATE);
            String trackedId = prefs.getString(KEY_LAUNCH_CLONE_ID, null);
            long launchStart = prefs.getLong(KEY_LAUNCH_START_MS, 0L);
            if (!cloneId.equals(trackedId) || launchStart <= 0L) return false;
            long delta = System.currentTimeMillis() - launchStart;
            return delta >= 0L && delta <= windowMs;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void markLaunchStarted(Context context, String cloneId, int slot) {
        if (context == null || cloneId == null) return;
        try {
            File marker = getCrashMarkerFile(context, cloneId);
            if (marker != null && marker.exists()) {
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
            }
            context.getSharedPreferences(PREFS_LOGS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAUNCH_CLONE_ID, cloneId)
                    .putInt(KEY_LAUNCH_SLOT, slot)
                    .putLong(KEY_LAUNCH_START_MS, System.currentTimeMillis())
                    .remove(KEY_CRASH_REASON)
                    .commit();
        } catch (Throwable ignored) {
        }
    }

    public static void recordSandboxCrashMarker(Context context, String cloneId, String reasonLine) {
        if (context == null || cloneId == null || cloneId.isEmpty()) return;
        try {
            File marker = getCrashMarkerFile(context, cloneId);
            if (marker != null) {
                File parent = marker.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                try (FileOutputStream fos = new FileOutputStream(marker, false)) {
                    String payload = System.currentTimeMillis() + "|" + (reasonLine != null ? reasonLine : "CLONE_CRASH");
                    fos.write(payload.getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static File getCrashMarkerFile(Context context, String cloneId) {
        if (context == null || cloneId == null) return null;
        File baseDir = context.getFilesDir();
        if (baseDir == null) return null;
        File parent = baseDir.getParentFile();
        if (parent == null) parent = baseDir;
        File dir = new File(parent, "virtual/logs");
        return new File(dir, "crash_" + cloneId.replaceAll("[^a-zA-Z0-9._-]", "_") + ".txt");
    }

    public static final class EarlyExitInfo {
        public final String cloneId;
        public final String reason;

        public EarlyExitInfo(String cloneId, String reason) {
            this.cloneId = cloneId;
            this.reason = reason;
        }
    }

    /**
     * Checks if the most recently launched clone died unexpectedly within 5 seconds of starting
     * (either via uncaught crash marker or ApplicationExitInfo on Android 11+).
     */
    public static EarlyExitInfo consumeEarlyExitWithin5s(Context context) {
        if (context == null) return null;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_LOGS, Context.MODE_PRIVATE);
            String cloneId = prefs.getString(KEY_LAUNCH_CLONE_ID, null);
            int slot = prefs.getInt(KEY_LAUNCH_SLOT, -1);
            long launchStart = prefs.getLong(KEY_LAUNCH_START_MS, 0L);
            if (cloneId == null || cloneId.isEmpty() || launchStart <= 0L) {
                return null;
            }
            long now = System.currentTimeMillis();
            if (now - launchStart > 120_000L) {
                // Stale record from an earlier session; clear quietly
                prefs.edit().remove(KEY_LAUNCH_CLONE_ID).remove(KEY_LAUNCH_START_MS).apply();
                return null;
            }

            File marker = getCrashMarkerFile(context, cloneId);
            if (marker != null && marker.exists()) {
                String content = new String(readFileBytes(marker), StandardCharsets.UTF_8).trim();
                //noinspection ResultOfMethodCallIgnored
                marker.delete();
                int sep = content.indexOf('|');
                long crashTs = sep > 0 ? parseLongSafe(content.substring(0, sep), now) : now;
                String reason = sep >= 0 ? content.substring(sep + 1) : content;
                if (crashTs - launchStart <= 5_000L) {
                    prefs.edit().remove(KEY_LAUNCH_CLONE_ID).remove(KEY_LAUNCH_START_MS).apply();
                    return new EarlyExitInfo(cloneId, reason);
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && slot >= 0) {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    String targetProc = context.getPackageName() + ":p" + slot;
                    List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(context.getPackageName(), 0, 10);
                    if (exits != null) {
                        for (ApplicationExitInfo exit : exits) {
                            if (exit == null || !targetProc.equals(exit.getProcessName())) continue;
                            long exitTs = exit.getTimestamp();
                            if (exitTs >= launchStart && (exitTs - launchStart) <= 5_000L) {
                                int reasonCode = exit.getReason();
                                if (reasonCode == ApplicationExitInfo.REASON_CRASH
                                        || reasonCode == ApplicationExitInfo.REASON_CRASH_NATIVE
                                        || reasonCode == ApplicationExitInfo.REASON_ANR
                                        || reasonCode == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                                        || reasonCode == ApplicationExitInfo.REASON_SIGNALED) {
                                    prefs.edit().remove(KEY_LAUNCH_CLONE_ID).remove(KEY_LAUNCH_START_MS).apply();
                                    String desc = exit.getDescription();
                                    String fullReason = exitReasonName(reasonCode)
                                            + " (" + reasonCode + ", status=" + exit.getStatus()
                                            + ", proc=" + targetProc
                                            + ", pid=" + exit.getPid()
                                            + ", importance=" + exit.getImportance() + ")"
                                            + (desc != null && !desc.trim().isEmpty() ? ": " + desc.trim() : "");
                                    return new EarlyExitInfo(cloneId, fullReason);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static byte[] readFileBytes(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    private static long parseLongSafe(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static String safeMsg(String msg) {
        if (msg == null) return "";
        return msg.replace('\n', ' ').replace('\r', ' ').trim();
    }

    public static void i(String tag, String message) {
        try {
            try {
                Log.i(TAG, "[" + tag + "] " + message);
            } catch (Throwable ignored) {
            }
            append("I", tag, message);
        } catch (Throwable ignored) {
        }
    }

    public static void w(String tag, String message) {
        try {
            try {
                Log.w(TAG, "[" + tag + "] " + message);
            } catch (Throwable ignored) {
            }
            append("W", tag, message);
            SecurityMonitor.onLogWarning(tag, message);
        } catch (Throwable ignored) {
        }
    }

    public static void e(String tag, String message, Throwable t) {
        try {
            if (t != null) {
                logFileExceptionChainIfPresent(appContext, tag, t);
                logSdkExceptionIfPresent(tag, t);
            }
            String stack = t != null ? "\n" + formatThrowableChain(t) : "";
            String full = message + stack;
            try {
                Log.e(TAG, "[" + tag + "] " + message, t);
            } catch (Throwable ignored) {
            }
            append("E", tag, full);
            ErrorReporter.recordError(
                    appContext,
                    tag,
                    activeClonePackage,
                    activeSlot,
                    message,
                    t,
                    ErrorReporter.isCriticalCode(tag));
        } catch (Throwable ignored) {
        }
    }

    public static void diagFailure(String code, String strategy, String message, Throwable t) {
        diagFailureInternal(code, strategy, message, t, true);
    }

    public static void diagFailureSilent(String code, String strategy, String message, Throwable t) {
        diagFailureInternal(code, strategy, message, t, false);
    }

    private static void diagFailureInternal(
            String code, String strategy, String message, Throwable t, boolean reportToErrorReporter) {
        try {
            if (t != null) {
                logFileExceptionChainIfPresent(appContext, strategy, t);
                logSdkExceptionIfPresent(code + ":" + strategy, t);
            }
            String env = getDeviceEnvironmentSummary();
            String stack = t != null ? "\n" + formatThrowableChain(t) : "";
            String entry = "DIAG[" + code + "] strategy=" + strategy + " | " + env + " | " + message + stack;
            try {
                Log.e(TAG, entry, t);
            } catch (Throwable ignored) {
            }
            append("E", "DIAG", entry);
            if (reportToErrorReporter) {
                boolean openNow = !"PROVIDER_INIT".equals(code) && ErrorReporter.isCriticalCode(code);
                ErrorReporter.recordError(
                        appContext,
                        code,
                        activeClonePackage,
                        activeSlot,
                        "[" + strategy + "] " + message,
                        t,
                        openNow);
            } else if (appContext != null && SecurityMonitor.isDeepAuditEnabled(appContext)) {
                SecurityMonitor.recordMinorAnomaly(
                        appContext,
                        ErrorReporter.SEVERITY_WARN,
                        ErrorReporter.inferDefaultCategory(code),
                        code,
                        "[" + strategy + "] " + message,
                        t);
            }
        } catch (Throwable ignored) {
        }
    }

    private static final int STACK_HEAD_FRAMES = 45;
    private static final int STACK_TAIL_FRAMES = 25;
    private static final int MAX_COMPACTED_STACK_CHARS = 16 * 1024;

    public static String formatThrowableChain(Throwable t) {
        if (t == null) return "";
        try {
            StringBuilder out = new StringBuilder();
            Set<Throwable> visitedHeader = Collections.newSetFromMap(new IdentityHashMap<>());
            Throwable cur = t;
            int index = 0;
            while (cur != null && visitedHeader.add(cur) && index < 32) {
                String fullMsg = cur.getMessage();
                out.append("Cause #").append(index).append(": ")
                        .append(cur.getClass().getName())
                        .append(" | msg=").append(fullMsg != null ? fullMsg : "<null>");
                String path = extractPathFromMessage(fullMsg);
                if (path != null) {
                    out.append(" | failingPath=").append(path);
                }
                try {
                    if (cur instanceof ErrnoException) {
                        out.append(" | errno=").append(((ErrnoException) cur).errno);
                    }
                } catch (Throwable ignored) {
                }
                if (cur instanceof UndeclaredThrowableException) {
                    Throwable undeclared = ((UndeclaredThrowableException) cur).getUndeclaredThrowable();
                    if (undeclared != null) {
                        out.append(" | undeclared=").append(undeclared.getClass().getName())
                                .append(": ").append(undeclared.getMessage() != null ? undeclared.getMessage() : "<null>");
                    }
                }
                out.append('\n');
                Throwable[] suppressed = cur.getSuppressed();
                if (suppressed != null) {
                    for (Throwable sup : suppressed) {
                        if (sup != null) {
                            String supMsg = sup.getMessage();
                            out.append("  Suppressed: ").append(sup.getClass().getName())
                                    .append(" | msg=").append(supMsg != null ? supMsg : "<null>");
                            String supPath = extractPathFromMessage(supMsg);
                            if (supPath != null) {
                                out.append(" | failingPath=").append(supPath);
                            }
                            out.append('\n');
                        }
                    }
                }
                Throwable next = null;
                if (cur instanceof UndeclaredThrowableException) {
                    next = ((UndeclaredThrowableException) cur).getUndeclaredThrowable();
                }
                if (next == null || next == cur) {
                    next = cur.getCause();
                }
                cur = next;
                index++;
            }

            appendCompactedStackTrace(t, out);
            return out.toString().trim();
        } catch (Throwable ignored) {
            return String.valueOf(t);
        }
    }

    private static void appendCompactedStackTrace(Throwable root, StringBuilder out) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = root;
        int causeDepth = 0;
        while (cur != null && visited.add(cur) && causeDepth < 16 && out.length() < MAX_COMPACTED_STACK_CHARS) {
            if (causeDepth == 0) {
                out.append(cur).append('\n');
            } else {
                out.append("Caused by: ").append(cur).append('\n');
            }
            StackTraceElement[] frames = cur.getStackTrace();
            if (frames != null) {
                int len = frames.length;
                if (len <= STACK_HEAD_FRAMES + STACK_TAIL_FRAMES + 5) {
                    for (int i = 0; i < len && out.length() < MAX_COMPACTED_STACK_CHARS; i++) {
                        out.append("\tat ").append(frames[i]).append('\n');
                    }
                } else {
                    for (int i = 0; i < STACK_HEAD_FRAMES && out.length() < MAX_COMPACTED_STACK_CHARS; i++) {
                        out.append("\tat ").append(frames[i]).append('\n');
                    }
                    int omitted = len - STACK_HEAD_FRAMES - STACK_TAIL_FRAMES;
                    out.append("\t... [").append(omitted).append(" repeated/deep frames compacted] ...\n");
                    for (int i = len - STACK_TAIL_FRAMES; i < len && out.length() < MAX_COMPACTED_STACK_CHARS; i++) {
                        out.append("\tat ").append(frames[i]).append('\n');
                    }
                }
            }
            Throwable[] suppressed = cur.getSuppressed();
            if (suppressed != null) {
                for (Throwable sup : suppressed) {
                    if (sup != null && visited.add(sup) && out.length() < MAX_COMPACTED_STACK_CHARS) {
                        out.append("\tSuppressed: ").append(sup).append('\n');
                        StackTraceElement[] sf = sup.getStackTrace();
                        if (sf != null) {
                            int cap = Math.min(sf.length, 15);
                            for (int i = 0; i < cap; i++) {
                                out.append("\t\tat ").append(sf[i]).append('\n');
                            }
                            if (sf.length > cap) {
                                out.append("\t\t... [").append(sf.length - cap).append(" more]\n");
                            }
                        }
                    }
                }
            }
            Throwable next = null;
            if (cur instanceof UndeclaredThrowableException) {
                next = ((UndeclaredThrowableException) cur).getUndeclaredThrowable();
            }
            if (next == null || next == cur) {
                next = cur.getCause();
            }
            cur = next;
            causeDepth++;
        }
    }

    @SuppressLint("PrivateApi")
    public static String getDeviceEnvironmentSummary() {
        String miui = "";
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("get", String.class, String.class);
            miui = (String) get.invoke(null, "ro.miui.ui.version.name", "");
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        sb.append("API=").append(Build.VERSION.SDK_INT)
                .append(" MFR=").append(Build.MANUFACTURER)
                .append(" MODEL=").append(Build.MODEL)
                .append(" ABIS=").append(Arrays.toString(Build.SUPPORTED_ABIS))
                .append(" PROC=").append(currentProcessLabel);
        if (activeClonePackage != null && !activeClonePackage.isEmpty()) {
            sb.append(" CLONE=").append(activeClonePackage);
        }
        if (miui != null && !miui.isEmpty()) {
            sb.append(" MIUI=").append(miui);
        }
        sb.append(" FP=").append(Build.FINGERPRINT);
        return sb.toString();
    }

    public static String formatLine(String level, String procLabel, String clonePkg, String tag, String message) {
        SimpleDateFormat fmt = TIME_FORMAT.get();
        String ts = fmt != null ? fmt.format(new Date()) : "";
        String proc = (procLabel != null && !procLabel.isEmpty()) ? procLabel : "host";
        String pkgPart = (clonePkg != null && !clonePkg.isEmpty()) ? " {" + clonePkg + "}" : "";
        return ts + " " + level + "/" + proc + pkgPart + " [" + tag + "] " + message + "\n";
    }

    private static void ensureWriterStarted() {
        if (writerStarted) return;
        synchronized (SandboxLog.class) {
            if (writerStarted) return;
            Thread t = new Thread(() -> {
                List<String> batch = new ArrayList<>(32);
                while (true) {
                    try {
                        String first = ASYNC_QUEUE.poll(500, TimeUnit.MILLISECONDS);
                        if (first == null) continue;
                        batch.clear();
                        batch.add(first);
                        ASYNC_QUEUE.drainTo(batch, 63);
                        writeBatchToDisk(batch);
                    } catch (Throwable ignored) {
                    }
                }
            }, "CloneSpace-LogWriter");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            t.start();
            writerStarted = true;
        }
    }

    private static void append(String level, String tag, String message) {
        File target = logFile;
        if (target == null) return;
        String line = formatLine(level, ProcessUtils.getShortProcessLabel(), activeClonePackage, tag, message);
        boolean syncFlush = "E".equals(level) || "F".equals(level);
        if (syncFlush) {
            List<String> batch = new ArrayList<>(32);
            ASYNC_QUEUE.drainTo(batch);
            batch.add(line);
            writeBatchToDisk(batch);
            return;
        }
        ensureWriterStarted();
        if (!ASYNC_QUEUE.offer(line)) {
            ASYNC_QUEUE.poll();
            ASYNC_QUEUE.offer(line);
        }
    }

    private static void writeBatchToDisk(List<String> lines) {
        File target = logFile;
        if (target == null || lines == null || lines.isEmpty()) return;
        synchronized (LOCK) {
            try {
                if (target.exists() && target.length() > MAX_LOG_BYTES
                        && ProcessUtils.extractSandboxSlot(currentProcessLabel) < 0) {
                    trimOldLines(target);
                }
                try (FileOutputStream fos = new FileOutputStream(target, true)) {
                    for (int i = 0; i < lines.size(); i++) {
                        fos.write(lines.get(i).getBytes(StandardCharsets.UTF_8));
                    }
                    fos.flush();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    public static void flushAsyncLogs() {
        if (ASYNC_QUEUE.isEmpty()) return;
        List<String> batch = new ArrayList<>(64);
        ASYNC_QUEUE.drainTo(batch);
        writeBatchToDisk(batch);
    }

    private static void trimOldLines(File target) {
        try {
            List<String> lines = readLinesInternal(target);
            int start = Math.max(0, lines.size() / 2);
            try (FileOutputStream fos = new FileOutputStream(target, false)) {
                for (int i = start; i < lines.size(); i++) {
                    fos.write((lines.get(i) + "\n").getBytes(StandardCharsets.UTF_8));
                }
                fos.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    public static List<String> readAll() {
        flushAsyncLogs();
        File target = logFile;
        if (target == null || !target.exists()) {
            return new ArrayList<>();
        }
        synchronized (LOCK) {
            return readLinesInternal(target);
        }
    }

    public static String readAllAsText() {
        List<String> lines = readAll();
        StringBuilder sb = new StringBuilder();
        sb.append("=== ").append(getDeviceEnvironmentSummary()).append(" ===\n");
        if (lines.isEmpty()) {
            sb.append("No engine logs yet.\n");
            return sb.toString();
        }
        for (int i = Math.max(0, lines.size() - 500); i < lines.size(); i++) {
            sb.append(lines.get(i)).append('\n');
        }
        return sb.toString();
    }

    private static List<String> readLinesInternal(File target) {
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(target), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                lines.add(line);
            }
        } catch (Throwable ignored) {
        }
        return lines;
    }

    public static void removeCloneLogs(Context context, String cloneId, String packageName) {
        if (context != null) init(context);
        flushAsyncLogs();
        ErrorReporter.clearPendingStandardError(context != null ? context : appContext, cloneId);
        File marker = getCrashMarkerFile(context != null ? context : appContext, cloneId);
        if (marker != null && marker.exists()) {
            //noinspection ResultOfMethodCallIgnored
            marker.delete();
        }
        File target = logFile;
        if (target == null || !target.exists()) return;
        synchronized (LOCK) {
            try {
                List<String> lines = readLinesInternal(target);
                List<String> kept = new ArrayList<>(lines.size());
                String pkgToken = (packageName != null && !packageName.isEmpty()) ? "{" + packageName + "}" : null;
                for (String line : lines) {
                    if (cloneId != null && !cloneId.isEmpty() && line.contains(cloneId)) continue;
                    if (pkgToken != null && line.contains(pkgToken)) continue;
                    kept.add(line);
                }
                try (FileOutputStream fos = new FileOutputStream(target, false)) {
                    for (String k : kept) {
                        fos.write((k + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    fos.flush();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    public static void clear() {
        ASYNC_QUEUE.clear();
        File target = logFile;
        if (target == null) return;
        synchronized (LOCK) {
            try (FileOutputStream fos = new FileOutputStream(target, false)) {
                fos.write(new byte[0]);
                fos.flush();
            } catch (Throwable ignored) {
            }
        }
    }
}
