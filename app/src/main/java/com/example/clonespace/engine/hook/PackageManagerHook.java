package com.example.clonespace.engine.hook;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.VersionedPackage;
import android.os.Build;
import android.os.Process;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.ParsedApkManifest;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hooks ActivityThread.sPackageManager and ApplicationPackageManager.mPM:
 * - Returns clone PackageInfo, ApplicationInfo, signatures, installerPackageName, and InstallSourceInfo.
 * - Ensures resolveIntent/queryIntentActivities ALWAYS return real system results for file pickers,
 *   ACTION_CHOOSER, capture, GMS auth, external share/send, settings, and browser intents
 *   (with fallback stripping explicit file-manager targets when empty).
 * - Keeps real installed SSO provider packages visible to Android; when SDK interception is
 *   enabled, their intents are not redirected into a second virtual provider clone.
 * - Custom Tabs service binding remains intercepted by the existing virtual-browser fallback;
 *   this fallback is not a supported Google embedded-WebView sign-in path.
 * - Evaluates checkPermission and shouldShowRequestPermissionRationale against live clone policy.
 */
public final class PackageManagerHook {
    private static final String TAG = "PackageManagerHook";

    /** Native SSO apps remain visible to PackageManager and the operating system. */
    public static final Set<String> HIDDEN_SSO_PACKAGES = Collections.emptySet();

