package com.example.clonespace.engine;

import android.app.Application;
import android.content.ContentProvider;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;

import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.hook.ProxyInvocationUtils;
import com.example.clonespace.log.SandboxLog;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;

import dalvik.system.DexClassLoader;
import dalvik.system.PathClassLoader;

/**
 * Holds the live runtime environment for a cloned app executing inside a :p0..:p9 sandbox process:
 * - Fast manifest loading via manifest_cache.json (zero APK ZIP re-parsing on launch)
 * - Resolves <uses-library> into a parent PathClassLoader when EngineFlags.usesLibraryChain is true
 * - Isolated DexClassLoader with writable code_cache/oat & lib dirs and read-only APKs
 * - Real Android startup order: Application.attach(virtualContext) -> context verification ->
 *   enabled ContentProviders sorted by initOrder desc -> Application.onCreate() -> manifest receivers
 */
public final class VirtualAppRuntime {
    private static final String TAG = "VirtualAppRuntime";
    private static volatile VirtualAppRuntime activeInstance;
    private static volatile Resources savedHostResources;
    private static volatile AssetManager savedHostAssets;
    private static volatile String savedHostResDir;
    private static volatile String[] savedHostSplitResDirs;
    private static volatile boolean hostLoadedApkCaptured = false;

    public static final class AppInitException extends Exception {
        public AppInitException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final VirtualAppInfo appInfo;
    private final long loadedImportTimestamp;
    private final ParsedApkManifest parsedManifest;
    private final ApplicationInfo cloneApplicationInfo;
    private final DexClassLoader classLoader;
    private final AssetManager assetManager;
    private final Resources resources;
    private final VirtualContextWrapper virtualContext;
    private final VirtualBroadcastManager broadcastManager;
    private final Map<String, ContentProvider> startupProvidersByAuthority = new ConcurrentHashMap<>();
    private final Set<ContentProvider> startupProvidersSet = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private Application virtualApplication;

    private VirtualAppRuntime(
            Context hostContext,
            VirtualAppInfo info,
            ParsedApkManifest manifest,
            ApplicationInfo cloneApplicationInfo,
            DexClassLoader classLoader,
            AssetManager assetManager,
            Resources resources) {
        this.appInfo = info;
        this.loadedImportTimestamp = info.importTimestamp > 0 ? info.importTimestamp : info.createdAt;
        this.parsedManifest = manifest;
        this.cloneApplicationInfo = cloneApplicationInfo;
        this.classLoader = classLoader;
        this.assetManager = assetManager;
        this.resources = resources;
        this.broadcastManager = new VirtualBroadcastManager();
        this.virtualContext = new VirtualContextWrapper(hostContext.getApplicationContext(), this);
    }

    public static VirtualAppRuntime getActive() {
        return activeInstance;
    }

    public static synchronized void invalidateCache(String cloneId) {
        if (activeInstance != null) {
            if (cloneId == null || cloneId.equals(activeInstance.appInfo.cloneId)) {
                SandboxLog.i(TAG, "Invalidated cached VirtualAppRuntime for " + activeInstance.appInfo.cloneId);
                activeInstance = null;
            }
        }
    }

    public static synchronized VirtualAppRuntime ensureLoaded(Context hostContext, String cloneId) throws Exception {
        return ensureLoaded(hostContext, cloneId, -1, 0L);
    }

