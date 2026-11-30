package com.example.clonespace.engine;

import android.accounts.AccountManager;
import android.app.AppOpsManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.view.Display;
import android.view.LayoutInflater;

import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.hook.AccountManagerHook;
import com.example.clonespace.engine.hook.ActivityManagerHook;
import com.example.clonespace.engine.hook.AppOpsManagerHook;
import com.example.clonespace.engine.hook.GmsBinderProxy;
import com.example.clonespace.engine.hook.PackageManagerHook;
import com.example.clonespace.engine.hook.WindowManagerHook;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.SafStorageHelper;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;

/**
 * Per-clone isolated ContextWrapper redirecting ApplicationInfo, APK paths, PackageManager,
 * AccountManager, files, cache, databases, shared_prefs, external storage, media dirs, OBB,
 * ClassLoader, Resources, Theme, broadcasts, Custom Tabs service blocking, and thread-consistent
 * permissions into the clone's private sandbox under /data/data/<host>/virtual/<cloneId>/.
 */
public final class VirtualContextWrapper extends ContextWrapper {
    private static final String TAG = "VirtualContext";

    private final VirtualAppRuntime runtime;
    private final VirtualAppInfo info;
    private final Context hostBase;
    private final File dataDir;
    private final File filesDir;
    private final File cacheDir;
    private final File codeCacheDir;
    private final File noBackupDir;
    private final File dbDir;
    private final File prefsDir;
    private final File extFilesDir;
    private final File extCacheDir;
    private final File extMediaDir;
    private final File obbDir;
    private final Map<String, VirtualSharedPreferences> prefsCache = new HashMap<>();
    private final Map<ServiceConnection, WeakReference<ServiceConnection>> serviceConnWrappers = new WeakHashMap<>();
    private final Map<BroadcastReceiver, BroadcastReceiver> receiverWrappers = new WeakHashMap<>();
    private final Resources overrideResources;
    private Resources.Theme virtualTheme;

    public VirtualContextWrapper(Context base, VirtualAppRuntime runtime) {
        this(base, runtime, null);
    }

    public VirtualContextWrapper(Context base, VirtualAppRuntime runtime, Resources overrideResources) {
        super(base);
        Context app = base != null ? base.getApplicationContext() : null;
        this.hostBase = app != null ? app : base;
        this.runtime = runtime;
        this.overrideResources = overrideResources;
        this.info = runtime.getAppInfo();
        this.dataDir = new File(info.dataDir);
        VirtualAppRepository.ensureSandboxSubdirs(dataDir, info.packageName);
        this.filesDir = ensureWritableDir(new File(dataDir, "files"));
        this.cacheDir = ensureWritableDir(new File(dataDir, "cache"));
        this.codeCacheDir = ensureWritableDir(new File(dataDir, "code_cache"));
        this.noBackupDir = ensureWritableDir(new File(dataDir, "no_backup"));
        this.dbDir = ensureWritableDir(new File(dataDir, "databases"));
        this.prefsDir = ensureWritableDir(new File(dataDir, "shared_prefs"));
        this.extFilesDir = ensureWritableDir(new File(dataDir, "external_files"));
        this.extCacheDir = ensureWritableDir(new File(dataDir, "external_cache"));
        this.extMediaDir = ensureWritableDir(new File(dataDir, "external_media"));
        this.obbDir = ensureWritableDir(new File(info.obbDir));
    }

    private static File ensureWritableDir(File dir) {
        if (dir != null) {
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            //noinspection ResultOfMethodCallIgnored
            dir.setWritable(true, false);
            //noinspection ResultOfMethodCallIgnored
            dir.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            dir.setExecutable(true, false);
        }
        return dir;
    }

    private static File ensureExistsFast(File dir) {
        if (dir != null && !dir.exists()) {
            ensureWritableDir(dir);
        }
        return dir;
    }

    @Override
    public Context getApplicationContext() {
        return runtime.getVirtualApplication() != null ? runtime.getVirtualApplication() : this;
    }

    @Override
    public ApplicationInfo getApplicationInfo() {
        return runtime.getCloneApplicationInfo();
    }

    @Override
    public String getPackageName() {
        return info.packageName;
    }

