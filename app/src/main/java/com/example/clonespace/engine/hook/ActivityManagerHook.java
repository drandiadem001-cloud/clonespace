package com.example.clonespace.engine.hook;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.ContentProviderResult;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import android.text.TextUtils;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.ParsedApkManifest;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.SafStorageHelper;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hooks IActivityManager (Android 7+) and IActivityTaskManager (Android 10+):
 * - Logs every startActivit* Intent via SandboxLog.logIntentTrace.
 * - Immediately passes through sanitized file-picker/SAF Intents without virtual stub wrapping.
 * - Leaves GMS auth/sign-in Intents untouched for system GMS execution.
 * - Rewrites startActivit* / service / broadcast / ContentProvider IPCs to sandbox stubs.
 * - Intercepts ACTION_VIEW http/https, Custom Tabs intents, and ACTION_WEB_SEARCH into VirtualBrowserActivity.
 * - Rewrites special permission Settings intents to target host package.
 * - Blocks Custom Tabs bindService calls to Chrome/browsers so clones fall back to ACTION_VIEW.
 */
public final class ActivityManagerHook {
    private static final String TAG = "ActivityManagerHook";
    private static volatile boolean amsInstalled = false;
    private static volatile boolean atmInstalled = false;
    private static volatile boolean acInstalled = false;
    private static volatile Object rawActivityManagerBase;
    private static final ThreadLocal<Boolean> IN_AM_PERM_CHECK = new ThreadLocal<>();