    public static synchronized VirtualAppRuntime ensureLoaded(
            Context hostContext,
            String cloneId,
            int launchNum,
            long tapTimeMs) throws Exception {
        VirtualAppInfo info = VirtualAppRepository.getInstance(hostContext).getCloneById(cloneId);
        if (info == null) {
            activeInstance = null;
            throw new IllegalStateException("Clone metadata missing for " + cloneId);
        }
        int effectiveLaunchNum = launchNum > 0 ? launchNum : Math.max(1, info.launchCount);

        if (activeInstance != null) {
            String mismatchReason = checkReuseValidity(activeInstance, info);
            if (mismatchReason == null) {
                SandboxLog.setActiveCloneContext(info.cloneId, info.packageName, info.processSlot);
                VirtualProcessTracker.markSlotDirty(hostContext, info.processSlot, true);
                return activeInstance;
            }
            SandboxLog.w(TAG, "Discarding stale VirtualAppRuntime for " + cloneId + ": " + mismatchReason);
            activeInstance = null;
        }

        SandboxLog.setActiveCloneContext(info.cloneId, info.packageName, info.processSlot);
        VirtualProcessTracker.markSlotDirty(hostContext, info.processSlot, true);

        long t0 = SystemClock.elapsedRealtime();

        // Ensure data & lib dirs are writable and repair only if native lib dir is missing/empty when ABI expects libs
        if (info.dataDir != null) {
            VirtualAppRepository.ensureSandboxSubdirs(new File(info.dataDir));
        }
        File libDir = info.nativeLibDir != null ? new File(info.nativeLibDir) : null;
        if (libDir == null || !libDir.exists()
                || (info.primaryAbi != null && !info.primaryAbi.isEmpty()
                && (libDir.list() == null || libDir.list().length == 0))) {
            SandboxLog.w(TAG, "Native lib dir missing/empty for " + cloneId + "; extracting libs");
            if (!ApkImporter.verifyOrReextractNativeLibs(info)) {
                ApkImporter.reimportInPlace(hostContext, info);
                if (!ApkImporter.verifyOrReextractNativeLibs(info)) {
                    throw new UnsatisfiedLinkError("Native libraries missing for "
                            + info.packageName + " (" + info.primaryAbi + ")");
                }
            }
        } else {
            //noinspection ResultOfMethodCallIgnored
            libDir.setWritable(true, false);
        }

        // Enforce Android 14 read-only dex/apk rule ONLY on APK archives
        ApkImporter.markReadOnly(new File(info.baseApkPath));
        StringBuilder dexPathBuilder = new StringBuilder(info.baseApkPath);
        for (String split : info.splitApkPaths) {
            ApkImporter.markReadOnly(new File(split));
            dexPathBuilder.append(File.pathSeparator).append(split);
        }

        File oatDir = new File(info.dataDir, "code_cache/oat");
        if (!oatDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            oatDir.mkdirs();
        }
        //noinspection ResultOfMethodCallIgnored
        oatDir.setWritable(true, false);

        captureHostResourcesOnce(hostContext);

        ParsedApkManifest parsed = ParsedApkManifest.loadCachedOrParse(hostContext, info);
        EngineFlags flags = EngineFlags.forClone(info);

        ParsedApkManifest.StaticLibraryResolution staticLibRes =
                ParsedApkManifest.resolveStaticSharedLibraries(hostContext, parsed.usesStaticLibraries);
        if (!staticLibRes.apkPaths.isEmpty()) {
            SandboxLog.i(TAG, "Resolved <uses-static-library> APKs for " + info.packageName + ": " + staticLibRes.apkPaths);
        }

        // Resolve <uses-library> declarations into a parent PathClassLoader over bootParent
        ClassLoader bootParent = ClassLoader.getSystemClassLoader().getParent();
        if (bootParent == null) {
            bootParent = Object.class.getClassLoader();
        }
        ClassLoader parentLoader = bootParent;
        List<String> parentJars = new ArrayList<>();
        if (flags.usesLibraryChain) {
            List<String> libJars = ParsedApkManifest.resolveUsesLibraries(hostContext, parsed.usesLibraries);
            if (!libJars.isEmpty()) {
                parentJars.addAll(libJars);
                SandboxLog.i(TAG, "Attached <uses-library> jars for " + info.packageName + ": " + libJars);
            }
        } else {
            SandboxLog.i(TAG, "COMPAT profile: skipping <uses-library> chain for " + info.packageName);
        }
        parentJars.addAll(staticLibRes.apkPaths);
        if (!parentJars.isEmpty()) {
            parentLoader = new PathClassLoader(TextUtils.join(File.pathSeparator, parentJars), bootParent);
        }

        StringBuilder nativeLibSearchPath = new StringBuilder();
        if (info.nativeLibDir != null && !info.nativeLibDir.isEmpty()) {
            nativeLibSearchPath.append(info.nativeLibDir);
        }
        for (String extraNativeDir : staticLibRes.nativeLibDirs) {
            if (extraNativeDir != null && !extraNativeDir.isEmpty()) {
                if (nativeLibSearchPath.length() > 0) nativeLibSearchPath.append(File.pathSeparator);
                nativeLibSearchPath.append(extraNativeDir);
            }
        }

        DexClassLoader cl = new DexClassLoader(
                dexPathBuilder.toString(),
                oatDir.getAbsolutePath(),
                nativeLibSearchPath.length() > 0 ? nativeLibSearchPath.toString() : info.nativeLibDir,
                parentLoader
        );
        if (tapTimeMs > 0) {
            SandboxLog.logLaunchPhase(cloneId, effectiveLaunchNum, "classloader",
                    SystemClock.elapsedRealtime() - tapTimeMs, "dt=" + (SystemClock.elapsedRealtime() - t0) + "ms");
        }

        AssetManager am = AssetManager.class.getDeclaredConstructor().newInstance();
        Method addAssetPath = AssetManager.class.getDeclaredMethod("addAssetPath", String.class);
        addAssetPath.setAccessible(true);
        Method addSharedLib = null;
        try {
            addSharedLib = AssetManager.class.getDeclaredMethod("addAssetPathAsSharedLibrary", String.class);
            addSharedLib.setAccessible(true);
        } catch (Throwable ignored) {
        }
        int baseCookie = (Integer) addAssetPath.invoke(am, info.baseApkPath);
        if (baseCookie == 0) {
            SandboxLog.w(TAG, "AssetManager.addAssetPath returned 0 for base APK: " + info.baseApkPath);
        }
        for (String split : info.splitApkPaths) {
            int splitCookie = (Integer) addAssetPath.invoke(am, split);
            if (splitCookie == 0) {
                SandboxLog.w(TAG, "AssetManager.addAssetPath returned 0 for split APK: " + split);
            }
        }
        for (String staticApk : staticLibRes.apkPaths) {
            int staticCookie = 0;
            if (addSharedLib != null) {
                try {
                    staticCookie = (Integer) addSharedLib.invoke(am, staticApk);
                } catch (Throwable ignored) {
                }
            }
            if (staticCookie == 0) {
                try {
                    staticCookie = (Integer) addAssetPath.invoke(am, staticApk);
                } catch (Throwable ignored) {
                }
            }
            if (staticCookie == 0) {
                SandboxLog.w(TAG, "AssetManager failed adding static shared library APK: " + staticApk);
            }
        }

        Resources hostRes = getHostResourcesOrFallback(hostContext.getResources());
        Resources res = new Resources(am, hostRes.getDisplayMetrics(), hostRes.getConfiguration());

        ApplicationInfo cloneAppInfo = (parsed.packageInfo != null && parsed.packageInfo.applicationInfo != null)
                ? parsed.packageInfo.applicationInfo
                : ParsedApkManifest.buildCloneApplicationInfo(
                        hostContext, null, info.packageName, info.baseApkPath, info.splitApkPaths, info);

        VirtualAppRuntime runtime = new VirtualAppRuntime(hostContext, info, parsed, cloneAppInfo, cl, am, res);
        activeInstance = runtime;

        // 0) Configure native C/C++ IO redirection & PLT/GOT hooks BEFORE clone Application or Providers execute
        NativeEngine.configureForClone(hostContext, info, parsed, flags);
        com.example.clonespace.log.SecurityMonitor.refreshNativeContext(hostContext, info.packageName);

        // Cache real :pN process name before spoofing ActivityThread processName to the cloned package
        ProcessUtils.getCurrentProcessName(hostContext);
        String targetProcName = !TextUtils.isEmpty(cloneAppInfo.processName) ? cloneAppInfo.processName : info.packageName;
        patchActivityThreadProcessName(targetProcName);

        // 1) Create Application and call attachBaseContext(virtualContext) BEFORE initializing providers
        long tApp = SystemClock.elapsedRealtime();
        try {
            runtime.attachVirtualApplication();
        } catch (Throwable t) {
            activeInstance = null;
            Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
            if (real instanceof AppInitException) {
                throw (AppInitException) real;
            }
            throw new AppInitException("Application.attach failed for " + info.packageName, real);
        }

        // 2) Verify context/resource/classloader bindings before providers or Application.onCreate()
        runtime.verifyContextBindings(info, res, am, cl, cloneAppInfo);

        // 3) Initialize matching ContentProviders BEFORE Application.onCreate()
        long tProv = SystemClock.elapsedRealtime();
        if (flags.eagerProviders) {
            runtime.initStartupProviders();
        } else {
            SandboxLog.i(TAG, "COMPAT profile: skipping eager startup providers for " + info.packageName);
        }
        if (tapTimeMs > 0) {
            SandboxLog.logLaunchPhase(cloneId, effectiveLaunchNum, "providers",
                    SystemClock.elapsedRealtime() - tapTimeMs,
                    "count=" + runtime.startupProvidersSet.size()
                            + " dt=" + (SystemClock.elapsedRealtime() - tProv) + "ms");
        }

        // 4) Dispatch Application.onCreate() on main thread AFTER providers are ready
        try {
            runtime.dispatchApplicationOnCreate();
        } catch (Throwable t) {
            activeInstance = null;
            Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
            if (real instanceof AppInitException) {
                throw (AppInitException) real;
            }
            throw new AppInitException("Application.onCreate failed for " + info.packageName, real);
        }
        if (tapTimeMs > 0) {
            SandboxLog.logLaunchPhase(cloneId, effectiveLaunchNum, "applicationOnCreate",
                    SystemClock.elapsedRealtime() - tapTimeMs,
                    "dt=" + (SystemClock.elapsedRealtime() - tApp) + "ms");
        }

        // 5) Register manifest receivers after Application is up
        runtime.broadcastManager.registerManifestReceivers(runtime.virtualContext, cl, parsed);
        SandboxLog.i(TAG, "Loaded runtime for " + info.packageName + " (" + info.cloneId + "), profile="
                + flags.profile + ", abi=" + info.primaryAbi + ", stamp=" + runtime.loadedImportTimestamp);
        return runtime;
    }