    @Override
    public String getOpPackageName() {
        return hostBase.getPackageName();
    }

    @Override
    public String getPackageCodePath() {
        return info.baseApkPath;
    }

    @Override
    public String getPackageResourcePath() {
        return info.baseApkPath;
    }

    @Override
    public PackageManager getPackageManager() {
        if (!PackageManagerHook.isInstalled()) {
            PackageManagerHook.install(hostBase);
        }
        PackageManager pm = hostBase.getPackageManager();
        PackageManagerHook.patchPackageManager(pm);
        return pm;
    }

    @Override
    public Object getSystemService(String name) {
        if (Context.LAYOUT_INFLATER_SERVICE.equals(name)) {
            Object li = super.getSystemService(name);
            if (li instanceof LayoutInflater) {
                return ((LayoutInflater) li).cloneInContext(this);
            }
            return li;
        }
        if (Context.WINDOW_SERVICE.equals(name)) {
            try {
                if (!WindowManagerHook.isInstalled()) {
                    WindowManagerHook.install(hostBase);
                }
                return WindowManagerHook.wrapWindowManager(hostBase, super.getSystemService(name));
            } catch (Throwable ignored) {
            }
        }
        if (Context.ACCOUNT_SERVICE.equals(name)) {
            try {
                if (!AccountManagerHook.isInstalled()) {
                    AccountManagerHook.install(hostBase);
                }
                Object svc = super.getSystemService(name);
                if (svc instanceof AccountManager) {
                    AccountManagerHook.patchAccountManager((AccountManager) svc);
                }
                return svc;
            } catch (Throwable ignored) {
            }
        }
        if (Context.APP_OPS_SERVICE.equals(name)) {
            try {
                if (!AppOpsManagerHook.isInstalled()) {
                    AppOpsManagerHook.install(hostBase);
                }
                Object svc = super.getSystemService(name);
                if (svc instanceof AppOpsManager) {
                    AppOpsManagerHook.patchAppOpsManager((AppOpsManager) svc);
                }
                return svc;
            } catch (Throwable ignored) {
            }
        }
        return super.getSystemService(name);
    }

    @Override
    public Context createPackageContext(String packageName, int flags) throws PackageManager.NameNotFoundException {
        if (info.packageName != null && info.packageName.equals(packageName)) {
            return this;
        }
        return super.createPackageContext(packageName, flags);
    }