    public static void sanitizeFallbackProviderInfo(
            ProviderInfo pi,
            String authority,
            String hostPkg,
            ApplicationInfo hostAppInfo) {
        if (pi == null) return;
        String safePkg = (hostPkg != null && !hostPkg.isEmpty()) ? hostPkg : "com.example";
        pi.authority = authority != null ? authority : "";
        pi.packageName = safePkg;
        pi.name = "com.example.clonespace.EmptyFallbackProvider";
        pi.exported = true;
        pi.enabled = true;
        pi.multiprocess = false;
        if (pi.applicationInfo == null) {
            pi.applicationInfo = hostAppInfo != null ? new ApplicationInfo(hostAppInfo) : new ApplicationInfo();
        }
        if (pi.applicationInfo.packageName == null || pi.applicationInfo.packageName.isEmpty()) {
            pi.applicationInfo.packageName = safePkg;
        }
        if (pi.applicationInfo.uid <= 0 && hostAppInfo != null && hostAppInfo.uid > 0) {
            pi.applicationInfo.uid = hostAppInfo.uid;
        }
        if (pi.applicationInfo.uid <= 0) {
            try {
                pi.applicationInfo.uid = Process.myUid();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final Set<String> BROWSER_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "org.mozilla.firefox_beta",
            "com.microsoft.emmx",
            "com.brave.browser",
            "com.opera.browser",
            "com.UCMobile.intl"
    ));

    private ActivityManagerHook() {}

    public static boolean isAmsInstalled() {
        return amsInstalled;
    }

    public static boolean isAtmInstalled() {
        return atmInstalled;
    }

    public static boolean isActivityClientInstalled() {
        return acInstalled;
    }

    public static Integer checkRawPermissionOrNull(String permission, int pid, int uid) {
        Object base = rawActivityManagerBase;
        if (base == null || permission == null) return null;
        try {
            Method m = base.getClass().getMethod("checkPermission", String.class, int.class, int.class);
            Object res = m.invoke(base, permission, pid, uid);
            return res instanceof Integer ? (Integer) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isCustomTabsServiceIntent(Intent intent) {
        if (intent == null) return false;
        String action = intent.getAction();
        if (action != null && action.contains("CustomTabsService")) {
            return true;
        }
        String pkg = intent.getPackage();
        if (pkg != null && BROWSER_PACKAGES.contains(pkg)) {
            return true;
        }
        ComponentName comp = intent.getComponent();
        return comp != null && BROWSER_PACKAGES.contains(comp.getPackageName());
    }

    public static boolean isBrowserInterceptCandidate(Intent intent, String clonePkg) {
        if (intent == null) return false;
        ComponentName comp = intent.getComponent();
        if (comp != null && (comp.getClassName().contains("VirtualBrowserActivity")
                || comp.getClassName().contains("StubActivity"))) {
            return false;
        }
        String action = intent.getAction();
        if (Intent.ACTION_WEB_SEARCH.equals(action)) {
            return true;
        }
        Bundle extras = intent.getExtras();
        boolean hasCustomTabsSession = extras != null && (
                extras.containsKey("android.support.customtabs.extra.SESSION")
                        || extras.containsKey("androidx.browser.customtabs.extra.SESSION"));
        Uri data = intent.getData();
        boolean isHttp = data != null && ("http".equalsIgnoreCase(data.getScheme())
                || "https".equalsIgnoreCase(data.getScheme()));

        if (hasCustomTabsSession && isHttp) {
            return true;
        }
        if (Intent.ACTION_VIEW.equals(action) && isHttp) {
            if (comp != null && clonePkg != null && clonePkg.equals(comp.getPackageName())) {
                return false;
            }
            return true;
        }
        return false;
    }

    public static String extractBrowserUrl(Intent intent) {
        if (intent == null) return null;
        if (Intent.ACTION_WEB_SEARCH.equals(intent.getAction())) {
            String query = intent.getStringExtra("query");
            if (!TextUtils.isEmpty(query) && (query.startsWith("http://") || query.startsWith("https://"))) {
                return query;
            }
            return "https://www.google.com/search?q=" + Uri.encode(query != null ? query : "");
        }
        Uri data = intent.getData();
        return data != null ? data.toString() : null;
    }

    @SuppressLint("PrivateApi")
    public static void install(Context hostContext) {
        Context appCtx = hostContext.getApplicationContext();
        if (appCtx == null) appCtx = hostContext;

        if (!amsInstalled) {
            try {
                Object singleton = findSingleton(
                        "android.app.ActivityManager", "IActivityManagerSingleton",
                        "android.app.ActivityManagerNative", "gDefault"
                );
                if (singleton != null) {
                    hookSingleton(singleton, "android.app.IActivityManager", appCtx);
                    amsInstalled = true;
                    SandboxLog.i(TAG, "IActivityManager hook installed");
                } else {
                    SandboxLog.diagFailure("HOOK_AMS", "ActivityManagerHook.ams", "Singleton not found", null);
                }
            } catch (Throwable t) {
                SandboxLog.diagFailure("HOOK_AMS", "ActivityManagerHook.ams", "Failed hooking IActivityManager", t);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !atmInstalled) {
            try {
                Object singleton = findSingleton(
                        "android.app.ActivityTaskManager", "IActivityTaskManagerSingleton",
                        null, null
                );
                if (singleton != null) {
                    hookSingleton(singleton, "android.app.IActivityTaskManager", appCtx);
                    atmInstalled = true;
                    SandboxLog.i(TAG, "IActivityTaskManager hook installed");
                } else {
                    SandboxLog.diagFailure("HOOK_ATM", "ActivityManagerHook.atm", "IActivityTaskManagerSingleton not found", null);
                }
            } catch (Throwable t) {
                SandboxLog.diagFailure("HOOK_ATM", "ActivityManagerHook.atm", "Failed hooking IActivityTaskManager", t);
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !acInstalled) {
            try {
                Class<?> acClass = Class.forName("android.app.ActivityClient");
                Field singletonField = ReflectHelper.findFieldByNameInHierarchy(acClass, "INTERFACE_SINGLETON");
                Object singleton = singletonField != null ? singletonField.get(null) : null;
                if (singleton != null) {
                    Object proxy = hookSingleton(singleton, "android.app.IActivityClientController", appCtx);
                    Field knownField = ReflectHelper.findFieldByNameInHierarchy(singleton.getClass(), "mKnownInstance");
                    if (knownField != null && proxy != null) {
                        knownField.set(singleton, proxy);
                    }
                    acInstalled = true;
                    SandboxLog.i(TAG, "IActivityClientController hook installed");
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "IActivityClientController hook skipped: " + t.getMessage());
            }
        }
    }

    @SuppressLint("PrivateApi")
    private static Object findSingleton(String primaryClass, String primaryField, String fallbackClass, String fallbackField) {
        Class<?> singletonBase = null;
        try {
            singletonBase = Class.forName("android.util.Singleton");
        } catch (Throwable ignored) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && primaryClass != null) {
            Object s = extractStaticSingleton(primaryClass, singletonBase, primaryField);
            if (s != null) return s;
        }
        if (fallbackClass != null) {
            Object s = extractStaticSingleton(fallbackClass, singletonBase, fallbackField);
            if (s != null) return s;
        }
        if (primaryClass != null) {
            return extractStaticSingleton(primaryClass, singletonBase, primaryField);
        }
        return null;
    }

    private static Object extractStaticSingleton(String className, Class<?> singletonBase, String preferredField) {
        try {
            Class<?> cls = Class.forName(className);
            Field f = singletonBase != null
                    ? ReflectHelper.findStaticFieldByType(cls, singletonBase, preferredField)
                    : ReflectHelper.findFieldByNameInHierarchy(cls, preferredField);
            return f != null ? f.get(null) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressLint("PrivateApi")
    private static Object hookSingleton(Object singleton, String interfaceName, Context hostContext) throws Exception {
        Class<?> singletonClass = Class.forName("android.util.Singleton");
        Method getMethod = ReflectHelper.findZeroArgMethodByReturnType(singleton.getClass(), Object.class, "get");
        if (getMethod == null) {
            getMethod = ReflectHelper.findMethod(singletonClass, "get");
        }
        if (getMethod == null) {
            throw new NoSuchMethodException("Singleton.get() not found on " + singleton.getClass().getName());
        }
        Object rawService = getMethod.invoke(singleton);
        if (rawService == null) {
            throw new IllegalStateException("Singleton.get() returned null for " + interfaceName);
        }
        if ("android.app.IActivityManager".equals(interfaceName)) {
            rawActivityManagerBase = rawService;
        }

        Field mInstanceField = ReflectHelper.findFieldByNameInHierarchy(singleton.getClass(), "mInstance");
        if (mInstanceField == null) {
            for (Field f : ReflectHelper.findAllFieldsByType(singleton.getClass(), Object.class)) {
                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())
                        && !java.lang.reflect.Modifier.isFinal(f.getModifiers())) {
                    mInstanceField = f;
                    break;
                }
            }
        }
        if (mInstanceField == null) {
            throw new NoSuchFieldException("mInstance not found on " + singleton.getClass().getName());
        }

        Class<?> serviceInterface = Class.forName(interfaceName);
        Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(rawService.getClass(), serviceInterface);

        Object proxy = Proxy.newProxyInstance(
                serviceInterface.getClassLoader(),
                interfaces,
                new AmInvocationHandler(hostContext, rawService)
        );
        mInstanceField.set(singleton, proxy);
        return proxy;
    }

    public static String rewriteCallingPackageResult(
            Object rawResult,
            String hostPkg,
            String clonePkg,
            VirtualInstrumentation.CallerRecord callerRecord) {
        if (clonePkg == null || clonePkg.isEmpty()) {
            return rawResult instanceof String ? (String) rawResult : null;
        }
        if (rawResult instanceof String) {
            String pkg = (String) rawResult;
            if (hostPkg != null && !hostPkg.isEmpty() && hostPkg.equals(pkg)) {
                return clonePkg;
            }
            return pkg;
        }
        if (rawResult == null && callerRecord != null && callerRecord.forResult
                && callerRecord.clonePkg != null && !callerRecord.clonePkg.isEmpty()) {
            return callerRecord.clonePkg;
        }
        return null;
    }

    public static String resolveCallingActivityClassName(
            String rawClassName,
            VirtualAppInfo info,
            VirtualInstrumentation.CallerRecord callerRecord) {
        String fallbackClass = (callerRecord != null && callerRecord.callerClass != null && !callerRecord.callerClass.isEmpty())
                ? callerRecord.callerClass
                : (info != null ? info.launchActivity : null);
        if (rawClassName != null
                && !rawClassName.contains(".stub.StubActivity")
                && !rawClassName.contains("PermissionProxyActivity")) {
            return rawClassName;
        }
        return (fallbackClass != null && !fallbackClass.isEmpty()) ? fallbackClass : rawClassName;
    }

    public static ComponentName rewriteCallingActivityResult(
            Object rawResult,
            String hostPkg,
            VirtualAppInfo info,
            VirtualInstrumentation.CallerRecord callerRecord) {
        String clonePkg = info != null ? info.packageName : (callerRecord != null ? callerRecord.clonePkg : null);
        String fallbackClass = (callerRecord != null && callerRecord.callerClass != null && !callerRecord.callerClass.isEmpty())
                ? callerRecord.callerClass
                : (info != null ? info.launchActivity : null);
        if (rawResult instanceof ComponentName) {
            ComponentName cn = (ComponentName) rawResult;
            if (hostPkg != null && !hostPkg.isEmpty() && hostPkg.equals(cn.getPackageName())
                    && clonePkg != null && !clonePkg.isEmpty()) {
                String cls = resolveCallingActivityClassName(cn.getClassName(), info, callerRecord);
                return new ComponentName(clonePkg, cls);
            }
            return cn;
        }
        if (rawResult == null && callerRecord != null && callerRecord.forResult
                && clonePkg != null && !clonePkg.isEmpty()
                && fallbackClass != null && !fallbackClass.isEmpty()) {
            return new ComponentName(clonePkg, fallbackClass);
        }
        return null;
    }

    public static void rewriteRunningAppProcesses(List<?> procs, String clonePkg, int targetPid) {
        if (procs == null || clonePkg == null || clonePkg.isEmpty()) return;
        for (Object obj : procs) {
            if (obj instanceof android.app.ActivityManager.RunningAppProcessInfo) {
                android.app.ActivityManager.RunningAppProcessInfo p =
                        (android.app.ActivityManager.RunningAppProcessInfo) obj;
                if (p.pid == targetPid) {
                    p.processName = clonePkg;
                    p.pkgList = new String[]{clonePkg};
                }
            }
        }
    }

    private static final class AmInvocationHandler implements InvocationHandler {
        private final Context hostContext;
        private final Object base;

        AmInvocationHandler(Context hostContext, Object base) {
            this.hostContext = hostContext;
            this.base = base;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
            EngineFlags flags = EngineFlags.forRuntime(runtime);
            boolean isContentProviderCall = ("getContentProvider".equals(name) || "getContentProviderExternal".equals(name));
            boolean isVirtualProviderTarget = false;
            String requestedAuthority = null;

            if (runtime != null && args != null) {
                VirtualAppInfo info = runtime.getAppInfo();
                try {
                    if (name.startsWith("startActivit")) {
                        rewriteCallingPackage(args, info.packageName);
                        rewriteAnyIntentArgs(args, runtime, flags);
                    } else if (name.startsWith("bindService") || "bindIsolatedService".equals(name)) {
                        if (flags.sdkIntercept) {
                            for (Object arg : args) {
                                if (arg instanceof Intent && isCustomTabsServiceIntent((Intent) arg)) {
                                    SandboxLog.i(TAG, "Blocked CustomTabs bindService (AMS) clone="
                                            + info.packageName + " slot=:p" + info.processSlot);
                                    if (boolean.class.equals(method.getReturnType()) || Boolean.class.equals(method.getReturnType())) {
                                        return false;
                                    }
                                    return 0;
                                }
                            }
                        }
                        rewriteCallingPackage(args, info.packageName);
                        rewriteServiceIntent(args, runtime);
                        maybeWrapExternalIServiceConnection(args, info.packageName);
                    } else if ("unbindService".equals(name)) {
                        maybeMapWrappedIServiceConnection(args);
                    } else if ("startService".equals(name)
                            || "stopService".equals(name)
                            || "startForegroundService".equals(name)
                            || "setServiceForeground".equals(name)) {
                        rewriteCallingPackage(args, info.packageName);
                        rewriteServiceIntent(args, runtime);
                    } else if (name.startsWith("broadcastIntent")) {
                        rewriteCallingPackage(args, info.packageName);
                        if (tryInterceptBroadcast(args, runtime)) {
                            return 0;
                        }
                    } else if (name.startsWith("registerReceiver")
                            || "unregisterReceiver".equals(name)
                            || name.startsWith("getIntentSender")) {
                        rewriteCallingPackage(args, info.packageName);
                    } else if (isContentProviderCall) {
                        requestedAuthority = extractRequestedAuthority(args);
                        isVirtualProviderTarget = isVirtualProviderAuthority(requestedAuthority, runtime);
                        rewriteCallingPackage(args, info.packageName);
                        rewriteContentProviderAuthority(args, runtime);
                    } else if ("checkPermission".equals(name) && args.length >= 1 && args[0] instanceof String) {
                        if (!Boolean.TRUE.equals(IN_AM_PERM_CHECK.get())
                                && !VirtualPermissionManager.isCheckingClonePermission()) {
                            IN_AM_PERM_CHECK.set(Boolean.TRUE);
                            try {
                                VirtualAppInfo latest = VirtualAppRepository.getInstance(hostContext).getCloneById(info.cloneId);
                                return VirtualPermissionManager.checkClonePermission(
                                        hostContext, latest != null ? latest : info, (String) args[0]);
                            } finally {
                                IN_AM_PERM_CHECK.remove();
                            }
                        }
                    } else if ("checkUriPermission".equals(name)
                            || "checkGrantUriPermission".equals(name)
                            || "grantUriPermission".equals(name)
                            || "revokeUriPermission".equals(name)
                            || "takePersistableUriPermission".equals(name)
                            || "releasePersistableUriPermission".equals(name)
                            || "getPersistedUriPermissions".equals(name)
                            || "getUriPermissions".equals(name)) {
                        rewriteCallingPackage(args, info.packageName);
                    } else if ("getHistoricalProcessExitReasons".equals(name)
                            || "getHistoricalProcessExitReasonsWithFilter".equals(name)
                            || "setProcessStateSummary".equals(name)) {
                        rewriteCallingPackage(args, info.packageName);
                    }
                } catch (Throwable t) {
                    ProxyInvocationUtils.logHookWarning(TAG, name, t);
                }
            }
            if (runtime != null && ("checkUriPermission".equals(name)
                    || "checkGrantUriPermission".equals(name)
                    || "grantUriPermission".equals(name)
                    || "revokeUriPermission".equals(name)
                    || "takePersistableUriPermission".equals(name)
                    || "releasePersistableUriPermission".equals(name)
                    || "getPersistedUriPermissions".equals(name)
                    || "getUriPermissions".equals(name))) {
                try {
                    return ProxyInvocationUtils.invokeTarget(base, method, args);
                } catch (Throwable t) {
                    Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                    if (real instanceof SecurityException || real instanceof IllegalArgumentException) {
                        SandboxLog.w(TAG, "Isolated AMS URI grant " + name + ": " + real.getMessage());
                        com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                                hostContext, "AM_AUDIT", "AMS_URI_ISOLATED",
                                "IActivityManager." + name, real.getMessage(), real);
                        if ("getPersistedUriPermissions".equals(name) || "getUriPermissions".equals(name)) {
                            return wrapEmptyParceledListSlice(method);
                        }
                        if ("checkUriPermission".equals(name) || "checkGrantUriPermission".equals(name)) {
                            return android.content.pm.PackageManager.PERMISSION_DENIED;
                        }
                        return ContentServiceHook.safeDefaultForReturnType(method.getReturnType());
                    }
                    throw t;
                }
            }
            if (runtime != null && ("getHistoricalProcessExitReasons".equals(name)
                    || "getHistoricalProcessExitReasonsWithFilter".equals(name)
                    || "setProcessStateSummary".equals(name))) {
                try {
                    return ProxyInvocationUtils.invokeTarget(base, method, args);
                } catch (Throwable t) {
                    Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                    if (real instanceof SecurityException) {
                        SandboxLog.w(TAG, "Suppressed AMS DUMP SecurityException on " + name + ": " + real.getMessage());
                        com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                                hostContext, "AM_AUDIT", "AMS_DUMP_DENIED",
                                "IActivityManager." + name, real.getMessage(), real);
                        if ("setProcessStateSummary".equals(name)) {
                            return null;
                        }
                        return wrapEmptyParceledListSlice(method);
                    }
                    throw t;
                }
            }
            if (runtime != null && isContentProviderCall && !isVirtualProviderTarget) {
                try {
                    Object holder = ProxyInvocationUtils.invokeTarget(base, method, args);
                    if (holder != null) {
                        wrapContentProviderHolder(holder, hostContext.getPackageName(), runtime.getAppInfo().packageName);
                    }
                    return holder;
                } catch (Throwable t) {
                    Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                    if (real instanceof SecurityException) {
                        SandboxLog.w(TAG, "Isolated external ContentProvider SecurityException auth="
                                + requestedAuthority + ": " + real.getMessage());
                        com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                                hostContext, "CONTENT_PROVIDER", "PROVIDER_ISOLATED",
                                "IActivityManager." + name + " auth=" + requestedAuthority,
                                real.getMessage(), real);
                        return buildFallbackContentProviderHolder(
                                method.getReturnType(), requestedAuthority,
                                hostContext.getPackageName(), runtime.getAppInfo().packageName,
                                hostContext.getApplicationInfo());
                    }
                    throw t;
                }
            }
            if (runtime != null && (name.startsWith("broadcastIntent") || name.startsWith("registerReceiver"))) {
                try {
                    return ProxyInvocationUtils.invokeTarget(base, method, args);
                } catch (Throwable t) {
                    Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                    if (real instanceof SecurityException) {
                        SandboxLog.w(TAG, "Isolated AMS " + name + " SecurityException: " + real.getMessage());
                        return ContentServiceHook.safeDefaultForReturnType(method.getReturnType());
                    }
                    throw t;
                }
            }
            Object result = ProxyInvocationUtils.invokeTarget(base, method, args);
            if (runtime != null) {
                VirtualAppInfo info = runtime.getAppInfo();
                String hostPkg = hostContext.getPackageName();
                IBinder token = (args != null && args.length > 0 && args[0] instanceof IBinder)
                        ? (IBinder) args[0] : null;
                if ("getCallingPackage".equals(name)) {
                    return rewriteCallingPackageResult(
                            result, hostPkg, info.packageName, VirtualInstrumentation.getCallerRecordForToken(token));
                } else if ("getLaunchedFromPackage".equals(name)) {
                    if (result instanceof String && hostPkg.equals(result) && !TextUtils.isEmpty(info.packageName)) {
                        return info.packageName;
                    }
                } else if ("getCallingActivity".equals(name)) {
                    return rewriteCallingActivityResult(
                            result, hostPkg, info, VirtualInstrumentation.getCallerRecordForToken(token));
                } else if ("getRunningAppProcesses".equals(name) && result instanceof List) {
                    rewriteRunningAppProcesses((List<?>) result, info.packageName, Process.myPid());
                }
            }
            return result;
        }

        private Object wrapEmptyParceledListSlice(Method method) {
            Class<?> ret = method.getReturnType();
            if (List.class.isAssignableFrom(ret)) {
                return Collections.emptyList();
            }
            try {
                Class<?> sliceClass = Class.forName("android.content.pm.ParceledListSlice");
                try {
                    Method emptyMethod = sliceClass.getMethod("emptyList");
                    return emptyMethod.invoke(null);
                } catch (Throwable ignored) {
                    Constructor<?> ctor = sliceClass.getConstructor(List.class);
                    return ctor.newInstance(new ArrayList<>());
                }
            } catch (Throwable ignored) {
                return null;
            }
        }

        private void rewriteCallingPackage(Object[] args, String virtualPkg) {
            if (virtualPkg == null) return;
            String hostPkg = hostContext.getPackageName();
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof String && virtualPkg.equals(args[i])) {
                    args[i] = hostPkg;
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && args[i] != null) {
                    args[i] = AppOpsManagerHook.rewriteAttributionSource(args[i], virtualPkg, hostPkg);
                }
            }
        }