    private static String checkReuseValidity(VirtualAppRuntime cached, VirtualAppInfo latest) {
        if (!latest.cloneId.equals(cached.appInfo.cloneId)) {
            return "cloneId changed (" + cached.appInfo.cloneId + " != " + latest.cloneId + ")";
        }
        long latestStamp = latest.importTimestamp > 0 ? latest.importTimestamp : latest.createdAt;
        if (latestStamp <= 0 || cached.loadedImportTimestamp != latestStamp) {
            return "importTimestamp mismatch (" + cached.loadedImportTimestamp + " != " + latestStamp + ")";
        }
        if (latest.baseApkPath == null) {
            return "baseApkPath is null";
        }
        File baseApk = new File(latest.baseApkPath);
        if (!baseApk.exists() || baseApk.length() <= 0) {
            return "base.apk missing";
        }
        if (latest.splitApkPaths != null) {
            for (String split : latest.splitApkPaths) {
                File sf = new File(split);
                if (!sf.exists() || sf.length() <= 0) {
                    return "split APK missing: " + split;
                }
            }
        }
        if (latest.dataDir == null || !new File(latest.dataDir).exists()) {
            return "dataDir missing";
        }
        File oatDir = new File(latest.dataDir, "code_cache/oat");
        if (!oatDir.exists()) {
            return "code_cache/oat missing";
        }
        if (latest.nativeLibDir == null || !new File(latest.nativeLibDir).exists()) {
            return "nativeLibDir missing";
        }
        if (!cached.isClassLoaderAlive()) {
            return "classLoader not alive";
        }
        return null;
    }

