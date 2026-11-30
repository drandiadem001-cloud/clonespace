package com.example.clonespace.engine.hook;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.view.WindowManager;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Coordinates floating overlay windows (SYSTEM_ALERT_WINDOW) and WindowManager IPC inside :p0..:p9:
 * - Hooks WindowManagerGlobal.sWindowManagerService (IWindowManager) and sWindowSession (IWindowSession).
 * - Wraps Context.WINDOW_SERVICE WindowManager instances returned to cloned Activities/Services/Views.
 * - Rewrites WindowManager.LayoutParams.packageName -> hostPackageName so WMS UID checks pass.
 * - Upgrades deprecated overlay types (TYPE_PHONE, TYPE_SYSTEM_ALERT, TYPE_TOAST, etc.)
 *   to TYPE_APPLICATION_OVERLAY on Android 8.0+ (API 26+) so legacy floating menus & mod overlays
 *   like libSPINOX.so render reliably over other apps and games.
 */
public final class WindowManagerHook {
    private static final String TAG = "WindowManagerHook";

    @SuppressWarnings("deprecation")
    private static final int TYPE_PHONE = WindowManager.LayoutParams.TYPE_PHONE; // 2002
    @SuppressWarnings("deprecation")
    private static final int TYPE_SYSTEM_ALERT = WindowManager.LayoutParams.TYPE_SYSTEM_ALERT; // 2003
    @SuppressWarnings("deprecation")
    private static final int TYPE_TOAST = WindowManager.LayoutParams.TYPE_TOAST; // 2005
    @SuppressWarnings("deprecation")
    private static final int TYPE_SYSTEM_OVERLAY = WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY; // 2006
    @SuppressWarnings("deprecation")
    private static final int TYPE_PRIORITY_PHONE = WindowManager.LayoutParams.TYPE_PRIORITY_PHONE; // 2007
    @SuppressWarnings("deprecation")
    private static final int TYPE_SYSTEM_ERROR = WindowManager.LayoutParams.TYPE_SYSTEM_ERROR; // 2010
    public static final int TYPE_APPLICATION_OVERLAY = 2038;

    private static volatile boolean installed = false;
    private static final Map<Object, WeakReference<Object>> WRAPPED_WM_CACHE = new WeakHashMap<>();

    private WindowManagerHook() {}

    public static boolean isInstalled() {
        return installed;
    }