        private void maybeWrapExternalIServiceConnection(Object[] args, String clonePkg) {
            if (args == null) return;
            String hostPkg = hostContext.getPackageName();
            boolean targetsHostOrStub = false;
            for (Object arg : args) {
                if (arg instanceof Intent) {
                    Intent intent = (Intent) arg;
                    if (StubRouter.isAlreadyWrappedStubIntent(hostContext, intent)) {
                        targetsHostOrStub = true;
                        break;
                    }
                    ComponentName comp = intent.getComponent();
                    if (comp != null && hostPkg.equals(comp.getPackageName())) {
                        targetsHostOrStub = true;
                        break;
                    }
                }
            }
            if (targetsHostOrStub) return;

            Class<?> iServiceConnCls = null;
            try {
                iServiceConnCls = Class.forName("android.app.IServiceConnection");
            } catch (Throwable ignored) {
            }
            for (int i = 0; i < args.length; i++) {
                Object arg = args[i];
                if (arg == null || Proxy.isProxyClass(arg.getClass())) continue;
                if ((iServiceConnCls != null && iServiceConnCls.isInstance(arg))
                        || arg.getClass().getName().contains("InnerConnection")) {
                    args[i] = GmsBinderProxy.wrapIServiceConnection(arg, hostPkg, clonePkg);
                }
            }
        }

