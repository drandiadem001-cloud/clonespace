package com.example.clonespace.engine;

import android.content.Context;
import android.os.Build;

import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.SafStorageHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Bridge to the native C/C++ virtualization engine (libclonespace.so):
 * - PLT/GOT POSIX I/O hook engine covering open/openat/stat/access/mkdir/unlink/rename/realpath/opendir/fopen/dlopen.
 * - Longest-prefix-first path redirection table mapping virtual /data/data/<pkg>, /data/user/0/<pkg>,
 *   isolated external storage/OBB directories, and virtual root su paths into the sandbox's private tree.
 * - Maintains a pure-Java rule builder and path-relocation helper for diagnostics and JVM unit tests.
 */
public final class NativeEngine {
    private static final String TAG = "NativeEngine";

    public static final class RedirectRule {
        public final String srcPrefix;
        public final String dstPrefix;

        public RedirectRule(String srcPrefix, String dstPrefix) {
            this.srcPrefix = trimTrailingSlashes(srcPrefix);
            this.dstPrefix = trimTrailingSlashes(dstPrefix);
        }
    }

    private static volatile boolean libraryAttempted = false;
    private static volatile boolean libraryLoaded = false;
    private static volatile String loadError = null;
    private static volatile boolean configuredForProcess = false;
    private static volatile int lastPatchedHookCount = 0;
    private static final List<RedirectRule> activeJavaRules = new ArrayList<>();

    private NativeEngine() {}

    public static boolean preloadLibrary() {
        if (libraryAttempted) {
            return libraryLoaded;
        }
        synchronized (NativeEngine.class) {
            if (libraryAttempted) {
                return libraryLoaded;
            }
            libraryAttempted = true;
            try {
                System.loadLibrary("clonespace");
                libraryLoaded = true;
                loadError = null;
                SandboxLog.i(TAG, "Loaded native virtualization library libclonespace.so");
            } catch (Throwable t) {
                libraryLoaded = false;
                loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
                SandboxLog.w(TAG, "Failed loading libclonespace.so: " + loadError);
            }
            return libraryLoaded;
        }
    }

    public static boolean isNativeLoaded() {
        return libraryLoaded;
    }

    public static String getLoadError() {
        return loadError;
    }

    public static boolean isConfigured() {
        return configuredForProcess;
    }

    public static int getLastPatchedHookCount() {
        return lastPatchedHookCount;
    }

    public static void configureForClone(
            Context hostContext,
            VirtualAppInfo info,
            ParsedApkManifest parsed,
            EngineFlags flags) {
        if (info == null || isNullOrEmpty(info.packageName)) return;
        preloadLibrary();

        List<RedirectRule> rules = buildRedirectRules(hostContext, info, parsed, flags);
        ensureRedirectTargetDirs(info);

        synchronized (NativeEngine.class) {
            activeJavaRules.clear();
            activeJavaRules.addAll(rules);
        }

        if (!libraryLoaded) {
            configuredForProcess = false;
            return;
        }

        try {
            String hostPkg = hostContext != null ? hostContext.getPackageName() : "";
            boolean rootActive = isRootEffective(hostContext, info, flags);
            nativeInit(Build.VERSION.SDK_INT, hostPkg, info.packageName);
            nativeSetNativeLibDir(info.nativeLibDir != null ? info.nativeLibDir : "");
            nativeSetRootEnabled(rootActive);
            nativeClearRedirectRules();
            for (RedirectRule r : rules) {
                nativeAddRedirectRule(r.srcPrefix, r.dstPrefix);
            }
            lastPatchedHookCount = nativeEnableIoRedirect(true);
            configuredForProcess = true;
            SandboxLog.i(TAG, "Native IO redirect active for " + info.packageName
                    + ": rules=" + nativeGetRedirectRuleCount()
                    + " hooks=" + nativeGetHookCount()
                    + " root=" + rootActive
                    + " libDir=" + info.nativeLibDir);
        } catch (Throwable t) {
            configuredForProcess = false;
            SandboxLog.w(TAG, "NativeEngine configuration failed: " + t.getMessage());
        }
    }