    private boolean isClassLoaderAlive() {
        if (classLoader == null || assetManager == null || resources == null) {
            return false;
        }
        try {
            if (classLoader.getResource("AndroidManifest.xml") == null) {
                return false;
            }
            if (appInfo.launchActivity != null && !appInfo.launchActivity.isEmpty()) {
                String checkCls = appInfo.launchActivity;
                if (parsedManifest != null) {
                    ActivityInfo ai = parsedManifest.activityMap.get(checkCls);
                    if (ai != null && ai.targetActivity != null && !ai.targetActivity.isEmpty()) {
                        checkCls = ai.targetActivity;
                    }
                }
                Class.forName(checkCls, false, classLoader);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Instantiates and attaches all enabled ContentProviders belonging to the main clone process
     * (plus multiprocess providers), sorted by initOrder descending, BEFORE Application.onCreate().
     * Individual provider failures are logged with PROVIDER_INIT without aborting launch.
     */
    private void initStartupProviders() {
        if (parsedManifest == null || parsedManifest.providerList.isEmpty()) return;
        List<ProviderInfo> matching = new ArrayList<>();
        for (ProviderInfo pi : parsedManifest.providerList) {
            if (pi == null || pi.name == null || pi.name.isEmpty()) continue;
            if (!pi.enabled) continue;
            boolean multi = pi.multiprocess;
            boolean mainProc = TextUtils.isEmpty(pi.processName) || appInfo.packageName.equals(pi.processName);
            if (!multi && !mainProc) continue;
            matching.add(pi);
        }
        if (matching.isEmpty()) return;

        Collections.sort(matching, (a, b) -> Integer.compare(b.initOrder, a.initOrder));

        Callable<Void> task = () -> {
            for (ProviderInfo pi : matching) {
                try {
                    pi.applicationInfo = getCloneApplicationInfo();
                    Class<?> cls = classLoader.loadClass(pi.name);
                    ContentProvider cp = (ContentProvider) ReflectHelper.newInstance(cls);
                    cp.attachInfo(virtualContext, pi);
                    registerStartupProvider(pi, cp);
                    SandboxLog.i(TAG, "Initialized startup provider " + pi.name
                            + " (order=" + pi.initOrder + ", auth=" + pi.authority + ")");
                } catch (Throwable t) {
                    SandboxLog.diagFailure("PROVIDER_INIT", "VirtualAppRuntime.initStartupProviders",
                            "Provider init failed name=" + pi.name + " auth=" + pi.authority, t);
                }
            }
            return null;
        };

        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                task.call();
            } else {
                FutureTask<Void> future = new FutureTask<>(task);
                new Handler(Looper.getMainLooper()).post(future);
                future.get();
            }
        } catch (Throwable t) {
            SandboxLog.diagFailure("PROVIDER_INIT", "VirtualAppRuntime.initStartupProviders",
                    "Failed dispatching startup provider initialization", t);
        }
    }

    public void registerStartupProvider(ProviderInfo pi, ContentProvider cp) {
        if (cp == null) return;
        startupProvidersSet.add(cp);
        if (pi != null && pi.authority != null) {
            for (String auth : pi.authority.split(";")) {
                String trimmed = auth.trim();
                if (!trimmed.isEmpty()) {
                    startupProvidersByAuthority.put(trimmed, cp);
                }
            }
        }
    }

    public ContentProvider getProviderForAuthority(String authority) {
        if (authority == null) return null;
        return startupProvidersByAuthority.get(authority);
    }

    public Collection<ContentProvider> getAllStartupProviders() {
        return new LinkedHashSet<>(startupProvidersSet);
    }

    private String resolveApplicationClassName() {
        String appClass = appInfo.applicationClassName;
        if ((appClass == null || appClass.isEmpty()) && cloneApplicationInfo != null) {
            appClass = cloneApplicationInfo.className;
        }
        if (appClass == null || appClass.isEmpty()) {
            appClass = Application.class.getName();
        }
        return appClass;
    }

    private void attachVirtualApplication() throws AppInitException {
        final String resolvedAppClass = resolveApplicationClassName();
        Callable<Void> attachTask = () -> {
            Class<?> cls = classLoader.loadClass(resolvedAppClass);
            Application app = (Application) ReflectHelper.newInstance(cls);
            Method attach = Application.class.getDeclaredMethod("attach", Context.class);
            attach.setAccessible(true);
            attach.invoke(app, virtualContext);
            this.virtualApplication = app;
            patchActivityThreadInitialApplication(app);
            return null;
        };

        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                attachTask.call();
            } else {
                FutureTask<Void> future = new FutureTask<>(attachTask);
                new Handler(Looper.getMainLooper()).post(future);
                future.get();
            }
            SandboxLog.i(TAG, "Clone Application attached cleanly: " + resolvedAppClass);
        } catch (Throwable t) {
            Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
            SandboxLog.diagFailureSilent("APP_INIT", "VirtualAppRuntime.attachVirtualApplication",
                    "Failed attaching clone Application " + resolvedAppClass + " (" + appInfo.packageName + ")", real);
            throw new AppInitException("Failed attaching Application " + resolvedAppClass, real);
        }
    }

