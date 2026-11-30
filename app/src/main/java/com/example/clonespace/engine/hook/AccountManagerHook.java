package com.example.clonespace.engine.hook;

import android.Manifest;
import android.accounts.Account;
import android.accounts.AccountManager;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

/**
 * Proxies android.accounts.IAccountManager inside :p0..:p9 sandbox processes:
 * - Honors per-clone GET_ACCOUNTS permission overrides.
 * - Rewrites clone calling package to host package so Binder UID checks pass.
 * - Passes through to real system AccountManager without fake account overrides.
 */
public final class AccountManagerHook {
    private static final String TAG = "AccountManagerHook";

    private static volatile boolean installed = false;
    private static volatile Object cachedProxy;
    private static volatile Class<?> cachedInterface;

    private AccountManagerHook() {}

    public static boolean isInstalled() {
        return installed;
    }

    @SuppressLint("PrivateApi")
    public static void install(Context hostContext) {
        if (installed) return;
        try {
            Context appCtx = hostContext.getApplicationContext();
            if (appCtx == null) appCtx = hostContext;
            AccountManager am = (AccountManager) appCtx.getSystemService(Context.ACCOUNT_SERVICE);
            if (am == null) return;

            Class<?> iAccountManager = Class.forName("android.accounts.IAccountManager");
            Field serviceField = ReflectHelper.findFieldByType(am.getClass(), iAccountManager, "mService");
            if (serviceField == null) {
                SandboxLog.w(TAG, "IAccountManager mService field not found");
                return;
            }
            Object rawService = serviceField.get(am);
            if (rawService == null) {
                SandboxLog.w(TAG, "IAccountManager rawService is null");
                return;
            }
            if (Proxy.isProxyClass(rawService.getClass())
                    && Proxy.getInvocationHandler(rawService) instanceof AmInvocationHandler) {
                cachedProxy = rawService;
                cachedInterface = iAccountManager;
                installed = true;
                return;
            }

            Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(rawService.getClass(), iAccountManager);
            Object proxy = Proxy.newProxyInstance(
                    iAccountManager.getClassLoader(),
                    interfaces,
                    new AmInvocationHandler(appCtx, rawService)
            );
            serviceField.set(am, proxy);
            cachedProxy = proxy;
            cachedInterface = iAccountManager;
            installed = true;
            SandboxLog.i(TAG, "IAccountManager hook installed");
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Failed installing AccountManagerHook: " + t.getMessage());
        }
    }

    public static void patchAccountManager(AccountManager am) {
        if (am == null || cachedProxy == null || cachedInterface == null) return;
        try {
            Field f = ReflectHelper.findFieldByType(am.getClass(), cachedInterface, "mService");
            if (f != null && f.get(am) != cachedProxy) {
                f.set(am, cachedProxy);
            }
        } catch (Throwable ignored) {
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
            if (runtime != null) {
                try {
                    VirtualAppInfo info = VirtualAppRepository.getInstance(hostContext).getCloneById(runtime.getAppInfo().cloneId);
                    if (info == null) info = runtime.getAppInfo();
                    String hostPkg = hostContext.getPackageName();

                    if (args != null && info.packageName != null) {
                        for (int i = 0; i < args.length; i++) {
                            if (args[i] instanceof String && info.packageName.equals(args[i])) {
                                args[i] = hostPkg;
                            }
                        }
                    }

                    if (flags.sdkIntercept && isAccountQueryMethod(name)) {
                        boolean allowed = VirtualPermissionManager.checkClonePermission(
                                hostContext, info, Manifest.permission.GET_ACCOUNTS) == PackageManager.PERMISSION_GRANTED;
                        if (!allowed) {
                            SandboxLog.i(TAG, "Account query blocked (GET_ACCOUNTS denied) method=" + name
                                    + " clone=" + info.packageName + " slot=:p" + info.processSlot);
                            if (Map.class.isAssignableFrom(method.getReturnType())) {
                                return new HashMap<>();
                            }
                            return new Account[0];
                        }
                    }
                } catch (Throwable hookEx) {
                    ProxyInvocationUtils.logHookWarning(TAG, name, hookEx);
                }
            }

            try {
                return ProxyInvocationUtils.invokeTarget(base, method, args);
            } catch (Throwable t) {
                Throwable unwrapped = ProxyInvocationUtils.unwrapUndeclared(t);
                if (unwrapped instanceof SecurityException) {
                    com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                            hostContext,
                            "ACCOUNT_AUDIT",
                            "ACCOUNT_SECURITY_EX",
                            "IAccountManager." + name,
                            unwrapped.getMessage(),
                            unwrapped);
                    if (isAccountQueryMethod(name)) {
                        SandboxLog.w(TAG, "AccountManagerHook." + name + " SecurityException; returning empty result: "
                                + unwrapped.getMessage());
                        if (Map.class.isAssignableFrom(method.getReturnType())) {
                            return new HashMap<>();
                        }
                        if (Account[].class.equals(method.getReturnType())) {
                            return new Account[0];
                        }
                    }
                    SandboxLog.diagFailure("GMS_AUTH", "AccountManagerHook." + name, "AccountManager SecurityException", unwrapped);
                }
                throw ProxyInvocationUtils.adaptExceptionForMethod(method, unwrapped);
            }
        }

        private static boolean isAccountQueryMethod(String name) {
            return "getAccounts".equals(name)
                    || "getAccountsAsUser".equals(name)
                    || "getAccountsForPackage".equals(name)
                    || "getAccountsByTypeForPackage".equals(name)
                    || "getAccountsAndVisibilityForPackage".equals(name);
        }
    }
}
