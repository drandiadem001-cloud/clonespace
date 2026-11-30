package com.example.clonespace.engine.hook;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Context;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import android.text.TextUtils;
import android.view.WindowManager;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.log.SandboxLog;

import java.io.FileDescriptor;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Installs lightweight package-rewriting and cross-UID SecurityException-shielding proxies
 * on system Binder services commonly accessed during cloned app initialization on Android 10-14:
 * - INotificationManager ("notification")
 * - IJobScheduler ("jobscheduler")
 * - IConnectivityManager ("connectivity")
 * - IWifiManager ("wifi")
 * - IUserManager ("user")
 * - IAlarmManager ("alarm")
 * - IClipboard ("clipboard")
 * - IAudioService ("audio")
 * - ITelephony ("phone") & IPhoneSubInfo ("iphonesubinfo")
 *
 * Patches both ServiceManager.sCache (so new Contexts/Managers get proxied IInterfaces via
 * queryLocalInterface) and already-cached manager static/instance fields.
 */
public final class SystemServiceBinderHook {
    private static final String TAG = "SystemBinderHook";
    private static volatile boolean installed = false;
    private static volatile int hookedCount = 0;

    private SystemServiceBinderHook() {}

    public static boolean isInstalled() {
        return installed;
    }

    public static int getHookedCount() {
        return hookedCount;
    }

    @SuppressLint("PrivateApi")
    public static void installAll(Context hostContext) {
        if (installed || hostContext == null) return;
        Context appCtx = hostContext.getApplicationContext();
        if (appCtx == null) appCtx = hostContext;

        int count = 0;
        if (hookBinderService(appCtx, "notification", "android.app.INotificationManager",
                "android.app.NotificationManager", "sService", Context.NOTIFICATION_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "jobscheduler", "android.app.job.IJobScheduler",
                null, "mBinder", Context.JOB_SCHEDULER_SERVICE, true)) count++;
        if (hookBinderService(appCtx, "connectivity", "android.net.IConnectivityManager",
                "android.net.ConnectivityManager", "mService", Context.CONNECTIVITY_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "wifi", "android.net.wifi.IWifiManager",
                "android.net.wifi.WifiManager", "mService", Context.WIFI_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "user", "android.os.IUserManager",
                "android.os.UserManager", "mService", Context.USER_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "alarm", "android.app.IAlarmManager",
                "android.app.AlarmManager", "mService", Context.ALARM_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "clipboard", "android.content.IClipboard",
                "android.content.ClipboardManager", "mService", Context.CLIPBOARD_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "audio", "android.media.IAudioService",
                "android.media.AudioManager", "sService", Context.AUDIO_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "phone", "com.android.internal.telephony.ITelephony",
                "android.telephony.TelephonyManager", null, Context.TELEPHONY_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo",
                null, null, null, false)) count++;
        if (hookBinderService(appCtx, "appwidget", "com.android.internal.appwidget.IAppWidgetService",
                "android.appwidget.AppWidgetManager", "mService", "appwidget", false)) count++;
        if (hookBinderService(appCtx, "shortcut", "android.content.pm.IShortcutService",
                "android.content.pm.ShortcutManager", "mService", Context.SHORTCUT_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "storagestats", "android.app.usage.IStorageStatsManager",
                "android.app.usage.StorageStatsManager", "mService", Context.STORAGE_STATS_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "usagestats", "android.app.usage.IUsageStatsManager",
                "android.app.usage.UsageStatsManager", "mService", Context.USAGE_STATS_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "location", "android.location.ILocationManager",
                "android.location.LocationManager", "mService", Context.LOCATION_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "power", "android.os.IPowerManager",
                "android.os.PowerManager", "mService", Context.POWER_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "media_session", "android.media.session.ISessionManager",
                "android.media.session.MediaSessionManager", "mService", Context.MEDIA_SESSION_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "autofill", "android.view.autofill.IAutoFillManager",
                "android.view.autofill.AutofillManager", "mService", "autofill", false)) count++;
        if (hookBinderService(appCtx, "vibrator", "android.os.IVibratorService",
                "android.os.Vibrator", "mService", Context.VIBRATOR_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "vibrator_manager", "android.os.IVibratorManagerService",
                "android.os.VibratorManager", "mService", "vibrator_manager", false)) count++;
        if (hookBinderService(appCtx, "biometric", "android.hardware.biometrics.IBiometricService",
                "android.hardware.biometrics.BiometricManager", "mService", "biometric", false)) count++;
        if (hookBinderService(appCtx, "window", "android.view.IWindowManager",
                null, null, null, false)) count++;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (hookBinderService(appCtx, "uri_grants", "android.app.IUriGrantsManager",
                    "android.app.UriGrantsManager", "IUriGrantsManagerSingleton", null, false)) {
                patchUriGrantsSingleton(appCtx);
                count++;
            }
        }
        if (hookBinderService(appCtx, "mount", "android.os.storage.IStorageManager",
                "android.os.storage.StorageManager", "mStorageManager", Context.STORAGE_SERVICE, false)) count++;
        if (hookBinderService(appCtx, "device_policy", "android.app.admin.IDevicePolicyManager",
                "android.app.admin.DevicePolicyManager", "mService", Context.DEVICE_POLICY_SERVICE, false)) count++;