    @Override
    public Context createAttributionContext(String attributionTag) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Context attrBase = super.createAttributionContext(attributionTag);
            return new VirtualContextWrapper(attrBase != null ? attrBase : this, runtime, overrideResources);
        }
        return this;
    }

    @Override
    public Context createConfigurationContext(Configuration overrideConfiguration) {
        Context configBase = super.createConfigurationContext(overrideConfiguration);
        Resources currentRes = getResources();
        Resources configRes = new Resources(
                getAssets(),
                currentRes != null ? currentRes.getDisplayMetrics() : hostBase.getResources().getDisplayMetrics(),
                overrideConfiguration);
        return new VirtualContextWrapper(configBase != null ? configBase : this, runtime, configRes);
    }

    @Override
    public Context createDisplayContext(Display display) {
        Context dispBase = super.createDisplayContext(display);
        return new VirtualContextWrapper(dispBase != null ? dispBase : this, runtime, overrideResources);
    }

    @Override
    public Context createDeviceProtectedStorageContext() {
        Context dpBase = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                ? super.createDeviceProtectedStorageContext()
                : hostBase;
        return new VirtualContextWrapper(dpBase != null ? dpBase : hostBase, runtime, overrideResources);
    }

    @Override
    public ClassLoader getClassLoader() {
        return runtime.getClassLoader();
    }

    @Override
    public AssetManager getAssets() {
        if (overrideResources != null && overrideResources.getAssets() != null) {
            return overrideResources.getAssets();
        }
        return runtime.getAssetManager() != null ? runtime.getAssetManager() : super.getAssets();
    }

    @Override
    public Resources getResources() {
        if (overrideResources != null) {
            return overrideResources;
        }
        return runtime.getResources() != null ? runtime.getResources() : super.getResources();
    }

    public static int selectDefaultTheme(int targetSdkVersion) {
        try {
            java.lang.reflect.Method selectMethod = Resources.class.getDeclaredMethod(
                    "selectDefaultTheme", int.class, int.class);
            selectMethod.setAccessible(true);
            Object res = selectMethod.invoke(null, 0, targetSdkVersion);
            if (res instanceof Integer && (Integer) res != 0) {
                return (Integer) res;
            }
        } catch (Throwable ignored) {
        }
        if (targetSdkVersion < Build.VERSION_CODES.HONEYCOMB) {
            return android.R.style.Theme;
        }
        if (targetSdkVersion < Build.VERSION_CODES.ICE_CREAM_SANDWICH) {
            return android.R.style.Theme_Holo;
        }
        if (targetSdkVersion < Build.VERSION_CODES.N) {
            return android.R.style.Theme_DeviceDefault;
        }
        return android.R.style.Theme_DeviceDefault_Light_DarkActionBar;
    }

    @Override
    public Resources.Theme getTheme() {
        if (virtualTheme == null) {
            Resources res = getResources();
            if (res != null) {
                Resources.Theme theme = res.newTheme();
                ApplicationInfo cloneAppInfo = runtime.getCloneApplicationInfo();
                int targetSdk = cloneAppInfo != null ? cloneAppInfo.targetSdkVersion : Build.VERSION_CODES.P;
                int defaultTheme = selectDefaultTheme(targetSdk);
                if (defaultTheme != 0) {
                    try {
                        theme.applyStyle(defaultTheme, true);
                    } catch (Throwable ignored) {
                    }
                }
                int themeRes = cloneAppInfo != null ? cloneAppInfo.theme : 0;
                if (themeRes == 0 && info != null && info.launchActivity != null) {
                    ActivityInfo launchAi = runtime.findActivityInfo(info.launchActivity);
                    if (launchAi != null) {
                        themeRes = launchAi.getThemeResource();
                    }
                }
                if (themeRes == 0 && runtime.getParsedManifest() != null) {
                    for (ActivityInfo ai : runtime.getParsedManifest().activityMap.values()) {
                        if (ai != null && ai.theme != 0) {
                            themeRes = ai.theme;
                            break;
                        }
                    }
                }
                if (themeRes != 0) {
                    try {
                        theme.applyStyle(themeRes, true);
                    } catch (Throwable t) {
                        SandboxLog.w(TAG, "Failed applying clone theme 0x"
                                + Integer.toHexString(themeRes) + ": " + t.getMessage());
                    }
                }
                virtualTheme = theme;
            }
        }
        return virtualTheme != null ? virtualTheme : super.getTheme();
    }

    @Override
    public void setTheme(int resid) {
        Resources.Theme t = getTheme();
        if (t != null && resid != 0) {
            t.applyStyle(resid, true);
        }
        try {
            super.setTheme(resid);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public File getDataDir() {
        return ensureExistsFast(dataDir);
    }

    @Override
    public File getFilesDir() {
        return ensureExistsFast(filesDir);
    }

    @Override
    public File getCacheDir() {
        return ensureExistsFast(cacheDir);
    }

    @Override
    public File getCodeCacheDir() {
        return ensureExistsFast(codeCacheDir);
    }

    @Override
    public File getNoBackupFilesDir() {
        return ensureExistsFast(noBackupDir);
    }

    @Override
    public File getDir(String name, int mode) {
        return ensureExistsFast(new File(dataDir, "app_" + name));
    }

    @Override
    public FileInputStream openFileInput(String name) throws FileNotFoundException {
        File target = new File(getFilesDir(), name);
        try {
            return new FileInputStream(target);
        } catch (FileNotFoundException e) {
            SandboxLog.logFileIoDiagnostic(hostBase, "read_miss", target.getAbsolutePath(), e);
            throw e;
        } catch (SecurityException e) {
            SandboxLog.logFileIoDiagnostic(hostBase, "read", target.getAbsolutePath(), e);
            throw e;
        }
    }

    @Override
    public FileOutputStream openFileOutput(String name, int mode) throws FileNotFoundException {
        boolean append = (mode & MODE_APPEND) != 0;
        File target = new File(getFilesDir(), name);
        try {
            return new FileOutputStream(target, append);
        } catch (FileNotFoundException e) {
            SandboxLog.logFileIoDiagnostic(hostBase, "write", target.getAbsolutePath(), e);
            throw e;
        } catch (SecurityException e) {
            SandboxLog.logFileIoDiagnostic(hostBase, "write", target.getAbsolutePath(), e);
            throw e;
        }
    }

    @Override
    public boolean deleteFile(String name) {
        return new File(getFilesDir(), name).delete();
    }

    @Override
    public String[] fileList() {
        String[] list = getFilesDir().list();
        return list != null ? list : new String[0];
    }

    @Override
    public File getDatabasePath(String name) {
        ensureExistsFast(dbDir);
        if (name != null && name.startsWith("/")) {
            return new File(dbDir, new File(name).getName());
        }
        return new File(dbDir, name);
    }

    @Override
    public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
        return openOrCreateDatabase(name, mode, factory, null);
    }

    @Override
    public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler errorHandler) {
        File dbFile = getDatabasePath(name);
        try {
            return SQLiteDatabase.openOrCreateDatabase(dbFile.getAbsolutePath(), factory, errorHandler);
        } catch (RuntimeException e) {
            SandboxLog.logFileIoDiagnostic(hostBase, "create", dbFile.getAbsolutePath(), e);
            throw e;
        }
    }

    @Override
    public boolean deleteDatabase(String name) {
        return SQLiteDatabase.deleteDatabase(getDatabasePath(name));
    }

    @Override
    public String[] databaseList() {
        String[] list = dbDir.list();
        return list != null ? list : new String[0];
    }

    @Override
    public SharedPreferences getSharedPreferences(String name, int mode) {
        synchronized (prefsCache) {
            VirtualSharedPreferences sp = prefsCache.get(name);
            if (sp == null) {
                sp = new VirtualSharedPreferences(prefsDir, name);
                prefsCache.put(name, sp);
            }
            return sp;
        }
    }

    @Override
    public boolean deleteSharedPreferences(String name) {
        synchronized (prefsCache) {
            prefsCache.remove(name);
            File f = new File(prefsDir, name.replaceAll("[^a-zA-Z0-9._-]", "_") + ".xml");
            return !f.exists() || f.delete();
        }
    }

    private boolean isSharedStorageEnabled() {
        return info != null && info.sharedStorage;
    }

    @Override
    public File getExternalFilesDir(String type) {
        if (isSharedStorageEnabled()) {
            try {
                File shared = super.getExternalFilesDir(type);
                if (shared != null) {
                    ensureWritableDir(shared);
                    if (shared.exists() && shared.isDirectory()) {
                        return shared;
                    }
                }
            } catch (Throwable t) {
                SandboxLog.logFileIoDiagnostic(hostBase, "create", "getExternalFilesDir:" + type, t);
            }
        }
        File target = (type == null || type.isEmpty()) ? extFilesDir : new File(extFilesDir, type);
        return ensureWritableDir(target);
    }

    @Override
    public File[] getExternalFilesDirs(String type) {
        List<File> out = new ArrayList<>();
        if (isSharedStorageEnabled()) {
            try {
                File[] shared = super.getExternalFilesDirs(type);
                if (shared != null) {
                    for (File f : shared) {
                        if (f != null) {
                            ensureWritableDir(f);
                            if (f.exists()) out.add(f);
                        }
                    }
                }
            } catch (Throwable t) {
                SandboxLog.logFileIoDiagnostic(hostBase, "create", "getExternalFilesDirs:" + type, t);
            }
        }
        if (out.isEmpty()) {
            out.add(getExternalFilesDir(type));
        }
        return out.toArray(new File[0]);
    }

    @Override
    public File getExternalCacheDir() {
        if (isSharedStorageEnabled()) {
            try {
                File shared = super.getExternalCacheDir();
                if (shared != null) {
                    ensureWritableDir(shared);
                    if (shared.exists() && shared.isDirectory()) {
                        return shared;
                    }
                }
            } catch (Throwable t) {
                SandboxLog.logFileIoDiagnostic(hostBase, "create", "getExternalCacheDir", t);
            }
        }
        return ensureWritableDir(extCacheDir);
    }

    @Override
    public File[] getExternalCacheDirs() {
        List<File> out = new ArrayList<>();
        if (isSharedStorageEnabled()) {
            try {
                File[] shared = super.getExternalCacheDirs();
                if (shared != null) {
                    for (File f : shared) {
                        if (f != null) {
                            ensureWritableDir(f);
                            if (f.exists()) out.add(f);
                        }
                    }
                }
            } catch (Throwable t) {
                SandboxLog.logFileIoDiagnostic(hostBase, "create", "getExternalCacheDirs", t);
            }
        }
        if (out.isEmpty()) {
            out.add(getExternalCacheDir());
        }
        return out.toArray(new File[0]);
    }

    @Override
    public File getObbDir() {
        return ensureExistsFast(obbDir);
    }

    @Override
    public File[] getObbDirs() {
        List<File> dirs = new ArrayList<>();
        File primaryObb = getObbDir();
        dirs.add(primaryObb);
        if (info.packageName != null) {
            if (!isSharedStorageEnabled()) {
                File sandboxSdObb = new File(dataDir, "sdcard/Android/obb/" + info.packageName);
                ensureWritableDir(sandboxSdObb);
                if (primaryObb == null || !sandboxSdObb.getAbsolutePath().equals(primaryObb.getAbsolutePath())) {
                    dirs.add(sandboxSdObb);
                }
            } else {
                try {
                    File extCloneObb = new File(Environment.getExternalStorageDirectory(), "Android/obb/" + info.packageName);
                    if (!extCloneObb.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        extCloneObb.mkdirs();
                    }
                    if (extCloneObb.exists() && extCloneObb.isDirectory()) {
                        ensureWritableDir(extCloneObb);
                        dirs.add(extCloneObb);
                    }
                } catch (Throwable t) {
                    SandboxLog.logFileIoDiagnostic(hostBase, "create", "getObbDirs:" + info.packageName, t);
                }
            }
        }
        return dirs.toArray(new File[0]);
    }

    @Override
    @SuppressWarnings("deprecation")
    public File[] getExternalMediaDirs() {
        List<File> dirs = new ArrayList<>();
        if (isSharedStorageEnabled()) {
            try {
                File[] shared = super.getExternalMediaDirs();
                if (shared != null) {
                    for (File f : shared) {
                        if (f != null) {
                            ensureWritableDir(f);
                            if (f.exists()) dirs.add(f);
                        }
                    }
                }
            } catch (Throwable t) {
                SandboxLog.logFileIoDiagnostic(hostBase, "create", "getExternalMediaDirs", t);
            }
        }
        if (dirs.isEmpty()) {
            dirs.add(ensureWritableDir(extMediaDir));
        }
        return dirs.toArray(new File[0]);
    }

    @Override
    public int checkPermission(String permission, int pid, int uid) {
        return checkSelfPermission(permission);
    }

    @Override
    public int checkCallingPermission(String permission) {
        return checkSelfPermission(permission);
    }

    @Override
    public int checkCallingOrSelfPermission(String permission) {
        return checkSelfPermission(permission);
    }

    @Override
    public int checkSelfPermission(String permission) {
        VirtualAppInfo latest = VirtualAppRepository.getInstance(hostBase).getCloneById(info.cloneId);
        return VirtualPermissionManager.checkClonePermission(hostBase, latest != null ? latest : info, permission);
    }

    @Override
    public boolean bindService(Intent service, ServiceConnection conn, int flags) {
        if (ActivityManagerHook.isCustomTabsServiceIntent(service)) {
            SandboxLog.i(TAG, "B4 blocked CustomTabs bindService clone=" + info.packageName + " slot=:p" + info.processSlot);
            return false;
        }
        Intent wrappedIntent = maybeWrapServiceForClone(service);
        ServiceConnection effectiveConn = maybeWrapExternalServiceConnection(wrappedIntent, conn);
        return super.bindService(wrappedIntent, effectiveConn, flags);
    }

    @Override
    public boolean bindService(Intent service, int flags, Executor executor, ServiceConnection conn) {
        if (ActivityManagerHook.isCustomTabsServiceIntent(service)) {
            SandboxLog.i(TAG, "B4 blocked CustomTabs bindService(exec) clone=" + info.packageName + " slot=:p" + info.processSlot);
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent wrappedIntent = maybeWrapServiceForClone(service);
            ServiceConnection effectiveConn = maybeWrapExternalServiceConnection(wrappedIntent, conn);
            return super.bindService(wrappedIntent, flags, executor, effectiveConn);
        }
        return bindService(service, conn, flags);
    }

    @Override
    public void unbindService(ServiceConnection conn) {
        ServiceConnection effectiveConn = conn;
        if (conn != null) {
            synchronized (serviceConnWrappers) {
                WeakReference<ServiceConnection> ref = serviceConnWrappers.remove(conn);
                ServiceConnection wrapped = ref != null ? ref.get() : null;
                if (wrapped != null) {
                    effectiveConn = wrapped;
                }
            }
        }
        super.unbindService(effectiveConn);
    }

    private ServiceConnection maybeWrapExternalServiceConnection(Intent service, ServiceConnection conn) {
        if (conn == null || service == null || StubRouter.isAlreadyWrappedStubIntent(hostBase, service)) {
            return conn;
        }
        ComponentName comp = service.getComponent();
        if (comp != null && hostBase.getPackageName().equals(comp.getPackageName())) {
            return conn;
        }
        synchronized (serviceConnWrappers) {
            WeakReference<ServiceConnection> existingRef = serviceConnWrappers.get(conn);
            ServiceConnection existing = existingRef != null ? existingRef.get() : null;
            if (existing != null) {
                return existing;
            }
            ServiceConnection wrapped = GmsBinderProxy.wrapServiceConnection(
                    conn, hostBase.getPackageName(), info.packageName);
            serviceConnWrappers.put(conn, new WeakReference<>(wrapped));
            return wrapped;
        }
    }

    private Intent maybeWrapServiceForClone(Intent service) {
        if (service == null || StubRouter.isAlreadyWrappedStubIntent(hostBase, service)) return service;
        ComponentName comp = service.getComponent();
        if (comp != null && hostBase.getPackageName().equals(comp.getPackageName())) {
            return service;
        }
        ParsedApkManifest manifest = runtime.getParsedManifest();
        boolean targetsVirtual = (comp != null && info.packageName.equals(comp.getPackageName()))
                || info.packageName.equals(service.getPackage())
                || (comp == null && manifest != null && manifest.resolveServiceForIntent(service) != null);
        if (targetsVirtual) {
            return StubRouter.wrapServiceIntent(hostBase, info,
                    StubRouter.stripInternalStubExtras(new Intent(service)));
        }
        return service;
    }

    private BroadcastReceiver wrapBroadcastReceiver(final BroadcastReceiver inner) {
        if (inner == null) return null;
        synchronized (receiverWrappers) {
            BroadcastReceiver existing = receiverWrappers.get(inner);
            if (existing != null) {
                return existing;
            }
            BroadcastReceiver wrapper = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent != null) {
                        try {
                            intent.setExtrasClassLoader(runtime.getClassLoader());
                        } catch (Throwable ignored) {
                        }
                    }
                    PendingResult pr = VirtualBroadcastManager.getPendingResultCompat(this);
                    PendingResult syntheticPr = null;
                    if (pr != null) {
                        VirtualBroadcastManager.setPendingResultCompat(inner, pr);
                    } else if (VirtualBroadcastManager.getPendingResultCompat(inner) == null) {
                        syntheticPr = VirtualBroadcastManager.createSyntheticPendingResult();
                        if (syntheticPr != null) {
                            VirtualBroadcastManager.setPendingResultCompat(inner, syntheticPr);
                        }
                    }
                    try {
                        inner.onReceive(VirtualContextWrapper.this, intent);
                    } finally {
                        if (pr != null && VirtualBroadcastManager.getPendingResultCompat(inner) == null) {
                            VirtualBroadcastManager.setPendingResultCompat(this, null);
                        } else if (syntheticPr != null
                                && VirtualBroadcastManager.getPendingResultCompat(inner) == syntheticPr) {
                            VirtualBroadcastManager.setPendingResultCompat(inner, null);
                        }
                    }
                }
            };
            receiverWrappers.put(inner, wrapper);
            return wrapper;
        }
    }

    private Intent prepareStickyResult(Intent sticky) {
        if (sticky != null) {
            try {
                sticky.setExtrasClassLoader(runtime.getClassLoader());
            } catch (Throwable ignored) {
            }
        }
        return sticky;
    }

    @Override
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        if (receiver != null && filter != null) {
            runtime.getBroadcastManager().registerDynamicReceiver(receiver, filter);
        }
        BroadcastReceiver effective = wrapBroadcastReceiver(receiver);
        return prepareStickyResult(CompatUtils.registerNotExportedReceiver(hostBase, effective, filter));
    }

    @Override
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, int flags) {
        if (receiver != null && filter != null) {
            runtime.getBroadcastManager().registerDynamicReceiver(receiver, filter);
        }
        BroadcastReceiver effective = wrapBroadcastReceiver(receiver);
        if (Build.VERSION.SDK_INT >= 33) {
            int safeFlags = (flags & (RECEIVER_EXPORTED | RECEIVER_NOT_EXPORTED)) == 0
                    ? (flags | RECEIVER_NOT_EXPORTED) : flags;
            return prepareStickyResult(hostBase.registerReceiver(effective, filter, safeFlags));
        }
        return prepareStickyResult(hostBase.registerReceiver(effective, filter));
    }

    @Override
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, String broadcastPermission, Handler scheduler) {
        if (receiver != null && filter != null) {
            runtime.getBroadcastManager().registerDynamicReceiver(receiver, filter);
        }
        BroadcastReceiver effective = wrapBroadcastReceiver(receiver);
        if (Build.VERSION.SDK_INT >= 33) {
            return prepareStickyResult(hostBase.registerReceiver(effective, filter, broadcastPermission, scheduler, RECEIVER_NOT_EXPORTED));
        }
        return prepareStickyResult(hostBase.registerReceiver(effective, filter, broadcastPermission, scheduler));
    }

    @Override
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, String broadcastPermission, Handler scheduler, int flags) {
        if (receiver != null && filter != null) {
            runtime.getBroadcastManager().registerDynamicReceiver(receiver, filter);
        }
        BroadcastReceiver effective = wrapBroadcastReceiver(receiver);
        if (Build.VERSION.SDK_INT >= 33) {
            int safeFlags = (flags & (RECEIVER_EXPORTED | RECEIVER_NOT_EXPORTED)) == 0
                    ? (flags | RECEIVER_NOT_EXPORTED) : flags;
            return prepareStickyResult(hostBase.registerReceiver(effective, filter, broadcastPermission, scheduler, safeFlags));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return prepareStickyResult(hostBase.registerReceiver(effective, filter, broadcastPermission, scheduler, flags));
        }
        return prepareStickyResult(hostBase.registerReceiver(effective, filter, broadcastPermission, scheduler));
    }

    @Override
    public void unregisterReceiver(BroadcastReceiver receiver) {
        runtime.getBroadcastManager().unregisterDynamicReceiver(receiver);
        BroadcastReceiver effective = receiver;
        if (receiver != null) {
            synchronized (receiverWrappers) {
                BroadcastReceiver wrapped = receiverWrappers.remove(receiver);
                if (wrapped != null) {
                    effective = wrapped;
                }
            }
        }
        try {
            hostBase.unregisterReceiver(effective);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void sendBroadcast(Intent intent) {
        if (runtime.getBroadcastManager().dispatchSandboxBroadcast(this, intent)) {
            return;
        }
        super.sendBroadcast(intent);
    }

    @Override
    public void sendBroadcast(Intent intent, String receiverPermission) {
        if (runtime.getBroadcastManager().dispatchSandboxBroadcast(this, intent)) {
            return;
        }
        super.sendBroadcast(intent, receiverPermission);
    }

    @Override
    public void startActivity(Intent intent) {
        startActivity(intent, null);
    }

    @Override
    public void startActivity(Intent intent, android.os.Bundle options) {
        if (intent == null) return;
        Intent prepared = prepareExternalOrVirtualStartIntent(intent);
        try {
            super.startActivity(prepared, options);
        } catch (RuntimeException firstErr) {
            boolean isNotFound = firstErr instanceof android.content.ActivityNotFoundException;
            boolean isSec = firstErr instanceof SecurityException;
            boolean isUriExposed = Build.VERSION.SDK_INT >= 24 && firstErr instanceof android.os.FileUriExposedException;
            if ((isNotFound || isSec || isUriExposed)
                    && !StubRouter.isAlreadyWrappedStubIntent(hostBase, prepared)
                    && !VirtualPermissionManager.targetsPackage(prepared, info.packageName)) {
                com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                        hostBase,
                        "INTENT_AUDIT",
                        "START_ACTIVITY_FALLBACK",
                        "Context.startActivity action=" + prepared.getAction() + " pkg=" + prepared.getPackage(),
                        firstErr.getClass().getSimpleName() + ": " + firstErr.getMessage(),
                        firstErr);
                Intent uriSafe = VirtualPermissionManager.rewriteFileUrisToContent(hostBase, prepared, info.packageName);
                if (isUriExposed && uriSafe != prepared) {
                    try {
                        super.startActivity(uriSafe, options);
                        return;
                    } catch (RuntimeException ignored) {
                    }
                }
                if (uriSafe.getComponent() != null || uriSafe.getPackage() != null) {
                    Intent fallback = new Intent(uriSafe);
                    fallback.setComponent(null);
                    fallback.setPackage(null);
                    try {
                        super.startActivity(fallback, options);
                        return;
                    } catch (RuntimeException ignored) {
                    }
                }
                Intent broadPicker = VirtualPermissionManager.buildPickerFallbackIntent(uriSafe);
                if (broadPicker != null && broadPicker != uriSafe) {
                    try {
                        super.startActivity(broadPicker, options);
                        return;
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                    hostBase,
                    "INTENT_AUDIT",
                    "START_ACTIVITY_FAILED",
                    "Context.startActivity action=" + prepared.getAction() + " comp=" + prepared.getComponent(),
                    firstErr.getClass().getSimpleName() + ": " + firstErr.getMessage(),
                    firstErr);
            throw firstErr;
        }
    }

    private Intent prepareExternalOrVirtualStartIntent(Intent intent) {
        Intent copy = new Intent(intent);
        if (StubRouter.isAlreadyWrappedStubIntent(hostBase, copy)) {
            return copy;
        }
        if (VirtualPermissionManager.isDocumentPickerIntent(copy, info.packageName)
                || Intent.ACTION_CHOOSER.equals(copy.getAction())
                || VirtualPermissionManager.isCaptureIntent(copy)) {
            copy = VirtualPermissionManager.sanitizePickerIntent(copy, info.packageName);
            SafStorageHelper.ensureInitialUriDirExists(hostBase, copy, info.packageName);
        } else if (VirtualPermissionManager.isSpecialPermissionSettingsIntent(copy)) {
            copy = VirtualPermissionManager.rewriteSpecialSettingsIntentForHost(hostBase, copy);
        } else {
            EngineFlags flags = EngineFlags.forClone(info);
            VirtualAppInfo crossClone = VirtualLauncher.findCrossCloneTargetForIntent(
                    hostBase, info, copy, flags.sdkIntercept);
            if (crossClone != null) {
                Intent safeOutbound = VirtualPermissionManager.rewriteFileUrisToContent(
                        hostBase, copy, crossClone.packageName);
                Intent crossStub = VirtualLauncher.prepareCrossCloneStubIntent(
                        hostBase, crossClone, safeOutbound, info.processSlot);
                if (crossStub != null) {
                    copy = crossStub;
                }
            }
        }
        if (!StubRouter.isAlreadyWrappedStubIntent(hostBase, copy)) {
            copy = VirtualPermissionManager.rewriteFileUrisToContent(hostBase, copy, info.packageName);
        }
        if (!(getBaseContext() instanceof android.app.Activity)) {
            copy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        return copy;
    }
}
