package com.example.clonespace.log;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.os.Build;

import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.engine.hook.ProxyInvocationUtils;
import com.example.clonespace.ui.ErrorReportActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilenameFilter;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Cross-process global error recorder and launcher for the unified ErrorReportActivity.
 * - Synchronously or asynchronously persists structured records into <filesDir>/errors_<proc>.log
 *   (and picks up native errors_native_<proc>.log written async-signal-safely by fault_monitor.cpp).
 * - Enforces global zero-duplicate error storage across all time and processes until cleared,
 *   incrementing repeatCount in place when an identical signature re-occurs.
 * - Enforces single-dismissal semantics so pressing X in ErrorReportActivity never immediately
 *   triggers or uncovers another error window.
 */
public final class ErrorReporter {
    public static final int MAX_CLIPBOARD_BYTES = 400 * 1024;
    private static final int MAX_PER_PROC_FILE_BYTES = 384 * 1024;
    private static final long OPEN_COOLDOWN_MS = 2000L;
    private static final long DISMISS_SUPPRESS_MS = 3500L;

    public static final String SEVERITY_CRITICAL = "CRITICAL";
    public static final String SEVERITY_ERROR = "ERROR";
    public static final String SEVERITY_WARN = "WARN";
    public static final String SEVERITY_AUDIT = "AUDIT";

    public static final String ACTION_ERRORS_UPDATED = "com.example.clonespace.ACTION_ERRORS_UPDATED";

    private static final String ENTRY_BEGIN = "<<<CLONESPACE_ERROR_V1";
    private static final String ENTRY_SEP = "---";
    private static final String ENTRY_END = ">>>END_ERROR_V1";
    private static final String FILE_PREFIX = "errors_";
    private static final String FILE_SUFFIX = ".log";
    private static final String SEEN_TS_FILE = "errors_seen_ts.txt";
    private static final String DISMISS_TS_FILE = "errors_dismiss_ts.txt";
    private static final String LAST_OPEN_FILE = "error_report_last_open.txt";
    private static final String ERRORS_BUILD_FILE = "errors_app_build.txt";
    private static final String PENDING_COMPAT_PREFIX = "pending_compat_";

    private static final Pattern HEX_HASH_PAT = Pattern.compile("@[0-9a-fA-F]{4,}");
    private static final Pattern PID_PAT = Pattern.compile("\\b(pid|uid|tid|exitPid|id)=\\d+");
    private static final Pattern THREAD_PAT = Pattern.compile("\\bthread=[^|\\n]+");
    private static final Pattern ELAPSED_PAT = Pattern.compile("\\b(elapsedMs|ts)=\\d+");
    private static final Pattern TIMESTAMP_PAT = Pattern.compile("\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,3})?");
    private static final Pattern HEAP_PAT = Pattern.compile("\\bheap=\\S+");
    private static final Pattern HASH_NUM_PAT = Pattern.compile("#\\d+");

    private static final Object WRITE_LOCK = new Object();
    private static final ThreadLocal<Boolean> IN_REPORTER = new ThreadLocal<>();

    private static final Object ASYNC_QUEUE_LOCK = new Object();
    private static final Map<String, PendingAsyncRecord> PENDING_ASYNC = new LinkedHashMap<>();
    private static volatile boolean asyncFlushScheduled = false;
    private static final ExecutorService ASYNC_WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CloneSpace-ErrWriter");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private static final class PendingAsyncRecord {
        final Context appCtx;
        ErrorEntry entry;

