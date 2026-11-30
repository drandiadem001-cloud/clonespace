package com.example.clonespace.engine.hook;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AppOpsManager;
import android.content.AttributionSource;
import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;
import android.text.TextUtils;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Proxies com.android.internal.app.IAppOpsService inside :p0..:p9 sandbox processes:
 * - Rewrites any clone packageName String argument to hostPackageName before system_server IPC.
 * - Rewrites Android 12+ (API 31+) AttributionSource arguments referencing clonePkg -> hostPkg.
 * - Prevents system_server AppOpsService SecurityException on checkPackage / noteOp / startOp.
 */
public final class AppOpsManagerHook {
    private static final String TAG = "AppOpsManagerHook";

    private static volatile boolean installed = false;
    private static volatile Object cachedProxy;
    private static volatile Class<?> cachedInterface;

    private AppOpsManagerHook() {}

    public static boolean isInstalled() {
        return installed;
    }

    @SuppressLint("PrivateApi")
    public static void install(Context hostContext) {
        if (installed || hostContext == null) return;
        try {
            Context appCtx = hostContext.getApplicationContext();
            if (appCtx == null) appCtx = hostContext;
            Object rawMgr = appCtx.getSystemService(Context.APP_OPS_SERVICE);
            if (!(rawMgr instanceof AppOpsManager)) return;
            AppOpsManager aom = (AppOpsManager) rawMgr;

            Class<?> iAppOpsService = Class.forName("com.android.internal.app.IAppOpsService");
            Field serviceField = ReflectHelper.findFieldByType(aom.getClass(), iAppOpsService, "mService");
            if (serviceField == null) {
                SandboxLog.w(TAG, "IAppOpsService mService field not found");
                return;
            }
            Object rawService = serviceField.get(aom);
            if (rawService == null) {
                SandboxLog.w(TAG, "IAppOpsService rawService is null");
                return;
            }
            if (Proxy.isProxyClass(rawService.getClass())
                    && Proxy.getInvocationHandler(rawService) instanceof AppOpsInvocationHandler) {
                cachedProxy = rawService;
                cachedInterface = iAppOpsService;
                installed = true;
                return;
            }

            Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(rawService.getClass(), iAppOpsService);
            Object proxy = Proxy.newProxyInstance(
                    iAppOpsService.getClassLoader(),
                    interfaces,
                    new AppOpsInvocationHandler(appCtx, rawService)
            );
            serviceField.set(aom, proxy);
            cachedProxy = proxy;
            cachedInterface = iAppOpsService;
            installed = true;
            SandboxLog.i(TAG, "IAppOpsService hook installed");
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Failed installing AppOpsManagerHook: " + t.getMessage());
        }
    }

    public static void patchAppOpsManager(AppOpsManager aom) {
        if (aom == null || cachedProxy == null || cachedInterface == null) return;
        try {
            Field f = ReflectHelper.findFieldByType(aom.getClass(), cachedInterface, "mService");
            if (f != null && f.get(aom) != cachedProxy) {
                f.set(aom, cachedProxy);
            }
        } catch (Throwable ignored) {
        }
    }

    public static Object rewriteAttributionSource(Object arg, String clonePkg, String hostPkg) {
        if (arg == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || TextUtils.isEmpty(clonePkg) || TextUtils.isEmpty(hostPkg)) {
            return arg;
        }
        return Api31AttributionHelper.rewriteIfNeeded(arg, clonePkg, hostPkg);
    }

    private static final class Api31AttributionHelper {
        @SuppressLint("NewApi")
        static Object rewriteIfNeeded(Object arg, String clonePkg, String hostPkg) {
            if (!(arg instanceof AttributionSource)) return arg;
            AttributionSource src = (AttributionSource) arg;
            AttributionSource rewrittenNext = null;
            boolean nextChanged = false;
            AttributionSource next = src.getNext();
            if (next != null) {
                Object candidate = rewriteIfNeeded(next, clonePkg, hostPkg);
                if (candidate instanceof AttributionSource && candidate != next) {
                    rewrittenNext = (AttributionSource) candidate;
                    nextChanged = true;
                } else {
                    rewrittenNext = next;
                }
            }
            boolean selfMatches = clonePkg.equals(src.getPackageName());
            if (!selfMatches && !nextChanged) {
                return src;
            }
            try {
                int uid = selfMatches ? Process.myUid() : src.getUid();
                String pkg = selfMatches ? hostPkg : src.getPackageName();
                AttributionSource.Builder builder = new AttributionSource.Builder(uid)
                        .setPackageName(pkg)
                        .setAttributionTag(src.getAttributionTag());
                if (rewrittenNext != null) {
                    builder.setNext(rewrittenNext);
                }
                return builder.build();
            } catch (Throwable t) {
                return src;
            }
        }
    }