    private void verifyContextBindings(
            VirtualAppInfo info,
            Resources res,
            AssetManager am,
            DexClassLoader cl,
            ApplicationInfo cloneAppInfo) {
        try {
            Context appCtx = virtualContext.getApplicationContext();
            if (appCtx == null) {
                SandboxLog.diagFailure("RES_CTX", "VirtualAppRuntime.verifyContextBindings",
                        "virtualContext.getApplicationContext() is null for " + info.packageName, null);
            }
            ApplicationInfo boundInfo = virtualContext.getApplicationInfo();
            if (boundInfo == null || !TextUtils.equals(boundInfo.packageName, info.packageName)) {
                SandboxLog.diagFailure("RES_CTX", "VirtualAppRuntime.verifyContextBindings",
                        "virtualContext.getApplicationInfo().packageName mismatch: expected=" + info.packageName
                                + " actual=" + (boundInfo != null ? boundInfo.packageName : "null"), null);
            }
            if (virtualContext.getAssets() != am) {
                SandboxLog.diagFailure("RES_CTX", "VirtualAppRuntime.verifyContextBindings",
                        "virtualContext.getAssets() does not match clone AssetManager for " + info.packageName, null);
            }
            if (virtualContext.getClassLoader() != cl) {
                SandboxLog.diagFailure("RES_CTX", "VirtualAppRuntime.verifyContextBindings",
                        "virtualContext.getClassLoader() does not match clone DexClassLoader for " + info.packageName, null);
            }
            if (cloneAppInfo != null && cloneAppInfo.labelRes != 0 && res != null) {
                try {
                    String resolvedLabel = virtualContext.getResources().getString(cloneAppInfo.labelRes);
                    SandboxLog.i(TAG, "Verified labelRes=0x" + Integer.toHexString(cloneAppInfo.labelRes)
                            + " -> \"" + resolvedLabel + "\" for " + info.packageName);
                } catch (Throwable labelErr) {
                    SandboxLog.diagFailure("RES_CTX", "VirtualAppRuntime.verifyContextBindings",
                            "Failed resolving clone labelRes=0x" + Integer.toHexString(cloneAppInfo.labelRes)
                                    + " pkg=" + info.packageName, labelErr);
                }
            }
        } catch (Throwable t) {
            SandboxLog.diagFailure("RES_CTX", "VirtualAppRuntime.verifyContextBindings",
                    "Context verification error for " + info.packageName, t);
        }
    }