        PendingAsyncRecord(Context appCtx, ErrorEntry entry) {
            this.appCtx = appCtx;
            this.entry = entry;
        }
    }

    public static final class ErrorSummary {
        public final int total;
        public final int critical;

        public ErrorSummary(int total, int critical) {
            this.total = total;
            this.critical = critical;
        }
    }

    private ErrorReporter() {}

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    public static final class ErrorEntry {
        public final long timestampMs;
        public final long lastTimestampMs;
        public final String formattedTime;
        public final String process;
        public final String clonePkg;
        public final String slot;
        public final String code;
        public final String severity;
        public final String category;
        public final int repeatCount;
        public final String diagnostics;
        public final String body;

        public ErrorEntry(
                long timestampMs,
                String formattedTime,
                String process,
                String clonePkg,
                String slot,
                String code,
                String body) {
            this(timestampMs, timestampMs, formattedTime, process, clonePkg, slot, code,
                    inferDefaultSeverity(code), inferDefaultCategory(code), 1, "", body);
        }

        public ErrorEntry(
                long timestampMs,
                long lastTimestampMs,
                String formattedTime,
                String process,
                String clonePkg,
                String slot,
                String code,
                String severity,
                String category,
                int repeatCount,
                String diagnostics,
                String body) {
            this.timestampMs = timestampMs;
            this.lastTimestampMs = lastTimestampMs > 0 ? lastTimestampMs : timestampMs;
            this.formattedTime = formattedTime != null ? formattedTime : "";
            this.process = process != null ? process : "main";
            this.clonePkg = clonePkg != null ? clonePkg : "-";
            this.slot = slot != null ? slot : "-";
            this.code = code != null ? code : "ERROR";
            this.severity = !isEmpty(severity) ? severity : inferDefaultSeverity(this.code);
            this.category = !isEmpty(category) ? category : inferDefaultCategory(this.code);
            this.repeatCount = Math.max(1, repeatCount);
            this.diagnostics = diagnostics != null ? diagnostics : "";
            this.body = body != null ? body : "";
        }

        public long effectiveSortTimestamp() {
            return Math.max(timestampMs, lastTimestampMs);
        }

        public String headerLine() {
            String cloneDisplay = (clonePkg == null || clonePkg.isEmpty() || "-".equals(clonePkg))
                    ? "-"
                    : clonePkg + ((slot != null && !slot.isEmpty() && !"-".equals(slot)) ? " (" + slot + ")" : "");
            StringBuilder sb = new StringBuilder();
            sb.append(formattedTime)
                    .append(" | ").append(severity)
                    .append(" | ").append(category)
                    .append(" | ").append(process)
                    .append(" | ").append(cloneDisplay)
                    .append(" | ").append(code);
            if (repeatCount > 1) {
                sb.append(" (x").append(repeatCount).append(')');
            }
            return sb.toString();
        }

        public ErrorEntry withIncrementedRepeat(long newTs, String newDiagnostics) {
            return withAddedRepeats(1, newTs, newDiagnostics);
        }

        public ErrorEntry withAddedRepeats(int delta, long newTs, String newDiagnostics) {
            String mergedDiag = !isEmpty(newDiagnostics) ? newDiagnostics : diagnostics;
            long earliest = timestampMs;
            if (newTs > 0L && (earliest <= 0L)) earliest = newTs;
            return new ErrorEntry(
                    earliest,
                    Math.max(lastTimestampMs, newTs),
                    formattedTime,
                    process,
                    clonePkg,
                    slot,
                    code,
                    severity,
                    category,
                    repeatCount + Math.max(1, delta),
                    mergedDiag,
                    body);
        }
    }

    public static String inferDefaultSeverity(String code) {
        if (code == null) return SEVERITY_ERROR;
        String upper = code.toUpperCase(Locale.US);
        if (upper.contains("CRASH") || upper.contains("FATAL") || upper.contains("ANR")
                || upper.contains("DEX_MISSING") || upper.contains("NO_STUB")
                || upper.contains("ABI") || upper.contains("EARLY_EXIT")) {
            return SEVERITY_CRITICAL;
        }
        if (upper.contains("WARN") || upper.contains("TIMEOUT") || upper.contains("FILE_IO")
                || upper.contains("HOOK") || upper.contains("MEMORY") || upper.contains("CONSOLE")) {
            return SEVERITY_WARN;
        }
        return SEVERITY_ERROR;
    }

    public static String inferDefaultCategory(String code) {
        if (code == null) return "RUNTIME";
        String upper = code.toUpperCase(Locale.US);
        if (upper.contains("NATIVE")) return "NATIVE";
        if (upper.contains("ANR") || upper.contains("FREEZE") || upper.contains("STALL")) return "ANR_WATCHDOG";
        if (upper.contains("HOOK") || upper.contains("HIDDEN_API")) return "HOOK_AUDIT";
        if (upper.contains("GMS") || upper.contains("BINDER") || upper.contains("IPC")) return "BINDER_IPC";
        if (upper.contains("FILE") || upper.contains("IO") || upper.contains("SAF")) return "FILE_IO";
        if (upper.contains("WEB") || upper.contains("LOGIN") || upper.contains("SSL") || upper.contains("HTTP")) return "WEBVIEW";
        if (upper.contains("MEM") || upper.contains("OOM")) return "MEMORY";
        if (upper.contains("SYSTEM_ERR")) return "SYSTEM_ERR";
        if (upper.contains("PROVIDER") || upper.contains("APP_INIT") || upper.contains("RES")) return "LIFECYCLE";
        if (upper.contains("CRASH") || upper.contains("EARLY_EXIT")) return "CRASH";
        return "RUNTIME";
    }

    public static void setReporterSuspendedForThread(boolean suspended) {
        if (suspended) {
            IN_REPORTER.set(Boolean.TRUE);
        } else {
            IN_REPORTER.remove();
        }
    }

    public static boolean isReporterActiveOnThread() {
        return Boolean.TRUE.equals(IN_REPORTER.get());
    }

    public static boolean shouldIgnoreError(String code, String message, Throwable t) {
        if ("PERM_DENIED".equalsIgnoreCase(code)
                || "PERMISSION_DENIED".equalsIgnoreCase(code)
                || "USER_CANCEL".equalsIgnoreCase(code)
                || "CANCELLED".equalsIgnoreCase(code)
                || "CANCELED".equalsIgnoreCase(code)) {
            return true;
        }

        String lowerMsg = message != null ? message.toLowerCase(Locale.US) : "";
        if (lowerMsg.contains("user canceled")
                || lowerMsg.contains("user cancelled")
                || lowerMsg.contains("canceled by user")
                || lowerMsg.contains("cancelled by user")
                || lowerMsg.contains("gmsstatus=12501")
                || lowerMsg.contains("status=12501")
                || lowerMsg.contains("code=12501")
                || lowerMsg.contains("miuimultiwindowutils")
                || lowerMsg.contains("/data/misc/profiles/")) {
            return true;
        }

        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof CancellationException) {
                return true;
            }
            String m = cur.getMessage() != null ? cur.getMessage().toLowerCase(Locale.US) : "";
            if (m.contains("user canceled")
                    || m.contains("user cancelled")
                    || m.contains("canceled by user")
                    || m.contains("cancelled by user")
                    || m.contains("status code: 12501")
                    || m.contains("12501:")
                    || m.contains("miuimultiwindowutils")
                    || m.contains("/data/misc/profiles/")) {
                return true;
            }
            Throwable next = ProxyInvocationUtils.unwrapUndeclared(cur);
            if (next != null && next != cur) {
                cur = next;
                continue;
            }
            cur = cur.getCause();
        }
        return false;
    }

    public static boolean isCriticalCode(String code) {
        return SEVERITY_CRITICAL.equals(inferDefaultSeverity(code));
    }

    public static boolean recordError(
            Context context,
            String code,
            String clonePkg,
            int slot,
            String message,
            Throwable t,
            boolean openImmediately) {
        return recordDetailedError(
                context,
                inferDefaultSeverity(code),
                inferDefaultCategory(code),
                code,
                clonePkg,
                slot,
                message,
                null,
                t,
                openImmediately);
    }

    public static void recordAsyncDetailedError(
            Context context,
            String severity,
            String category,
            String code,
            String clonePkg,
            int slot,
            String message,
            String diagnostics,
            Throwable t) {
        if (context == null || Boolean.TRUE.equals(IN_REPORTER.get())) {
            return;
        }
        if (shouldIgnoreError(code, message, t)) {
            return;
        }
        try {
            Context appCtx = context.getApplicationContext();
            final Context ctx = appCtx != null ? appCtx : context;
            ErrorEntry entry = buildEntry(ctx, severity, category, code, clonePkg, slot, message, diagnostics, t);
            if (entry == null) return;
            String key = computeDedupKey(entry);
            synchronized (ASYNC_QUEUE_LOCK) {
                PendingAsyncRecord existing = PENDING_ASYNC.get(key);
                if (existing != null) {
                    existing.entry = existing.entry.withAddedRepeats(1, entry.effectiveSortTimestamp(), entry.diagnostics);
                } else {
                    if (PENDING_ASYNC.size() >= 256) {
                        String oldestKey = PENDING_ASYNC.keySet().iterator().next();
                        PENDING_ASYNC.remove(oldestKey);
                    }
                    PENDING_ASYNC.put(key, new PendingAsyncRecord(ctx, entry));
                }
                if (!asyncFlushScheduled) {
                    asyncFlushScheduled = true;
                    ASYNC_WRITER.execute(ErrorReporter::drainPendingAsyncBatch);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void drainPendingAsyncBatch() {
        while (true) {
            List<PendingAsyncRecord> batch;
            synchronized (ASYNC_QUEUE_LOCK) {
                if (PENDING_ASYNC.isEmpty()) {
                    asyncFlushScheduled = false;
                    return;
                }
                batch = new ArrayList<>(PENDING_ASYNC.values());
                PENDING_ASYNC.clear();
            }
            IN_REPORTER.set(Boolean.TRUE);
            try {
                for (PendingAsyncRecord item : batch) {
                    if (item == null || item.appCtx == null || item.entry == null) continue;
                    File filesDir = item.appCtx.getFilesDir();
                    if (filesDir == null) continue;
                    if (!filesDir.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        filesDir.mkdirs();
                    }
                    File outFile = new File(filesDir,
                            FILE_PREFIX + sanitizeProcSuffix(item.appCtx, item.entry.process) + FILE_SUFFIX);
                    writeEntrySyncWithDedup(outFile, item.entry);
                    notifyErrorObservers(item.appCtx, item.entry);
                }
            } catch (Throwable ignored) {
            } finally {
                IN_REPORTER.remove();
            }
        }
    }

    private static ErrorEntry buildEntry(
            Context ctx,
            String severity,
            String category,
            String code,
            String clonePkg,
            int slot,
            String message,
            String diagnostics,
            Throwable t) {
        long now = System.currentTimeMillis();
        String formattedTime = formatTimeMs(now);
        String procLabel = resolveProcessLabel(ctx);
        String safeClone = !isEmpty(clonePkg) ? clonePkg : "-";
        String safeSlot = slot >= 0 ? (":p" + slot) : "-";
        String safeCode = !isEmpty(code) ? code.trim() : "ERROR";
        String safeSeverity = !isEmpty(severity) ? severity.trim() : inferDefaultSeverity(safeCode);
        String safeCategory = !isEmpty(category) ? category.trim() : inferDefaultCategory(safeCode);
        String safeDiag = !isEmpty(diagnostics) ? diagnostics.trim() : buildCompactRuntimeDiagnostics();

        StringBuilder body = new StringBuilder();
        if (!isEmpty(message)) {
            body.append(message.trim());
        }
        if (t != null) {
            if (body.length() > 0) body.append('\n');
            body.append(SandboxLog.formatThrowableChain(t));
        }
        if (body.length() == 0) {
            body.append(safeCode);
        }

        return new ErrorEntry(
                now, now, formattedTime, procLabel, safeClone, safeSlot, safeCode,
                safeSeverity, safeCategory, 1, safeDiag, body.toString());
    }

    public static boolean recordDetailedError(
            Context context,
            String severity,
            String category,
            String code,
            String clonePkg,
            int slot,
            String message,
            String diagnostics,
            Throwable t,
            boolean openImmediately) {
        if (context == null || Boolean.TRUE.equals(IN_REPORTER.get())) {
            return false;
        }
        if (shouldIgnoreError(code, message, t)) {
            return false;
        }
        IN_REPORTER.set(Boolean.TRUE);
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return false;
            if (!filesDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                filesDir.mkdirs();
            }

            ErrorEntry entry = buildEntry(ctx, severity, category, code, clonePkg, slot, message, diagnostics, t);
            File outFile = new File(filesDir, FILE_PREFIX + sanitizeProcSuffix(ctx, entry.process) + FILE_SUFFIX);
            writeEntrySyncWithDedup(outFile, entry);

            notifyErrorObservers(ctx, entry);

            if (openImmediately && SEVERITY_CRITICAL.equals(entry.severity)) {
                openReportIfAllowed(ctx);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            IN_REPORTER.remove();
        }
    }

    private static void notifyErrorObservers(Context ctx, ErrorEntry entry) {
        try {
            if (ErrorReportActivity.isShowingInForeground()) {
                Intent update = new Intent(ACTION_ERRORS_UPDATED);
                update.setPackage(ctx.getPackageName());
                ctx.sendBroadcast(update);
            }
        } catch (Throwable ignored) {
        }
        try {
            SecurityMonitor.onErrorRecorded(ctx, entry);
        } catch (Throwable ignored) {
        }
    }

    private static String buildCompactRuntimeDiagnostics() {
        try {
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
            long maxMb = Math.max(1L, rt.maxMemory() / (1024L * 1024L));
            Thread cur = Thread.currentThread();
            return "thread=" + cur.getName() + "(" + cur.getId() + ")"
                    + " heap=" + usedMb + "/" + maxMb + "MB"
                    + " activeThreads=" + Thread.activeCount();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void savePendingStandardError(
            Context context,
            String cloneId,
            String clonePkg,
            int slot,
            String code,
            String message,
            Throwable t) {
        if (context == null || isEmpty(cloneId) || Boolean.TRUE.equals(IN_REPORTER.get())) {
            return;
        }
        IN_REPORTER.set(Boolean.TRUE);
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;
            long now = System.currentTimeMillis();
            String formattedTime = formatTimeMs(now);
            String procLabel = resolveProcessLabel(ctx);
            StringBuilder body = new StringBuilder();
            body.append("[STANDARD profile failure before COMPAT retry]\n");
            if (!isEmpty(message)) body.append(message.trim());
            if (t != null) {
                if (body.length() > 0) body.append('\n');
                body.append(SandboxLog.formatThrowableChain(t));
            }
            String safeCode = !isEmpty(code) ? code : "CLONE_CRASH";
            ErrorEntry entry = new ErrorEntry(
                    now, now, formattedTime, procLabel,
                    !isEmpty(clonePkg) ? clonePkg : "-",
                    slot >= 0 ? (":p" + slot) : "-",
                    safeCode,
                    SEVERITY_CRITICAL,
                    inferDefaultCategory(safeCode),
                    1,
                    buildCompactRuntimeDiagnostics(),
                    body.toString());
            File pendingFile = getPendingCompatFile(filesDir, cloneId);
            writeEntrySyncWithDedup(pendingFile, entry);
        } catch (Throwable ignored) {
        } finally {
            IN_REPORTER.remove();
        }
    }

    public static boolean flushPendingStandardErrorIfPresent(
            Context context,
            String cloneId,
            boolean alsoOpenReport) {
        if (context == null || isEmpty(cloneId) || Boolean.TRUE.equals(IN_REPORTER.get())) {
            return false;
        }
        IN_REPORTER.set(Boolean.TRUE);
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return false;
            File pendingFile = getPendingCompatFile(filesDir, cloneId);
            if (!pendingFile.exists()) return false;

            List<ErrorEntry> pending = parseEntriesFromText(readUtf8(pendingFile));
            //noinspection ResultOfMethodCallIgnored
            pendingFile.delete();
            if (pending.isEmpty()) return false;

            File outFile = new File(filesDir, FILE_PREFIX + sanitizeProcSuffix(ctx, resolveProcessLabel(ctx)) + FILE_SUFFIX);
            for (ErrorEntry e : pending) {
                writeEntrySyncWithDedup(outFile, e);
            }
            if (alsoOpenReport) {
                openReportIfAllowed(ctx);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            IN_REPORTER.remove();
        }
    }

    public static void clearPendingStandardError(Context context, String cloneId) {
        if (context == null || isEmpty(cloneId)) return;
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;
            File pendingFile = getPendingCompatFile(filesDir, cloneId);
            if (pendingFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                pendingFile.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static File getPendingCompatFile(File filesDir, String cloneId) {
        return new File(filesDir, PENDING_COMPAT_PREFIX + cloneId.replaceAll("[^a-zA-Z0-9._-]", "_") + ".log");
    }

    public static void openReportIfAllowed(Context context) {
        if (context == null) return;
        try {
            if (ErrorReportActivity.isShowingInForeground()) {
                Intent refresh = new Intent(ACTION_ERRORS_UPDATED);
                refresh.setPackage(context.getPackageName());
                context.sendBroadcast(refresh);
                return;
            }
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;

            long now = System.currentTimeMillis();
            synchronized (WRITE_LOCK) {
                long lastDismiss = parseLongSafe(readUtf8(new File(filesDir, DISMISS_TS_FILE)), 0L);
                if (now - lastDismiss < DISMISS_SUPPRESS_MS) {
                    return;
                }
                File lockFile = new File(filesDir, LAST_OPEN_FILE);
                long lastOpen = parseLongSafe(readUtf8(lockFile), 0L);
                if (now - lastOpen < OPEN_COOLDOWN_MS) {
                    return;
                }
                writeUtf8Sync(lockFile, String.valueOf(now), false);
            }

            launchSingleReportActivity(ctx);
        } catch (Throwable ignored) {
        }
    }

    public static void openReportForce(Context context) {
        if (context == null) return;
        try {
            launchSingleReportActivity(context);
        } catch (Throwable ignored) {
        }
    }

    private static void launchSingleReportActivity(Context ctx) {
        Intent intent = new Intent(ctx, ErrorReportActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        ctx.startActivity(intent);
    }

    public static String getStoreStamp(Context context) {
        if (context == null) return "";
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null || !filesDir.exists()) return "empty";
            File[] files = filesDir.listFiles((dir, name) ->
                    name != null && name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX));
            if (files == null || files.length == 0) return "0";
            Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
            StringBuilder sb = new StringBuilder();
            for (File f : files) {
                if (f != null && f.isFile()) {
                    sb.append(f.getName()).append(':')
                            .append(f.length()).append(':')
                            .append(f.lastModified()).append(';');
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static ErrorSummary readSummary(Context context) {
        List<ErrorEntry> entries = readAllErrorsSorted(context);
        int critical = 0;
        for (int i = 0; i < entries.size(); i++) {
            if (SEVERITY_CRITICAL.equals(entries.get(i).severity)) {
                critical++;
            }
        }
        return new ErrorSummary(entries.size(), critical);
    }

    public static List<ErrorEntry> readAllErrorsSorted(Context context) {
        if (context == null) return new ArrayList<>();
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null || !filesDir.exists()) return new ArrayList<>();
            File[] files = filesDir.listFiles(new FilenameFilter() {
                @Override
                public boolean accept(File dir, String name) {
                    return name != null && name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX);
                }
            });
            if (files == null || files.length == 0) return new ArrayList<>();

            List<ErrorEntry> all = new ArrayList<>();
            for (File f : files) {
                if (f != null && f.isFile()) {
                    all.addAll(parseEntriesFromText(readUtf8(f)));
                }
            }
            return deduplicateAndMerge(all);
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    public static List<ErrorEntry> deduplicateAndMerge(List<ErrorEntry> entries) {
        if (entries == null || entries.isEmpty()) return new ArrayList<>();
        Map<String, ErrorEntry> merged = new LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            ErrorEntry e = entries.get(i);
            if (e == null) continue;
            String key = computeDedupKey(e);
            ErrorEntry existing = merged.get(key);
            if (existing == null) {
                merged.put(key, e);
            } else {
                long minTs;
                String earliestTime;
                if (existing.timestampMs > 0L && (e.timestampMs <= 0L || existing.timestampMs <= e.timestampMs)) {
                    minTs = existing.timestampMs;
                    earliestTime = !isEmpty(existing.formattedTime) ? existing.formattedTime : e.formattedTime;
                } else {
                    minTs = e.timestampMs;
                    earliestTime = !isEmpty(e.formattedTime) ? e.formattedTime : existing.formattedTime;
                }
                long maxLastTs = Math.max(existing.effectiveSortTimestamp(), e.effectiveSortTimestamp());
                int totalRepeat = Math.max(1, existing.repeatCount) + Math.max(1, e.repeatCount);
                String diag = e.effectiveSortTimestamp() >= existing.effectiveSortTimestamp()
                        ? (!isEmpty(e.diagnostics) ? e.diagnostics : existing.diagnostics)
                        : (!isEmpty(existing.diagnostics) ? existing.diagnostics : e.diagnostics);
                String body = existing.body.length() >= e.body.length() ? existing.body : e.body;
                String slot = !"-".equals(existing.slot) ? existing.slot : e.slot;
                String proc = existing.process;
                if (!existing.process.equals(e.process) && !isEmpty(e.process) && !diag.contains(e.process)) {
                    diag = isEmpty(diag) ? ("procs=" + existing.process + "," + e.process) : (diag + " | alsoProc=" + e.process);
                }
                merged.put(key, new ErrorEntry(
                        minTs,
                        maxLastTs,
                        earliestTime,
                        proc,
                        existing.clonePkg,
                        slot,
                        existing.code,
                        existing.severity,
                        existing.category,
                        totalRepeat,
                        diag,
                        body));
            }
        }
        List<ErrorEntry> result = new ArrayList<>(merged.values());
        sortEntriesNewestFirst(result);
        return result;
    }

    public static void sortEntriesNewestFirst(List<ErrorEntry> entries) {
        if (entries == null || entries.size() <= 1) return;
        Collections.sort(entries, (a, b) -> Long.compare(b.effectiveSortTimestamp(), a.effectiveSortTimestamp()));
    }

    public static int getUnseenCount(Context context) {
        List<ErrorEntry> all = readAllErrorsSorted(context);
        if (all.isEmpty()) return 0;
        long seenTs = getLastSeenTimestamp(context);
        int unseen = 0;
        for (ErrorEntry e : all) {
            if (e.effectiveSortTimestamp() > seenTs) {
                unseen++;
            }
        }
        return unseen;
    }

    public static boolean hasUnseenErrors(Context context) {
        return getUnseenCount(context) > 0;
    }

    public static boolean shouldAutoOpenReport(Context context) {
        if (context == null) return false;
        if (wasRecentlyDismissed(context)) return false;
        List<ErrorEntry> all = readAllErrorsSorted(context);
        if (all.isEmpty()) return false;
        long seenTs = getLastSeenTimestamp(context);
        for (ErrorEntry e : all) {
            if (e.effectiveSortTimestamp() > seenTs && SEVERITY_CRITICAL.equals(e.severity)) {
                return true;
            }
        }
        return false;
    }

    public static boolean wasRecentlyDismissed(Context context) {
        if (context == null) return false;
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return false;
            long lastDismiss = parseLongSafe(readUtf8(new File(filesDir, DISMISS_TS_FILE)), 0L);
            return lastDismiss > 0L && (System.currentTimeMillis() - lastDismiss) < DISMISS_SUPPRESS_MS;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void dismissReport(Context context) {
        if (context == null) return;
        markAllSeen(context);
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;
            synchronized (WRITE_LOCK) {
                writeUtf8Sync(new File(filesDir, DISMISS_TS_FILE),
                        String.valueOf(System.currentTimeMillis()), false);
            }
            SecurityMonitor.cancelLiveNotification(ctx);
        } catch (Throwable ignored) {
        }
    }

    public static void markAllSeen(Context context) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;
            long maxTs = System.currentTimeMillis();
            List<ErrorEntry> all = readAllErrorsSorted(ctx);
            for (ErrorEntry e : all) {
                if (e.effectiveSortTimestamp() > maxTs) {
                    maxTs = e.effectiveSortTimestamp();
                }
            }
            synchronized (WRITE_LOCK) {
                writeUtf8Sync(new File(filesDir, SEEN_TS_FILE), String.valueOf(maxTs + 1000L), false);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void clearAllErrors(Context context) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null || !filesDir.exists()) return;
            synchronized (WRITE_LOCK) {
                clearAllErrorFilesLocked(filesDir);
            }
            SecurityMonitor.cancelLiveNotification(ctx);
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    public static void clearOldErrorsIfApkUpdated(Context context) {
        if (context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return;
            if (!filesDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                filesDir.mkdirs();
            }
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi == null) return;
            long verCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? pi.getLongVersionCode() : pi.versionCode;
            String currentBuildStamp = verCode + ":" + pi.lastUpdateTime;

            synchronized (WRITE_LOCK) {
                File buildFile = new File(filesDir, ERRORS_BUILD_FILE);
                String recordedStamp = readUtf8(buildFile).trim();
                if (!currentBuildStamp.equals(recordedStamp)) {
                    clearAllErrorFilesLocked(filesDir);
                    writeUtf8Sync(buildFile, currentBuildStamp, false);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void clearAllErrorFilesLocked(File filesDir) {
        File[] files = filesDir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f == null || !f.isFile()) continue;
                String name = f.getName();
                if ((name.startsWith(FILE_PREFIX) && name.endsWith(FILE_SUFFIX))
                        || (name.startsWith(PENDING_COMPAT_PREFIX) && name.endsWith(".log"))
                        || SEEN_TS_FILE.equals(name)
                        || DISMISS_TS_FILE.equals(name)
                        || LAST_OPEN_FILE.equals(name)) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    private static long getLastSeenTimestamp(Context context) {
        if (context == null) return 0L;
        try {
            Context appCtx = context.getApplicationContext();
            Context ctx = appCtx != null ? appCtx : context;
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) return 0L;
            return parseLongSafe(readUtf8(new File(filesDir, SEEN_TS_FILE)), 0L);
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    public static String buildClipboardHeader(Context context) {
        String verName = "unknown";
        long verCode = 0L;
        if (context != null) {
            try {
                PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                if (pi != null) {
                    if (pi.versionName != null) verName = pi.versionName;
                    verCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? pi.getLongVersionCode() : pi.versionCode;
                }
            } catch (Throwable ignored) {
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("CloneSpace Security & Microscopic Error Report\n");
        sb.append("Host: ").append(verName).append(" (").append(verCode).append(")\n");
        sb.append("API: ").append(Build.VERSION.SDK_INT).append(" (Android ").append(Build.VERSION.RELEASE).append(")\n");
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("ABIs: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        sb.append("ROM Fingerprint: ").append(Build.FINGERPRINT).append('\n');
        sb.append("========================================\n\n");
        return sb.toString();
    }

    public static String buildFullMicroscopicReport(Context context, List<ErrorEntry> entries, int maxBytes) {
        StringBuilder header = new StringBuilder();
        header.append(buildClipboardHeader(context));
        if (context != null) {
            try {
                String inspect = SecurityMonitor.buildSystemInspectReport(context);
                if (!isEmpty(inspect)) {
                    header.append(inspect).append("\n========================================\n\n");
                }
            } catch (Throwable ignored) {
            }
        }
        return formatForClipboard(header.toString(), entries, maxBytes);
    }

    public static String formatForClipboard(String header, List<ErrorEntry> sortedNewestFirst, int maxBytes) {
        StringBuilder out = new StringBuilder();
        if (header != null) {
            out.append(header);
        }
        int limit = maxBytes > 0 ? maxBytes : MAX_CLIPBOARD_BYTES;
        if (sortedNewestFirst != null) {
            int idx = 1;
            for (ErrorEntry e : sortedNewestFirst) {
                StringBuilder block = new StringBuilder();
                block.append("#").append(idx++).append(" | ").append(e.headerLine()).append('\n');
                if (!isEmpty(e.diagnostics)) {
                    block.append("[Diagnostics] ").append(e.diagnostics).append('\n');
                }
                if (e.lastTimestampMs > e.timestampMs && e.repeatCount > 1) {
                    block.append("[Window] ").append(formatTimeMs(e.timestampMs))
                            .append(" -> ").append(formatTimeMs(e.lastTimestampMs)).append('\n');
                }
                block.append(e.body).append("\n----------------------------------------\n\n");
                String blockStr = block.toString();
                if (out.toString().getBytes(StandardCharsets.UTF_8).length
                        + blockStr.getBytes(StandardCharsets.UTF_8).length > limit) {
                    String truncNote = "[Truncated at " + (limit / 1024) + " KB]\n";
                    if (out.toString().getBytes(StandardCharsets.UTF_8).length
                            + truncNote.getBytes(StandardCharsets.UTF_8).length <= limit) {
                        out.append(truncNote);
                    }
                    break;
                }
                out.append(blockStr);
            }
        }
        byte[] raw = out.toString().getBytes(StandardCharsets.UTF_8);
        if (raw.length <= limit) {
            return out.toString();
        }
        return truncateUtf8(out.toString(), limit);
    }

    public static boolean copyToClipboardSafely(Context context, String label, String text) {
        if (context == null || text == null) return false;
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return false;
        int[] caps = {MAX_CLIPBOARD_BYTES, 180 * 1024, 80 * 1024, 32 * 1024};
        for (int cap : caps) {
            try {
                String payload = truncateUtf8(text, cap);
                cm.setPrimaryClip(ClipData.newPlainText(label, payload));
                return true;
            } catch (Throwable ignored) {
                // Retry at a smaller Binder IPC transaction size if OEM rejects large clipboard payload
            }
        }
        return false;
    }

    public static File exportReportToFile(Context context, String fullReport) {
        if (context == null || fullReport == null) return null;
        try {
            File outDir = new File(context.getFilesDir(), "exported_reports");
            if (!outDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                outDir.mkdirs();
            }
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            File outFile = new File(outDir, "clonespace_report_" + stamp + ".txt");
            writeUtf8Sync(outFile, fullReport, false);
            return outFile;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String truncateUtf8(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return text;
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    public static String serializeEntry(ErrorEntry e) {
        String safeBody = (e.body != null ? e.body : "")
                .replace(ENTRY_BEGIN, "<ERR_BEGIN>")
                .replace(ENTRY_END, "<ERR_END>");
        return ENTRY_BEGIN + "\n"
                + "ts=" + e.timestampMs + "\n"
                + "last_ts=" + e.lastTimestampMs + "\n"
                + "time=" + sanitizeHeaderVal(e.formattedTime) + "\n"
                + "proc=" + sanitizeHeaderVal(e.process) + "\n"
                + "clone=" + sanitizeHeaderVal(e.clonePkg) + "\n"
                + "slot=" + sanitizeHeaderVal(e.slot) + "\n"
                + "code=" + sanitizeHeaderVal(e.code) + "\n"
                + "sev=" + sanitizeHeaderVal(e.severity) + "\n"
                + "cat=" + sanitizeHeaderVal(e.category) + "\n"
                + "cnt=" + Math.max(1, e.repeatCount) + "\n"
                + "diag=" + sanitizeHeaderVal(e.diagnostics) + "\n"
                + ENTRY_SEP + "\n"
                + safeBody + "\n"
                + ENTRY_END + "\n";
    }

    public static List<ErrorEntry> parseEntriesFromText(String raw) {
        List<ErrorEntry> result = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return result;

        int pos = 0;
        while (pos < raw.length()) {
            int begin = raw.indexOf(ENTRY_BEGIN, pos);
            if (begin < 0) break;
            int headerStart = begin + ENTRY_BEGIN.length();
            int end = raw.indexOf(ENTRY_END, headerStart);
            if (end < 0) {
                end = raw.length();
            }
            String chunk = raw.substring(headerStart, end);
            ErrorEntry parsed = parseSingleChunk(chunk);
            if (parsed != null) {
                result.add(parsed);
            }
            pos = end + ENTRY_END.length();
        }
        return result;
    }

    private static ErrorEntry parseSingleChunk(String chunk) {
        if (chunk == null) return null;
        int sepIdx = chunk.indexOf("\n" + ENTRY_SEP + "\n");
        String headerPart;
        String bodyPart;
        if (sepIdx >= 0) {
            headerPart = chunk.substring(0, sepIdx);
            bodyPart = chunk.substring(sepIdx + ENTRY_SEP.length() + 2).trim();
        } else {
            headerPart = chunk;
            bodyPart = "";
        }

        long ts = 0L;
        long lastTs = 0L;
        String time = "";
        String proc = "main";
        String clone = "-";
        String slot = "-";
        String code = "ERROR";
        String sev = "";
        String cat = "";
        int cnt = 1;
        String diag = "";

        for (String line : headerPart.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            int eq = trimmed.indexOf('=');
            if (eq <= 0) continue;
            String k = trimmed.substring(0, eq);
            String v = trimmed.substring(eq + 1);
            switch (k) {
                case "ts": ts = parseLongSafe(v, 0L); break;
                case "last_ts": lastTs = parseLongSafe(v, 0L); break;
                case "time": time = v; break;
                case "proc": proc = v; break;
                case "clone": clone = v; break;
                case "slot": slot = v; break;
                case "code": code = v; break;
                case "sev": sev = v; break;
                case "cat": cat = v; break;
                case "cnt": cnt = (int) Math.max(1L, parseLongSafe(v, 1L)); break;
                case "diag": diag = v; break;
                default: break;
            }
        }
        if (ts <= 0L && bodyPart.isEmpty()) return null;
        // Native C++ fault handler writes numeric epoch ms in time= when strftime isn't async-safe
        if (isDigitsOnly(time) && ts > 0L) {
            time = formatTimeMs(ts);
        }
        if (lastTs <= 0L) lastTs = ts;
        return new ErrorEntry(ts, lastTs, time, proc, clone, slot, code, sev, cat, cnt, diag, bodyPart);
    }

    private static boolean isDigitsOnly(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String formatTimeMs(long ms) {
        if (ms <= 0L) return "";
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date(ms));
    }

    public static String computeDedupKey(ErrorEntry e) {
        if (e == null) return "";
        return (e.severity != null ? e.severity : "")
                + "|" + (e.category != null ? e.category : "")
                + "|" + (e.code != null ? e.code : "")
                + "|" + (e.clonePkg != null ? e.clonePkg : "-")
                + "|" + normalizeBodySignature(e.body);
    }

    private static boolean isSameDeduplicationSignature(ErrorEntry prev, ErrorEntry next) {
        if (prev == null || next == null) return false;
        return computeDedupKey(prev).equals(computeDedupKey(next));
    }

    public static String normalizeBodySignature(String body) {
        if (body == null) return "";
        String[] lines = body.split("\n");
        StringBuilder sig = new StringBuilder();
        int count = 0;
        for (String l : lines) {
            String t = l.trim();
            if (t.isEmpty()) continue;
            t = HEX_HASH_PAT.matcher(t).replaceAll("@H");
            t = PID_PAT.matcher(t).replaceAll("$1=*");
            t = THREAD_PAT.matcher(t).replaceAll("thread=*");
            t = ELAPSED_PAT.matcher(t).replaceAll("$1=*");
            t = TIMESTAMP_PAT.matcher(t).replaceAll("<T>");
            t = HEAP_PAT.matcher(t).replaceAll("heap=*");
            t = HASH_NUM_PAT.matcher(t).replaceAll("#N");
            sig.append(t).append('\n');
            if (++count >= 6) break;
        }
        return sig.toString();
    }

    private static void writeEntrySyncWithDedup(File outFile, ErrorEntry entry) {
        if (outFile == null || entry == null) return;
        synchronized (WRITE_LOCK) {
            try {
                File parent = outFile.getParentFile();
                if (parent != null && !parent.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                if (!outFile.exists()) {
                    writeUtf8Sync(outFile, serializeEntry(entry), false);
                    return;
                }
                FileLock lock = null;
                try (RandomAccessFile raf = new RandomAccessFile(outFile, "rw");
                     FileChannel channel = raf.getChannel()) {
                    try {
                        lock = channel.lock();
                    } catch (Throwable ignored) {
                    }
                    String raw = readUtf8(outFile);
                    List<ErrorEntry> existing = parseEntriesFromText(raw);
                    String newKey = computeDedupKey(entry);
                    int matchIdx = -1;
                    for (int i = existing.size() - 1; i >= 0; i--) {
                        if (computeDedupKey(existing.get(i)).equals(newKey)) {
                            matchIdx = i;
                            break;
                        }
                    }
                    if (matchIdx >= 0) {
                        ErrorEntry matched = existing.get(matchIdx);
                        existing.set(matchIdx, matched.withAddedRepeats(
                                entry.repeatCount,
                                entry.effectiveSortTimestamp(),
                                entry.diagnostics));
                    } else {
                        existing.add(entry);
                    }
                    boolean overSize = outFile.length() > MAX_PER_PROC_FILE_BYTES && existing.size() > 8;
                    int keepFrom = overSize ? Math.max(0, existing.size() / 3) : 0;
                    StringBuilder rebuilt = new StringBuilder();
                    for (int i = keepFrom; i < existing.size(); i++) {
                        rebuilt.append(serializeEntry(existing.get(i)));
                    }
                    byte[] bytes = rebuilt.toString().getBytes(StandardCharsets.UTF_8);
                    channel.truncate(0);
                    channel.position(0);
                    java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(bytes);
                    while (bb.hasRemaining()) {
                        channel.write(bb);
                    }
                    channel.force(true);
                } finally {
                    if (lock != null && lock.isValid()) {
                        try {
                            lock.release();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
                try {
                    writeUtf8Sync(outFile, serializeEntry(entry), true);
                } catch (Throwable ignored2) {
                }
            }
        }
    }

    private static void writeUtf8Sync(File file, String content, boolean append) {
        try (FileOutputStream fos = new FileOutputStream(file, append)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    private static String readUtf8(File file) {
        if (file == null || !file.exists()) return "";
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String resolveProcessLabel(Context context) {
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

    private static String sanitizeProcSuffix(Context context, String procLabel) {
        int slot = ProcessUtils.extractSandboxSlot(ProcessUtils.getCurrentProcessName(context));
        if (slot >= 0) {
            return "p" + slot;
        }
        if ("main".equals(procLabel) || "host".equals(procLabel)) {
            return "main";
        }
        String sanitized = procLabel.replaceAll("[^a-zA-Z0-9._-]", "");
        return sanitized.isEmpty() ? "main" : sanitized;
    }

    private static String sanitizeHeaderVal(String val) {
        if (val == null) return "";
        return val.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static long parseLongSafe(String s, long fallback) {
        if (s == null || s.trim().isEmpty()) return fallback;
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }
}