    /** Do not route a game's SSO request into a second virtual copy of its identity provider. */
    public static final Set<String> NATIVE_SSO_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.facebook.katana",
            "com.facebook.lite",
            "com.facebook.mlite",
            "com.facebook.orca",
            "com.twitter.android",
            "com.x.android"
    )));

    private static volatile boolean installed = false;
    private static volatile Object cachedProxy;
    private static volatile Object rawPackageManagerBase;
    private static volatile Class<?> cachedPmInterface;
    private static final ThreadLocal<Boolean> IN_PM_PERM_CHECK = new ThreadLocal<>();
    private static final Map<String, Integer> virtualComponentStates = new ConcurrentHashMap<>();
    private static final Map<String, Integer> virtualApplicationStates = new ConcurrentHashMap<>();

    private PackageManagerHook() {}

    public static boolean isInstalled() {
        return installed;
    }

    public static Integer checkRawPermissionOrNull(String perm, String hostPkg) {
        Object base = rawPackageManagerBase;
        if (base == null || perm == null || hostPkg == null) return null;
        try {
            try {
                Method m = base.getClass().getMethod("checkPermission", String.class, String.class, int.class);
                int userId = Process.myUid() / 100000;
                Object res = m.invoke(base, perm, hostPkg, userId);
                if (res instanceof Integer) return (Integer) res;
            } catch (NoSuchMethodException ignored) {
            }
            Method m2 = base.getClass().getMethod("checkPermission", String.class, String.class);
            Object res2 = m2.invoke(base, perm, hostPkg);
            return res2 instanceof Integer ? (Integer) res2 : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void setVirtualComponentEnabledState(ComponentName cn, int newState) {
        if (cn == null) return;
        setVirtualComponentEnabledState(cn.getPackageName(), cn.getClassName(), newState);
    }

    public static void setVirtualComponentEnabledState(String pkg, String cls, int newState) {
        if (pkg == null || pkg.isEmpty() || cls == null || cls.isEmpty()) return;
        virtualComponentStates.put(pkg + "/" + cls, newState);
    }

    public static int getVirtualComponentEnabledState(ComponentName cn) {
        if (cn == null) return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        return getVirtualComponentEnabledState(cn.getPackageName(), cn.getClassName());
    }

    public static int getVirtualComponentEnabledState(String pkg, String cls) {
        if (pkg == null || pkg.isEmpty() || cls == null || cls.isEmpty()) {
            return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        }
        Integer state = virtualComponentStates.get(pkg + "/" + cls);
        return state != null ? state : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
    }

    public static void setVirtualApplicationEnabledState(String pkg, int newState) {
        if (pkg == null || pkg.isEmpty()) return;
        virtualApplicationStates.put(pkg, newState);
    }

    public static int getVirtualApplicationEnabledState(String pkg) {
        if (pkg == null || pkg.isEmpty()) return PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        Integer state = virtualApplicationStates.get(pkg);
        return state != null ? state : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    public static void clearVirtualEnabledStates() {
        virtualComponentStates.clear();
        virtualApplicationStates.clear();
    }

    static boolean isPrivilegedMutatorMethod(String name) {
        return "setComponentEnabledSetting".equals(name)
                || "setComponentEnabledSettings".equals(name)
                || "setApplicationEnabledSetting".equals(name)
                || "setMimeGroup".equals(name)
                || "clearPackagePreferredActivities".equals(name)
                || "addPreferredActivity".equals(name)
                || "setPackagesSuspendedAsUser".equals(name)
                || "setSyntheticAppDetailsActivityEnabled".equals(name)
                || "setDistractingPackageRestrictionsAsUser".equals(name)
                || "setBlockUninstallForUser".equals(name)
                || "setKeepUninstalledPackages".equals(name)
                || "setHarmfulAppWarning".equals(name);
    }

    public static void install(Context hostContext) {
        if (installed) return;
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentActivityThread = ReflectHelper.findMethod(activityThreadClass, "currentActivityThread");
            Object activityThread = currentActivityThread != null ? currentActivityThread.invoke(null) : null;
            if (activityThread == null) {
                Field atField = ReflectHelper.findStaticFieldByType(activityThreadClass, activityThreadClass, "sCurrentActivityThread");
                if (atField != null) activityThread = atField.get(null);
            }

            Class<?> iPackageManagerInterface = Class.forName("android.content.pm.IPackageManager");
            Field sPackageManagerField = ReflectHelper.findStaticFieldByType(
                    activityThreadClass, iPackageManagerInterface, "sPackageManager");
            Object originalPm = sPackageManagerField != null ? sPackageManagerField.get(activityThread) : null;
            if (originalPm == null) {
                Method getPm = ReflectHelper.findMethod(activityThreadClass, "getPackageManager");
                if (getPm != null) originalPm = getPm.invoke(null);
            }
            if (originalPm == null) {
                SandboxLog.w(TAG, "Original IPackageManager is null");
                return;
            }
            rawPackageManagerBase = originalPm;

            Context appCtx = hostContext.getApplicationContext();
            Class<?>[] interfaces = ReflectHelper.collectAllInterfaces(originalPm.getClass(), iPackageManagerInterface);
            Object proxy = Proxy.newProxyInstance(
                    iPackageManagerInterface.getClassLoader(),
                    interfaces,
                    new PmInvocationHandler(appCtx != null ? appCtx : hostContext, originalPm)
            );

            if (sPackageManagerField != null) {
                sPackageManagerField.set(activityThread, proxy);
            }

            cachedProxy = proxy;
            cachedPmInterface = iPackageManagerInterface;
            patchPackageManager(hostContext.getPackageManager());

            installed = true;
            SandboxLog.i(TAG, "IPackageManager hook installed");
        } catch (Throwable t) {
            SandboxLog.diagFailure("HOOK_PM", "PackageManagerHook", "Failed installing PackageManagerHook", t);
        }
    }

    public static void patchPackageManager(PackageManager pm) {
        if (pm == null || cachedProxy == null || cachedPmInterface == null) return;
        try {
            Field mPmField = ReflectHelper.findFieldByType(pm.getClass(), cachedPmInterface, "mPM");
            if (mPmField != null) {
                Object cur = mPmField.get(pm);
                if (cur != cachedProxy) {
                    mPmField.set(pm, cachedProxy);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static final class PmInvocationHandler implements InvocationHandler {
        private final Context hostContext;
        private final Object base;
        private final Map<String, ParsedApkManifest> otherManifestCache = new HashMap<>();

        PmInvocationHandler(Context hostContext, Object base) {
            this.hostContext = hostContext;
            this.base = base;
        }

        private ParsedApkManifest getManifestForClone(VirtualAppInfo targetInfo) {
            if (targetInfo == null || targetInfo.cloneId == null) return null;
            String key = targetInfo.cloneId + ":" + targetInfo.importTimestamp;
            synchronized (otherManifestCache) {
                ParsedApkManifest cached = otherManifestCache.get(key);
                if (cached != null) return cached;
            }
            ParsedApkManifest loaded = ParsedApkManifest.loadCachedOrParse(hostContext, targetInfo);
            if (loaded != null) {
                if (loaded.packageInfo != null) {
                    ParsedApkManifest.ensurePackageInfoDefaults(loaded.packageInfo);
                }
                synchronized (otherManifestCache) {
                    otherManifestCache.put(key, loaded);
                }
            }
            return loaded;
        }

        private VirtualAppInfo findOtherClone(String pkg, VirtualAppInfo currentInfo, boolean ignoreLegacyFilter) {
            if (pkg == null || pkg.isEmpty()) return null;
            if (currentInfo != null && pkg.equals(currentInfo.packageName)) return null;
            if (pkg.equals(hostContext.getPackageName())) return null;
            List<VirtualAppInfo> all = VirtualAppRepository.getInstance(hostContext).getAllClones();
            if (all == null) return null;
            for (VirtualAppInfo c : all) {
                if (c != null && pkg.equals(c.packageName)) {
                    return c;
                }
            }
            return null;
        }

        private boolean isManagedClonePackage(String pkg, VirtualAppInfo currentInfo) {
            if (pkg == null || pkg.isEmpty()) return false;
            if (currentInfo != null && pkg.equals(currentInfo.packageName)) return true;
            return findOtherClone(pkg, currentInfo, false) != null;
        }

        private ComponentName extractComponentFromSetting(Object settingObj) {
            if (settingObj == null) return null;
            try {
                Method m = settingObj.getClass().getMethod("getComponentName");
                Object res = m.invoke(settingObj);
                return res instanceof ComponentName ? (ComponentName) res : null;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private Integer extractStateFromSetting(Object settingObj) {
            if (settingObj == null) return null;
            try {
                Method m = settingObj.getClass().getMethod("getEnabledState");
                Object res = m.invoke(settingObj);
                return res instanceof Integer ? (Integer) res : null;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private ResolveInfo resolveCrossCloneActivity(Intent intent, VirtualAppInfo currentInfo, boolean sdkIntercept) {
            if (intent == null || currentInfo == null) return null;
            if (VirtualPermissionManager.isDocumentPickerIntent(intent, currentInfo.packageName)
                    || VirtualPermissionManager.isCaptureIntent(intent)
                    || VirtualPermissionManager.isGmsAuthIntent(intent, currentInfo.packageName)
                    || VirtualPermissionManager.isSpecialPermissionSettingsIntent(intent)
                    || ActivityManagerHook.isBrowserInterceptCandidate(intent, currentInfo.packageName)) {
                return null;
            }
            VirtualAppInfo other = VirtualLauncher.findCrossCloneTargetForIntent(
                    hostContext, currentInfo, intent, sdkIntercept);
            if (other == null) return null;
            ParsedApkManifest otherManifest = getManifestForClone(other);
            if (otherManifest == null) return null;
            ResolveInfo ri = resolveVirtualActivity(otherManifest, other, intent);
            if (ri != null) {
                if (ri.activityInfo != null && ri.activityInfo.applicationInfo != null) {
                    ri.activityInfo.applicationInfo.uid = Process.myUid();
                }
                return ri;
            }
            // Fallback for ACTION_MAIN / explicit package queries when category/filter isn't matched strictly
            String cls = other.launchActivity;
            if ((cls == null || cls.isEmpty())) {
                cls = otherManifest.launchActivity;
            }
            if (cls != null && !cls.isEmpty()) {
                ActivityInfo ai = otherManifest.activityMap.get(cls);
                if (ai != null) {
                    ResolveInfo fallback = new ResolveInfo();
                    fallback.activityInfo = copyActivityInfo(ai, otherManifest.packageInfo != null
                            ? otherManifest.packageInfo.applicationInfo : null);
                    if (fallback.activityInfo.applicationInfo != null) {
                        fallback.activityInfo.applicationInfo.uid = Process.myUid();
                    }
                    fallback.resolvePackageName = other.packageName;
                    return fallback;
                }
            }
            return null;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
            EngineFlags flags = EngineFlags.forRuntime(runtime);

            if (runtime != null && runtime.getParsedManifest() != null) {
                VirtualAppInfo info = runtime.getAppInfo();
                ParsedApkManifest manifest = runtime.getParsedManifest();
                try {
                    if (flags.installerSource && "getInstallerPackageName".equals(name)
                            && args != null && args.length >= 1 && args[0] instanceof String) {
                        if (info.packageName.equals(args[0])) {
                            return info.installerPackageName;
                        }
                    } else if (flags.installerSource && "getInstallSourceInfo".equals(name)
                            && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                            && args != null && args.length >= 1 && args[0] instanceof String) {
                        if (info.packageName.equals(args[0])) {
                            Object installSrc = buildInstallSourceInfo(info.installerPackageName);
                            if (installSrc != null) {
                                return installSrc;
                            }
                        }
                    } else if ("getPackageInfo".equals(name) && args != null && args.length >= 1 && args[0] instanceof String) {
                        String pkg = (String) args[0];
                        if (info.packageName.equals(pkg) && manifest.packageInfo != null) {
                            manifest.packageInfo.applicationInfo = runtime.getCloneApplicationInfo();
                            ParsedApkManifest.ensurePackageInfoDefaults(manifest.packageInfo);
                            return manifest.packageInfo;
                        }
                        VirtualAppInfo other = findOtherClone(pkg, info, false);
                        if (other != null) {
                            ParsedApkManifest om = getManifestForClone(other);
                            if (om != null && om.packageInfo != null) {
                                ParsedApkManifest.ensurePackageInfoDefaults(om.packageInfo);
                                return om.packageInfo;
                            }
                        }
                    } else if ("getPackageInfoVersioned".equals(name) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            && args != null && args.length >= 1 && args[0] instanceof VersionedPackage) {
                        String pkg = ((VersionedPackage) args[0]).getPackageName();
                        if (info.packageName.equals(pkg) && manifest.packageInfo != null) {
                            manifest.packageInfo.applicationInfo = runtime.getCloneApplicationInfo();
                            ParsedApkManifest.ensurePackageInfoDefaults(manifest.packageInfo);
                            return manifest.packageInfo;
                        }
                        VirtualAppInfo other = findOtherClone(pkg, info, false);
                        if (other != null) {
                            ParsedApkManifest om = getManifestForClone(other);
                            if (om != null && om.packageInfo != null) {
                                ParsedApkManifest.ensurePackageInfoDefaults(om.packageInfo);
                                return om.packageInfo;
                            }
                        }
                    } else if ("getApplicationInfo".equals(name) && args != null && args.length >= 1 && args[0] instanceof String) {
                        String pkg = (String) args[0];
                        if (info.packageName.equals(pkg)) {
                            return runtime.getCloneApplicationInfo();
                        }
                        VirtualAppInfo other = findOtherClone(pkg, info, false);
                        if (other != null) {
                            ParsedApkManifest om = getManifestForClone(other);
                            if (om != null && om.packageInfo != null && om.packageInfo.applicationInfo != null) {
                                return om.packageInfo.applicationInfo;
                            }
                        }
                    } else if ("isPackageAvailable".equals(name) && args != null && args.length >= 1 && args[0] instanceof String) {
                        String pkg = (String) args[0];
                        if (info.packageName.equals(pkg) || findOtherClone(pkg, info, false) != null) {
                            return true;
                        }
                    } else if ("getApplicationEnabledSetting".equals(name) && args != null && args.length >= 1 && args[0] instanceof String) {
                        String pkg = (String) args[0];
                        if (isManagedClonePackage(pkg, info)) {
                            return getVirtualApplicationEnabledState(pkg);
                        }
                    } else if ("setApplicationEnabledSetting".equals(name) && args != null && args.length >= 2 && args[0] instanceof String) {
                        String pkg = (String) args[0];
                        if (isManagedClonePackage(pkg, info)) {
                            int newState = (args[1] instanceof Integer)
                                    ? (Integer) args[1] : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
                            setVirtualApplicationEnabledState(pkg, newState);
                            return null;
                        }
                    } else if ("getComponentEnabledSetting".equals(name) && args != null && args.length >= 1 && args[0] instanceof ComponentName) {
                        ComponentName cn = (ComponentName) args[0];
                        if (isManagedClonePackage(cn.getPackageName(), info)) {
                            return getVirtualComponentEnabledState(cn);
                        }
                    } else if ("setComponentEnabledSetting".equals(name) && args != null && args.length >= 2 && args[0] instanceof ComponentName) {
                        ComponentName cn = (ComponentName) args[0];
                        if (isManagedClonePackage(cn.getPackageName(), info)) {
                            int newState = (args[1] instanceof Integer)
                                    ? (Integer) args[1] : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
                            setVirtualComponentEnabledState(cn, newState);
                            return null;
                        }
                    } else if ("setComponentEnabledSettings".equals(name) && args != null && args.length >= 1 && args[0] instanceof List) {
                        List<?> settings = (List<?>) args[0];
                        List<Object> remaining = new ArrayList<>();
                        boolean touchedClone = false;
                        for (Object item : settings) {
                            ComponentName cn = extractComponentFromSetting(item);
                            if (cn != null && isManagedClonePackage(cn.getPackageName(), info)) {
                                touchedClone = true;
                                Integer st = extractStateFromSetting(item);
                                setVirtualComponentEnabledState(cn,
                                        st != null ? st : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
                            } else {
                                remaining.add(item);
                            }
                        }
                        if (touchedClone) {
                            if (remaining.isEmpty()) {
                                return null;
                            }
                            args[0] = remaining;
                        }
                    } else if ("getPackagesForUid".equals(name) && args != null && args.length >= 1 && args[0] instanceof Integer) {
                        if (((Integer) args[0]) == Process.myUid()) {
                            return new String[]{info.packageName};
                        }
                    } else if ("getNameForUid".equals(name) && args != null && args.length >= 1 && args[0] instanceof Integer) {
                        if (((Integer) args[0]) == Process.myUid()) {
                            return info.packageName;
                        }
                    } else if (("getPackageUid".equals(name) || "getPackageUidAsUser".equals(name))
                            && args != null && args.length >= 1 && args[0] instanceof String) {
                        String pkg = (String) args[0];
                        if (info.packageName.equals(pkg) || findOtherClone(pkg, info, false) != null) {
                            return Process.myUid();
                        }
                    } else if (("getPackageGids".equals(name) || "getPackageGidsAsUser".equals(name))
                            && args != null && args.length >= 1 && args[0] instanceof String) {
                        if (info.packageName.equals(args[0])) {
                            args[0] = hostContext.getPackageName();
                        }
                    } else if ("resolveIntent".equals(name) && args != null && args.length >= 1 && args[0] instanceof Intent) {
                        Intent intent = (Intent) args[0];
                        ResolveInfo cross = resolveCrossCloneActivity(intent, info, false);
                        if (cross != null) return cross;
                        if (flags.sdkIntercept && isUnclonedSsoAuthIntent(intent, info)) return null;
                        if (!isExternalNonVirtualIntent(intent, info.packageName)) {
                            ResolveInfo resolved = resolveVirtualActivity(manifest, info, intent);
                            if (resolved != null) return resolved;
                        }
                    } else if ("queryIntentActivities".equals(name) && args != null && args.length >= 1 && args[0] instanceof Intent) {
                        Intent intent = (Intent) args[0];
                        ResolveInfo cross = resolveCrossCloneActivity(intent, info, false);
                        if (cross != null) {
                            List<ResolveInfo> list = new ArrayList<>();
                            list.add(cross);
                            return wrapResolveListResult(method, list);
                        }
                        if (flags.sdkIntercept && (isUnclonedSsoAuthIntent(intent, info)
                                || ActivityManagerHook.isCustomTabsServiceIntent(intent))) {
                            return wrapResolveListResult(method, new ArrayList<>());
                        }
                        if (!isExternalNonVirtualIntent(intent, info.packageName)) {
                            ResolveInfo resolved = resolveVirtualActivity(manifest, info, intent);
                            if (resolved != null) {
                                List<ResolveInfo> list = new ArrayList<>();
                                list.add(resolved);
                                return wrapResolveListResult(method, list);
                            }
                        }
                    } else if ("resolveService".equals(name) && args != null && args.length >= 1 && args[0] instanceof Intent) {
                        Intent intent = (Intent) args[0];
                        if (flags.sdkIntercept && (isUnclonedSsoAuthIntent(intent, info)
                                || ActivityManagerHook.isCustomTabsServiceIntent(intent))) {
                            return null;
                        }
                        ResolveInfo resolved = resolveVirtualService(manifest, info, intent);
                        if (resolved != null) return resolved;
                    } else if ("queryIntentServices".equals(name) && args != null && args.length >= 1 && args[0] instanceof Intent) {
                        Intent intent = (Intent) args[0];
                        if (flags.sdkIntercept && (isUnclonedSsoAuthIntent(intent, info)
                                || ActivityManagerHook.isCustomTabsServiceIntent(intent))) {
                            return wrapResolveListResult(method, new ArrayList<>());
                        }
                        ResolveInfo resolved = resolveVirtualService(manifest, info, intent);
                        if (resolved != null) {
                            List<ResolveInfo> list = new ArrayList<>();
                            list.add(resolved);
                            return wrapResolveListResult(method, list);
                        }
                    } else if ("getActivityInfo".equals(name) && args != null && args.length >= 1 && args[0] instanceof ComponentName) {
                        ComponentName cn = (ComponentName) args[0];
                        if (info.packageName.equals(cn.getPackageName())) {
                            ActivityInfo ai = manifest.activityMap.get(cn.getClassName());
                            if (ai != null) {
                                return copyActivityInfo(ai, runtime.getCloneApplicationInfo());
                            }
                        } else {
                            VirtualAppInfo other = findOtherClone(cn.getPackageName(), info, flags.sdkIntercept);
                            if (other != null) {
                                ParsedApkManifest om = getManifestForClone(other);
                                ActivityInfo ai = om != null ? om.activityMap.get(cn.getClassName()) : null;
                                if (ai != null) {
                                    return copyActivityInfo(ai, om.packageInfo != null ? om.packageInfo.applicationInfo : null);
                                }
                            }
                        }
                    } else if ("getServiceInfo".equals(name) && args != null && args.length >= 1 && args[0] instanceof ComponentName) {
                        ComponentName cn = (ComponentName) args[0];
                        if (info.packageName.equals(cn.getPackageName())) {
                            ServiceInfo si = manifest.serviceMap.get(cn.getClassName());
                            if (si != null) {
                                return copyServiceInfo(si, runtime.getCloneApplicationInfo());
                            }
                        }
                    } else if ("getReceiverInfo".equals(name) && args != null && args.length >= 1 && args[0] instanceof ComponentName) {
                        ComponentName cn = (ComponentName) args[0];
                        if (info.packageName.equals(cn.getPackageName())
                                && manifest.packageInfo != null
                                && manifest.packageInfo.receivers != null) {
                            for (ActivityInfo ri : manifest.packageInfo.receivers) {
                                if (ri != null && cn.getClassName().equals(ri.name)) {
                                    return copyActivityInfo(ri, runtime.getCloneApplicationInfo());
                                }
                            }
                        }
                    } else if ("getProviderInfo".equals(name) && args != null && args.length >= 1 && args[0] instanceof ComponentName) {
                        ComponentName cn = (ComponentName) args[0];
                        if (info.packageName.equals(cn.getPackageName())) {
                            for (ProviderInfo pi : manifest.providerList) {
                                if (pi != null && cn.getClassName().equals(pi.name)) {
                                    return copyProviderInfo(pi, runtime.getCloneApplicationInfo());
                                }
                            }
                        }
                    } else if ("resolveContentProvider".equals(name) && args != null && args.length >= 1 && args[0] instanceof String) {
                        String authority = (String) args[0];
                        ProviderInfo pi = manifest.providerAuthorityMap.get(authority);
                        if (pi != null) {
                            return copyProviderInfo(pi, runtime.getCloneApplicationInfo());
                        }
                    } else if ("queryIntentContentProviders".equals(name) && args != null && args.length >= 1 && args[0] instanceof Intent) {
                        Intent intent = (Intent) args[0];
                        boolean targetsClone = info.packageName.equals(intent.getPackage())
                                || (intent.getComponent() != null && info.packageName.equals(intent.getComponent().getPackageName()));
                        if (targetsClone) {
                            List<ResolveInfo> list = new ArrayList<>();
                            String compCls = intent.getComponent() != null ? intent.getComponent().getClassName() : null;
                            ApplicationInfo cloneApp = runtime.getCloneApplicationInfo();
                            for (ProviderInfo pi : manifest.providerList) {
                                if (pi == null) continue;
                                if (compCls != null && !compCls.equals(pi.name)) continue;
                                ResolveInfo ri = new ResolveInfo();
                                ri.providerInfo = copyProviderInfo(pi, cloneApp);
                                ri.resolvePackageName = info.packageName;
                                list.add(ri);
                            }
                            if (!list.isEmpty()) {
                                return wrapResolveListResult(method, list);
                            }
                        }
                    } else if ("checkPermission".equals(name) && args != null && args.length >= 2) {
                        String perm = String.valueOf(args[0]);
                        String pkg = String.valueOf(args[1]);
                        if (!Boolean.TRUE.equals(IN_PM_PERM_CHECK.get())
                                && !VirtualPermissionManager.isCheckingClonePermission()
                                && (info.packageName.equals(pkg) || hostContext.getPackageName().equals(pkg))) {
                            IN_PM_PERM_CHECK.set(Boolean.TRUE);
                            try {
                                VirtualAppInfo latest = VirtualAppRepository.getInstance(hostContext).getCloneById(info.cloneId);
                                return VirtualPermissionManager.checkClonePermission(
                                        hostContext, latest != null ? latest : info, perm);
                            } finally {
                                IN_PM_PERM_CHECK.remove();
                            }
                        } else if (info.packageName.equals(pkg)) {
                            args[1] = hostContext.getPackageName();
                        }
                    } else if ("checkUidPermission".equals(name) && args != null && args.length >= 2
                            && args[1] instanceof Integer && ((Integer) args[1]) == Process.myUid()) {
                        if (!Boolean.TRUE.equals(IN_PM_PERM_CHECK.get())
                                && !VirtualPermissionManager.isCheckingClonePermission()) {
                            String perm = String.valueOf(args[0]);
                            IN_PM_PERM_CHECK.set(Boolean.TRUE);
                            try {
                                VirtualAppInfo latest = VirtualAppRepository.getInstance(hostContext).getCloneById(info.cloneId);
                                return VirtualPermissionManager.checkClonePermission(
                                        hostContext, latest != null ? latest : info, perm);
                            } finally {
                                IN_PM_PERM_CHECK.remove();
                            }
                        }
                    } else if ("shouldShowRequestPermissionRationale".equals(name) && args != null && args.length >= 2) {
                        String perm = String.valueOf(args[0]);
                        String pkg = String.valueOf(args[1]);
                        if (!Boolean.TRUE.equals(IN_PM_PERM_CHECK.get())
                                && !VirtualPermissionManager.isCheckingClonePermission()) {
                            IN_PM_PERM_CHECK.set(Boolean.TRUE);
                            try {
                                VirtualAppInfo latest = VirtualAppRepository.getInstance(hostContext).getCloneById(info.cloneId);
                                VirtualAppInfo eff = latest != null ? latest : info;
                                if (Boolean.FALSE.equals(eff.permissionOverrides.get(perm))
                                        || VirtualPermissionManager.checkClonePermission(hostContext, eff, perm)
                                        == PackageManager.PERMISSION_GRANTED) {
                                    return false;
                                }
                            } finally {
                                IN_PM_PERM_CHECK.remove();
                            }
                        }
                        if (info.packageName.equals(pkg)) {
                            args[1] = hostContext.getPackageName();
                        }
                    }
                } catch (Throwable hookEx) {
                    ProxyInvocationUtils.logHookWarning(TAG, name, hookEx);
                }
            }

            Object result;
            if (runtime != null && isPrivilegedMutatorMethod(name)) {
                try {
                    result = ProxyInvocationUtils.invokeTarget(base, method, args);
                } catch (Throwable t) {
                    Throwable real = ProxyInvocationUtils.unwrapUndeclared(t);
                    if (real instanceof SecurityException || real instanceof IllegalArgumentException) {
                        SandboxLog.w(TAG, "Isolated PM mutator " + name + ": " + real.getMessage());
                        com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                                hostContext, "PM_AUDIT", "PM_MUTATOR_ISOLATED",
                                "IPackageManager." + name, real.getMessage(), real);
                        return ContentServiceHook.safeDefaultForReturnType(method.getReturnType());
                    }
                    throw t;
                }
            } else {
                result = ProxyInvocationUtils.invokeTarget(base, method, args);
            }

            if (runtime != null && runtime.getParsedManifest() != null) {
                VirtualAppInfo info = runtime.getAppInfo();
                ParsedApkManifest manifest = runtime.getParsedManifest();
                try {
                    if ("resolveIntent".equals(name) && args != null && args.length >= 1 && args[0] instanceof Intent) {
                        Intent intent = (Intent) args[0];
                        if (result == null && flags.pickerBrowserIntercept
                                && (VirtualPermissionManager.isExplicitFileManagerTarget(intent, info.packageName)
                                || VirtualPermissionManager.isDocumentPickerIntent(intent, info.packageName))) {
                            Object[] sanitizedArgs = args.clone();
                            sanitizedArgs[0] = VirtualPermissionManager.sanitizePickerIntent(intent, info.packageName);
                            result = ProxyInvocationUtils.invokeTarget(base, method, sanitizedArgs);
                        }
                        return result;
                    } else if ("queryIntentActivities".equals(name) && args != null && args.length >= 1 && args[0] instanceof Intent) {
                        Intent intent = (Intent) args[0];
                        if (isResolveResultEmpty(result) && flags.pickerBrowserIntercept
                                && (VirtualPermissionManager.isExplicitFileManagerTarget(intent, info.packageName)
                                || VirtualPermissionManager.isDocumentPickerIntent(intent, info.packageName))) {
                            Object[] sanitizedArgs = args.clone();
                            sanitizedArgs[0] = VirtualPermissionManager.sanitizePickerIntent(intent, info.packageName);
                            result = ProxyInvocationUtils.invokeTarget(base, method, sanitizedArgs);
                        }
                        return result;
                    } else if ("queryIntentServices".equals(name)) {
                        return result;
                    } else if ("getInstalledPackages".equals(name)) {
                        if (manifest.packageInfo != null) {
                            manifest.packageInfo.applicationInfo = runtime.getCloneApplicationInfo();
                            ParsedApkManifest.ensurePackageInfoDefaults(manifest.packageInfo);
                        }
                        Object injected = injectAndFilterPackageInfo(result, manifest.packageInfo, info.packageName, false);
                        return injectOtherClonedPackages(injected, info, false);
                    } else if ("getInstalledApplications".equals(name)) {
                        ApplicationInfo ai = runtime.getCloneApplicationInfo();
                        Object injected = injectAndFilterApplicationInfo(result, ai, info.packageName, false);
                        return injectOtherClonedApplications(injected, info, false);
                    } else if ("queryContentProviders".equals(name)) {
                        String procArg = (args != null && args.length >= 1 && args[0] instanceof String)
                                ? (String) args[0] : null;
                        ApplicationInfo cloneApp = runtime.getCloneApplicationInfo();
                        if (procArg == null || info.packageName.equals(procArg)
                                || (cloneApp != null && procArg.equals(cloneApp.processName))) {
                            return injectVirtualProviders(result, manifest.providerList, cloneApp, info.packageName);
                        }
                    }
                } catch (Throwable postEx) {
                    ProxyInvocationUtils.logHookWarning(TAG, name + ":post", postEx);
                }
            }
            return result;
        }

        private boolean isExternalNonVirtualIntent(Intent intent, String clonePkg) {
            if (intent == null) return false;
            if (VirtualPermissionManager.isExternalSystemIntent(intent, clonePkg, hostContext.getPackageName())) {
                return true;
            }
            return ActivityManagerHook.isBrowserInterceptCandidate(intent, clonePkg);
        }

        private Object buildInstallSourceInfo(String installerPkg) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
            try {
                Class<?> cls = Class.forName("android.content.pm.InstallSourceInfo");
                for (Constructor<?> c : cls.getDeclaredConstructors()) {
                    c.setAccessible(true);
                    Class<?>[] params = c.getParameterTypes();
                    Object[] vals = new Object[params.length];
                    int stringIdx = 0;
                    for (int i = 0; i < params.length; i++) {
                        Class<?> pt = params[i];
                        if (pt == String.class) {
                            vals[i] = (stringIdx == 0 || stringIdx == 2) ? installerPkg : null;
                            stringIdx++;
                        } else if (pt == int.class) {
                            vals[i] = 0;
                        } else if (pt == boolean.class) {
                            vals[i] = false;
                        } else {
                            vals[i] = null;
                        }
                    }
                    try {
                        return c.newInstance(vals);
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        private boolean isResolveResultEmpty(Object raw) {
            if (raw == null) return true;
            if (raw instanceof List) {
                return ((List<?>) raw).isEmpty();
            }
            try {
                Method getList = raw.getClass().getMethod("getList");
                Object inner = getList.invoke(raw);
                return !(inner instanceof List) || ((List<?>) inner).isEmpty();
            } catch (Throwable ignored) {
                return false;
            }
        }

        private boolean isUnclonedSsoAuthIntent(Intent intent, VirtualAppInfo currentInfo) {
            if (intent == null || currentInfo == null) return false;
            String clonePkg = currentInfo.packageName;
            String targetPkg = intent.getComponent() != null
                    ? intent.getComponent().getPackageName()
                    : intent.getPackage();
            if (targetPkg == null || targetPkg.equals(clonePkg) || !HIDDEN_SSO_PACKAGES.contains(targetPkg)) {
                return false;
            }
            if (findOtherClone(targetPkg, currentInfo, false) != null) {
                return false;
            }
            String action = intent.getAction();
            if (action != null && (action.contains("com.facebook.platform.")
                    || action.contains("com.twitter.sdk.")
                    || "com.facebook.katana.Authorization".equals(action))) {
                return true;
            }
            if (intent.getComponent() != null) {
                String cls = intent.getComponent().getClassName();
                if (cls != null && (cls.contains("ProxyAuth")
                        || cls.contains("AuthorizeActivity")
                        || cls.contains("AuthActivity")
                        || cls.contains("OAuth")
                        || cls.contains("SSO"))) {
                    return true;
                }
            }
            return false;
        }

        private boolean targetsHiddenSsoPackage(Intent intent, String clonePkg) {
            if (intent == null) return false;
            String pkg = intent.getPackage();
            if (pkg != null && !pkg.equals(clonePkg) && HIDDEN_SSO_PACKAGES.contains(pkg)) {
                return true;
            }
            if (intent.getComponent() != null) {
                String compPkg = intent.getComponent().getPackageName();
                return compPkg != null && !compPkg.equals(clonePkg) && HIDDEN_SSO_PACKAGES.contains(compPkg);
            }
            return false;
        }

        private boolean isHiddenResolveInfo(ResolveInfo ri, String clonePkg) {
            if (ri == null) return false;
            if (ri.resolvePackageName != null && !ri.resolvePackageName.equals(clonePkg)
                    && HIDDEN_SSO_PACKAGES.contains(ri.resolvePackageName)) {
                return true;
            }
            if (ri.activityInfo != null && !clonePkg.equals(ri.activityInfo.packageName)
                    && HIDDEN_SSO_PACKAGES.contains(ri.activityInfo.packageName)) {
                return true;
            }
            return ri.serviceInfo != null && !clonePkg.equals(ri.serviceInfo.packageName)
                    && HIDDEN_SSO_PACKAGES.contains(ri.serviceInfo.packageName);
        }

        @SuppressWarnings("unchecked")
        private Object filterHiddenResolveInfos(Method method, Object raw, String clonePkg) {
            if (raw == null) return null;
            try {
                List<ResolveInfo> source = null;
                boolean isSlice = false;
                if (raw instanceof List) {
                    source = (List<ResolveInfo>) raw;
                } else {
                    Method getList = raw.getClass().getMethod("getList");
                    Object inner = getList.invoke(raw);
                    if (inner instanceof List) {
                        source = (List<ResolveInfo>) inner;
                        isSlice = true;
                    }
                }
                if (source != null) {
                    List<ResolveInfo> filtered = new ArrayList<>();
                    for (ResolveInfo ri : source) {
                        if (!isHiddenResolveInfo(ri, clonePkg)) filtered.add(ri);
                    }
                    if (!isSlice) return filtered;
                    Constructor<?> ctor = raw.getClass().getConstructor(List.class);
                    return ctor.newInstance(filtered);
                }
            } catch (Throwable ignored) {
            }
            return raw;
        }

        private ResolveInfo resolveVirtualActivity(ParsedApkManifest manifest, VirtualAppInfo info, Intent intent) {
            if (intent == null) return null;
            if (intent.getPackage() != null && !info.packageName.equals(intent.getPackage())
                    && !hostContext.getPackageName().equals(intent.getPackage())) {
                return null;
            }
            if (intent.getComponent() != null && !info.packageName.equals(intent.getComponent().getPackageName())) {
                return null;
            }
            String cls = manifest.resolveActivityForIntent(intent);
            if (cls == null) return null;
            ActivityInfo ai = manifest.activityMap.get(cls);
            if (ai == null) return null;
            ResolveInfo ri = new ResolveInfo();
            ri.activityInfo = ai;
            ri.resolvePackageName = info.packageName;
            return ri;
        }

        private ResolveInfo resolveVirtualService(ParsedApkManifest manifest, VirtualAppInfo info, Intent intent) {
            if (intent == null) return null;
            if (intent.getComponent() != null && !info.packageName.equals(intent.getComponent().getPackageName())) {
                return null;
            }
            String cls = manifest.resolveServiceForIntent(intent);
            if (cls == null) return null;
            ServiceInfo si = manifest.serviceMap.get(cls);
            if (si == null) return null;
            ResolveInfo ri = new ResolveInfo();
            ri.serviceInfo = si;
            ri.resolvePackageName = info.packageName;
            return ri;
        }

        private Object wrapResolveListResult(Method method, List<ResolveInfo> list) {
            Class<?> ret = method.getReturnType();
            if (List.class.isAssignableFrom(ret)) {
                return list;
            }
            try {
                Class<?> sliceClass = Class.forName("android.content.pm.ParceledListSlice");
                Constructor<?> ctor = sliceClass.getConstructor(List.class);
                return ctor.newInstance(list);
            } catch (Throwable ignored) {
                return list;
            }
        }

        @SuppressWarnings("unchecked")
        private Object injectAndFilterPackageInfo(Object raw, PackageInfo vPkg, String pkgName, boolean filterSso) {
            if (raw == null || vPkg == null) return raw;
            try {
                if (raw instanceof List) {
                    List<PackageInfo> list = new ArrayList<>();
                    for (PackageInfo pi : (List<PackageInfo>) raw) {
                        if (pi != null && (!filterSso || pkgName.equals(pi.packageName) || !HIDDEN_SSO_PACKAGES.contains(pi.packageName))) {
                            list.add(pi);
                        }
                    }
                    replaceOrAddPkg(list, vPkg, pkgName);
                    return list;
                }
                Method getList = raw.getClass().getMethod("getList");
                List<PackageInfo> inner = (List<PackageInfo>) getList.invoke(raw);
                if (inner != null) {
                    List<PackageInfo> copy = new ArrayList<>();
                    for (PackageInfo pi : inner) {
                        if (pi != null && (!filterSso || pkgName.equals(pi.packageName) || !HIDDEN_SSO_PACKAGES.contains(pi.packageName))) {
                            copy.add(pi);
                        }
                    }
                    replaceOrAddPkg(copy, vPkg, pkgName);
                    Constructor<?> ctor = raw.getClass().getConstructor(List.class);
                    return ctor.newInstance(copy);
                }
            } catch (Throwable ignored) {
            }
            return raw;
        }

        private void replaceOrAddPkg(List<PackageInfo> list, PackageInfo vPkg, String pkgName) {
            for (int i = 0; i < list.size(); i++) {
                if (pkgName.equals(list.get(i).packageName)) {
                    list.set(i, vPkg);
                    return;
                }
            }
            list.add(0, vPkg);
        }

        private Object injectOtherClonedPackages(Object raw, VirtualAppInfo currentInfo, boolean filterSso) {
            List<VirtualAppInfo> clones = VirtualAppRepository.getInstance(hostContext).getAllClones();
            if (clones == null || clones.size() <= 1 || raw == null) return raw;
            Object cur = raw;
            for (VirtualAppInfo c : clones) {
                if (c == null || c.packageName == null || c.packageName.equals(currentInfo.packageName)) continue;
                if (filterSso && HIDDEN_SSO_PACKAGES.contains(c.packageName)) continue;
                ParsedApkManifest om = getManifestForClone(c);
                if (om != null && om.packageInfo != null) {
                    cur = injectAndFilterPackageInfo(cur, om.packageInfo, c.packageName, filterSso);
                }
            }
            return cur;
        }

        private Object injectOtherClonedApplications(Object raw, VirtualAppInfo currentInfo, boolean filterSso) {
            List<VirtualAppInfo> clones = VirtualAppRepository.getInstance(hostContext).getAllClones();
            if (clones == null || clones.size() <= 1 || raw == null) return raw;
            Object cur = raw;
            for (VirtualAppInfo c : clones) {
                if (c == null || c.packageName == null || c.packageName.equals(currentInfo.packageName)) continue;
                if (filterSso && HIDDEN_SSO_PACKAGES.contains(c.packageName)) continue;
                ParsedApkManifest om = getManifestForClone(c);
                if (om != null && om.packageInfo != null && om.packageInfo.applicationInfo != null) {
                    cur = injectAndFilterApplicationInfo(cur, om.packageInfo.applicationInfo, c.packageName, filterSso);
                }
            }
            return cur;
        }

        @SuppressWarnings("unchecked")
        private Object injectAndFilterApplicationInfo(Object raw, ApplicationInfo vApp, String pkgName, boolean filterSso) {
            if (raw == null || vApp == null) return raw;
            try {
                if (raw instanceof List) {
                    List<ApplicationInfo> list = new ArrayList<>();
                    for (ApplicationInfo ai : (List<ApplicationInfo>) raw) {
                        if (ai != null && (!filterSso || pkgName.equals(ai.packageName) || !HIDDEN_SSO_PACKAGES.contains(ai.packageName))) {
                            list.add(ai);
                        }
                    }
                    replaceOrAddApp(list, vApp, pkgName);
                    return list;
                }
                Method getList = raw.getClass().getMethod("getList");
                List<ApplicationInfo> inner = (List<ApplicationInfo>) getList.invoke(raw);
                if (inner != null) {
                    List<ApplicationInfo> copy = new ArrayList<>();
                    for (ApplicationInfo ai : inner) {
                        if (ai != null && (!filterSso || pkgName.equals(ai.packageName) || !HIDDEN_SSO_PACKAGES.contains(ai.packageName))) {
                            copy.add(ai);
                        }
                    }
                    replaceOrAddApp(copy, vApp, pkgName);
                    Constructor<?> ctor = raw.getClass().getConstructor(List.class);
                    return ctor.newInstance(copy);
                }
            } catch (Throwable ignored) {
            }
            return raw;
        }

        private void replaceOrAddApp(List<ApplicationInfo> list, ApplicationInfo vApp, String pkgName) {
            for (int i = 0; i < list.size(); i++) {
                if (pkgName.equals(list.get(i).packageName)) {
                    list.set(i, vApp);
                    return;
                }
            }
            list.add(0, vApp);
        }

        private ActivityInfo copyActivityInfo(ActivityInfo src, ApplicationInfo cloneApp) {
            ActivityInfo copy = new ActivityInfo(src);
            copy.applicationInfo = cloneApp;
            return copy;
        }

        private ServiceInfo copyServiceInfo(ServiceInfo src, ApplicationInfo cloneApp) {
            ServiceInfo copy = new ServiceInfo(src);
            copy.applicationInfo = cloneApp;
            return copy;
        }

        private ProviderInfo copyProviderInfo(ProviderInfo src, ApplicationInfo cloneApp) {
            ProviderInfo copy = new ProviderInfo(src);
            copy.applicationInfo = cloneApp;
            return copy;
        }

        @SuppressWarnings("unchecked")
        private Object injectVirtualProviders(Object raw, List<ProviderInfo> vProviders, ApplicationInfo cloneApp, String pkgName) {
            if (raw == null || vProviders == null || vProviders.isEmpty()) return raw;
            try {
                if (raw instanceof List) {
                    List<ProviderInfo> list = new ArrayList<>((List<ProviderInfo>) raw);
                    appendVirtualProviders(list, vProviders, cloneApp, pkgName);
                    return list;
                }
                Method getList = raw.getClass().getMethod("getList");
                List<ProviderInfo> inner = (List<ProviderInfo>) getList.invoke(raw);
                if (inner != null) {
                    List<ProviderInfo> copy = new ArrayList<>(inner);
                    appendVirtualProviders(copy, vProviders, cloneApp, pkgName);
                    Constructor<?> ctor = raw.getClass().getConstructor(List.class);
                    return ctor.newInstance(copy);
                }
            } catch (Throwable ignored) {
            }
            return raw;
        }

        private void appendVirtualProviders(List<ProviderInfo> list, List<ProviderInfo> vProviders, ApplicationInfo cloneApp, String pkgName) {
            Set<String> existingAuths = new HashSet<>();
            for (ProviderInfo existing : list) {
                if (existing != null && pkgName.equals(existing.packageName) && existing.authority != null) {
                    existingAuths.add(existing.authority);
                }
            }
            for (ProviderInfo pi : vProviders) {
                if (pi != null && (pi.authority == null || !existingAuths.contains(pi.authority))) {
                    list.add(copyProviderInfo(pi, cloneApp));
                }
            }
        }
    }
}
