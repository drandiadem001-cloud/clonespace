package com.example.clonespace.engine;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;

import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.PermissionProxyActivity;
import com.example.clonespace.perm.SafStorageHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Validates and launches a cloned app exclusively inside CloneSpace's :p0..:p9 stub processes:
 * - Fast launch path: zero APK ZIP re-parse or SHA hashing when files exist and importTimestamp > 0.
 * - Non-blocking same-second concurrent launch dispatch across isolated :p0..:p9 slots.
 * - Cross-clone launching helper (prepareCrossCloneStubIntent) so one clone can open another.
 */
public final class VirtualLauncher {
    private static final String TAG = "VirtualLauncher";
    private static final String PREFS_NAME = "clonespace_prefs";
    private static final String KEY_BATTERY_OPT_PROMPTED = "battery_opt_prompted";
    private static final String PKG_FREE_FIRE = "com.dts.freefireth";
    private static final String PKG_FREE_FIRE_MAX = "com.dts.freefiremax";
    private static final ExecutorService LAUNCH_EXECUTOR = Executors.newCachedThreadPool();
    private static volatile Handler mainHandler;

    private VirtualLauncher() {}

    private static Handler getMainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    public static final class LaunchResult {
        public final boolean launched;
        public final String errorReason;

        public LaunchResult(boolean launched, String errorReason) {
            this.launched = launched;
            this.errorReason = errorReason;
        }
    }

    public static boolean isFreeFirePackage(String packageName) {
        return PKG_FREE_FIRE.equals(packageName) || PKG_FREE_FIRE_MAX.equals(packageName);
    }

    public static boolean needsBackgroundRepair(VirtualAppInfo info) {
        if (info == null || info.importTimestamp <= 0) return true;
        File baseApk = info.baseApkPath != null ? new File(info.baseApkPath) : null;
        if (baseApk == null || !baseApk.exists() || baseApk.length() <= 0) return true;
        if (info.splitApkPaths != null) {
            for (String s : info.splitApkPaths) {
                File sf = new File(s);
                if (!sf.exists() || sf.length() <= 0) return true;
            }
        }
        File dataDir = info.dataDir != null ? new File(info.dataDir) : null;
        if (dataDir == null || !dataDir.exists()) return true;
        File libDir = info.nativeLibDir != null ? new File(info.nativeLibDir) : null;
        if (libDir == null || !libDir.exists()) return true;
        if (info.primaryAbi != null && !info.primaryAbi.isEmpty()) {
            String[] libs = libDir.list();
            if (libs == null || libs.length == 0) return true;
        }
        return false;
    }