        private void maybeMapWrappedIServiceConnection(Object[] args) {
            if (args == null) return;
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof android.os.IInterface) {
                    args[i] = GmsBinderProxy.findWrappedIServiceConnection(args[i]);
                }
            }
        }

        private void rewriteAnyIntentArgs(Object[] args, VirtualAppRuntime runtime, EngineFlags flags) {
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Intent) {
                    args[i] = maybeWrapActivityIntent((Intent) args[i], runtime, flags);
                } else if (args[i] instanceof Intent[]) {
                    Intent[] arr = (Intent[]) args[i];
                    for (int j = 0; j < arr.length; j++) {
                        arr[j] = maybeWrapActivityIntent(arr[j], runtime, flags);
                    }
                }
            }
        }

        private Intent maybeWrapActivityIntent(Intent intent, VirtualAppRuntime runtime, EngineFlags flags) {
            if (intent == null) return null;
            VirtualAppInfo info = runtime.getAppInfo();
            if (StubRouter.isAlreadyWrappedStubIntent(hostContext, intent)) {
                return intent;
            }

            // Document / File / Media pickers & choosers & capture -> sanitize explicit file manager target and pass straight to system
            if (flags.pickerBrowserIntercept && (VirtualPermissionManager.isDocumentPickerIntent(intent, info.packageName)
                    || Intent.ACTION_CHOOSER.equals(intent.getAction())
                    || VirtualPermissionManager.isCaptureIntent(intent))) {
                Intent sanitized = VirtualPermissionManager.rewriteFileUrisToContent(
                        hostContext,
                        VirtualPermissionManager.sanitizePickerIntent(intent, info.packageName),
                        info.packageName);
                SafStorageHelper.ensureInitialUriDirExists(hostContext, sanitized, info.packageName);
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, sanitized, "AMS.pickerImmediate", null);
                return sanitized;
            }

            // GMS Auth / Sign-In -> never hijack into virtual stub
            if (VirtualPermissionManager.isGmsAuthIntent(intent, info.packageName)) {
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "AMS.gmsAuthPassthrough", null);
                return intent;
            }

            // Browser intercept
            if (flags.pickerBrowserIntercept && isBrowserInterceptCandidate(intent, info.packageName)) {
                String url = extractBrowserUrl(intent);
                if (!TextUtils.isEmpty(url)) {
                    SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "AMS.virtualBrowser", null);
                    return StubRouter.wrapBrowserIntent(hostContext, info, url);
                }
            }

            // Special Settings rewrite
            if (VirtualPermissionManager.isSpecialPermissionSettingsIntent(intent)) {
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "AMS.specialSettings", null);
                return VirtualPermissionManager.rewriteSpecialSettingsIntentForHost(hostContext, intent);
            }

            ComponentName comp = intent.getComponent();
            String hostPkg = hostContext.getPackageName();
            if (comp != null && hostPkg.equals(comp.getPackageName())) {
                return intent;
            }

            // Cross-clone launch: one cloned app opening another cloned app
            VirtualAppInfo crossClone = VirtualLauncher.findCrossCloneTargetForIntent(
                    hostContext, info, intent, flags.sdkIntercept);
            if (crossClone != null) {
                Intent safeOutbound = VirtualPermissionManager.rewriteFileUrisToContent(
                        hostContext, intent, crossClone.packageName);
                Intent crossStub = VirtualLauncher.prepareCrossCloneStubIntent(
                        hostContext, crossClone, safeOutbound, info.processSlot);
                if (crossStub != null) {
                    SandboxLog.logIntentTrace(info.packageName, info.processSlot, crossStub,
                            "AMS.crossClone->" + crossClone.packageName, null);
                    return crossStub;
                }
            }

            if (VirtualPermissionManager.isExternalSystemIntent(intent, info.packageName, hostPkg)) {
                Intent contentSafe = VirtualPermissionManager.rewriteFileUrisToContent(
                        hostContext, intent, info.packageName);
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, contentSafe, "AMS.externalSystemPassthrough", null);
                return contentSafe;
            }

            ParsedApkManifest manifest = runtime.getParsedManifest();
            boolean targetsVirtual = false;
            if (comp != null && info.packageName.equals(comp.getPackageName())) {
                targetsVirtual = true;
            } else if (info.packageName.equals(intent.getPackage())) {
                targetsVirtual = true;
            } else if (comp == null && manifest != null && manifest.resolveActivityForIntent(intent) != null) {
                targetsVirtual = true;
            }

            if (!targetsVirtual) {
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "AMS.systemPassthrough", null);
                return intent;
            }

            String targetClass = comp != null ? comp.getClassName() : manifest.resolveActivityForIntent(intent);
            if (targetClass == null || targetClass.isEmpty()) {
                targetClass = info.launchActivity;
            }
            Intent realCopy = StubRouter.stripInternalStubExtras(new Intent(intent));
            if (targetClass != null && !targetClass.isEmpty()) {
                realCopy.setComponent(new ComponentName(info.packageName, targetClass));
            }
            ActivityInfo targetInfo = manifest != null ? manifest.activityMap.get(targetClass) : null;
            String liveStub = VirtualInstrumentation.findLiveStubForVirtualClass(targetClass);
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "AMS.virtualActivity", null);
            return StubRouter.wrapActivityIntent(hostContext, info, realCopy, targetInfo, liveStub);
        }

        private void rewriteServiceIntent(Object[] args, VirtualAppRuntime runtime) {
            VirtualAppInfo info = runtime.getAppInfo();
            ParsedApkManifest manifest = runtime.getParsedManifest();
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof Intent) {
                    Intent intent = (Intent) args[i];
                    if (StubRouter.isAlreadyWrappedStubIntent(hostContext, intent)) continue;
                    ComponentName comp = intent.getComponent();
                    if (comp != null && hostContext.getPackageName().equals(comp.getPackageName())) continue;

                    boolean targetsVirtual = (comp != null && info.packageName.equals(comp.getPackageName()))
                            || info.packageName.equals(intent.getPackage())
                            || (comp == null && manifest != null && manifest.resolveServiceForIntent(intent) != null);
                    if (targetsVirtual) {
                        SandboxLog.i(TAG, "Proxying service -> stub: " + (comp != null ? comp.getClassName() : intent.getAction()));
                        args[i] = StubRouter.wrapServiceIntent(hostContext, info,
                                StubRouter.stripInternalStubExtras(new Intent(intent)));
                    }
                }
            }
        }

        private boolean tryInterceptBroadcast(Object[] args, VirtualAppRuntime runtime) {
            for (Object arg : args) {
                if (arg instanceof Intent) {
                    Intent intent = (Intent) arg;
                    ComponentName comp = intent.getComponent();
                    boolean targetsVirtual = (comp != null && runtime.getAppInfo().packageName.equals(comp.getPackageName()))
                            || runtime.getAppInfo().packageName.equals(intent.getPackage());
                    if (targetsVirtual) {
                        runtime.getBroadcastManager().dispatchSandboxBroadcast(runtime.getVirtualContext(), intent);
                        return true;
                    }
                    if (runtime.getBroadcastManager().dispatchSandboxBroadcast(runtime.getVirtualContext(), intent)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private String extractRequestedAuthority(Object[] args) {
            if (args == null) return null;
            for (Object arg : args) {
                if (arg instanceof String && !TextUtils.isEmpty((String) arg)) {
                    String s = (String) arg;
                    if (!hostContext.getPackageName().equals(s)) {
                        return s;
                    }
                }
            }
            return null;
        }

        private boolean isVirtualProviderAuthority(String authority, VirtualAppRuntime runtime) {
            if (TextUtils.isEmpty(authority) || runtime == null) return false;
            ParsedApkManifest manifest = runtime.getParsedManifest();
            return manifest != null && manifest.providerAuthorityMap.containsKey(authority);
        }

        private void rewriteContentProviderAuthority(Object[] args, VirtualAppRuntime runtime) {
            ParsedApkManifest manifest = runtime.getParsedManifest();
            if (manifest == null) return;
            for (int i = 0; i < args.length; i++) {
                if (args[i] instanceof String) {
                    String auth = (String) args[i];
                    if (manifest.providerAuthorityMap.containsKey(auth)) {
                        String stubAuth = StubRouter.getStubProviderAuthority(hostContext, runtime.getAppInfo().processSlot);
                        SandboxLog.i(TAG, "Redirecting ContentProvider " + auth + " -> " + stubAuth);
                        args[i] = stubAuth;
                        break;
                    }
                }
            }
        }

        private void wrapContentProviderHolder(Object holder, String hostPkg, String clonePkg) {
            try {
                Field infoField = ReflectHelper.findFieldByType(holder.getClass(), ProviderInfo.class, "info");
                if (infoField != null) {
                    Object infoObj = infoField.get(holder);
                    if (infoObj instanceof ProviderInfo) {
                        ProviderInfo pi = (ProviderInfo) infoObj;
                        if (pi.applicationInfo == null) {
                            ApplicationInfo hostAi = hostContext.getApplicationInfo();
                            pi.applicationInfo = hostAi != null ? new ApplicationInfo(hostAi) : new ApplicationInfo();
                            if (pi.applicationInfo.packageName == null || pi.applicationInfo.packageName.isEmpty()) {
                                pi.applicationInfo.packageName = !TextUtils.isEmpty(pi.packageName) ? pi.packageName : hostPkg;
                            }
                            if (pi.applicationInfo.uid <= 0) {
                                try {
                                    pi.applicationInfo.uid = Process.myUid();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                    }
                }
                Class<?> iContentProviderCls = Class.forName("android.content.IContentProvider");
                Field providerField = ReflectHelper.findFieldByType(holder.getClass(), iContentProviderCls, "provider");
                if (providerField == null) return;
                Object rawProvider = providerField.get(holder);
                if (rawProvider == null) return;
                if (Proxy.isProxyClass(rawProvider.getClass())
                        && Proxy.getInvocationHandler(rawProvider) instanceof ExternalContentProviderHandler) {
                    return;
                }
                Object wrapped = wrapExternalIContentProvider(rawProvider, iContentProviderCls, hostPkg, clonePkg);
                if (wrapped != null) {
                    providerField.set(holder, wrapped);
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "wrapContentProviderHolder skipped: " + t.getMessage());
            }
        }

        private Object buildFallbackContentProviderHolder(
                Class<?> holderClass,
                String authority,
                String hostPkg,
                String clonePkg,
                ApplicationInfo hostAppInfo) {
            try {
                Class<?> iContentProviderCls = Class.forName("android.content.IContentProvider");
                ProviderInfo pi = new ProviderInfo();
                sanitizeFallbackProviderInfo(pi, authority, hostPkg, hostAppInfo);

                Constructor<?> ctor = null;
                try {
                    ctor = holderClass.getDeclaredConstructor(ProviderInfo.class);
                } catch (Throwable ignored) {
                }
                if (ctor == null) {
                    for (Constructor<?> c : holderClass.getDeclaredConstructors()) {
                        if (c.getParameterTypes().length == 0) {
                            ctor = c;
                            break;
                        }
                    }
                }
                if (ctor == null) return null;
                ctor.setAccessible(true);
                Object holder = ctor.getParameterTypes().length == 1
                        ? ctor.newInstance(pi)
                        : ctor.newInstance();

                Field infoField = ReflectHelper.findFieldByType(holderClass, ProviderInfo.class, "info");
                if (infoField != null) {
                    Object existing = infoField.get(holder);
                    if (existing == null) {
                        infoField.set(holder, pi);
                    } else if (existing instanceof ProviderInfo && ((ProviderInfo) existing).applicationInfo == null) {
                        ((ProviderInfo) existing).applicationInfo = pi.applicationInfo;
                    }
                }
                Field noReleaseField = ReflectHelper.findFieldByNameInHierarchy(holderClass, "noReleaseNeeded");
                if (noReleaseField != null && (boolean.class.equals(noReleaseField.getType())
                        || Boolean.class.equals(noReleaseField.getType()))) {
                    noReleaseField.set(holder, true);
                }
                Field providerField = ReflectHelper.findFieldByType(holderClass, iContentProviderCls, "provider");
                if (providerField != null) {
                    providerField.set(holder, wrapExternalIContentProvider(null, iContentProviderCls, hostPkg, clonePkg));
                }
                return holder;
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Failed creating fallback ContentProviderHolder: " + t.getMessage());
                return null;
            }
        }

        private Object wrapExternalIContentProvider(
                Object rawProvider,
                Class<?> iContentProviderCls,
                String hostPkg,
                String clonePkg) {
            Class<?>[] interfaces = rawProvider != null
                    ? ReflectHelper.collectAllInterfaces(rawProvider.getClass(), iContentProviderCls)
                    : new Class<?>[]{iContentProviderCls};
            return Proxy.newProxyInstance(
                    iContentProviderCls.getClassLoader(),
                    interfaces,
                    new ExternalContentProviderHandler(rawProvider, hostPkg, clonePkg)
            );
        }
    }

    private static final class ExternalContentProviderHandler implements InvocationHandler {
        private final Object base;
        private final String hostPkg;
        private final String clonePkg;
        private final IBinder fallbackBinder = new Binder();

        ExternalContentProviderHandler(Object base, String hostPkg, String clonePkg) {
            this.base = base;
            this.hostPkg = hostPkg;
            this.clonePkg = clonePkg;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("asBinder".equals(name) && (args == null || args.length == 0)) {
                if (base instanceof IInterface) {
                    return ((IInterface) base).asBinder();
                }
                return fallbackBinder;
            }
            if (base == null) {
                return safeFallbackResult(method, name);
            }
            if (args != null && !TextUtils.isEmpty(clonePkg) && !TextUtils.isEmpty(hostPkg)) {
                for (int i = 0; i < args.length; i++) {
                    Object arg = args[i];
                    if (arg == null) continue;
                    if (arg instanceof String && clonePkg.equals(arg)) {
                        args[i] = hostPkg;
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        args[i] = AppOpsManagerHook.rewriteAttributionSource(arg, clonePkg, hostPkg);
                    }
                }
            }
            try {
                return ProxyInvocationUtils.invokeTarget(base, method, args);
            } catch (Throwable t) {
                Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                if (real instanceof SecurityException) {
                    SandboxLog.w(TAG, "Isolated IContentProvider SecurityException on "
                            + name + ": " + real.getMessage());
                    return safeFallbackResult(method, name);
                }
                throw t;
            }
        }

        private Object safeFallbackResult(Method method, String name) {
            Class<?> ret = method.getReturnType();
            if ("query".equals(name)) {
                return new MatrixCursor(new String[0]);
            }
            if ("call".equals(name) && Bundle.class.isAssignableFrom(ret)) {
                return new Bundle();
            }
            if (ContentProviderResult[].class.equals(ret)) {
                return new ContentProviderResult[0];
            }
            return ContentServiceHook.safeDefaultForReturnType(ret);
        }
    }
}