    private static boolean isRootEffective(Context hostContext, VirtualAppInfo info, EngineFlags flags) {
        if (flags == null || !flags.rootGate || hostContext == null || info == null || !info.rootEnabled) {
            return false;
        }
        try {
            if (!RootBridge.isMasterRootEnabled(hostContext)) {
                return false;
            }
            File suShim = RootBridge.getSuShimFile(hostContext);
            return suShim != null && suShim.exists();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static List<RedirectRule> buildRedirectRules(
            Context hostContext,
            VirtualAppInfo info,
            ParsedApkManifest parsed,
            EngineFlags flags) {
        List<RedirectRule> out = new ArrayList<>();
        if (info == null || isNullOrEmpty(info.packageName)) {
            return out;
        }
        String pkg = info.packageName;
        String nativeLibDir = trimTrailingSlashes(info.nativeLibDir);
        if (!isNullOrEmpty(nativeLibDir)) {
            addUniqueRule(out, "/data/data/" + pkg + "/lib", nativeLibDir);
            addUniqueRule(out, "/data/user/0/" + pkg + "/lib", nativeLibDir);
            addUniqueRule(out, "/data/user_de/0/" + pkg + "/lib", nativeLibDir);
            if (info.virtualUserId > 0) {
                addUniqueRule(out, "/data/user/" + info.virtualUserId + "/" + pkg + "/lib", nativeLibDir);
                addUniqueRule(out, "/data/user_de/" + info.virtualUserId + "/" + pkg + "/lib", nativeLibDir);
            }
        }

        String dataDir = trimTrailingSlashes(info.dataDir);
        if (!isNullOrEmpty(dataDir)) {
            addUniqueRule(out, "/data/data/" + pkg, dataDir);
            addUniqueRule(out, "/data/user/0/" + pkg, dataDir);
            addUniqueRule(out, "/data/user_de/0/" + pkg, dataDir);
            if (info.virtualUserId > 0) {
                addUniqueRule(out, "/data/user/" + info.virtualUserId + "/" + pkg, dataDir);
                addUniqueRule(out, "/data/user_de/" + info.virtualUserId + "/" + pkg, dataDir);
            }
            if (!info.sharedStorage) {
                addUniqueRule(out, "/storage/emulated/0/Android/data/" + pkg + "/files", dataDir + "/external_files");
                addUniqueRule(out, "/sdcard/Android/data/" + pkg + "/files", dataDir + "/external_files");
                addUniqueRule(out, "/storage/self/primary/Android/data/" + pkg + "/files", dataDir + "/external_files");
                addUniqueRule(out, "/mnt/sdcard/Android/data/" + pkg + "/files", dataDir + "/external_files");
                addUniqueRule(out, "/storage/emulated/0/Android/data/" + pkg + "/cache", dataDir + "/external_cache");
                addUniqueRule(out, "/sdcard/Android/data/" + pkg + "/cache", dataDir + "/external_cache");
                addUniqueRule(out, "/storage/self/primary/Android/data/" + pkg + "/cache", dataDir + "/external_cache");
                addUniqueRule(out, "/mnt/sdcard/Android/data/" + pkg + "/cache", dataDir + "/external_cache");
                addUniqueRule(out, "/storage/emulated/0/Android/data/" + pkg, dataDir + "/external_data");
                addUniqueRule(out, "/sdcard/Android/data/" + pkg, dataDir + "/external_data");
                addUniqueRule(out, "/storage/self/primary/Android/data/" + pkg, dataDir + "/external_data");
                addUniqueRule(out, "/mnt/sdcard/Android/data/" + pkg, dataDir + "/external_data");
                addUniqueRule(out, "/storage/emulated/0/Android/media/" + pkg, dataDir + "/external_media");
                addUniqueRule(out, "/sdcard/Android/media/" + pkg, dataDir + "/external_media");
                addUniqueRule(out, "/storage/self/primary/Android/media/" + pkg, dataDir + "/external_media");
                addUniqueRule(out, "/mnt/sdcard/Android/media/" + pkg, dataDir + "/external_media");

                addUniqueRule(out, "/storage/emulated/0/com.garena.msdk", dataDir + "/sdcard/com.garena.msdk");
                addUniqueRule(out, "/sdcard/com.garena.msdk", dataDir + "/sdcard/com.garena.msdk");
                addUniqueRule(out, "/storage/self/primary/com.garena.msdk", dataDir + "/sdcard/com.garena.msdk");
                addUniqueRule(out, "/mnt/sdcard/com.garena.msdk", dataDir + "/sdcard/com.garena.msdk");

                String[] sharedExtDirs = {
                        "Download", "Documents", "Pictures", "DCIM",
                        "Movies", "Music", "Alarms", "Notifications", "Ringtones", "Podcasts"
                };
                for (String dir : sharedExtDirs) {
                    String dst = dataDir + "/sdcard/" + dir;
                    addUniqueRule(out, "/storage/emulated/0/" + dir, dst);
                    addUniqueRule(out, "/sdcard/" + dir, dst);
                    addUniqueRule(out, "/storage/self/primary/" + dir, dst);
                    addUniqueRule(out, "/mnt/sdcard/" + dir, dst);
                }

                String obbDir = trimTrailingSlashes(info.obbDir);
                if (!isNullOrEmpty(obbDir)) {
                    addUniqueRule(out, "/storage/emulated/0/Android/obb/" + pkg, obbDir);
                    addUniqueRule(out, "/sdcard/Android/obb/" + pkg, obbDir);
                    addUniqueRule(out, "/storage/self/primary/Android/obb/" + pkg, obbDir);
                    addUniqueRule(out, "/mnt/sdcard/Android/obb/" + pkg, obbDir);
                }
            }
        }

        if (isRootEffective(hostContext, info, flags)) {
            try {
                File suShim = RootBridge.getSuShimFile(hostContext);
                if (suShim != null && suShim.exists()) {
                    String suPath = suShim.getAbsolutePath();
                    addUniqueRule(out, "/system/bin/su", suPath);
                    addUniqueRule(out, "/system/xbin/su", suPath);
                    addUniqueRule(out, "/sbin/su", suPath);
                    addUniqueRule(out, "/vendor/bin/su", suPath);
                    addUniqueRule(out, "/su/bin/su", suPath);
                }
            } catch (Throwable ignored) {
            }
        }

        Collections.sort(out, new Comparator<RedirectRule>() {
            @Override
            public int compare(RedirectRule a, RedirectRule b) {
                return Integer.compare(b.srcPrefix.length(), a.srcPrefix.length());
            }
        });
        return out;
    }

    /**
     * Pure-Java path relocation helper mirroring native cs_io_relocate_path semantics.
     */
    public static String relocatePath(String path, List<RedirectRule> rules) {
        if (path == null || path.isEmpty() || path.charAt(0) != '/' || rules == null || rules.isEmpty()) {
            return path;
        }
        for (RedirectRule r : rules) {
            if (r == null || r.srcPrefix.isEmpty() || r.dstPrefix.isEmpty()) continue;
            if (path.startsWith(r.srcPrefix)) {
                int len = r.srcPrefix.length();
                if (path.length() == len || path.charAt(len) == '/') {
                    return r.dstPrefix + path.substring(len);
                }
            }
        }
        return path;
    }

    public static String relocateActivePath(String path) {
        if (libraryLoaded && configuredForProcess) {
            try {
                return nativeRelocatePath(path);
            } catch (Throwable ignored) {
            }
        }
        synchronized (NativeEngine.class) {
            return relocatePath(path, activeJavaRules);
        }
    }

    private static boolean isNullOrEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static void addUniqueRule(List<RedirectRule> out, String src, String dst) {
        String cleanSrc = trimTrailingSlashes(src);
        String cleanDst = trimTrailingSlashes(dst);
        if (isNullOrEmpty(cleanSrc) || isNullOrEmpty(cleanDst) || cleanSrc.equals(cleanDst)) {
            return;
        }
        for (RedirectRule existing : out) {
            if (cleanSrc.equals(existing.srcPrefix)) {
                return;
            }
        }
        out.add(new RedirectRule(cleanSrc, cleanDst));
    }

    private static String trimTrailingSlashes(String path) {
        if (path == null) return "";
        int len = path.length();
        while (len > 1 && path.charAt(len - 1) == '/') {
            len--;
        }
        return path.substring(0, len);
    }

    private static void ensureRedirectTargetDirs(VirtualAppInfo info) {
        if (info == null || isNullOrEmpty(info.dataDir)) return;
        try {
            VirtualAppRepository.ensureSandboxSubdirs(new File(info.dataDir), info.packageName);
            if (!isNullOrEmpty(info.obbDir)) {
                File obb = new File(info.obbDir);
                if (!obb.exists()) obb.mkdirs();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void initFaultMonitor(String crashLogPath, String procLabel, String clonePkg) {
        if (!preloadLibrary() || crashLogPath == null || crashLogPath.isEmpty()) return;
        try {
            nativeInitFaultMonitor(
                    crashLogPath,
                    procLabel != null ? procLabel : "host",
                    clonePkg != null && !clonePkg.isEmpty() ? clonePkg : "-");
        } catch (Throwable ignored) {
        }
    }

    public static String drainNativeFaults() {
        if (!libraryLoaded) return "";
        try {
            String drained = nativeDrainFaults();
            return drained != null ? drained : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static int getRedirectRuleCountSafe() {
        if (!libraryLoaded) return activeJavaRules.size();
        try {
            return nativeGetRedirectRuleCount();
        } catch (Throwable ignored) {
            return activeJavaRules.size();
        }
    }

    private static native void nativeInit(int apiLevel, String hostPkg, String clonePkg);
    private static native void nativeSetNativeLibDir(String nativeLibDir);
    private static native void nativeSetRootEnabled(boolean enabled);
    private static native void nativeClearRedirectRules();
    private static native void nativeAddRedirectRule(String srcPrefix, String dstPrefix);
    private static native int nativeEnableIoRedirect(boolean hookLoadedLibs);
    private static native String nativeRelocatePath(String path);
    private static native int nativeGetHookCount();
    private static native int nativeGetRedirectRuleCount();
    private static native void nativeInitFaultMonitor(String crashLogPath, String procLabel, String clonePkg);
    private static native String nativeDrainFaults();
}
