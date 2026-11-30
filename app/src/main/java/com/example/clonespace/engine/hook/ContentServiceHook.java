package com.example.clonespace.engine.hook;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.ParsedApkManifest;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.log.SandboxLog;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Proxies ContentResolver.sContentService (android.content.IContentService) inside :p0..:p9:
 * - Rewrites clonePkg -> hostPkg (Strings & AttributionSource on API 31+).
 * - Routes clone-internal ContentProvider URIs cleanly when observers/notifications target virtual providers.
 * - Catches privileged cross-UID SecurityException / IllegalArgumentException (such as
 *   com.google.android.gsf.gservices.GservicesProvider requiring signature|privileged READ_GSERVICES)
 *   so Google Play / GMS apps never crash during Application.onCreate().
 */
public final class ContentServiceHook {
    private static final String TAG = "ContentServiceHook";
    private static volatile boolean installed = false;

    private ContentServiceHook() {}

    public static boolean isInstalled() {
        return installed;
    }

    @SuppressLint("PrivateApi")
    public static void install(Context hostContext) {
        if (installed || hostContext == null) return;
        try {
            // Force-initialize ContentResolver.sContentService before hooking it
            Method getContentService = ReflectHelper.findMethod(ContentResolver.class, "getContentService");
            Object rawService = getContentService != null ? getContentService.invoke(null) : null;

            Class<?> iContentServiceCls = Class.forName("android.content.IContentService");
            Field sContentServiceField = ReflectHelper.findStaticFieldByType(
                    ContentResolver.class, iContentServiceCls, "sContentService");
            if (sContentServiceField == null) {
                SandboxLog.w(TAG, "ContentResolver.sContentService field not found");
                return;
            }
            if (rawService == null) {
                rawService = sContentServiceField.get(null);
            }
            if (rawService == null) {
                SandboxLog.w(TAG, "IContentService instance is null");
                return;
            }
            if (Proxy.isProxyClass(rawService.getClass())
                    && Proxy.getInvocationHandler(rawService) instanceof ContentServiceInvocationHandler) {
                installed = true;
                return;
            }

            Context appCtx = hostContext.getApplicationContext();
            Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(rawService.getClass(), iContentServiceCls);
            Object proxy = Proxy.newProxyInstance(
                    iContentServiceCls.getClassLoader(),
                    interfaces,
                    new ContentServiceInvocationHandler(appCtx != null ? appCtx : hostContext, rawService)
            );
            sContentServiceField.set(null, proxy);
            installed = true;
            SandboxLog.i(TAG, "IContentService hook installed");
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Failed installing ContentServiceHook: " + t.getMessage());
        }
    }

    public static Object safeDefaultForReturnType(Class<?> returnType) {
        if (returnType == null || void.class.equals(returnType) || Void.class.equals(returnType)) {
            return null;
        }
        if (boolean.class.equals(returnType) || Boolean.class.equals(returnType)) {
            return Boolean.FALSE;
        }
        if (int.class.equals(returnType) || Integer.class.equals(returnType)) {
            return 0;
        }
        if (long.class.equals(returnType) || Long.class.equals(returnType)) {
            return 0L;
        }
        if (float.class.equals(returnType) || Float.class.equals(returnType)) {
            return 0f;
        }
        if (double.class.equals(returnType) || Double.class.equals(returnType)) {
            return 0.0;
        }
        if (List.class.isAssignableFrom(returnType)) {
            return Collections.emptyList();
        }
        if (Map.class.isAssignableFrom(returnType)) {
            return Collections.emptyMap();
        }
        if (returnType.isArray() && returnType.getComponentType() != null) {
            return Array.newInstance(returnType.getComponentType(), 0);
        }
        return null;
    }

    private static final class ContentServiceInvocationHandler implements InvocationHandler {
        private final Context hostContext;
        private final Object base;

        ContentServiceInvocationHandler(Context hostContext, Object base) {
            this.hostContext = hostContext;
            this.base = base;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
            if (runtime != null && args != null) {
                try {
                    VirtualAppInfo info = runtime.getAppInfo();
                    String clonePkg = info != null ? info.packageName : null;
                    String hostPkg = hostContext.getPackageName();
                    if (!TextUtils.isEmpty(clonePkg) && !TextUtils.isEmpty(hostPkg)) {
                        for (int i = 0; i < args.length; i++) {
                            Object arg = args[i];
                            if (arg == null) continue;
                            if (arg instanceof String && clonePkg.equals(arg)) {
                                args[i] = hostPkg;
                            } else if (arg instanceof Uri) {
                                args[i] = maybeRewriteVirtualUri((Uri) arg, runtime);
                            } else if (arg instanceof Uri[]) {
                                Uri[] uris = (Uri[]) arg;
                                Uri[] copy = null;
                                for (int j = 0; j < uris.length; j++) {
                                    Uri rw = maybeRewriteVirtualUri(uris[j], runtime);
                                    if (rw != uris[j]) {
                                        if (copy == null) copy = uris.clone();
                                        copy[j] = rw;
                                    }
                                }
                                if (copy != null) {
                                    args[i] = copy;
                                }
                            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                args[i] = AppOpsManagerHook.rewriteAttributionSource(arg, clonePkg, hostPkg);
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
                    SandboxLog.w(TAG, "Isolated IContentService " + real.getClass().getSimpleName()
                            + " on " + name + ": " + real.getMessage());
                    com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                            hostContext,
                            "CONTENT_AUDIT",
                            "CONTENT_SERVICE_ISOLATED",
                            "IContentService." + name,
                            real.getClass().getSimpleName() + ": " + real.getMessage(),
                            real);
                    return safeDefaultForReturnType(method.getReturnType());
                }
                throw t;
            }
        }

        private Uri maybeRewriteVirtualUri(Uri uri, VirtualAppRuntime runtime) {
            if (uri == null || runtime == null) return uri;
            ParsedApkManifest manifest = runtime.getParsedManifest();
            VirtualAppInfo appInfo = runtime.getAppInfo();
            if (manifest == null || appInfo == null) return uri;
            String auth = uri.getAuthority();
            if (auth != null && manifest.providerAuthorityMap.containsKey(auth)) {
                String stubAuth = StubRouter.getStubProviderAuthority(hostContext, appInfo.processSlot);
                return uri.buildUpon().authority(stubAuth).build();
            }
            return uri;
        }
    }

    public static String rewriteVirtualAuthorityIfNeeded(
            String authority, Map<String, ?> providerAuthorityMap, String stubAuthority) {
        if (authority == null || providerAuthorityMap == null || stubAuthority == null || stubAuthority.isEmpty()) {
            return authority;
        }
        return providerAuthorityMap.containsKey(authority) ? stubAuthority : authority;
    }
}