    private void dispatchApplicationOnCreate() throws AppInitException {
        final Application app = this.virtualApplication;
        final String resolvedAppClass = app != null ? app.getClass().getName() : resolveApplicationClassName();
        if (app == null) {
            throw new AppInitException("virtualApplication is null before onCreate", null);
        }
        Callable<Void> createTask = () -> {
            app.onCreate();
            return null;
        };

        try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                createTask.call();
            } else {
                FutureTask<Void> future = new FutureTask<>(createTask);
                new Handler(Looper.getMainLooper()).post(future);
                future.get();
            }
            SandboxLog.i(TAG, "Clone Application onCreate completed cleanly: " + resolvedAppClass);
        } catch (Throwable t) {
            Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
            SandboxLog.diagFailureSilent("APP_INIT", "VirtualAppRuntime.dispatchApplicationOnCreate",
                    "Failed Application.onCreate " + resolvedAppClass + " (" + appInfo.packageName + ")", real);
            throw new AppInitException("Failed Application.onCreate " + resolvedAppClass, real);
        }
    }

    private static Object obtainActivityThread() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method currentAt = ReflectHelper.findMethod(atClass, "currentActivityThread");
            Object at = currentAt != null ? currentAt.invoke(null) : null;
            if (at != null) return at;
            Field sAtField = ReflectHelper.findStaticFieldByType(atClass, atClass, "sCurrentActivityThread");
            if (sAtField != null) return sAtField.get(null);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void patchActivityThreadProcessName(String targetProcessName) {
        if (TextUtils.isEmpty(targetProcessName)) return;
        try {
            Object at = obtainActivityThread();
            if (at == null) return;
            Field boundField = ReflectHelper.findFieldByNameInHierarchy(at.getClass(), "mBoundApplication");
            Object boundApp = boundField != null ? boundField.get(at) : null;
            if (boundApp != null) {
                Field procField = ReflectHelper.findFieldByNameInHierarchy(boundApp.getClass(), "processName");
                if (procField != null && String.class.equals(procField.getType())) {
                    procField.set(boundApp, targetProcessName);
                }
                Field appInfoField = ReflectHelper.findFieldByNameInHierarchy(boundApp.getClass(), "appInfo");
                Object boundAppInfo = appInfoField != null ? appInfoField.get(boundApp) : null;
                if (boundAppInfo instanceof ApplicationInfo) {
                    ((ApplicationInfo) boundAppInfo).processName = targetProcessName;
                }
            }
            SandboxLog.i(TAG, "Patched ActivityThread processName -> " + targetProcessName);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "patchActivityThreadProcessName skipped: " + t.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static void patchActivityThreadInitialApplication(Application app) {
        if (app == null) return;
        try {
            Object at = obtainActivityThread();
            if (at == null) return;
            Field initAppField = ReflectHelper.findFieldByType(at.getClass(), Application.class, "mInitialApplication");
            if (initAppField != null) {
                initAppField.set(at, app);
            }
            Field allAppsField = ReflectHelper.findFieldByNameInHierarchy(at.getClass(), "mAllApplications");
            Object allApps = allAppsField != null ? allAppsField.get(at) : null;
            if (allApps instanceof List) {
                List<Application> list = (List<Application>) allApps;
                if (!list.contains(app)) {
                    list.add(app);
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "patchActivityThreadInitialApplication skipped: " + t.getMessage());
        }
    }

    public static synchronized void captureHostResourcesOnce(Context hostContext) {
        if (hostLoadedApkCaptured || hostContext == null) return;
        try {
            Context appCtx = hostContext.getApplicationContext();
            Context src = appCtx != null ? appCtx : hostContext;
            if (savedHostResources == null) {
                savedHostResources = src.getResources();
            }
            if (savedHostAssets == null && savedHostResources != null) {
                savedHostAssets = savedHostResources.getAssets();
            }
            Object loadedApk = obtainHostLoadedApk(src);
            if (loadedApk != null) {
                Field resField = ReflectHelper.findFieldByType(loadedApk.getClass(), Resources.class, "mResources");
                if (resField != null) {
                    Object r = resField.get(loadedApk);
                    if (r instanceof Resources) {
                        savedHostResources = (Resources) r;
                        savedHostAssets = ((Resources) r).getAssets();
                    }
                }
                Field dirField = ReflectHelper.findFieldByNameInHierarchy(loadedApk.getClass(), "mResDir");
                if (dirField != null && String.class.equals(dirField.getType())) {
                    savedHostResDir = (String) dirField.get(loadedApk);
                }
                Field splitsField = ReflectHelper.findFieldByNameInHierarchy(loadedApk.getClass(), "mSplitResDirs");
                if (splitsField != null && String[].class.equals(splitsField.getType())) {
                    savedHostSplitResDirs = (String[]) splitsField.get(loadedApk);
                }
            }
            hostLoadedApkCaptured = true;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "captureHostResourcesOnce warning: " + t.getMessage());
        }
    }

    public static Resources getHostResourcesOrFallback(Resources fallback) {
        return savedHostResources != null ? savedHostResources : fallback;
    }

    public static AssetManager getHostAssetsOrFallback(AssetManager fallback) {
        return savedHostAssets != null ? savedHostAssets : fallback;
    }

    public static void bindLoadedApkResources(Context hostContext, boolean useCloneResources) {
        if (hostContext == null) return;
        try {
            captureHostResourcesOnce(hostContext);
            Object loadedApk = obtainHostLoadedApk(hostContext);
            if (loadedApk == null) return;

            Field resField = ReflectHelper.findFieldByType(loadedApk.getClass(), Resources.class, "mResources");
            Field dirField = ReflectHelper.findFieldByNameInHierarchy(loadedApk.getClass(), "mResDir");
            Field splitsField = ReflectHelper.findFieldByNameInHierarchy(loadedApk.getClass(), "mSplitResDirs");

            VirtualAppRuntime runtime = activeInstance;
            if (useCloneResources && runtime != null && runtime.resources != null) {
                if (resField != null) resField.set(loadedApk, runtime.resources);
                if (dirField != null && String.class.equals(dirField.getType()) && runtime.appInfo.baseApkPath != null) {
                    dirField.set(loadedApk, runtime.appInfo.baseApkPath);
                }
                if (splitsField != null && String[].class.equals(splitsField.getType())) {
                    String[] splits = runtime.appInfo.splitApkPaths != null
                            ? runtime.appInfo.splitApkPaths.toArray(new String[0])
                            : null;
                    splitsField.set(loadedApk, splits);
                }
            } else if (savedHostResources != null) {
                if (resField != null) resField.set(loadedApk, savedHostResources);
                if (dirField != null && String.class.equals(dirField.getType()) && savedHostResDir != null) {
                    dirField.set(loadedApk, savedHostResDir);
                }
                if (splitsField != null && String[].class.equals(splitsField.getType())) {
                    splitsField.set(loadedApk, savedHostSplitResDirs);
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "bindLoadedApkResources(" + useCloneResources + ") warning: " + t.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private static Object obtainHostLoadedApk(Context hostContext) {
        try {
            Object at = obtainActivityThread();
            if (at == null) return null;
            Field boundField = ReflectHelper.findFieldByNameInHierarchy(at.getClass(), "mBoundApplication");
            Object boundApp = boundField != null ? boundField.get(at) : null;
            if (boundApp != null) {
                Field infoField = ReflectHelper.findFieldByNameInHierarchy(boundApp.getClass(), "info");
                Object info = infoField != null ? infoField.get(boundApp) : null;
                if (info != null) return info;
            }
            String hostPkg = hostContext.getPackageName();
            Field pkgsField = ReflectHelper.findFieldByNameInHierarchy(at.getClass(), "mPackages");
            Object pkgsObj = pkgsField != null ? pkgsField.get(at) : null;
            if (pkgsObj instanceof Map) {
                Object refObj = ((Map<String, Object>) pkgsObj).get(hostPkg);
                if (refObj instanceof java.lang.ref.WeakReference) {
                    return ((java.lang.ref.WeakReference<?>) refObj).get();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public VirtualAppInfo getAppInfo() {
        return appInfo;
    }

    public ParsedApkManifest getParsedManifest() {
        return parsedManifest;
    }

    public ApplicationInfo getCloneApplicationInfo() {
        ApplicationInfo copy = new ApplicationInfo(cloneApplicationInfo);
        if (appInfo.primaryAbi != null && !appInfo.primaryAbi.isEmpty()) {
            try {
                Field abiField = ReflectHelper.findFieldByNameInHierarchy(ApplicationInfo.class, "primaryCpuAbi");
                if (abiField != null) {
                    abiField.set(copy, appInfo.primaryAbi);
                }
            } catch (Throwable ignored) {
            }
        }
        return copy;
    }

    public DexClassLoader getClassLoader() {
        return classLoader;
    }

    public AssetManager getAssetManager() {
        return assetManager;
    }

    public Resources getResources() {
        return resources;
    }

    public VirtualContextWrapper getVirtualContext() {
        return virtualContext;
    }

    public VirtualBroadcastManager getBroadcastManager() {
        return broadcastManager;
    }

    public Application getVirtualApplication() {
        return virtualApplication;
    }

    public ActivityInfo findActivityInfo(String className) {
        if (parsedManifest == null || className == null) return null;
        return parsedManifest.activityMap.get(className);
    }
}