    private static final class AppOpsInvocationHandler implements InvocationHandler {
        private final Context hostContext;
        private final Object base;

        AppOpsInvocationHandler(Context hostContext, Object base) {
            this.hostContext = hostContext;
            this.base = base;
        }

        private static boolean isSystemAlertWindowOp(Object[] args) {
            if (args == null) return false;
            for (Object a : args) {
                if (a instanceof Integer && ((Integer) a) == 24) { // OP_SYSTEM_ALERT_WINDOW
                    return true;
                }
                if (a instanceof String && "android:system_alert_window".equals(a)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isManageExternalStorageOp(Object[] args) {
            if (args == null) return false;
            for (Object a : args) {
                if (a instanceof Integer && ((Integer) a) == 92) { // OP_MANAGE_EXTERNAL_STORAGE
                    return true;
                }
                if (a instanceof String && "android:manage_external_storage".equals(a)) {
                    return true;
                }
            }
            return false;
        }

        private static final ThreadLocal<Boolean> IN_APP_OPS = new ThreadLocal<>();

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (Boolean.TRUE.equals(IN_APP_OPS.get())) {
                return ProxyInvocationUtils.invokeTarget(base, method, args);
            }
            IN_APP_OPS.set(Boolean.TRUE);
            try {
                VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
                if (runtime != null && args != null) {
                    try {
                        VirtualAppInfo info = runtime.getAppInfo();
                        VirtualAppInfo freshInfo = info != null
                                ? VirtualAppRepository.getInstance(hostContext).getCloneById(info.cloneId)
                                : null;
                        if (freshInfo != null) info = freshInfo;

                        boolean isOpCheck = name.startsWith("check") || name.startsWith("note")
                                || name.startsWith("start") || name.startsWith("unsafeCheck");
                        if (isOpCheck && isSystemAlertWindowOp(args)) {
                            if (!VirtualPermissionManager.isPermissionSwitchAllowed(info, Manifest.permission.SYSTEM_ALERT_WINDOW)) {
                                com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                                        hostContext, "APPOPS_AUDIT", "APPOPS_DENIED",
                                        "IAppOpsService." + name + " (SYSTEM_ALERT_WINDOW)",
                                        "Blocked by per-clone permission switch", null);
                                return AppOpsManager.MODE_IGNORED;
                            }
                        } else if (isOpCheck && isManageExternalStorageOp(args)) {
                            if (!VirtualPermissionManager.isPermissionSwitchAllowed(
                                    info, VirtualPermissionManager.PERM_MANAGE_EXTERNAL_STORAGE)) {
                                com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                                        hostContext, "APPOPS_AUDIT", "APPOPS_DENIED",
                                        "IAppOpsService." + name + " (MANAGE_EXTERNAL_STORAGE)",
                                        "Blocked by per-clone permission switch", null);
                                return AppOpsManager.MODE_IGNORED;
                            }
                        }

                        String clonePkg = info != null ? info.packageName : null;
                        String hostPkg = hostContext.getPackageName();
                        if (!TextUtils.isEmpty(clonePkg) && !TextUtils.isEmpty(hostPkg)) {
                            for (int i = 0; i < args.length; i++) {
                                Object arg = args[i];
                                if (arg == null) continue;
                                if (arg instanceof String && clonePkg.equals(arg)) {
                                    args[i] = hostPkg;
                                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    args[i] = rewriteAttributionSource(arg, clonePkg, hostPkg);
                                }
                            }
                        }
                    } catch (Throwable hookEx) {
                        ProxyInvocationUtils.logHookWarning(TAG, name, hookEx);
                    }
                }
                try {
                    return ProxyInvocationUtils.invokeTarget(base, method, args);
                } catch (Throwable t) {
                    Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                    if (runtime != null && (real instanceof SecurityException || real instanceof IllegalArgumentException)) {
                        SandboxLog.w(TAG, "Isolated IAppOpsService." + name + " "
                                + real.getClass().getSimpleName() + ": " + real.getMessage());
                        com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                                hostContext, "APPOPS_AUDIT", "APPOPS_ISOLATED",
                                "IAppOpsService." + name,
                                real.getClass().getSimpleName() + ": " + real.getMessage(), real);
                        if ("checkPackage".equals(name)) {
                            return AppOpsManager.MODE_ALLOWED;
                        }
                        return ContentServiceHook.safeDefaultForReturnType(method.getReturnType());
                    }
                    throw t;
                }
            } finally {
                IN_APP_OPS.remove();
            }
        }
    }
}