    @SuppressLint("PrivateApi")
    public static void install(Context hostContext) {
        if (installed || hostContext == null) return;
        Context appCtx = hostContext.getApplicationContext();
        if (appCtx == null) appCtx = hostContext;

        boolean wmHooked = false;
        boolean sessionHooked = false;
        try {
            Class<?> wmgClass = Class.forName("android.view.WindowManagerGlobal");

            try {
                Method getWms = ReflectHelper.findMethod(wmgClass, "getWindowManagerService");
                if (getWms != null) getWms.invoke(null);
            } catch (Throwable ignored) {
            }

            Class<?> iWmCls = Class.forName("android.view.IWindowManager");
            Field sWmsField = ReflectHelper.findStaticFieldByType(wmgClass, iWmCls, "sWindowManagerService");
            if (sWmsField != null) {
                Object rawWms = sWmsField.get(null);
                if (rawWms != null) {
                    if (!Proxy.isProxyClass(rawWms.getClass())
                            || !(Proxy.getInvocationHandler(rawWms) instanceof WindowBinderInvocationHandler)) {
                        Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(rawWms.getClass(), iWmCls);
                        Object proxy = Proxy.newProxyInstance(
                                iWmCls.getClassLoader(),
                                interfaces,
                                new WindowBinderInvocationHandler(appCtx, "IWindowManager", rawWms)
                        );
                        sWmsField.set(null, proxy);
                    }
                    wmHooked = true;
                }
            }

            try {
                Method getSession = ReflectHelper.findMethod(wmgClass, "getWindowSession");
                if (getSession != null) getSession.invoke(null);
            } catch (Throwable ignored) {
            }

            Class<?> iSessionCls = Class.forName("android.view.IWindowSession");
            Field sSessionField = ReflectHelper.findStaticFieldByType(wmgClass, iSessionCls, "sWindowSession");
            if (sSessionField != null) {
                Object rawSession = sSessionField.get(null);
                if (rawSession != null) {
                    if (!Proxy.isProxyClass(rawSession.getClass())
                            || !(Proxy.getInvocationHandler(rawSession) instanceof WindowBinderInvocationHandler)) {
                        Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(rawSession.getClass(), iSessionCls);
                        Object proxy = Proxy.newProxyInstance(
                                iSessionCls.getClassLoader(),
                                interfaces,
                                new WindowBinderInvocationHandler(appCtx, "IWindowSession", rawSession)
                        );
                        sSessionField.set(null, proxy);
                    }
                    sessionHooked = true;
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "WindowManagerGlobal hook partial/skipped: " + t.getMessage());
        }
        installed = wmHooked || sessionHooked;
        SandboxLog.i(TAG, "WindowManagerHook installed: wms=" + wmHooked + " session=" + sessionHooked);
    }

    /**
     * Wraps a Context.WINDOW_SERVICE WindowManager instance so cloned views calling addView/updateViewLayout
     * automatically sanitize LayoutParams (packageName + Android 8+ TYPE_APPLICATION_OVERLAY upgrade).
     */
    public static Object wrapWindowManager(Context hostContext, Object rawWindowManager) {
        if (rawWindowManager == null) return null;
        if (Proxy.isProxyClass(rawWindowManager.getClass())
                && Proxy.getInvocationHandler(rawWindowManager) instanceof WindowManagerWrapperHandler) {
            return rawWindowManager;
        }
        synchronized (WRAPPED_WM_CACHE) {
            WeakReference<Object> ref = WRAPPED_WM_CACHE.get(rawWindowManager);
            Object cached = ref != null ? ref.get() : null;
            if (cached != null) {
                return cached;
            }
        }
        try {
            Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(
                    rawWindowManager.getClass(), WindowManager.class);
            Object proxy = Proxy.newProxyInstance(
                    WindowManager.class.getClassLoader(),
                    interfaces,
                    new WindowManagerWrapperHandler(hostContext, rawWindowManager)
            );
            synchronized (WRAPPED_WM_CACHE) {
                WRAPPED_WM_CACHE.put(rawWindowManager, new WeakReference<>(proxy));
            }
            return proxy;
        } catch (Throwable t) {
            return rawWindowManager;
        }
    }

    public static boolean isLegacyOverlayType(int type) {
        return type == TYPE_PHONE
                || type == TYPE_SYSTEM_ALERT
                || type == TYPE_TOAST
                || type == TYPE_SYSTEM_OVERLAY
                || type == TYPE_PRIORITY_PHONE
                || type == TYPE_SYSTEM_ERROR;
    }

    public static boolean isOverlayType(int type) {
        return type == TYPE_APPLICATION_OVERLAY || isLegacyOverlayType(type);
    }

    public static boolean isCloneOverlayAllowed(Context hostContext) {
        if (hostContext == null) return false;
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        if (runtime != null && runtime.getAppInfo() != null) {
            VirtualAppInfo info = VirtualAppRepository.getInstance(hostContext)
                    .getCloneById(runtime.getAppInfo().cloneId);
            if (info == null) info = runtime.getAppInfo();
            return VirtualPermissionManager.checkClonePermission(
                    hostContext, info, Manifest.permission.SYSTEM_ALERT_WINDOW) == PackageManager.PERMISSION_GRANTED;
        }
        return Settings.canDrawOverlays(hostContext);
    }

    public static void sanitizeLayoutParams(
            WindowManager.LayoutParams lp,
            String clonePkg,
            String hostPkg,
            boolean overlayAllowed) {
        sanitizeLayoutParams(lp, clonePkg, hostPkg, overlayAllowed, Build.VERSION.SDK_INT);
    }

    public static void sanitizeLayoutParams(
            WindowManager.LayoutParams lp,
            String clonePkg,
            String hostPkg,
            boolean overlayAllowed,
            int sdkInt) {
        if (lp == null) return;
        if (!TextUtils.isEmpty(hostPkg)) {
            if (lp.packageName == null || lp.packageName.isEmpty() || lp.packageName.equals(clonePkg)) {
                lp.packageName = hostPkg;
            }
        }
        if (sdkInt >= Build.VERSION_CODES.O && isLegacyOverlayType(lp.type)) {
            lp.type = TYPE_APPLICATION_OVERLAY;
        }
        if (!overlayAllowed && lp.type == TYPE_APPLICATION_OVERLAY) {
            SandboxLog.w(TAG, "Clone overlay requested without SYSTEM_ALERT_WINDOW permission (clone=" + clonePkg + ")");
            com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                    null,
                    "WINDOW_AUDIT",
                    "OVERLAY_PERM_MISSING",
                    "WindowManager.TYPE_APPLICATION_OVERLAY",
                    "Overlay window requested without SYSTEM_ALERT_WINDOW permission (clone=" + clonePkg + ")",
                    null);
        }
    }