    public static LaunchResult launch(Context context, VirtualAppInfo info) {
        if (info == null) {
            return new LaunchResult(false, "DEX_MISSING");
        }
        if (ApkImporter.isProtectedPlatformPackage(info.packageName)) {
            SandboxLog.w(TAG, "Refused to launch protected platform package in virtual space: " + info.packageName);
            return new LaunchResult(false, "PROTECTED_PLATFORM_APP: " + info.packageName);
        }
        long tapTimeMs = SystemClock.elapsedRealtime();

        SandboxLog.setActiveCloneContext(info.cloneId, info.packageName, info.processSlot);
        SandboxLog.logHistoricalExitReasonsAtLaunch(context, info.packageName, info.processSlot);

        // 1. Fast file existence + importTimestamp check; repair only when missing
        String repairError = verifyOrRepairInstallState(context, info);
        if (repairError != null) {
            SandboxLog.diagFailure(repairError, "VirtualLauncher.verifyInstallState",
                    "Missing/invalid sandbox files for " + info.packageName, null);
            return new LaunchResult(false, repairError);
        }

        // 2. Enforce read-only APK rule for Android 14 (keep lib & data dirs writable)
        ApkImporter.markReadOnly(new File(info.baseApkPath));
        for (String split : info.splitApkPaths) {
            ApkImporter.markReadOnly(new File(split));
        }

        // 3. Use cached launchActivity on VirtualAppInfo if present & safe; repair stale/blocked fallbacks
        VirtualAppRepository repo = VirtualAppRepository.getInstance(context);
        ParsedApkManifest[] manifestHolder = new ParsedApkManifest[1];
        String launchCls = resolveLaunchActivityWithRepair(context, info, repo, manifestHolder);
        ParsedApkManifest cachedManifest = manifestHolder[0];
        if (launchCls == null || launchCls.isEmpty()) {
            SandboxLog.diagFailure("NO_STUB", "VirtualLauncher.resolveLaunch",
                    "No launchable activity in " + info.packageName, null);
            return new LaunchResult(false, "NO_STUB");
        }

        // 4. Bind & reserve process slot (:p0..:p9) atomically
        repo.ensureValidProcessSlot(context, info);

        // 5. Free Fire first-launch sequential permission prompt (preserved)
        if (isFreeFirePackage(info.packageName) && !info.permissionsPrompted) {
            try {
                Intent proxy = new Intent(context, PermissionProxyActivity.class);
                proxy.putExtra(PermissionProxyActivity.EXTRA_MODE, PermissionProxyActivity.MODE_FREEFIRE_PRELAUNCH);
                proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_ID, info.cloneId);
                proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_PKG, info.packageName);
                proxy.putExtra(PermissionProxyActivity.EXTRA_SLOT, info.processSlot);
                proxy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(proxy);
                return new LaunchResult(true, null);
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Free Fire prelaunch proxy failed; launching directly: " + t.getMessage());
                info.permissionsPrompted = true;
                repo.updateClone(info);
            }
        }

        return launchNow(context, info, cachedManifest, launchCls, tapTimeMs);
    }

    private static String resolveLaunchActivityWithRepair(
            Context context,
            VirtualAppInfo info,
            VirtualAppRepository repo,
            ParsedApkManifest[] outManifest) {
        String launchCls = info.launchActivity;
        boolean wasBlocked = ParsedApkManifest.isBlockedFallbackLauncher(launchCls);
        if (launchCls != null && !launchCls.isEmpty() && !wasBlocked) {
            return launchCls;
        }
        ParsedApkManifest cachedManifest = ParsedApkManifest.loadCachedOrParse(context, info);
        String resolved = ParsedApkManifest.resolveInstalledLaunchActivity(
                context, info.packageName, cachedManifest.activityMap);
        if (resolved != null && !resolved.isEmpty()) {
            launchCls = resolved;
        } else {
            launchCls = cachedManifest.launchActivity;
        }
        if ((launchCls == null || launchCls.isEmpty()
                || ParsedApkManifest.isBlockedFallbackLauncher(launchCls))
                && info.baseApkPath != null) {
            cachedManifest = ParsedApkManifest.parse(context, info.baseApkPath, info.splitApkPaths, info);
            File cacheFile = ParsedApkManifest.getCacheFile(context, info);
            long stamp = info.importTimestamp > 0 ? info.importTimestamp : info.createdAt;
            if (cacheFile != null && cachedManifest.packageInfo != null) {
                cachedManifest.saveToCache(cacheFile, stamp);
            }
            String reparsedHost = ParsedApkManifest.resolveInstalledLaunchActivity(
                    context, info.packageName, cachedManifest.activityMap);
            launchCls = (reparsedHost != null && !reparsedHost.isEmpty())
                    ? reparsedHost : cachedManifest.launchActivity;
        }
        if (launchCls != null && !launchCls.isEmpty()
                && !ParsedApkManifest.isBlockedFallbackLauncher(launchCls)) {
            info.launchActivity = launchCls;
            if (wasBlocked && EngineFlags.PROFILE_COMPAT.equals(info.engineProfile)) {
                info.engineProfile = EngineFlags.PROFILE_STANDARD;
            }
            if (repo != null) {
                repo.updateClone(info);
            }
        }
        if (outManifest != null && outManifest.length > 0) {
            outManifest[0] = cachedManifest;
        }
        return launchCls;
    }

    public static void launchAfterPrelaunch(Context context, String cloneId) {
        if (context == null || cloneId == null || cloneId.isEmpty()) return;
        VirtualAppRepository repo = VirtualAppRepository.getInstance(context);
        VirtualAppInfo info = repo.getCloneById(cloneId);
        if (info == null || ApkImporter.isProtectedPlatformPackage(info.packageName)) return;
        info.permissionsPrompted = true;
        repo.updateClone(info);

        ParsedApkManifest[] manifestHolder = new ParsedApkManifest[1];
        String launchCls = resolveLaunchActivityWithRepair(context, info, repo, manifestHolder);
        ParsedApkManifest cached = manifestHolder[0];
        if (launchCls == null || launchCls.isEmpty()) {
            SandboxLog.diagFailure("NO_STUB", "VirtualLauncher.launchAfterPrelaunch",
                    "No launchable activity in " + info.packageName, null);
            return;
        }
        launchNow(context, info, cached, launchCls, SystemClock.elapsedRealtime());
    }

    public static VirtualAppInfo findCrossCloneTargetForIntent(
            Context hostContext,
            VirtualAppInfo currentInfo,
            Intent intent,
            boolean sdkIntercept) {
        if (hostContext == null || currentInfo == null || intent == null) return null;
        VirtualAppRepository repo = VirtualAppRepository.getInstance(hostContext);
        List<VirtualAppInfo> all = repo.getAllClones();
        if (all == null || all.isEmpty()) return null;

        String compPkg = intent.getComponent() != null ? intent.getComponent().getPackageName() : null;
        String intentPkg = intent.getPackage();
        VirtualAppInfo explicit = VirtualAppRepository.findCrossCloneTarget(
                all,
                currentInfo.packageName,
                intentPkg,
                compPkg,
                hostContext.getPackageName(),
                com.example.clonespace.engine.hook.PackageManagerHook.NATIVE_SSO_PACKAGES,
                sdkIntercept);
        if (explicit != null) {
            return explicit;
        }
        if ((compPkg != null && !compPkg.isEmpty()) || (intentPkg != null && !intentPkg.isEmpty())) {
            return null;
        }
        String scheme = intent.getScheme();
        if (scheme == null || "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)
                || "content".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme)
                || "mailto".equalsIgnoreCase(scheme) || "tel".equalsIgnoreCase(scheme)
                || "sms".equalsIgnoreCase(scheme) || "smsto".equalsIgnoreCase(scheme)
                || "geo".equalsIgnoreCase(scheme) || "market".equalsIgnoreCase(scheme)) {
            return null;
        }
        for (VirtualAppInfo candidate : all) {
            if (candidate == null || candidate.packageName == null) continue;
            if (candidate.packageName.equals(currentInfo.packageName)) continue;
            ParsedApkManifest m = ParsedApkManifest.loadCachedOrParse(hostContext, candidate);
            if (m != null && m.resolveActivityForIntent(intent) != null) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Wraps an Intent originating from one cloned app (or host) targeting another cloned app
     * into its own isolated :pN stub slot without colliding with the caller's process slot.
     */
    public static Intent prepareCrossCloneStubIntent(
            Context hostContext,
            VirtualAppInfo targetClone,
            Intent outboundIntent,
            int excludeSlot) {
        if (hostContext == null || targetClone == null || outboundIntent == null) return null;
        VirtualAppRepository repo = VirtualAppRepository.getInstance(hostContext);
        if (targetClone.dataDir != null && new File(targetClone.dataDir).exists()) {
            VirtualAppRepository.ensureSandboxSubdirs(new File(targetClone.dataDir), targetClone.packageName);
        }
        precreateCloneExternalPaths(targetClone);
        if (targetClone.baseApkPath != null) {
            ApkImporter.markReadOnly(new File(targetClone.baseApkPath));
        }
        repo.ensureValidProcessSlotExcluding(hostContext, targetClone, excludeSlot);

        ParsedApkManifest manifest = ParsedApkManifest.loadCachedOrParse(hostContext, targetClone);
        String targetClass = outboundIntent.getComponent() != null
                ? outboundIntent.getComponent().getClassName()
                : null;
        if (targetClass == null || targetClass.isEmpty() || !manifest.activityMap.containsKey(targetClass)) {
            String resolved = manifest.resolveActivityForIntent(outboundIntent);
            if (resolved != null && !resolved.isEmpty()) {
                targetClass = resolved;
            } else if (!ParsedApkManifest.isBlockedFallbackLauncher(targetClone.launchActivity)) {
                targetClass = targetClone.launchActivity;
            } else {
                targetClass = null;
            }
        }
        if (targetClass == null || targetClass.isEmpty()
                || ParsedApkManifest.isBlockedFallbackLauncher(targetClass)) {
            String hostResolved = ParsedApkManifest.resolveInstalledLaunchActivity(
                    hostContext, targetClone.packageName, manifest.activityMap);
            targetClass = (hostResolved != null && !hostResolved.isEmpty())
                    ? hostResolved : manifest.launchActivity;
        }
        if (targetClass == null || targetClass.isEmpty()) {
            return null;
        }

        Intent realCopy = StubRouter.stripInternalStubExtras(new Intent(outboundIntent));
        realCopy.setComponent(new ComponentName(targetClone.packageName, targetClass));
        ActivityInfo targetActivityInfo = manifest.activityMap.get(targetClass);

        Intent stubIntent = StubRouter.wrapActivityIntent(hostContext, targetClone, realCopy, targetActivityInfo);
        stubIntent.setData(StubRouter.buildCloneTaskUri(targetClone.cloneId));
        stubIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        SandboxLog.markLaunchStarted(hostContext, targetClone.cloneId, targetClone.processSlot);
        return stubIntent;
    }

    private static LaunchResult launchNow(
            Context context,
            VirtualAppInfo info,
            ParsedApkManifest cachedManifestOpt,
            String launchCls,
            long tapTimeMs) {
        info.launchCount = info.launchCount + 1;
        info.lastLaunchedAt = System.currentTimeMillis();
        final int launchNum = info.launchCount;

        SandboxLog.logLaunchPhase(info.cloneId, launchNum, "tap",
                SystemClock.elapsedRealtime() - tapTimeMs, "pkg=" + info.packageName + " slot=:p" + info.processSlot);

        precreateCloneExternalPaths(info);
        if (isFreeFirePackage(info.packageName) && SafStorageHelper.hasPersistedGarenaTreeUri(context, info)) {
            final Context syncCtx = context.getApplicationContext() != null
                    ? context.getApplicationContext() : context;
            LAUNCH_EXECUTOR.execute(() -> SafStorageHelper.syncGarenaTreeWithSandbox(syncCtx, info, null));
        }

        // If this clone already has a live task window in its own :pN slot, bring it directly to front!
        if (VirtualProcessTracker.bringLiveCloneTaskToFront(context, info)) {
            VirtualAppRepository.getInstance(context).updateClone(info);
            SandboxLog.logLaunchPhase(info.cloneId, launchNum, "resumeLiveTask",
                    SystemClock.elapsedRealtime() - tapTimeMs,
                    "pkg=" + info.packageName + " slot=:p" + info.processSlot);
            return new LaunchResult(true, null);
        }

        Intent realIntent = new Intent(Intent.ACTION_MAIN);
        realIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        realIntent.setComponent(new ComponentName(info.packageName, launchCls));
        realIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        ActivityInfo targetActivityInfo = null;
        if (cachedManifestOpt != null) {
            targetActivityInfo = cachedManifestOpt.activityMap.get(launchCls);
        } else if (info.manifestCachePath != null && !info.manifestCachePath.isEmpty()) {
            ParsedApkManifest fastCached = ParsedApkManifest.loadCachedOrParse(context, info);
            targetActivityInfo = fastCached.activityMap.get(launchCls);
        }
        final ActivityInfo resolvedActivityInfo = targetActivityInfo;

        long tKill = SystemClock.elapsedRealtime();
        boolean running = VirtualProcessTracker.isSlotRunning(context, info.processSlot);
        boolean dirty = VirtualProcessTracker.isSlotDirty(context, info.processSlot);
        boolean needsKillWait = running && dirty
                && !VirtualProcessTracker.isSlotHostingForegroundActivity(context, info.processSlot)
                && !VirtualProcessTracker.hasLiveCloneTask(context, info);

        if (needsKillWait) {
            // Try immediate zero-wait slot reassignment first so same-second parallel launches never stall
            if (VirtualAppRepository.getInstance(context).tryReassignToCleanSlotIfBusy(context, info)) {
                needsKillWait = false;
                running = false;
            }
        }

        if (needsKillWait && Looper.myLooper() == Looper.getMainLooper()) {
            // Offload kill-and-wait onto background executor so main UI stays responsive for parallel taps
            final Context appCtx = context.getApplicationContext() != null ? context.getApplicationContext() : context;
            final int slotToKill = info.processSlot;
            VirtualAppRepository.getInstance(context).updateClone(info);
            LAUNCH_EXECUTOR.execute(() -> {
                SandboxLog.i(TAG, "Async killing dirty sandbox process :p" + slotToKill
                        + " before LAUNCH #" + launchNum);
                VirtualProcessTracker.killSlotAndWait(appCtx, slotToKill, 1500L);
                SandboxLog.logLaunchPhase(info.cloneId, launchNum, "processKillWait",
                        SystemClock.elapsedRealtime() - tapTimeMs,
                        "dt=" + (SystemClock.elapsedRealtime() - tKill) + "ms async=true");
                getMainHandler().post(() -> startPreparedStub(context, info, realIntent, resolvedActivityInfo, launchNum, tapTimeMs));
            });
            return new LaunchResult(true, null);
        }

        if (needsKillWait) {
            SandboxLog.i(TAG, "Killing dirty non-foreground sandbox process :p" + info.processSlot
                    + " before LAUNCH #" + launchNum);
            VirtualProcessTracker.killSlotAndWait(context, info.processSlot, 1500L);
        }
        SandboxLog.logLaunchPhase(info.cloneId, launchNum, "processKillWait",
                SystemClock.elapsedRealtime() - tapTimeMs,
                "dt=" + (SystemClock.elapsedRealtime() - tKill) + "ms running=" + running + " dirty=" + dirty);

        return startPreparedStub(context, info, realIntent, resolvedActivityInfo, launchNum, tapTimeMs);
    }

    private static LaunchResult startPreparedStub(
            Context context,
            VirtualAppInfo info,
            Intent realIntent,
            ActivityInfo targetActivityInfo,
            int launchNum,
            long tapTimeMs) {
        Intent stubIntent = StubRouter.wrapActivityIntent(context, info, realIntent, targetActivityInfo);
        stubIntent.setData(StubRouter.buildCloneTaskUri(info.cloneId));
        stubIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        stubIntent.putExtra(StubRouter.EXTRA_LAUNCH_NUM, launchNum);
        stubIntent.putExtra(StubRouter.EXTRA_TAP_TIME_MS, tapTimeMs);

        try {
            VirtualAppRepository.getInstance(context).updateClone(info);
            SandboxLog.markLaunchStarted(context, info.cloneId, info.processSlot);
            SandboxLog.logLaunchPhase(info.cloneId, launchNum, "processStart",
                    SystemClock.elapsedRealtime() - tapTimeMs,
                    "stub=" + (stubIntent.getComponent() != null ? stubIntent.getComponent().getShortClassName() : ""));
            context.startActivity(stubIntent);
            maybePromptIgnoreBatteryOptimizationsOnce(context, info.packageName);
            return new LaunchResult(true, null);
        } catch (Throwable t) {
            SandboxLog.diagFailure("NO_STUB", "VirtualLauncher.startActivity", info.cloneId, t);
            return new LaunchResult(false, "NO_STUB");
        }
    }

    public static void precreateCloneExternalPaths(VirtualAppInfo info) {
        if (info == null || info.packageName == null || info.packageName.isEmpty()) return;
        if (info.dataDir != null && !info.dataDir.isEmpty()) {
            VirtualAppRepository.ensureSandboxSubdirs(new File(info.dataDir));
        }
        List<File> roots = new ArrayList<>();
        try {
            File envRoot = Environment.getExternalStorageDirectory();
            if (envRoot != null) roots.add(envRoot);
        } catch (Throwable ignored) {
        }
        File emulatedZero = new File("/storage/emulated/0");
        boolean hasZero = false;
        for (File r : roots) {
            if (emulatedZero.getAbsolutePath().equals(r.getAbsolutePath())) {
                hasZero = true;
                break;
            }
        }
        if (!hasZero) {
            roots.add(emulatedZero);
        }

        String pkg = info.packageName;
        for (File root : roots) {
            String[] relPaths = isFreeFirePackage(pkg)
                    ? new String[]{
                    "Android/data/" + pkg,
                    "Android/data/" + pkg + "/files",
                    "Android/data/" + pkg + "/cache",
                    "Android/media/" + pkg,
                    "Android/obb/" + pkg,
                    "com.garena.msdk"
            }
                    : new String[]{
                    "Android/data/" + pkg,
                    "Android/data/" + pkg + "/files",
                    "Android/data/" + pkg + "/cache",
                    "Android/media/" + pkg,
                    "Android/obb/" + pkg
            };
            for (String rel : relPaths) {
                File dir = new File(root, rel);
                if (!dir.exists()) {
                    try {
                        if (dir.mkdirs() || dir.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            dir.setWritable(true, false);
                            //noinspection ResultOfMethodCallIgnored
                            dir.setReadable(true, false);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private static String verifyOrRepairInstallState(Context context, VirtualAppInfo info) {
        boolean needsRepair = needsBackgroundRepair(info);
        if (info.dataDir != null && new File(info.dataDir).exists()) {
            VirtualAppRepository.ensureSandboxSubdirs(new File(info.dataDir));
        }

        if (needsRepair) {
            SandboxLog.w(TAG, "Sandbox files incomplete for " + info.cloneId + "; repairing in place");
            if (!ApkImporter.reimportInPlace(context, info)) {
                return "DEX_MISSING";
            }
        }

        File verifiedBase = info.baseApkPath != null ? new File(info.baseApkPath) : null;
        if (verifiedBase == null || !verifiedBase.exists() || verifiedBase.length() <= 0) {
            return "DEX_MISSING";
        }
        return null;
    }

    private static void maybePromptIgnoreBatteryOptimizationsOnce(Context context, String clonePkg) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || context == null) return;
        if (isFreeFirePackage(clonePkg)) return;
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (prefs.getBoolean(KEY_BATTERY_OPT_PROMPTED, false)) {
                return;
            }
            prefs.edit().putBoolean(KEY_BATTERY_OPT_PROMPTED, true).apply();

            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            String hostPkg = context.getPackageName();
            if (pm != null && pm.isIgnoringBatteryOptimizations(hostPkg)) {
                return;
            }
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + hostPkg));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable ignored) {
        }
    }
}