        hookedCount = count;
        installed = count > 0;
        SandboxLog.i(TAG, "Installed system Binder service hooks: count=" + count);
    }

    @SuppressLint("PrivateApi")
    private static void patchUriGrantsSingleton(Context appCtx) {
        try {
            Class<?> serviceMgrCls = Class.forName("android.os.ServiceManager");
            Method getService = ReflectHelper.findMethod(serviceMgrCls, "getService", String.class);
            if (getService == null) return;
            IBinder binder = (IBinder) getService.invoke(null, "uri_grants");
            if (!(binder instanceof LocalServiceBinderWrapper)) return;
            IInterface proxy = ((LocalServiceBinderWrapper) binder).localProxy;
            if (proxy == null) return;

            Class<?> ugmCls = Class.forName("android.app.UriGrantsManager");
            Field singletonField = ReflectHelper.findFieldByNameInHierarchy(ugmCls, "IUriGrantsManagerSingleton");
            if (singletonField == null) return;
            Object singleton = singletonField.get(null);
            if (singleton == null) return;

            Method getMethod = ReflectHelper.findZeroArgMethodByReturnType(singleton.getClass(), Object.class, "get");
            if (getMethod != null) {
                getMethod.invoke(singleton);
            }
            Field mInstanceField = ReflectHelper.findFieldByNameInHierarchy(singleton.getClass(), "mInstance");
            if (mInstanceField != null) {
                mInstanceField.set(singleton, proxy);
            }
        } catch (Throwable ignored) {
        }
    }

    public static ComponentName rewriteComponentNameIfClone(ComponentName component, String clonePkg, String hostPkg) {
        if (component == null || TextUtils.isEmpty(clonePkg) || TextUtils.isEmpty(hostPkg)) {
            return component;
        }
        if (clonePkg.equals(component.getPackageName())) {
            return new ComponentName(hostPkg, component.getClassName());
        }
        return component;
    }

    public static boolean shouldSuppressBinderAnomaly(String serviceName, String methodName, Throwable real) {
        if (!"jobscheduler".equals(serviceName) || real == null) {
            return false;
        }
        if (!(real instanceof IllegalArgumentException || real instanceof SecurityException)) {
            return false;
        }
        return "schedule".equals(methodName)
                || "enqueue".equals(methodName)
                || "scheduleAsPackage".equals(methodName);
    }

    private static void rewriteJobInfoComponentIfClone(Object jobInfo, String clonePkg, String hostPkg) {
        if (jobInfo == null || TextUtils.isEmpty(clonePkg) || TextUtils.isEmpty(hostPkg)) {
            return;
        }
        try {
            Field serviceField = ReflectHelper.findFieldByType(jobInfo.getClass(), ComponentName.class, "service");
            if (serviceField != null) {
                Object val = serviceField.get(jobInfo);
                if (val instanceof ComponentName) {
                    ComponentName rewritten = rewriteComponentNameIfClone((ComponentName) val, clonePkg, hostPkg);
                    if (rewritten != val) {
                        serviceField.set(jobInfo, rewritten);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressLint("PrivateApi")
    @SuppressWarnings("unchecked")
    private static boolean hookBinderService(
            Context appCtx,
            String serviceName,
            String interfaceName,
            String managerClassName,
            String managerFieldName,
            String systemServiceKey,
            boolean isJobScheduler) {
        try {
            Class<?> serviceMgrCls = Class.forName("android.os.ServiceManager");
            Method getService = ReflectHelper.findMethod(serviceMgrCls, "getService", String.class);
            if (getService == null) return false;
            IBinder rawBinder = (IBinder) getService.invoke(null, serviceName);
            if (rawBinder == null) return false;

            Class<?> serviceInterface = Class.forName(interfaceName);
            Class<?> stubClass = Class.forName(interfaceName + "$Stub");
            Method asInterface = ReflectHelper.findMethod(stubClass, "asInterface", IBinder.class);
            if (asInterface == null) return false;

            Object rawService = asInterface.invoke(null, rawBinder);
            if (rawService == null) return false;
            if (Proxy.isProxyClass(rawService.getClass())
                    && Proxy.getInvocationHandler(rawService) instanceof GenericSystemBinderHandler) {
                return true;
            }

            IBinder underlyingBinder = rawBinder;
            if (rawBinder instanceof LocalServiceBinderWrapper) {
                underlyingBinder = ((LocalServiceBinderWrapper) rawBinder).remote;
            }

            Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(rawService.getClass(), serviceInterface);
            Object serviceProxy = Proxy.newProxyInstance(
                    serviceInterface.getClassLoader(),
                    interfaces,
                    new GenericSystemBinderHandler(appCtx, serviceName, underlyingBinder, rawService, isJobScheduler)
            );

            // Replace in ServiceManager.sCache so future Stub.asInterface calls resolve queryLocalInterface -> serviceProxy
            Field cacheField = ReflectHelper.findStaticFieldByType(serviceMgrCls, Map.class, "sCache");
            if (cacheField != null) {
                Object cacheObj = cacheField.get(null);
                if (cacheObj instanceof Map) {
                    LocalServiceBinderWrapper binderWrapper = new LocalServiceBinderWrapper(
                            underlyingBinder, interfaceName, (IInterface) serviceProxy);
                    ((Map<String, IBinder>) cacheObj).put(serviceName, binderWrapper);
                }
            }

            // Also patch already-instantiated static/instance manager field
            if (managerFieldName != null) {
                if (systemServiceKey != null) {
                    try {
                        Object mgr = appCtx.getSystemService(systemServiceKey);
                        if (mgr != null) {
                            Field f = ReflectHelper.findFieldByType(mgr.getClass(), serviceInterface, managerFieldName);
                            if (f != null) {
                                f.set(mgr, serviceProxy);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (managerClassName != null) {
                    try {
                        Class<?> mgrCls = Class.forName(managerClassName);
                        Field sf = ReflectHelper.findStaticFieldByType(mgrCls, serviceInterface, managerFieldName);
                        if (sf != null) {
                            sf.set(null, serviceProxy);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Skipped hook for " + serviceName + ": " + t.getMessage());
            return false;
        }
    }

    private static final class LocalServiceBinderWrapper extends Binder {
        final IBinder remote;
        final String descriptor;
        final IInterface localProxy;

        LocalServiceBinderWrapper(IBinder remote, String descriptor, IInterface localProxy) {
            this.remote = remote;
            this.descriptor = descriptor;
            this.localProxy = localProxy;
        }

        @Override
        public String getInterfaceDescriptor() {
            try {
                String d = remote.getInterfaceDescriptor();
                return d != null ? d : descriptor;
            } catch (Throwable ignored) {
                return descriptor;
            }
        }

        @Override
        public boolean pingBinder() {
            return remote.pingBinder();
        }

        @Override
        public boolean isBinderAlive() {
            return remote.isBinderAlive();
        }

        @Override
        public IInterface queryLocalInterface(String desc) {
            if (descriptor.equals(desc) && localProxy != null) {
                return localProxy;
            }
            return remote.queryLocalInterface(desc);
        }

        @Override
        public void dump(FileDescriptor fd, String[] args) {
            try {
                remote.dump(fd, args);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void linkToDeath(DeathRecipient recipient, int flags) {
            try {
                remote.linkToDeath(recipient, flags);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
            return remote.unlinkToDeath(recipient, flags);
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            return remote.transact(code, data, reply, flags);
        }
    }

    private static final class GenericSystemBinderHandler implements InvocationHandler {
        private final Context hostContext;
        private final String serviceName;
        private final IBinder rawBinder;
        private final Object base;
        private final boolean isJobScheduler;

        GenericSystemBinderHandler(
                Context hostContext,
                String serviceName,
                IBinder rawBinder,
                Object base,
                boolean isJobScheduler) {
            this.hostContext = hostContext;
            this.serviceName = serviceName;
            this.rawBinder = rawBinder;
            this.base = base;
            this.isJobScheduler = isJobScheduler;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("asBinder".equals(name) && (args == null || args.length == 0)) {
                return rawBinder;
            }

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
                            } else if (arg instanceof ComponentName) {
                                args[i] = rewriteComponentNameIfClone((ComponentName) arg, clonePkg, hostPkg);
                            } else if ("android.app.job.JobInfo".equals(arg.getClass().getName())) {
                                rewriteJobInfoComponentIfClone(arg, clonePkg, hostPkg);
                            } else if (arg instanceof WindowManager.LayoutParams) {
                                WindowManagerHook.sanitizeLayoutParams((WindowManager.LayoutParams) arg,
                                        clonePkg, hostPkg, WindowManagerHook.isCloneOverlayAllowed(hostContext));
                            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                args[i] = AppOpsManagerHook.rewriteAttributionSource(arg, clonePkg, hostPkg);
                            }
                        }
                    }
                } catch (Throwable hookEx) {
                    ProxyInvocationUtils.logHookWarning(TAG, serviceName + "." + name, hookEx);
                }
            }

            try {
                return ProxyInvocationUtils.invokeTarget(base, method, args);
            } catch (Throwable t) {
                Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                if (runtime != null && (real instanceof SecurityException
                        || real instanceof IllegalArgumentException)) {
                    if (shouldSuppressBinderAnomaly(serviceName, name, real)) {
                        SandboxLog.w(TAG, "Suppressed expected JobScheduler isolation " + serviceName + "." + name
                                + " " + real.getClass().getSimpleName() + ": " + real.getMessage());
                        return buildSafeFallback(method, name);
                    }
                    SandboxLog.w(TAG, "Isolated " + serviceName + "." + name + " "
                            + real.getClass().getSimpleName() + ": " + real.getMessage());
                    com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                            hostContext,
                            "BINDER_IPC",
                            "SYS_BINDER_ISOLATED",
                            serviceName + "." + name,
                            real.getClass().getSimpleName() + ": " + real.getMessage(),
                            real);
                    return buildSafeFallback(method, name);
                }
                throw t;
            }
        }

        private Object buildSafeFallback(Method method, String methodName) {
            Class<?> ret = method.getReturnType();
            if (isJobScheduler && ("schedule".equals(methodName) || "enqueue".equals(methodName)
                    || "scheduleAsPackage".equals(methodName))
                    && (int.class.equals(ret) || Integer.class.equals(ret))) {
                return 1; // JobScheduler.RESULT_SUCCESS
            }
            if ("android.content.pm.ParceledListSlice".equals(ret.getName())) {
                try {
                    try {
                        Method emptyMethod = ret.getMethod("emptyList");
                        return emptyMethod.invoke(null);
                    } catch (Throwable ignored) {
                        Constructor<?> ctor = ret.getConstructor(List.class);
                        return ctor.newInstance(Collections.emptyList());
                    }
                } catch (Throwable ignored) {
                    return null;
                }
            }
            if (Set.class.isAssignableFrom(ret)) {
                return Collections.emptySet();
            }
            if (Bundle.class.equals(ret)) {
                return new Bundle();
            }
            if (String.class.equals(ret)) {
                return "";
            }
            return ContentServiceHook.safeDefaultForReturnType(ret);
        }
    }
}