    private static void sanitizeArgs(Context hostContext, Object[] args) {
        if (args == null) return;
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        String clonePkg = (runtime != null && runtime.getAppInfo() != null)
                ? runtime.getAppInfo().packageName : null;
        String hostPkg = hostContext != null ? hostContext.getPackageName() : null;
        boolean overlayAllowed = isCloneOverlayAllowed(hostContext);

        for (int i = 0; i < args.length; i++) {
            Object arg = args[i];
            if (arg instanceof WindowManager.LayoutParams) {
                sanitizeLayoutParams((WindowManager.LayoutParams) arg, clonePkg, hostPkg, overlayAllowed);
            } else if (arg instanceof String && !TextUtils.isEmpty(clonePkg)
                    && !TextUtils.isEmpty(hostPkg) && clonePkg.equals(arg)) {
                args[i] = hostPkg;
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && arg != null
                    && !TextUtils.isEmpty(clonePkg) && !TextUtils.isEmpty(hostPkg)) {
                args[i] = AppOpsManagerHook.rewriteAttributionSource(arg, clonePkg, hostPkg);
            }
        }
    }

    private static final class WindowManagerWrapperHandler implements InvocationHandler {
        private final Context hostContext;
        private final Object base;

        WindowManagerWrapperHandler(Context hostContext, Object base) {
            this.hostContext = hostContext;
            this.base = base;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (("addView".equals(name) || "updateViewLayout".equals(name)) && args != null) {
                for (Object arg : args) {
                    if (arg instanceof ViewGroup.LayoutParams && arg instanceof WindowManager.LayoutParams) {
                        VirtualAppRuntime rt = VirtualAppRuntime.getActive();
                        String clonePkg = (rt != null && rt.getAppInfo() != null) ? rt.getAppInfo().packageName : null;
                        String hostPkg = hostContext != null ? hostContext.getPackageName() : null;
                        sanitizeLayoutParams((WindowManager.LayoutParams) arg, clonePkg, hostPkg,
                                isCloneOverlayAllowed(hostContext));
                    }
                }
            }
            return ProxyInvocationUtils.invokeTarget(base, method, args);
        }
    }

    private static final class WindowBinderInvocationHandler implements InvocationHandler {
        private final Context hostContext;
        private final String ifaceName;
        private final Object base;

        WindowBinderInvocationHandler(Context hostContext, String ifaceName, Object base) {
            this.hostContext = hostContext;
            this.ifaceName = ifaceName;
            this.base = base;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            try {
                sanitizeArgs(hostContext, args);
            } catch (Throwable hookEx) {
                ProxyInvocationUtils.logHookWarning(TAG, ifaceName + "." + name, hookEx);
            }
            try {
                return ProxyInvocationUtils.invokeTarget(base, method, args);
            } catch (Throwable t) {
                Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                if (real instanceof SecurityException) {
                    SandboxLog.w(TAG, "Isolated " + ifaceName + "." + name + " SecurityException: " + real.getMessage());
                    com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                            hostContext,
                            "WINDOW_AUDIT",
                            "WM_SECURITY_ISOLATED",
                            ifaceName + "." + name,
                            real.getMessage(),
                            real);
                    return ContentServiceHook.safeDefaultForReturnType(method.getReturnType());
                }
                throw t;
            }
        }
    }
}
