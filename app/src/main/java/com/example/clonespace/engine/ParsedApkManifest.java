package com.example.clonespace.engine;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.SharedLibraryInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PatternMatcher;
import android.os.Process;
import android.util.ArraySet;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Xml;

import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.log.SandboxLog;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Full parsed representation of an imported APK's manifest:
 * - PackageInfo with defensive clone ApplicationInfo on PackageInfo and all components.
 * - Parsed IntentFilters (scheme, host, port, path, pathPrefix, pathPattern,
 *   pathAdvancedPattern, pathSuffix, and mimeType) for activities, services, and receivers.
 * - Parsed <uses-library> declarations and system framework JAR resolution.
 * - Fast JSON manifest cache (manifest_cache.json) keyed by importTimestamp so launch
 *   never re-parses APK archives on the critical path.
 */
public final class ParsedApkManifest {
    private static final String TAG = "ParsedApkManifest";
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final int CACHE_VERSION = 10;

    private static final String[] BLOCKED_FALLBACK_LAUNCHER_PREFIXES = {
            "com.android.billingclient.",
            "com.google.android.gms.",
            "com.android.vending.",
            "androidx.test."
    };

    private static final String[] BLOCKED_FALLBACK_LAUNCHER_CLASSES = {
            "com.android.billingclient.api.ProxyBillingActivity",
            "com.android.billingclient.api.ProxyBillingActivityV2",
            "com.facebook.CustomTabActivity",
            "com.facebook.CustomTabMainActivity",
            "com.facebook.FacebookActivity",
            "net.openid.appauth.RedirectUriReceiverActivity"
    };

    public static final class UsesLibrarySpec {
        public final String name;
        public final boolean required;

        public UsesLibrarySpec(String name, boolean required) {
            this.name = name;
            this.required = required;
        }
    }

    public static final class MissingLibraryException extends Exception {
        public MissingLibraryException(String message) {
            super(message);
        }
    }

    public PackageInfo packageInfo;
    public String launchActivity;
    public final List<UsesLibrarySpec> usesLibraries = new ArrayList<>();
    public final List<UsesLibrarySpec> usesStaticLibraries = new ArrayList<>();
    public final List<ComponentFilter> activityFilters = new ArrayList<>();
    public final List<ComponentFilter> serviceFilters = new ArrayList<>();
    public final List<ComponentFilter> receiverFilters = new ArrayList<>();
    public final Map<String, ActivityInfo> activityMap = new HashMap<>();
    public final Map<String, ServiceInfo> serviceMap = new HashMap<>();
    public final Map<String, ActivityInfo> receiverMap = new HashMap<>();
    public final Map<String, ProviderInfo> providerAuthorityMap = new HashMap<>();
    public final List<ProviderInfo> providerList = new ArrayList<>();
    public final Set<String> grantUriProviderNames = new LinkedHashSet<>();

    public static final class ComponentFilter {
        public final String className;
        public final IntentFilter filter;
        public final boolean enabled;

        public ComponentFilter(String className, IntentFilter filter) {
            this(className, filter, true);
        }

        public ComponentFilter(String className, IntentFilter filter, boolean enabled) {
            this.className = className;
            this.filter = filter;
            this.enabled = enabled;
        }
    }

    public static boolean isBlockedFallbackLauncher(String className) {
        if (className == null || className.isEmpty()) return false;
        for (String exact : BLOCKED_FALLBACK_LAUNCHER_CLASSES) {
            if (exact.equals(className)) return true;
        }
        for (String prefix : BLOCKED_FALLBACK_LAUNCHER_PREFIXES) {
            if (className.startsWith(prefix)) return true;
        }
        return false;
    }

    public static String selectSafeFallbackActivity(ActivityInfo[] activities) {
        if (activities == null || activities.length == 0) return null;
        for (ActivityInfo ai : activities) {
            if (ai == null || ai.name == null || ai.name.isEmpty()) continue;
            if (!ai.enabled) continue;
            if ((ai.targetActivity == null || ai.targetActivity.isEmpty())
                    && !isBlockedFallbackLauncher(ai.name)) {
                return ai.name;
            }
        }
        for (ActivityInfo ai : activities) {
            if (ai == null || ai.name == null || ai.name.isEmpty()) continue;
            if (!isBlockedFallbackLauncher(ai.name)) {
                return (ai.targetActivity != null && !ai.targetActivity.isEmpty())
                        ? ai.targetActivity : ai.name;
            }
        }
        return activities[0] != null ? activities[0].name : null;
    }

    public static String resolveInstalledLaunchActivity(
            Context context,
            String packageName,
            Map<String, ActivityInfo> activityMap) {
        if (context == null || packageName == null || packageName.isEmpty()) return null;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return null;
            Intent launch = pm.getLaunchIntentForPackage(packageName);
            if (launch == null || launch.getComponent() == null) return null;
            String cls = resolveClassName(packageName, launch.getComponent().getClassName());
            if (cls == null || cls.isEmpty()) return null;
            if (activityMap != null) {
                ActivityInfo mapped = activityMap.get(cls);
                if (mapped != null && mapped.targetActivity != null && !mapped.targetActivity.isEmpty()) {
                    cls = resolveClassName(packageName, mapped.targetActivity);
                }
            }
            try {
                ActivityInfo hostAi = pm.getActivityInfo(launch.getComponent(), 0);
                if (hostAi != null && hostAi.targetActivity != null && !hostAi.targetActivity.isEmpty()) {
                    cls = resolveClassName(packageName, hostAi.targetActivity);
                }
            } catch (Throwable ignored) {
            }
            return isBlockedFallbackLauncher(cls) ? null : cls;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Loads from <cloneRoot>/manifest_cache.json if importTimestamp matches; otherwise parses APK
     * once and writes the cache.
     */
    public static ParsedApkManifest loadCachedOrParse(Context context, VirtualAppInfo info) {
        if (info == null) return new ParsedApkManifest();
        File cacheFile = getCacheFile(context, info);
        long expectedStamp = info.importTimestamp > 0 ? info.importTimestamp : info.createdAt;
        if (cacheFile != null && cacheFile.exists() && expectedStamp > 0) {
            ParsedApkManifest cached = loadFromCache(context, cacheFile, info, expectedStamp);
            if (cached != null && cached.packageInfo != null) {
                if (cached.launchActivity == null || cached.launchActivity.isEmpty()
                        || isBlockedFallbackLauncher(cached.launchActivity)) {
                    String resolved = resolveInstalledLaunchActivity(
                            context, info.packageName, cached.activityMap);
                    if (resolved != null && !resolved.isEmpty()) {
                        cached.launchActivity = resolved;
                        cached.saveToCache(cacheFile, expectedStamp);
                        return cached;
                    }
                } else {
                    return cached;
                }
            }
        }
        ParsedApkManifest parsed = parse(context, info.baseApkPath, info.splitApkPaths, info);
        if (cacheFile != null && parsed.packageInfo != null) {
            parsed.saveToCache(cacheFile, expectedStamp);
        }
        return parsed;
    }

    public static File getCacheFile(Context context, VirtualAppInfo info) {
        if (info == null) return null;
        if (info.manifestCachePath != null && !info.manifestCachePath.isEmpty()) {
            return new File(info.manifestCachePath);
        }
        if (context == null || info.cloneId == null) return null;
        return new File(VirtualAppRepository.getInstance(context).getCloneRootDir(info.cloneId), "manifest_cache.json");
    }

    @SuppressWarnings("deprecation")
    public static ParsedApkManifest parse(Context context, String baseApkPath, List<String> splitPaths, VirtualAppInfo infoOpt) {
        ParsedApkManifest result = new ParsedApkManifest();
        if (context == null || baseApkPath == null) return result;
        PackageManager pm = context.getPackageManager();
        int flags = PackageManager.GET_ACTIVITIES
                | PackageManager.GET_SERVICES
                | PackageManager.GET_RECEIVERS
                | PackageManager.GET_PROVIDERS
                | PackageManager.GET_PERMISSIONS
                | PackageManager.GET_META_DATA
                | PackageManager.GET_SIGNATURES;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            flags |= PackageManager.GET_SIGNING_CERTIFICATES;
        }

        PackageInfo pkgInfo = pm.getPackageArchiveInfo(baseApkPath, flags);
        if (pkgInfo == null) {
            SandboxLog.w(TAG, "getPackageArchiveInfo returned null for " + baseApkPath);
            return result;
        }

        ApplicationInfo appInfo = buildCloneApplicationInfo(
                context, pkgInfo.applicationInfo, pkgInfo.packageName, baseApkPath, splitPaths, infoOpt);
        pkgInfo.applicationInfo = appInfo;
        ensurePackageInfoDefaults(pkgInfo);
        result.packageInfo = pkgInfo;

        if (pkgInfo.activities != null) {
            for (ActivityInfo ai : pkgInfo.activities) {
                if (ai == null) continue;
                ai.applicationInfo = appInfo;
                result.activityMap.put(ai.name, ai);
            }
        }
        if (pkgInfo.services != null) {
            for (ServiceInfo si : pkgInfo.services) {
                if (si == null) continue;
                si.applicationInfo = appInfo;
                result.serviceMap.put(si.name, si);
            }
        }
        if (pkgInfo.providers != null) {
            for (ProviderInfo pi : pkgInfo.providers) {
                if (pi == null) continue;
                pi.applicationInfo = appInfo;
                result.providerList.add(pi);
                if (pi.authority != null) {
                    for (String auth : pi.authority.split(";")) {
                        String trimmed = auth.trim();
                        if (!trimmed.isEmpty()) {
                            result.providerAuthorityMap.put(trimmed, pi);
                        }
                    }
                }
            }
        }
        if (pkgInfo.receivers != null) {
            for (ActivityInfo ri : pkgInfo.receivers) {
                if (ri == null) continue;
                ri.applicationInfo = appInfo;
                if (ri.name != null) {
                    result.receiverMap.put(ri.name, ri);
                }
            }
        }

        parseXmlManifestExtras(context, baseApkPath, splitPaths, pkgInfo.packageName, result);

        if (appInfo.theme == 0 && pm != null && pkgInfo.packageName != null) {
            try {
                PackageInfo hostInfo = pm.getPackageInfo(
                        pkgInfo.packageName,
                        PackageManager.GET_ACTIVITIES
                                | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                                | PackageManager.MATCH_DISABLED_COMPONENTS);
                if (hostInfo != null) {
                    if (hostInfo.applicationInfo != null && hostInfo.applicationInfo.theme != 0) {
                        appInfo.theme = hostInfo.applicationInfo.theme;
                    }
                    if (hostInfo.activities != null) {
                        for (ActivityInfo hai : hostInfo.activities) {
                            if (hai == null || hai.name == null || hai.theme == 0) continue;
                            ActivityInfo vai = result.activityMap.get(hai.name);
                            if (vai != null && vai.theme == 0) {
                                vai.theme = hai.theme;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (!result.grantUriProviderNames.isEmpty()) {
            for (ProviderInfo pi : result.providerList) {
                if (pi != null && pi.name != null && result.grantUriProviderNames.contains(pi.name)) {
                    pi.grantUriPermissions = true;
                }
            }
        }

        String hostLauncher = resolveInstalledLaunchActivity(context, pkgInfo.packageName, result.activityMap);
        if (hostLauncher != null && !hostLauncher.isEmpty()) {
            result.launchActivity = hostLauncher;
        }
        if (result.launchActivity == null) {
            String firstDisabledMatch = null;
            for (ComponentFilter cf : result.activityFilters) {
                if (cf.filter.hasAction(Intent.ACTION_MAIN)
                        && (cf.filter.hasCategory(Intent.CATEGORY_LAUNCHER)
                        || cf.filter.hasCategory("android.intent.category.INFO"))) {
                    if (isBlockedFallbackLauncher(cf.className)) continue;
                    if (cf.enabled) {
                        result.launchActivity = cf.className;
                        break;
                    }
                    if (firstDisabledMatch == null) {
                        firstDisabledMatch = cf.className;
                    }
                }
            }
            if (result.launchActivity == null && firstDisabledMatch != null) {
                result.launchActivity = firstDisabledMatch;
            }
        }
        if (result.launchActivity == null) {
            result.launchActivity = selectSafeFallbackActivity(pkgInfo.activities);
        }
        return result;
    }

    public static ApplicationInfo buildCloneApplicationInfo(
            Context hostContext,
            ApplicationInfo parsedAppInfo,
            String manifestPackageName,
            String baseApkPath,
            List<String> splitPaths,
            VirtualAppInfo infoOpt) {
        ApplicationInfo appInfo = parsedAppInfo != null
                ? new ApplicationInfo(parsedAppInfo)
                : new ApplicationInfo();

        String pkgName = (infoOpt != null && infoOpt.packageName != null && !infoOpt.packageName.isEmpty())
                ? infoOpt.packageName : manifestPackageName;
        appInfo.packageName = pkgName;
        appInfo.sourceDir = baseApkPath;
        appInfo.publicSourceDir = baseApkPath;

        if (splitPaths != null && !splitPaths.isEmpty()) {
            String[] splits = splitPaths.toArray(new String[0]);
            appInfo.splitSourceDirs = splits;
            appInfo.splitPublicSourceDirs = splits.clone();
        } else {
            appInfo.splitSourceDirs = null;
            appInfo.splitPublicSourceDirs = null;
        }

        appInfo.uid = Process.myUid();
        appInfo.flags |= ApplicationInfo.FLAG_HAS_CODE;

        if (hostContext != null) {
            // Ensure real sandbox process name (e.g. ":p1") is cached before any process spoofing
            ProcessUtils.getCurrentProcessName(hostContext);
        }
        String targetProc = (parsedAppInfo != null && parsedAppInfo.processName != null && !parsedAppInfo.processName.isEmpty())
                ? parsedAppInfo.processName : pkgName;
        appInfo.processName = targetProc;

        if (infoOpt != null) {
            if (infoOpt.dataDir != null && !infoOpt.dataDir.isEmpty()) {
                appInfo.dataDir = infoOpt.dataDir;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    appInfo.deviceProtectedDataDir = infoOpt.dataDir;
                }
            }
            if (infoOpt.nativeLibDir != null && !infoOpt.nativeLibDir.isEmpty()) {
                appInfo.nativeLibraryDir = infoOpt.nativeLibDir;
            }
            if (infoOpt.applicationClassName != null && !infoOpt.applicationClassName.isEmpty()) {
                appInfo.className = infoOpt.applicationClassName;
            }
            if (infoOpt.primaryAbi != null && !infoOpt.primaryAbi.isEmpty()) {
                try {
                    Field abiField = ReflectHelper.findFieldByNameInHierarchy(ApplicationInfo.class, "primaryCpuAbi");
                    if (abiField != null) {
                        abiField.set(appInfo, infoOpt.primaryAbi);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return appInfo;
    }

    private static void parseXmlManifestExtras(
            Context context,
            String baseApkPath,
            List<String> splitPaths,
            String pkgName,
            ParsedApkManifest out) {
        AssetManager assets = null;
        try {
            assets = AssetManager.class.getDeclaredConstructor().newInstance();
            Method addAssetPath = AssetManager.class.getDeclaredMethod("addAssetPath", String.class);
            addAssetPath.setAccessible(true);
            int cookie = (Integer) addAssetPath.invoke(assets, baseApkPath);
            if (cookie == 0) return;
            if (splitPaths != null) {
                for (String split : splitPaths) {
                    if (split != null && !split.isEmpty()) {
                        try {
                            addAssetPath.invoke(assets, split);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }

            Resources cloneRes = null;
            try {
                DisplayMetrics dm = (context != null && context.getResources() != null)
                        ? context.getResources().getDisplayMetrics() : new DisplayMetrics();
                cloneRes = new Resources(assets, dm, null);
            } catch (Throwable ignored) {
            }

            XmlResourceParser parser = assets.openXmlResourceParser(cookie, "AndroidManifest.xml");
            String currentTag = null;
            String currentComponent = null;
            boolean currentEnabled = true;
            IntentFilter currentFilter = null;

            int eventType = parser.getEventType();
            while (eventType != XmlPullParser.END_DOCUMENT) {
                try {
                    if (eventType == XmlPullParser.START_TAG) {
                        String tag = parser.getName();
                        if ("uses-library".equals(tag) || "uses-static-library".equals(tag)) {
                            String libName = resolveManifestAttrString(parser, "name", cloneRes);
                            if (libName != null && !libName.trim().isEmpty()) {
                                String reqAttr = parser.getAttributeValue(ANDROID_NS, "required");
                                boolean required = reqAttr == null || !"false".equalsIgnoreCase(reqAttr);
                                UsesLibrarySpec spec = new UsesLibrarySpec(libName.trim(), required);
                                if ("uses-static-library".equals(tag)) {
                                    out.usesStaticLibraries.add(spec);
                                } else {
                                    out.usesLibraries.add(spec);
                                }
                            }
                        } else if ("application".equals(tag)) {
                            int appTheme = parser.getAttributeResourceValue(ANDROID_NS, "theme", 0);
                            if (appTheme != 0 && out.packageInfo != null
                                    && out.packageInfo.applicationInfo != null
                                    && out.packageInfo.applicationInfo.theme == 0) {
                                out.packageInfo.applicationInfo.theme = appTheme;
                            }
                        } else if ("activity".equals(tag) || "activity-alias".equals(tag)
                                || "service".equals(tag) || "receiver".equals(tag)
                                || "provider".equals(tag)) {
                            currentTag = tag;
                            currentEnabled = resolveManifestAttrBoolean(parser, "enabled", cloneRes, true);
                            String rawName = resolveManifestAttrString(parser, "name", cloneRes);
                            String resolvedSelf = resolveClassName(pkgName, rawName);
                            if ("activity-alias".equals(tag)) {
                                String target = resolveManifestAttrString(parser, "targetActivity", cloneRes);
                                if (target != null) rawName = target;
                            }
                            currentComponent = resolveClassName(pkgName, rawName);
                            if ("activity".equals(tag) || "activity-alias".equals(tag)) {
                                int actTheme = parser.getAttributeResourceValue(ANDROID_NS, "theme", 0);
                                if (actTheme != 0) {
                                    ActivityInfo ai = currentComponent != null ? out.activityMap.get(currentComponent) : null;
                                    if (ai != null && ai.theme == 0) {
                                        ai.theme = actTheme;
                                    }
                                    if (resolvedSelf != null && !resolvedSelf.equals(currentComponent)) {
                                        ActivityInfo aliasAi = out.activityMap.get(resolvedSelf);
                                        if (aliasAi != null && aliasAi.theme == 0) {
                                            aliasAi.theme = actTheme;
                                        }
                                    }
                                }
                            }
                            if ("provider".equals(tag) && currentComponent != null) {
                                String grantAttr = parser.getAttributeValue(ANDROID_NS, "grantUriPermissions");
                                if ("true".equalsIgnoreCase(grantAttr)) {
                                    out.grantUriProviderNames.add(currentComponent);
                                }
                            }
                        } else if ("grant-uri-permission".equals(tag) && "provider".equals(currentTag)
                                && currentComponent != null) {
                            out.grantUriProviderNames.add(currentComponent);
                        } else if ("intent-filter".equals(tag) && currentComponent != null) {
                            currentFilter = new IntentFilter();
                        } else if ("action".equals(tag) && currentFilter != null) {
                            String action = resolveManifestAttrString(parser, "name", cloneRes);
                            if (action != null) currentFilter.addAction(action);
                        } else if ("category".equals(tag) && currentFilter != null) {
                            String cat = resolveManifestAttrString(parser, "name", cloneRes);
                            if (cat != null) currentFilter.addCategory(cat);
                        } else if ("data".equals(tag) && currentFilter != null) {
                            parseDataTag(parser, currentFilter, cloneRes);
                        }
                    } else if (eventType == XmlPullParser.END_TAG) {
                        String tag = parser.getName();
                        if ("intent-filter".equals(tag) && currentFilter != null && currentComponent != null) {
                            ComponentFilter cf = new ComponentFilter(currentComponent, currentFilter, currentEnabled);
                            if ("activity".equals(currentTag) || "activity-alias".equals(currentTag)) {
                                out.activityFilters.add(cf);
                            } else if ("service".equals(currentTag)) {
                                out.serviceFilters.add(cf);
                            } else if ("receiver".equals(currentTag)) {
                                out.receiverFilters.add(cf);
                            }
                            currentFilter = null;
                        } else if ("activity".equals(tag) || "activity-alias".equals(tag)
                                || "service".equals(tag) || "receiver".equals(tag)
                                || "provider".equals(tag)) {
                            currentTag = null;
                            currentComponent = null;
                            currentEnabled = true;
                        }
                    }
                } catch (Throwable tagErr) {
                    SandboxLog.w(TAG, "Manifest tag parse warning: " + tagErr.getMessage());
                }
                eventType = parser.next();
            }
            parser.close();
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Manifest XML parse warning for " + new File(baseApkPath).getName() + ": " + t.getMessage());
        } finally {
            if (assets != null) {
                try {
                    assets.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean resolveManifestAttrBoolean(
            XmlResourceParser parser,
            String attrName,
            Resources res,
            boolean defaultValue) {
        if (parser == null || attrName == null) return defaultValue;
        if (res != null) {
            try {
                int resId = parser.getAttributeResourceValue(ANDROID_NS, attrName, 0);
                if (resId != 0) {
                    return res.getBoolean(resId);
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            return parser.getAttributeBooleanValue(ANDROID_NS, attrName, defaultValue);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    public static String resolveResourceReferenceString(String raw, Resources res) {
        if (raw == null || res == null) return raw;
        if (raw.startsWith("@")) {
            try {
                int parsedId = Integer.parseInt(raw.substring(1));
                String resolved = res.getString(parsedId);
                if (resolved != null && !resolved.isEmpty()) {
                    return resolved;
                }
            } catch (Throwable ignored) {
            }
        }
        return raw;
    }

    private static String resolveManifestAttrString(XmlResourceParser parser, String attrName, Resources res) {
        if (parser == null || attrName == null) return null;
        if (res != null) {
            try {
                int resId = parser.getAttributeResourceValue(ANDROID_NS, attrName, 0);
                if (resId != 0) {
                    String resolved = res.getString(resId);
                    if (resolved != null && !resolved.isEmpty()) {
                        return resolved;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        String raw = parser.getAttributeValue(ANDROID_NS, attrName);
        return resolveResourceReferenceString(raw, res);
    }

    /**
     * Resolves <uses-library> declarations against /system/framework/<name>.jar and
     * system/vendor/system_ext/product permission XML definitions.
     * Throws MissingLibraryException (classified as LIB_MISSING) if any required library is missing.
     */
    public static List<String> resolveUsesLibraries(List<UsesLibrarySpec> specs) throws MissingLibraryException {
        return resolveUsesLibraries(null, specs);
    }

    public static List<String> resolveUsesLibraries(Context context, List<UsesLibrarySpec> specs) throws MissingLibraryException {
        List<String> resolvedPaths = new ArrayList<>();
        if (specs == null || specs.isEmpty()) return resolvedPaths;

        Map<String, String> systemLibs = loadSystemSharedLibraryMap(context);
        Set<String> seen = new LinkedHashSet<>();

        for (UsesLibrarySpec spec : specs) {
            if (spec == null || spec.name == null || spec.name.isEmpty()) continue;
            String foundPath = null;
            String mapped = systemLibs.get(spec.name);
            if (mapped != null && new File(mapped).exists()) {
                foundPath = mapped;
            } else {
                String[] candidates = {
                        "/system/framework/" + spec.name + ".jar",
                        "/system_ext/framework/" + spec.name + ".jar",
                        "/product/framework/" + spec.name + ".jar",
                        "/vendor/framework/" + spec.name + ".jar"
                };
                for (String c : candidates) {
                    if (new File(c).exists()) {
                        foundPath = c;
                        break;
                    }
                }
            }
            if (foundPath != null) {
                if (seen.add(foundPath)) {
                    resolvedPaths.add(foundPath);
                }
            } else if (spec.required) {
                throw new MissingLibraryException("Required <uses-library> missing: " + spec.name);
            } else {
                SandboxLog.w(TAG, "Optional <uses-library> absent (continuing): " + spec.name);
            }
        }
        return resolvedPaths;
    }

    public static final class StaticLibraryResolution {
        public final List<String> apkPaths = new ArrayList<>();
        public final List<String> nativeLibDirs = new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    public static StaticLibraryResolution resolveStaticSharedLibraries(
            Context context, List<UsesLibrarySpec> staticSpecs) {
        StaticLibraryResolution res = new StaticLibraryResolution();
        if (context == null || staticSpecs == null || staticSpecs.isEmpty()) {
            return res;
        }
        Set<String> wantedNames = new LinkedHashSet<>();
        for (UsesLibrarySpec spec : staticSpecs) {
            if (spec != null && spec.name != null && !spec.name.trim().isEmpty()) {
                wantedNames.add(spec.name.trim());
            }
        }
        if (wantedNames.isEmpty()) return res;

        Set<String> seenApks = new LinkedHashSet<>();
        Set<String> seenLibs = new LinkedHashSet<>();
        PackageManager pm = context.getPackageManager();
        if (pm == null) return res;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                List<SharedLibraryInfo> sharedLibs = pm.getSharedLibraries(0);
                if (sharedLibs != null) {
                    Method getAllCodePaths = null;
                    try {
                        getAllCodePaths = SharedLibraryInfo.class.getMethod("getAllCodePaths");
                    } catch (Throwable ignored) {
                    }
                    Method getPath = null;
                    try {
                        getPath = SharedLibraryInfo.class.getMethod("getPath");
                    } catch (Throwable ignored) {
                    }
                    for (SharedLibraryInfo sli : sharedLibs) {
                        if (sli == null) continue;
                        String libName = sli.getName();
                        if (libName == null || !wantedNames.contains(libName)) continue;

                        if (getAllCodePaths != null) {
                            try {
                                Object pathsObj = getAllCodePaths.invoke(sli);
                                if (pathsObj instanceof List) {
                                    for (Object p : (List<?>) pathsObj) {
                                        if (p instanceof String && new File((String) p).exists()
                                                && seenApks.add((String) p)) {
                                            res.apkPaths.add((String) p);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        if (getPath != null) {
                            try {
                                Object p = getPath.invoke(sli);
                                if (p instanceof String && new File((String) p).exists()
                                        && seenApks.add((String) p)) {
                                    res.apkPaths.add((String) p);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        if (sli.getDeclaringPackage() != null) {
                            collectDeclaringPackagePaths(
                                    pm, sli.getDeclaringPackage().getPackageName(),
                                    seenApks, seenLibs, res);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // Direct package lookup fallback (e.g. com.google.android.trichromelibrary* / webview)
        if (res.apkPaths.isEmpty()) {
            for (String libName : wantedNames) {
                collectDeclaringPackagePaths(pm, libName, seenApks, seenLibs, res);
            }
        }
        return res;
    }

    private static void collectDeclaringPackagePaths(
            PackageManager pm,
            String pkgName,
            Set<String> seenApks,
            Set<String> seenLibs,
            StaticLibraryResolution out) {
        if (pm == null || pkgName == null || pkgName.isEmpty()) return;
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkgName, 0);
            if (ai == null) return;
            if (ai.sourceDir != null && new File(ai.sourceDir).exists() && seenApks.add(ai.sourceDir)) {
                out.apkPaths.add(ai.sourceDir);
            }
            if (ai.splitSourceDirs != null) {
                for (String s : ai.splitSourceDirs) {
                    if (s != null && new File(s).exists() && seenApks.add(s)) {
                        out.apkPaths.add(s);
                    }
                }
            }
            if (ai.nativeLibraryDir != null && new File(ai.nativeLibraryDir).exists()
                    && seenLibs.add(ai.nativeLibraryDir)) {
                out.nativeLibDirs.add(ai.nativeLibraryDir);
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> loadSystemSharedLibraryMap(Context context) {
        Map<String, String> map = new LinkedHashMap<>();
        String[] permDirs = {
                "/system/etc/permissions",
                "/vendor/etc/permissions",
                "/system_ext/etc/permissions",
                "/product/etc/permissions"
        };
        for (String dirPath : permDirs) {
            File dir = new File(dirPath);
            if (!dir.exists() || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith(".xml")) continue;
                parsePermissionXml(f, map);
            }
        }
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                List<SharedLibraryInfo> sharedLibs = context.getPackageManager().getSharedLibraries(0);
                if (sharedLibs != null) {
                    Method getAllCodePaths = null;
                    try {
                        getAllCodePaths = SharedLibraryInfo.class.getMethod("getAllCodePaths");
                    } catch (Throwable ignored) {
                    }
                    Method getPath = null;
                    try {
                        getPath = SharedLibraryInfo.class.getMethod("getPath");
                    } catch (Throwable ignored) {
                    }
                    for (SharedLibraryInfo sli : sharedLibs) {
                        if (sli == null) continue;
                        String libName = sli.getName();
                        if (libName == null || libName.isEmpty() || map.containsKey(libName)) continue;
                        String chosenPath = null;
                        if (getAllCodePaths != null) {
                            Object pathsObj = getAllCodePaths.invoke(sli);
                            if (pathsObj instanceof List) {
                                for (Object p : (List<?>) pathsObj) {
                                    if (p instanceof String && new File((String) p).exists()) {
                                        chosenPath = (String) p;
                                        break;
                                    }
                                }
                            }
                        }
                        if (chosenPath == null && getPath != null) {
                            Object pathObj = getPath.invoke(sli);
                            if (pathObj instanceof String && new File((String) pathObj).exists()) {
                                chosenPath = (String) pathObj;
                            }
                        }
                        if (chosenPath == null && sli.getDeclaringPackage() != null) {
                            try {
                                ApplicationInfo ai = context.getPackageManager()
                                        .getApplicationInfo(sli.getDeclaringPackage().getPackageName(), 0);
                                if (ai != null && ai.sourceDir != null && new File(ai.sourceDir).exists()) {
                                    chosenPath = ai.sourceDir;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        if (chosenPath != null) {
                            map.put(libName, chosenPath);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return map;
    }

    private static void parsePermissionXml(File xmlFile, Map<String, String> out) {
        try (FileInputStream fis = new FileInputStream(xmlFile)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(fis, "UTF-8");
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && "library".equals(parser.getName())) {
                    String name = parser.getAttributeValue(null, "name");
                    String file = parser.getAttributeValue(null, "file");
                    if (name != null && !name.isEmpty() && file != null && !file.isEmpty()) {
                        out.put(name, file);
                    }
                }
                event = parser.next();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void parseDataTag(XmlResourceParser parser, IntentFilter filter, Resources res) {
        String scheme = resolveManifestAttrString(parser, "scheme", res);
        String host = resolveManifestAttrString(parser, "host", res);
        String port = resolveManifestAttrString(parser, "port", res);
        String path = resolveManifestAttrString(parser, "path", res);
        String pathPrefix = resolveManifestAttrString(parser, "pathPrefix", res);
        String pathPattern = resolveManifestAttrString(parser, "pathPattern", res);
        String pathAdvancedPattern = resolveManifestAttrString(parser, "pathAdvancedPattern", res);
        String pathSuffix = resolveManifestAttrString(parser, "pathSuffix", res);
        String mime = resolveManifestAttrString(parser, "mimeType", res);

        if (scheme != null) filter.addDataScheme(scheme);
        if (host != null) {
            String safePort = null;
            if (port != null && !port.isEmpty()) {
                try {
                    Integer.parseInt(port);
                    safePort = port;
                } catch (NumberFormatException ignored) {
                }
            }
            try {
                filter.addDataAuthority(host, safePort);
            } catch (Throwable ignored) {
            }
        }
        if (path != null) filter.addDataPath(path, PatternMatcher.PATTERN_LITERAL);
        if (pathPrefix != null) filter.addDataPath(pathPrefix, PatternMatcher.PATTERN_PREFIX);
        if (pathPattern != null) filter.addDataPath(pathPattern, PatternMatcher.PATTERN_SIMPLE_GLOB);
        if (pathAdvancedPattern != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            filter.addDataPath(pathAdvancedPattern, PatternMatcher.PATTERN_ADVANCED_GLOB);
        }
        if (pathSuffix != null && Build.VERSION.SDK_INT >= 31) {
            filter.addDataPath(pathSuffix, PatternMatcher.PATTERN_SUFFIX);
        }
        if (mime != null) {
            try {
                filter.addDataType(mime);
            } catch (IntentFilter.MalformedMimeTypeException ignored) {
            }
        }
    }

    private static String resolveClassName(String pkg, String raw) {
        if (raw == null || raw.isEmpty()) return null;
        if (raw.startsWith(".")) return pkg + raw;
        if (!raw.contains(".")) return pkg + "." + raw;
        return raw;
    }

    public String resolveBrowsableActivityForUrl(Uri uri) {
        if (uri == null || uri.getScheme() == null) return null;
        String scheme = uri.getScheme().toLowerCase();
        boolean isWebScheme = "http".equals(scheme) || "https".equals(scheme);

        String bestMatch = null;
        int bestScore = Integer.MIN_VALUE;

        for (ComponentFilter cf : activityFilters) {
            if (!cf.filter.hasAction(Intent.ACTION_VIEW)) continue;
            if (cf.filter.countDataSchemes() == 0) continue;
            boolean hasBrowsable = cf.filter.hasCategory(Intent.CATEGORY_BROWSABLE);
            if (isWebScheme && !hasBrowsable) continue;
            if (!isWebScheme && !hasBrowsable && !cf.filter.hasCategory(Intent.CATEGORY_DEFAULT)) continue;

            int match = cf.filter.matchData(null, scheme, uri);
            if (match >= 0) {
                int score = match + (hasBrowsable ? 1000 : 0);
                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = cf.className;
                }
            }
        }
        return bestMatch;
    }

    public String resolveActivityForIntent(Intent intent) {
        if (intent == null) return null;
        ComponentName comp = intent.getComponent();
        if (comp != null && activityMap.containsKey(comp.getClassName())) {
            return comp.getClassName();
        }
        String action = intent.getAction();
        if (action == null) return launchActivity;
        Uri data = intent.getData();
        String type = intent.getType();

        // Only match filters strictly when data URI exists, or when filter declares matching action/category without wildcard capture
        String bestFallback = null;
        for (ComponentFilter cf : activityFilters) {
            if (!cf.filter.hasAction(action)) continue;
            if (data != null && data.getScheme() != null && !data.getScheme().isEmpty()) {
                if (cf.filter.countDataSchemes() > 0 && cf.filter.matchData(type, data.getScheme(), data) >= 0) {
                    return cf.className;
                }
            } else if (type != null) {
                if (cf.filter.countDataTypes() > 0 && cf.filter.hasDataType(type)) {
                    return cf.className;
                }
                if (cf.filter.countDataSchemes() == 0 && cf.filter.countDataTypes() == 0 && bestFallback == null) {
                    bestFallback = cf.className;
                }
            } else if (cf.filter.countDataSchemes() == 0 && cf.filter.countDataTypes() == 0) {
                if (bestFallback == null) {
                    bestFallback = cf.className;
                }
            }
        }
        return bestFallback;
    }

    public String resolveServiceForIntent(Intent intent) {
        if (intent == null) return null;
        ComponentName comp = intent.getComponent();
        if (comp != null && serviceMap.containsKey(comp.getClassName())) {
            return comp.getClassName();
        }
        String action = intent.getAction();
        if (action != null) {
            for (ComponentFilter cf : serviceFilters) {
                if (cf.filter.hasAction(action)) {
                    return cf.className;
                }
            }
        }
        return null;
    }

    // ==================== Manifest JSON Cache ====================

    public void saveToCache(File cacheFile, long importTimestamp) {
        if (cacheFile == null || packageInfo == null) return;
        try {
            JSONObject root = new JSONObject();
            root.put("cacheVersion", CACHE_VERSION);
            root.put("importTimestamp", importTimestamp);
            root.put("packageName", packageInfo.packageName != null ? packageInfo.packageName : "");
            root.put("versionName", packageInfo.versionName != null ? packageInfo.versionName : "");
            root.put("versionCode", Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? packageInfo.getLongVersionCode() : packageInfo.versionCode);
            root.put("launchActivity", launchActivity != null ? launchActivity : "");

            ApplicationInfo ai = packageInfo.applicationInfo;
            if (ai != null) {
                JSONObject appJson = new JSONObject();
                appJson.put("className", ai.className != null ? ai.className : "");
                appJson.put("processName", ai.processName != null ? ai.processName : "");
                appJson.put("theme", ai.theme);
                appJson.put("flags", ai.flags);
                appJson.put("targetSdkVersion", ai.targetSdkVersion);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    appJson.put("minSdkVersion", ai.minSdkVersion);
                }
                appJson.put("labelRes", ai.labelRes);
                if (ai.nonLocalizedLabel != null) {
                    appJson.put("nonLocalizedLabel", ai.nonLocalizedLabel.toString());
                }
                appJson.put("icon", ai.icon);
                appJson.put("logo", ai.logo);
                appJson.put("banner", ai.banner);
                appJson.put("descriptionRes", ai.descriptionRes);
                appJson.put("taskAffinity", ai.taskAffinity != null ? ai.taskAffinity : "");
                appJson.put("permission", ai.permission != null ? ai.permission : "");
                appJson.put("backupAgentName", ai.backupAgentName != null ? ai.backupAgentName : "");
                appJson.put("manageSpaceActivityName", ai.manageSpaceActivityName != null ? ai.manageSpaceActivityName : "");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && ai.appComponentFactory != null) {
                    appJson.put("appComponentFactory", ai.appComponentFactory);
                }
                if (ai.metaData != null) {
                    appJson.put("metaData", bundleToJson(ai.metaData));
                }
                root.put("application", appJson);
            }

            if (packageInfo.requestedPermissions != null) {
                JSONArray reqPerms = new JSONArray();
                for (String p : packageInfo.requestedPermissions) reqPerms.put(p);
                root.put("requestedPermissions", reqPerms);
            }
            if (packageInfo.requestedPermissionsFlags != null) {
                JSONArray reqFlags = new JSONArray();
                for (int fl : packageInfo.requestedPermissionsFlags) reqFlags.put(fl);
                root.put("requestedPermissionsFlags", reqFlags);
            }

            JSONArray sigArr = new JSONArray();
            Signature[] sigsToSave = packageInfo.signatures;
            if ((sigsToSave == null || sigsToSave.length == 0)
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    && packageInfo.signingInfo != null) {
                sigsToSave = packageInfo.signingInfo.getApkContentsSigners();
            }
            if (sigsToSave != null) {
                for (Signature s : sigsToSave) {
                    if (s != null) {
                        sigArr.put(Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP));
                    }
                }
            }
            root.put("signatures", sigArr);

            JSONArray libs = new JSONArray();
            for (UsesLibrarySpec lib : usesLibraries) {
                JSONObject lo = new JSONObject();
                lo.put("name", lib.name);
                lo.put("required", lib.required);
                libs.put(lo);
            }
            root.put("usesLibraries", libs);

            JSONArray staticLibs = new JSONArray();
            for (UsesLibrarySpec lib : usesStaticLibraries) {
                JSONObject lo = new JSONObject();
                lo.put("name", lib.name);
                lo.put("required", lib.required);
                staticLibs.put(lo);
            }
            root.put("usesStaticLibraries", staticLibs);

            JSONArray acts = new JSONArray();
            for (ActivityInfo info : activityMap.values()) {
                JSONObject ao = new JSONObject();
                ao.put("name", info.name);
                ao.put("launchMode", info.launchMode);
                ao.put("screenOrientation", info.screenOrientation);
                ao.put("theme", info.theme);
                ao.put("flags", info.flags);
                ao.put("processName", info.processName != null ? info.processName : "");
                ao.put("labelRes", info.labelRes);
                if (info.nonLocalizedLabel != null) {
                    ao.put("nonLocalizedLabel", info.nonLocalizedLabel.toString());
                }
                ao.put("icon", info.icon);
                ao.put("descriptionRes", info.descriptionRes);
                ao.put("taskAffinity", info.taskAffinity != null ? info.taskAffinity : "");
                if (info.targetActivity != null && !info.targetActivity.isEmpty()) {
                    ao.put("targetActivity", info.targetActivity);
                }
                if (info.metaData != null) {
                    ao.put("metaData", bundleToJson(info.metaData));
                }
                acts.put(ao);
            }
            root.put("activities", acts);

            JSONArray svcs = new JSONArray();
            for (ServiceInfo si : serviceMap.values()) {
                JSONObject so = new JSONObject();
                so.put("name", si.name);
                so.put("flags", si.flags);
                so.put("processName", si.processName != null ? si.processName : "");
                so.put("labelRes", si.labelRes);
                so.put("icon", si.icon);
                so.put("descriptionRes", si.descriptionRes);
                if (si.metaData != null) {
                    so.put("metaData", bundleToJson(si.metaData));
                }
                svcs.put(so);
            }
            root.put("services", svcs);

            JSONArray provs = new JSONArray();
            for (ProviderInfo pi : providerList) {
                JSONObject po = new JSONObject();
                po.put("name", pi.name);
                po.put("authority", pi.authority != null ? pi.authority : "");
                po.put("processName", pi.processName != null ? pi.processName : "");
                po.put("initOrder", pi.initOrder);
                po.put("enabled", pi.enabled);
                po.put("exported", pi.exported);
                po.put("multiprocess", pi.multiprocess);
                po.put("grantUriPermissions", pi.grantUriPermissions);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    po.put("forceUriPermissions", pi.forceUriPermissions);
                }
                if (pi.readPermission != null) {
                    po.put("readPermission", pi.readPermission);
                }
                if (pi.writePermission != null) {
                    po.put("writePermission", pi.writePermission);
                }
                po.put("flags", pi.flags);
                po.put("labelRes", pi.labelRes);
                po.put("icon", pi.icon);
                po.put("descriptionRes", pi.descriptionRes);
                if (pi.metaData != null) {
                    po.put("metaData", bundleToJson(pi.metaData));
                }
                provs.put(po);
            }
            root.put("providers", provs);

            if (packageInfo.receivers != null) {
                JSONArray recs = new JSONArray();
                for (ActivityInfo ri : packageInfo.receivers) {
                    if (ri == null) continue;
                    JSONObject ro = new JSONObject();
                    ro.put("name", ri.name);
                    ro.put("processName", ri.processName != null ? ri.processName : "");
                    ro.put("enabled", ri.enabled);
                    ro.put("exported", ri.exported);
                    ro.put("flags", ri.flags);
                    if (ri.permission != null) {
                        ro.put("permission", ri.permission);
                    }
                    if (ri.metaData != null) {
                        ro.put("metaData", bundleToJson(ri.metaData));
                    }
                    recs.put(ro);
                }
                root.put("receivers", recs);
            }

            root.put("activityFilters", filtersToJson(activityFilters));
            root.put("serviceFilters", filtersToJson(serviceFilters));
            root.put("receiverFilters", filtersToJson(receiverFilters));

            File parent = cacheFile.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(cacheFile, false)) {
                fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Failed writing manifest_cache.json: " + t.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private static ParsedApkManifest loadFromCache(Context context, File cacheFile, VirtualAppInfo infoOpt, long expectedStamp) {
        try (FileInputStream fis = new FileInputStream(cacheFile)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            JSONObject root = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
            if (root.optInt("cacheVersion", 1) != CACHE_VERSION) {
                return null;
            }
            if (root.optLong("importTimestamp", -1L) != expectedStamp) {
                return null;
            }

            ParsedApkManifest res = new ParsedApkManifest();
            PackageInfo pi = new PackageInfo();
            pi.packageName = root.optString("packageName", infoOpt.packageName);
            pi.versionName = root.optString("versionName", infoOpt.versionName);
            long vCode = root.optLong("versionCode", infoOpt.versionCode);
            pi.versionCode = (int) vCode;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.setLongVersionCode(vCode);
            }
            res.launchActivity = root.optString("launchActivity", infoOpt.launchActivity);

            ApplicationInfo baseAppInfo = new ApplicationInfo();
            JSONObject appJson = root.optJSONObject("application");
            if (appJson != null) {
                baseAppInfo.className = appJson.optString("className", "");
                String appProc = appJson.optString("processName", "");
                if (!appProc.isEmpty()) baseAppInfo.processName = appProc;
                baseAppInfo.theme = appJson.optInt("theme", 0);
                baseAppInfo.flags = appJson.optInt("flags", 0);
                baseAppInfo.targetSdkVersion = appJson.optInt("targetSdkVersion", 28);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    baseAppInfo.minSdkVersion = appJson.optInt("minSdkVersion", 21);
                }
                baseAppInfo.labelRes = appJson.optInt("labelRes", 0);
                if (appJson.has("nonLocalizedLabel") && !appJson.isNull("nonLocalizedLabel")) {
                    baseAppInfo.nonLocalizedLabel = appJson.optString("nonLocalizedLabel", null);
                }
                baseAppInfo.icon = appJson.optInt("icon", 0);
                baseAppInfo.logo = appJson.optInt("logo", 0);
                baseAppInfo.banner = appJson.optInt("banner", 0);
                baseAppInfo.descriptionRes = appJson.optInt("descriptionRes", 0);
                String affinity = appJson.optString("taskAffinity", "");
                if (!affinity.isEmpty()) baseAppInfo.taskAffinity = affinity;
                String perm = appJson.optString("permission", "");
                if (!perm.isEmpty()) baseAppInfo.permission = perm;
                String backupAgent = appJson.optString("backupAgentName", "");
                if (!backupAgent.isEmpty()) baseAppInfo.backupAgentName = backupAgent;
                String manageSpace = appJson.optString("manageSpaceActivityName", "");
                if (!manageSpace.isEmpty()) baseAppInfo.manageSpaceActivityName = manageSpace;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && appJson.has("appComponentFactory")) {
                    String factory = appJson.optString("appComponentFactory", "");
                    if (!factory.isEmpty()) baseAppInfo.appComponentFactory = factory;
                }
                if (appJson.has("metaData")) {
                    baseAppInfo.metaData = jsonToBundle(appJson.optJSONObject("metaData"));
                }
            }
            ApplicationInfo appInfo = buildCloneApplicationInfo(
                    context, baseAppInfo, pi.packageName, infoOpt.baseApkPath, infoOpt.splitApkPaths, infoOpt);
            pi.applicationInfo = appInfo;

            JSONArray reqPerms = root.optJSONArray("requestedPermissions");
            if (reqPerms != null) {
                String[] arr = new String[reqPerms.length()];
                for (int i = 0; i < reqPerms.length(); i++) {
                    arr[i] = reqPerms.getString(i);
                }
                pi.requestedPermissions = arr;
            }
            JSONArray reqFlags = root.optJSONArray("requestedPermissionsFlags");
            if (reqFlags != null) {
                int[] flagArr = new int[reqFlags.length()];
                for (int i = 0; i < reqFlags.length(); i++) {
                    flagArr[i] = reqFlags.optInt(i, PackageInfo.REQUESTED_PERMISSION_GRANTED);
                }
                pi.requestedPermissionsFlags = flagArr;
            }

            JSONArray sigArr = root.optJSONArray("signatures");
            if (sigArr != null && sigArr.length() > 0) {
                Signature[] sigs = new Signature[sigArr.length()];
                for (int i = 0; i < sigArr.length(); i++) {
                    sigs[i] = new Signature(Base64.decode(sigArr.getString(i), Base64.DEFAULT));
                }
                pi.signatures = sigs;
            }
            ensurePackageInfoDefaults(pi);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    && pi.signingInfo == null && context != null
                    && infoOpt != null && infoOpt.baseApkPath != null) {
                try {
                    PackageInfo sigArch = context.getPackageManager().getPackageArchiveInfo(
                            infoOpt.baseApkPath,
                            PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES);
                    if (sigArch != null) {
                        if (sigArch.signingInfo != null) {
                            pi.signingInfo = sigArch.signingInfo;
                        }
                        if (pi.signatures == null && sigArch.signatures != null) {
                            pi.signatures = sigArch.signatures;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            JSONArray libs = root.optJSONArray("usesLibraries");
            if (libs != null) {
                for (int i = 0; i < libs.length(); i++) {
                    JSONObject lo = libs.getJSONObject(i);
                    res.usesLibraries.add(new UsesLibrarySpec(lo.getString("name"), lo.optBoolean("required", true)));
                }
            }

            JSONArray staticLibs = root.optJSONArray("usesStaticLibraries");
            if (staticLibs != null) {
                for (int i = 0; i < staticLibs.length(); i++) {
                    JSONObject lo = staticLibs.getJSONObject(i);
                    res.usesStaticLibraries.add(new UsesLibrarySpec(lo.getString("name"), lo.optBoolean("required", true)));
                }
            }

            JSONArray acts = root.optJSONArray("activities");
            if (acts != null) {
                ActivityInfo[] actArr = new ActivityInfo[acts.length()];
                for (int i = 0; i < acts.length(); i++) {
                    JSONObject ao = acts.getJSONObject(i);
                    ActivityInfo ai = new ActivityInfo();
                    ai.packageName = pi.packageName;
                    ai.name = ao.getString("name");
                    ai.launchMode = ao.optInt("launchMode", 0);
                    ai.screenOrientation = ao.optInt("screenOrientation", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                    ai.theme = ao.optInt("theme", 0);
                    ai.flags = ao.optInt("flags", 0);
                    ai.processName = ao.optString("processName", "");
                    ai.labelRes = ao.optInt("labelRes", 0);
                    if (ao.has("nonLocalizedLabel") && !ao.isNull("nonLocalizedLabel")) {
                        ai.nonLocalizedLabel = ao.optString("nonLocalizedLabel", null);
                    }
                    ai.icon = ao.optInt("icon", 0);
                    ai.descriptionRes = ao.optInt("descriptionRes", 0);
                    String affinity = ao.optString("taskAffinity", "");
                    if (!affinity.isEmpty()) ai.taskAffinity = affinity;
                    String targetAct = ao.optString("targetActivity", "");
                    if (!targetAct.isEmpty()) ai.targetActivity = targetAct;
                    if (ao.has("metaData")) {
                        ai.metaData = jsonToBundle(ao.optJSONObject("metaData"));
                    }
                    ai.applicationInfo = appInfo;
                    actArr[i] = ai;
                    res.activityMap.put(ai.name, ai);
                }
                pi.activities = actArr;
            }

            JSONArray svcs = root.optJSONArray("services");
            if (svcs != null) {
                ServiceInfo[] svcArr = new ServiceInfo[svcs.length()];
                for (int i = 0; i < svcs.length(); i++) {
                    JSONObject so = svcs.getJSONObject(i);
                    ServiceInfo si = new ServiceInfo();
                    si.packageName = pi.packageName;
                    si.name = so.getString("name");
                    si.flags = so.optInt("flags", 0);
                    si.processName = so.optString("processName", "");
                    si.labelRes = so.optInt("labelRes", 0);
                    si.icon = so.optInt("icon", 0);
                    si.descriptionRes = so.optInt("descriptionRes", 0);
                    if (so.has("metaData")) {
                        si.metaData = jsonToBundle(so.optJSONObject("metaData"));
                    }
                    si.applicationInfo = appInfo;
                    svcArr[i] = si;
                    res.serviceMap.put(si.name, si);
                }
                pi.services = svcArr;
            }

            JSONArray provs = root.optJSONArray("providers");
            if (provs != null) {
                ProviderInfo[] provArr = new ProviderInfo[provs.length()];
                for (int i = 0; i < provs.length(); i++) {
                    JSONObject po = provs.getJSONObject(i);
                    ProviderInfo pri = new ProviderInfo();
                    pri.packageName = pi.packageName;
                    pri.name = po.getString("name");
                    pri.authority = po.optString("authority", "");
                    pri.processName = po.optString("processName", "");
                    pri.initOrder = po.optInt("initOrder", 0);
                    pri.enabled = po.optBoolean("enabled", true);
                    pri.exported = po.optBoolean("exported", false);
                    pri.multiprocess = po.optBoolean("multiprocess", false);
                    pri.grantUriPermissions = po.optBoolean("grantUriPermissions", false);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        pri.forceUriPermissions = po.optBoolean("forceUriPermissions", false);
                    }
                    String readPerm = po.optString("readPermission", "");
                    if (!readPerm.isEmpty()) pri.readPermission = readPerm;
                    String writePerm = po.optString("writePermission", "");
                    if (!writePerm.isEmpty()) pri.writePermission = writePerm;
                    pri.flags = po.optInt("flags", 0);
                    pri.labelRes = po.optInt("labelRes", 0);
                    pri.icon = po.optInt("icon", 0);
                    pri.descriptionRes = po.optInt("descriptionRes", 0);
                    if (po.has("metaData")) {
                        pri.metaData = jsonToBundle(po.optJSONObject("metaData"));
                    }
                    pri.applicationInfo = appInfo;
                    provArr[i] = pri;
                    res.providerList.add(pri);
                    if (pri.authority != null) {
                        for (String auth : pri.authority.split(";")) {
                            String trimmed = auth.trim();
                            if (!trimmed.isEmpty()) {
                                res.providerAuthorityMap.put(trimmed, pri);
                            }
                        }
                    }
                }
                pi.providers = provArr;
            }

            JSONArray recs = root.optJSONArray("receivers");
            if (recs != null) {
                ActivityInfo[] recArr = new ActivityInfo[recs.length()];
                for (int i = 0; i < recs.length(); i++) {
                    JSONObject ro = recs.getJSONObject(i);
                    ActivityInfo ri = new ActivityInfo();
                    ri.packageName = pi.packageName;
                    ri.name = ro.getString("name");
                    ri.processName = ro.optString("processName", "");
                    ri.enabled = ro.optBoolean("enabled", true);
                    ri.exported = ro.optBoolean("exported", false);
                    ri.flags = ro.optInt("flags", 0);
                    String recPerm = ro.optString("permission", "");
                    if (!recPerm.isEmpty()) ri.permission = recPerm;
                    if (ro.has("metaData")) {
                        ri.metaData = jsonToBundle(ro.optJSONObject("metaData"));
                    }
                    ri.applicationInfo = appInfo;
                    recArr[i] = ri;
                    if (ri.name != null) {
                        res.receiverMap.put(ri.name, ri);
                    }
                }
                pi.receivers = recArr;
            }

            jsonToFilters(root.optJSONArray("activityFilters"), res.activityFilters);
            jsonToFilters(root.optJSONArray("serviceFilters"), res.serviceFilters);
            jsonToFilters(root.optJSONArray("receiverFilters"), res.receiverFilters);

            res.packageInfo = pi;
            return res;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "manifest_cache.json read failed (will re-parse): " + t.getMessage());
            return null;
        }
    }

    @SuppressWarnings("deprecation")
    public static void ensurePackageInfoDefaults(PackageInfo pi) {
        if (pi == null) return;
        if (pi.requestedPermissions != null && (pi.requestedPermissionsFlags == null
                || pi.requestedPermissionsFlags.length != pi.requestedPermissions.length)) {
            int[] flags = new int[pi.requestedPermissions.length];
            for (int i = 0; i < flags.length; i++) {
                flags[i] = PackageInfo.REQUESTED_PERMISSION_GRANTED;
            }
            pi.requestedPermissionsFlags = flags;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && pi.signingInfo == null
                && pi.signatures != null && pi.signatures.length > 0) {
            try {
                Object signingDetails = buildSigningDetails(pi.signatures);
                if (signingDetails != null) {
                    java.lang.reflect.Constructor<SigningInfo> ctor =
                            SigningInfo.class.getDeclaredConstructor(signingDetails.getClass());
                    ctor.setAccessible(true);
                    pi.signingInfo = ctor.newInstance(signingDetails);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static Object buildSigningDetails(Signature[] sigs) {
        if (sigs == null || sigs.length == 0) return null;
        ArraySet<PublicKey> keys = extractPublicKeys(sigs);
        String[] candidateClasses = {
                "android.content.pm.SigningDetails",
                "android.content.pm.PackageParser$SigningDetails"
        };
        for (String clsName : candidateClasses) {
            try {
                Class<?> cls = Class.forName(clsName);
                try {
                    java.lang.reflect.Constructor<?> c = cls.getDeclaredConstructor(Signature[].class, int.class);
                    c.setAccessible(true);
                    return c.newInstance(sigs, 3);
                } catch (Throwable ignored) {
                }
                for (java.lang.reflect.Constructor<?> c : cls.getDeclaredConstructors()) {
                    Class<?>[] pts = c.getParameterTypes();
                    if (pts.length >= 2 && pts[0] == Signature[].class && pts[1] == int.class) {
                        Object[] args = new Object[pts.length];
                        args[0] = sigs;
                        args[1] = 3;
                        for (int i = 2; i < pts.length; i++) {
                            if (pts[i] == boolean.class) args[i] = false;
                            else if (pts[i] == int.class) args[i] = 0;
                            else if (ArraySet.class.isAssignableFrom(pts[i]) || Set.class.isAssignableFrom(pts[i])) args[i] = keys;
                            else args[i] = null;
                        }
                        try {
                            c.setAccessible(true);
                            return c.newInstance(args);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static ArraySet<PublicKey> extractPublicKeys(Signature[] sigs) {
        ArraySet<PublicKey> keys = new ArraySet<>();
        if (sigs == null) return keys;
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (Signature sig : sigs) {
                if (sig == null) continue;
                try {
                    Certificate cert = cf.generateCertificate(new ByteArrayInputStream(sig.toByteArray()));
                    if (cert != null && cert.getPublicKey() != null) {
                        keys.add(cert.getPublicKey());
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return keys;
    }

    private static JSONObject bundleToJson(Bundle bundle) {
        JSONObject out = new JSONObject();
        if (bundle == null) return out;
        for (String key : bundle.keySet()) {
            if (key == null) continue;
            Object val = bundle.get(key);
            if (val == null) continue;
            try {
                JSONObject wrapped = new JSONObject();
                if (val instanceof String) {
                    wrapped.put("t", "s");
                    wrapped.put("v", val);
                } else if (val instanceof Integer) {
                    wrapped.put("t", "i");
                    wrapped.put("v", val);
                } else if (val instanceof Long) {
                    wrapped.put("t", "l");
                    wrapped.put("v", val);
                } else if (val instanceof Float) {
                    wrapped.put("t", "f");
                    wrapped.put("v", ((Float) val).doubleValue());
                } else if (val instanceof Double) {
                    wrapped.put("t", "d");
                    wrapped.put("v", val);
                } else if (val instanceof Boolean) {
                    wrapped.put("t", "b");
                    wrapped.put("v", val);
                } else {
                    wrapped.put("t", "s");
                    wrapped.put("v", String.valueOf(val));
                }
                out.put(key, wrapped);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static Bundle jsonToBundle(JSONObject obj) {
        if (obj == null) return null;
        Bundle bundle = new Bundle();
        JSONArray names = obj.names();
        if (names == null) return bundle;
        for (int i = 0; i < names.length(); i++) {
            try {
                String key = names.getString(i);
                if (key == null) continue;
                JSONObject wrapped = obj.optJSONObject(key);
                if (wrapped == null) continue;
                String t = wrapped.optString("t", "s");
                switch (t) {
                    case "i":
                        bundle.putInt(key, wrapped.optInt("v", 0));
                        break;
                    case "l":
                        bundle.putLong(key, wrapped.optLong("v", 0L));
                        break;
                    case "f":
                        bundle.putFloat(key, (float) wrapped.optDouble("v", 0.0));
                        break;
                    case "d":
                        bundle.putDouble(key, wrapped.optDouble("v", 0.0));
                        break;
                    case "b":
                        bundle.putBoolean(key, wrapped.optBoolean("v", false));
                        break;
                    default:
                        bundle.putString(key, wrapped.optString("v", ""));
                        break;
                }
            } catch (Throwable ignored) {
            }
        }
        return bundle;
    }

    private static JSONArray filtersToJson(List<ComponentFilter> list) throws Exception {
        JSONArray arr = new JSONArray();
        for (ComponentFilter cf : list) {
            JSONObject obj = new JSONObject();
            obj.put("className", cf.className);
            obj.put("enabled", cf.enabled);
            IntentFilter f = cf.filter;

            JSONArray actions = new JSONArray();
            for (int i = 0; i < f.countActions(); i++) actions.put(f.getAction(i));
            obj.put("actions", actions);

            JSONArray cats = new JSONArray();
            for (int i = 0; i < f.countCategories(); i++) cats.put(f.getCategory(i));
            obj.put("categories", cats);

            JSONArray schemes = new JSONArray();
            for (int i = 0; i < f.countDataSchemes(); i++) schemes.put(f.getDataScheme(i));
            obj.put("schemes", schemes);

            JSONArray auths = new JSONArray();
            for (int i = 0; i < f.countDataAuthorities(); i++) {
                IntentFilter.AuthorityEntry ae = f.getDataAuthority(i);
                JSONObject aObj = new JSONObject();
                aObj.put("host", ae.getHost());
                aObj.put("port", ae.getPort());
                auths.put(aObj);
            }
            obj.put("authorities", auths);

            JSONArray paths = new JSONArray();
            for (int i = 0; i < f.countDataPaths(); i++) {
                PatternMatcher pm = f.getDataPath(i);
                JSONObject pObj = new JSONObject();
                pObj.put("path", pm.getPath());
                pObj.put("type", pm.getType());
                paths.put(pObj);
            }
            obj.put("paths", paths);

            JSONArray types = new JSONArray();
            for (int i = 0; i < f.countDataTypes(); i++) types.put(f.getDataType(i));
            obj.put("types", types);
            arr.put(obj);
        }
        return arr;
    }

    private static void jsonToFilters(JSONArray arr, List<ComponentFilter> out) {
        if (arr == null) return;
        try {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                String cls = obj.getString("className");
                boolean enabled = obj.optBoolean("enabled", true);
                IntentFilter f = new IntentFilter();

                JSONArray actions = obj.optJSONArray("actions");
                if (actions != null) {
                    for (int j = 0; j < actions.length(); j++) f.addAction(actions.getString(j));
                }
                JSONArray cats = obj.optJSONArray("categories");
                if (cats != null) {
                    for (int j = 0; j < cats.length(); j++) f.addCategory(cats.getString(j));
                }
                JSONArray schemes = obj.optJSONArray("schemes");
                if (schemes != null) {
                    for (int j = 0; j < schemes.length(); j++) f.addDataScheme(schemes.getString(j));
                }
                JSONArray auths = obj.optJSONArray("authorities");
                if (auths != null) {
                    for (int j = 0; j < auths.length(); j++) {
                        JSONObject aObj = auths.getJSONObject(j);
                        int port = aObj.optInt("port", -1);
                        f.addDataAuthority(aObj.getString("host"), port >= 0 ? String.valueOf(port) : null);
                    }
                }
                JSONArray paths = obj.optJSONArray("paths");
                if (paths != null) {
                    for (int j = 0; j < paths.length(); j++) {
                        JSONObject pObj = paths.getJSONObject(j);
                        f.addDataPath(pObj.getString("path"), pObj.optInt("type", PatternMatcher.PATTERN_LITERAL));
                    }
                }
                JSONArray types = obj.optJSONArray("types");
                if (types != null) {
                    for (int j = 0; j < types.length(); j++) {
                        try {
                            f.addDataType(types.getString(j));
                        } catch (IntentFilter.MalformedMimeTypeException ignored) {
                        }
                    }
                }
                out.add(new ComponentFilter(cls, f, enabled));
            }
        } catch (Throwable ignored) {
        }
    }
}
