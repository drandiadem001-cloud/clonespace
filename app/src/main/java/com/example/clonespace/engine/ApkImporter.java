package com.example.clonespace.engine;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Environment;

import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Imports an installed Android app into an isolated CloneSpace sandbox:
 * 1. Wipes any leftover directory for the same cloneId so every fresh import starts clean.
 * 2. Copies base.apk and split APKs to <host files>/../virtual/<id>/apk/.
 * 3. Marks ONLY APK/dex archives read-only (Android 14 rule); keeps lib/, data/, and code_cache/oat writable.
 * 4. Extracts native .so libraries for the host ABI (skipping unchanged matching-size files on repair).
 * 5. Records the real installer package name via InstallSourceInfo / getInstallerPackageName.
 * 6. Writes manifest_cache.json so launches never re-parse APKs on the critical path.
 */
public final class ApkImporter {
    private static final String TAG = "ApkImporter";
    private static final Set<String> PROTECTED_PLATFORM_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "com.android.vending",
                    "com.google.android.gms",
                    "com.google.android.gsf",
                    "com.android.documentsui",
                    "com.google.android.documentsui",
                    "com.android.permissioncontroller",
                    "com.google.android.permissioncontroller",
                    "com.android.packageinstaller",
                    "com.google.android.packageinstaller"
            )));

    private ApkImporter() {}

    /** Core OS / Play services must run as their installed system components, not as app clones. */
    public static boolean isProtectedPlatformPackage(String packageName) {
        return packageName != null && PROTECTED_PLATFORM_PACKAGES.contains(packageName);
    }

    public static final class ImportResult {
        public final boolean success;
        public final VirtualAppInfo appInfo;
        public final String errorReason;

        public ImportResult(boolean success, VirtualAppInfo appInfo, String errorReason) {
            this.success = success;
            this.appInfo = appInfo;
            this.errorReason = errorReason;
        }
    }

    public static ImportResult importPackage(Context context, String packageName) {
        return importPackageInternal(context, packageName, true);
    }

    private static ImportResult importPackageInternal(Context context, String packageName, boolean allowRetry) {
        if (isProtectedPlatformPackage(packageName)) {
            return new ImportResult(false, null,
                    "Protected Android platform component cannot be cloned: " + packageName);
        }
        PackageManager pm = context.getPackageManager();
        ApplicationInfo srcApp;
        PackageInfo srcPkg;
        try {
            srcApp = pm.getApplicationInfo(packageName,
                    PackageManager.GET_META_DATA
                            | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                            | PackageManager.MATCH_DISABLED_COMPONENTS);
            srcPkg = pm.getPackageInfo(packageName,
                    PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                            | PackageManager.MATCH_DISABLED_COMPONENTS);
        } catch (PackageManager.NameNotFoundException e) {
            return new ImportResult(false, null, "App not installed: " + packageName);
        }

        String baseApkPath = resolveReadablePath(srcApp.sourceDir, srcApp.publicSourceDir);
        if (baseApkPath == null) {
            return new ImportResult(false, null, "APK source directory unavailable");
        }

        List<String> resolvedSplits = resolveReadableSplits(srcApp.splitSourceDirs, srcApp.splitPublicSourceDirs);
        List<String> sourceApks = new ArrayList<>();
        sourceApks.add(baseApkPath);
        sourceApks.addAll(resolvedSplits);

        AbiDetector.AbiCheckResult abiCheck = AbiDetector.inspectApks(sourceApks);
        if (!abiCheck.compatible) {
            SandboxLog.w(TAG, "Import rejected for " + packageName + ": " + abiCheck.errorReason);
            return new ImportResult(false, null, abiCheck.errorReason);
        }

        VirtualAppRepository repo = VirtualAppRepository.getInstance(context);
        int virtualUserId = repo.nextVirtualUserId(packageName);
        int processSlot = repo.allocateProcessSlot(context, packageName, virtualUserId);
        String cloneId = packageName + "_u" + virtualUserId;

        File cloneRoot = repo.getCloneRootDir(cloneId);
        if (cloneRoot.exists()) {
            SandboxLog.w(TAG, "Wiping leftover directory for " + cloneId + " before fresh import");
            VirtualProcessTracker.killSlotAndWait(context, processSlot, 1500L);
            VirtualAppRepository.deleteRecursively(cloneRoot);
        }
        VirtualAppRuntime.invalidateCache(cloneId);

        File apkDir = new File(cloneRoot, "apk");
        File libDir = new File(cloneRoot, "lib");
        File dataDir = new File(cloneRoot, "data");
        File obbDir = new File(cloneRoot, "obb");
        //noinspection ResultOfMethodCallIgnored
        apkDir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        libDir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        dataDir.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        obbDir.mkdirs();
        // Keep libDir & dataDir strictly writable
        //noinspection ResultOfMethodCallIgnored
        libDir.setWritable(true, false);
        //noinspection ResultOfMethodCallIgnored
        libDir.setReadable(true, false);
        VirtualAppRepository.ensureSandboxSubdirs(dataDir, packageName);

        try {
            File srcBase = new File(baseApkPath);
            File destBase = new File(apkDir, "base.apk");
            copyFileIfNeeded(srcBase, destBase);
            markReadOnly(destBase);

            List<String> copiedSplits = new ArrayList<>();
            List<File> sourceSplitFiles = new ArrayList<>();
            int idx = 0;
            for (String splitPath : resolvedSplits) {
                File srcSplit = new File(splitPath);
                File destSplit = new File(apkDir, "split_" + idx + "_" + srcSplit.getName());
                copyFileIfNeeded(srcSplit, destSplit);
                markReadOnly(destSplit);
                sourceSplitFiles.add(srcSplit);
                copiedSplits.add(destSplit.getAbsolutePath());
                idx++;
            }

            if (abiCheck.hasNativeLibs && abiCheck.selectedAbi != null && !abiCheck.selectedAbi.isEmpty()) {
                extractNativeLibs(destBase, abiCheck.selectedAbi, libDir);
                for (String splitPath : copiedSplits) {
                    extractNativeLibs(new File(splitPath), abiCheck.selectedAbi, libDir);
                }
            }

            copyObbIfPresent(packageName, obbDir);

            long now = System.currentTimeMillis();
            VirtualAppInfo info = new VirtualAppInfo();
            info.cloneId = cloneId;
            info.packageName = packageName;
            String baseLabel = packageName;
            try {
                CharSequence labelSeq = pm.getApplicationLabel(srcApp);
                if (labelSeq != null && labelSeq.length() > 0) {
                    baseLabel = labelSeq.toString();
                }
            } catch (Throwable ignored) {
            }
            info.appName = virtualUserId == 0 ? baseLabel : baseLabel + " (" + (virtualUserId + 1) + ")";
            info.virtualUserId = virtualUserId;
            info.processSlot = processSlot;
            info.baseApkPath = destBase.getAbsolutePath();
            info.splitApkPaths = copiedSplits;
            info.nativeLibDir = libDir.getAbsolutePath();
            info.primaryAbi = abiCheck.selectedAbi;
            info.dataDir = dataDir.getAbsolutePath();
            info.obbDir = obbDir.getAbsolutePath();
            info.createdAt = now;
            info.importTimestamp = now;
            info.versionName = srcPkg.versionName != null ? srcPkg.versionName : "1.0";
            info.versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? srcPkg.getLongVersionCode() : srcPkg.versionCode;
            info.installerPackageName = readRealInstallerPackageName(pm, packageName);

            String verifyFail = verifyImportedArtifacts(srcBase, sourceSplitFiles, info, abiCheck);
            if (verifyFail != null) {
                SandboxLog.w(TAG, "Import verification failed for " + cloneId + " (retry=" + allowRetry + "): " + verifyFail);
                VirtualAppRepository.deleteRecursively(cloneRoot);
                if (allowRetry) {
                    return importPackageInternal(context, packageName, false);
                }
                return new ImportResult(false, null, "Import verification failed: " + verifyFail);
            }

            ParsedApkManifest parsed = ParsedApkManifest.parse(context, info.baseApkPath, copiedSplits, info);
            if (parsed.launchActivity == null || parsed.launchActivity.isEmpty()
                    || ParsedApkManifest.isBlockedFallbackLauncher(parsed.launchActivity)) {
                String fallback = ParsedApkManifest.resolveInstalledLaunchActivity(
                        context, packageName, parsed.activityMap);
                if (fallback != null && !fallback.isEmpty()) {
                    parsed.launchActivity = fallback;
                }
            }
            mergeApplicationMetaData(parsed, srcApp);
            File cacheFile = new File(cloneRoot, "manifest_cache.json");
            parsed.saveToCache(cacheFile, info.importTimestamp);
            info.manifestCachePath = cacheFile.getAbsolutePath();

            info.launchActivity = parsed.launchActivity;
            if (parsed.packageInfo != null && parsed.packageInfo.applicationInfo != null) {
                info.applicationClassName = parsed.packageInfo.applicationInfo.className;
            }
            if (parsed.packageInfo != null && parsed.packageInfo.requestedPermissions != null) {
                for (String perm : parsed.packageInfo.requestedPermissions) {
                    if (perm != null) {
                        info.declaredPermissions.add(perm);
                        info.permissionOverrides.put(perm, true);
                    }
                }
            }
            for (VirtualPermissionManager.PermissionGroupSpec group : VirtualPermissionManager.PERMISSION_GROUPS) {
                for (String p : group.permissions) {
                    if (p != null && !info.permissionOverrides.containsKey(p)) {
                        info.permissionOverrides.put(p, true);
                    }
                }
            }
            for (String p : VirtualPermissionManager.SPECIAL_PERMISSIONS) {
                if (p != null && !info.permissionOverrides.containsKey(p)) {
                    info.permissionOverrides.put(p, true);
                }
            }

            File iconFile = new File(cloneRoot, "icon.png");
            Drawable appIconDrawable = null;
            try {
                appIconDrawable = pm.getApplicationIcon(srcApp);
            } catch (Throwable ignored) {
            }
            if (appIconDrawable == null) {
                try {
                    appIconDrawable = pm.getDefaultActivityIcon();
                } catch (Throwable ignored) {
                }
            }
            saveAppIcon(appIconDrawable, iconFile);
            info.iconPath = iconFile.getAbsolutePath();

            repo.addClone(info);
            SandboxLog.i(TAG, "Imported " + packageName + " as " + cloneId + " on slot :p" + processSlot
                    + " (ABI=" + info.primaryAbi + ", splits=" + copiedSplits.size()
                    + ", installer=" + info.installerPackageName
                    + ", stamp=" + info.importTimestamp + ")");
            return new ImportResult(true, info, null);
        } catch (Throwable t) {
            SandboxLog.e(TAG, "Failed importing " + packageName, t);
            VirtualAppRepository.deleteRecursively(cloneRoot);
            if (allowRetry) {
                return importPackageInternal(context, packageName, false);
            }
            return new ImportResult(false, null, "Import failed: " + t.getMessage());
        }
    }

    private static void mergeApplicationMetaData(ParsedApkManifest parsed, ApplicationInfo srcApp) {
        if (parsed == null || parsed.packageInfo == null || parsed.packageInfo.applicationInfo == null
                || srcApp == null || srcApp.metaData == null) {
            return;
        }
        if (parsed.packageInfo.applicationInfo.metaData == null) {
            parsed.packageInfo.applicationInfo.metaData = new android.os.Bundle(srcApp.metaData);
            return;
        }
        android.os.Bundle dst = parsed.packageInfo.applicationInfo.metaData;
        for (String key : srcApp.metaData.keySet()) {
            if (key != null && !dst.containsKey(key)) {
                Object val = srcApp.metaData.get(key);
                if (val instanceof String) dst.putString(key, (String) val);
                else if (val instanceof Integer) dst.putInt(key, (Integer) val);
                else if (val instanceof Long) dst.putLong(key, (Long) val);
                else if (val instanceof Float) dst.putFloat(key, (Float) val);
                else if (val instanceof Double) dst.putDouble(key, (Double) val);
                else if (val instanceof Boolean) dst.putBoolean(key, (Boolean) val);
            }
        }
    }

    @SuppressWarnings("deprecation")
    public static String readRealInstallerPackageName(PackageManager pm, String packageName) {
        if (pm == null || packageName == null) return null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                InstallSourceInfo isi = pm.getInstallSourceInfo(packageName);
                if (isi != null) {
                    String inst = isi.getInstallingPackageName();
                    if (inst != null && !inst.isEmpty()) return inst;
                    String orig = isi.getOriginatingPackageName();
                    if (orig != null && !orig.isEmpty()) return orig;
                    String init = isi.getInitiatingPackageName();
                    if (init != null && !init.isEmpty()) return init;
                }
            } else {
                String inst = pm.getInstallerPackageName(packageName);
                if (inst != null && !inst.isEmpty()) return inst;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String verifyImportedArtifacts(
            File srcBase,
            List<File> srcSplits,
            VirtualAppInfo info,
            AbiDetector.AbiCheckResult abiCheck) {
        File destBase = new File(info.baseApkPath);
        if (!destBase.exists() || destBase.length() <= 0 || destBase.length() != srcBase.length()) {
            return "base.apk size mismatch";
        }
        if (info.splitApkPaths.size() != srcSplits.size()) {
            return "split count mismatch";
        }
        for (int i = 0; i < srcSplits.size(); i++) {
            File ss = srcSplits.get(i);
            File ds = new File(info.splitApkPaths.get(i));
            if (!ds.exists() || ds.length() <= 0 || ds.length() != ss.length()) {
                return "split size mismatch: " + ds.getName();
            }
        }
        if (abiCheck.hasNativeLibs && !verifyNativeLibsExist(info)) {
            return "native .so verification failed";
        }
        File oatDir = new File(info.dataDir, "code_cache/oat");
        if (!oatDir.exists() || !oatDir.isDirectory()) {
            return "code_cache/oat dir missing";
        }
        if (!verifyDexEntriesMatch(srcBase, destBase)) {
            return "dex entry verification failed in base.apk";
        }
        for (int i = 0; i < srcSplits.size(); i++) {
            if (!verifyDexEntriesMatch(srcSplits.get(i), new File(info.splitApkPaths.get(i)))) {
                return "dex entry verification failed in split " + i;
            }
        }
        return null;
    }

    private static boolean verifyDexEntriesMatch(File srcApk, File dstApk) {
        try (ZipFile srcZip = new ZipFile(srcApk);
             ZipFile dstZip = new ZipFile(dstApk)) {
            Map<String, Long> srcDexSizes = new LinkedHashMap<>();
            Enumeration<? extends ZipEntry> entries = srcZip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String n = e.getName();
                if (!e.isDirectory() && n.startsWith("classes") && n.endsWith(".dex") && !n.contains("/")) {
                    srcDexSizes.put(n, e.getSize());
                }
            }
            for (Map.Entry<String, Long> expected : srcDexSizes.entrySet()) {
                ZipEntry dstEntry = dstZip.getEntry(expected.getKey());
                if (dstEntry == null) {
                    return false;
                }
                long expSize = expected.getValue() != null ? expected.getValue() : -1L;
                long dstSize = dstEntry.getSize();
                if (expSize >= 0 && dstSize >= 0 && dstSize != expSize) {
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Dex verification warning for " + dstApk.getName() + ": " + t.getMessage());
            return false;
        }
    }

    /**
     * Repairs missing APKs, splits, native libs, and sandbox directories in place without
     * rewriting any existing file whose byte size already matches.
     */
    public static boolean reimportInPlace(Context context, VirtualAppInfo info) {
        if (context == null || info == null || isProtectedPlatformPackage(info.packageName)) return false;
        PackageManager pm = context.getPackageManager();
        try {
            ApplicationInfo srcApp = pm.getApplicationInfo(info.packageName, PackageManager.GET_META_DATA);
            PackageInfo srcPkg = pm.getPackageInfo(info.packageName, 0);
            String baseApkPath = resolveReadablePath(srcApp.sourceDir, srcApp.publicSourceDir);
            if (baseApkPath == null) return false;

            List<String> resolvedSplits = resolveReadableSplits(srcApp.splitSourceDirs, srcApp.splitPublicSourceDirs);
            List<String> sourceApks = new ArrayList<>();
            sourceApks.add(baseApkPath);
            sourceApks.addAll(resolvedSplits);
            AbiDetector.AbiCheckResult abiCheck = AbiDetector.inspectApks(sourceApks);
            if (!abiCheck.compatible) {
                SandboxLog.diagFailure("ABI", "ApkImporter.reimportInPlace", abiCheck.errorReason, null);
                return false;
            }

            VirtualAppRepository repo = VirtualAppRepository.getInstance(context);
            File cloneRoot = repo.getCloneRootDir(info.cloneId);
            File apkDir = new File(cloneRoot, "apk");
            File libDir = new File(cloneRoot, "lib");
            File dataDir = new File(cloneRoot, "data");
            File obbDir = new File(cloneRoot, "obb");
            //noinspection ResultOfMethodCallIgnored
            apkDir.mkdirs();
            //noinspection ResultOfMethodCallIgnored
            libDir.mkdirs();
            //noinspection ResultOfMethodCallIgnored
            dataDir.mkdirs();
            //noinspection ResultOfMethodCallIgnored
            obbDir.mkdirs();
            //noinspection ResultOfMethodCallIgnored
            libDir.setWritable(true, false);
            VirtualAppRepository.ensureSandboxSubdirs(dataDir, info.packageName);

            File destBase = new File(apkDir, "base.apk");
            copyFileIfNeeded(new File(baseApkPath), destBase);
            markReadOnly(destBase);

            List<String> copiedSplits = new ArrayList<>();
            int idx = 0;
            for (String splitPath : resolvedSplits) {
                File srcSplit = new File(splitPath);
                File destSplit = new File(apkDir, "split_" + idx + "_" + srcSplit.getName());
                copyFileIfNeeded(srcSplit, destSplit);
                markReadOnly(destSplit);
                copiedSplits.add(destSplit.getAbsolutePath());
                idx++;
            }

            if (abiCheck.hasNativeLibs && abiCheck.selectedAbi != null && !abiCheck.selectedAbi.isEmpty()) {
                extractNativeLibs(destBase, abiCheck.selectedAbi, libDir);
                for (String splitPath : copiedSplits) {
                    extractNativeLibs(new File(splitPath), abiCheck.selectedAbi, libDir);
                }
            }
            copyObbIfPresent(info.packageName, obbDir);

            info.baseApkPath = destBase.getAbsolutePath();
            info.splitApkPaths = copiedSplits;
            info.nativeLibDir = libDir.getAbsolutePath();
            info.primaryAbi = abiCheck.selectedAbi;
            info.dataDir = dataDir.getAbsolutePath();
            info.obbDir = obbDir.getAbsolutePath();
            info.importTimestamp = System.currentTimeMillis();
            info.versionName = srcPkg.versionName != null ? srcPkg.versionName : "1.0";
            info.versionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? srcPkg.getLongVersionCode() : srcPkg.versionCode;
            if (info.installerPackageName == null) {
                info.installerPackageName = readRealInstallerPackageName(pm, info.packageName);
            }

            ParsedApkManifest parsed = ParsedApkManifest.parse(context, info.baseApkPath, copiedSplits, info);
            if (parsed.launchActivity == null || parsed.launchActivity.isEmpty()
                    || ParsedApkManifest.isBlockedFallbackLauncher(parsed.launchActivity)) {
                String fallback = ParsedApkManifest.resolveInstalledLaunchActivity(
                        context, info.packageName, parsed.activityMap);
                if (fallback != null && !fallback.isEmpty()) {
                    parsed.launchActivity = fallback;
                }
            }
            mergeApplicationMetaData(parsed, srcApp);
            File cacheFile = new File(cloneRoot, "manifest_cache.json");
            parsed.saveToCache(cacheFile, info.importTimestamp);
            info.manifestCachePath = cacheFile.getAbsolutePath();

            if (parsed.launchActivity != null && !parsed.launchActivity.isEmpty()) {
                info.launchActivity = parsed.launchActivity;
            }
            if (parsed.packageInfo != null && parsed.packageInfo.applicationInfo != null) {
                info.applicationClassName = parsed.packageInfo.applicationInfo.className;
            }
            repo.updateClone(info);
            VirtualAppRuntime.invalidateCache(info.cloneId);
            SandboxLog.i(TAG, "Repaired sandbox files for " + info.cloneId);
            return true;
        } catch (Throwable t) {
            SandboxLog.diagFailure("DEX_MISSING", "ApkImporter.reimportInPlace", info.packageName, t);
            return false;
        }
    }

    public static boolean verifyNativeLibsExist(VirtualAppInfo info) {
        if (info == null || info.baseApkPath == null || info.nativeLibDir == null) return false;
        List<String> allApks = new ArrayList<>();
        allApks.add(info.baseApkPath);
        if (info.splitApkPaths != null) {
            allApks.addAll(info.splitApkPaths);
        }

        AbiDetector.AbiCheckResult abi = AbiDetector.inspectApks(allApks);
        if (!abi.compatible) return false;
        if (!abi.hasNativeLibs) return true;

        String selectedAbi = abi.selectedAbi;
        if (selectedAbi == null || selectedAbi.isEmpty()) selectedAbi = info.primaryAbi;
        if (selectedAbi == null || selectedAbi.isEmpty()) return false;

        File libDir = new File(info.nativeLibDir);
        if (!libDir.exists()) return false;
        String prefix = "lib/" + selectedAbi + "/";

        for (String apkPath : allApks) {
            File apkFile = new File(apkPath);
            if (!apkFile.exists()) return false;
            try (ZipFile zip = new ZipFile(apkFile)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".so")) continue;
                    String soName = name.substring(prefix.length());
                    if (soName.contains("/")) continue;
                    File outFile = new File(libDir, soName);
                    long expectedSize = entry.getSize();
                    if (!outFile.exists()
                            || (expectedSize > 0 && outFile.length() == 0)
                            || (expectedSize >= 0 && outFile.length() != expectedSize)) {
                        return false;
                    }
                }
            } catch (Throwable t) {
                return false;
            }
        }
        return true;
    }

    public static boolean verifyOrReextractNativeLibs(VirtualAppInfo info) {
        if (info == null || info.baseApkPath == null || info.nativeLibDir == null) return false;
        List<String> allApks = new ArrayList<>();
        allApks.add(info.baseApkPath);
        if (info.splitApkPaths != null) {
            allApks.addAll(info.splitApkPaths);
        }

        AbiDetector.AbiCheckResult abi = AbiDetector.inspectApks(allApks);
        if (!abi.compatible) return false;
        if (!abi.hasNativeLibs) return true;

        String selectedAbi = abi.selectedAbi;
        if (selectedAbi == null || selectedAbi.isEmpty()) {
            selectedAbi = info.primaryAbi;
        }
        if (selectedAbi == null || selectedAbi.isEmpty()) return false;
        info.primaryAbi = selectedAbi;

        File libDir = new File(info.nativeLibDir);
        if (!libDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            libDir.mkdirs();
        }
        //noinspection ResultOfMethodCallIgnored
        libDir.setWritable(true, false);

        String prefix = "lib/" + selectedAbi + "/";
        boolean allValid = true;
        byte[] buf = new byte[32 * 1024];

        for (String apkPath : allApks) {
            File apkFile = new File(apkPath);
            if (!apkFile.exists()) return false;
            try (ZipFile zip = new ZipFile(apkFile)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (entry.isDirectory() || !name.startsWith(prefix) || !name.endsWith(".so")) continue;
                    String soName = name.substring(prefix.length());
                    if (soName.contains("/")) continue;

                    File outFile = new File(libDir, soName);
                    long expectedSize = entry.getSize();
                    boolean needsExtract = !outFile.exists()
                            || (expectedSize >= 0 && outFile.length() != expectedSize)
                            || outFile.length() == 0;
                    if (needsExtract) {
                        SandboxLog.w(TAG, "Re-extracting native lib " + soName + " (" + selectedAbi
                                + ") from " + apkFile.getName());
                        extractZipEntry(zip, entry, outFile, buf);
                        if (!outFile.exists() || (expectedSize >= 0 && outFile.length() != expectedSize)) {
                            allValid = false;
                        }
                    }
                }
            } catch (Throwable t) {
                SandboxLog.e(TAG, "Failed verifying native libs in " + apkFile.getName(), t);
                return false;
            }
        }
        return allValid;
    }

    public static void markReadOnly(File file) {
        if (file == null || !file.exists()) return;
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(true, false);
        //noinspection ResultOfMethodCallIgnored
        file.setReadOnly();
    }

    private static void copyFileIfNeeded(File src, File dst) throws Exception {
        if (dst.exists() && dst.length() > 0 && dst.length() == src.length()) {
            return;
        }
        if (dst.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dst.setWritable(true, false);
        }
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = fis.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
        }
    }

    private static void extractNativeLibs(File apkFile, String targetAbi, File libDir) {
        String prefix = "lib/" + targetAbi + "/";
        try (ZipFile zip = new ZipFile(apkFile)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            byte[] buf = new byte[32 * 1024];
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.startsWith(prefix) && name.endsWith(".so")) {
                    String soName = name.substring(prefix.length());
                    if (soName.contains("/")) continue;
                    File outFile = new File(libDir, soName);
                    long expectedSize = entry.getSize();
                    if (outFile.exists() && outFile.length() > 0
                            && (expectedSize < 0 || outFile.length() == expectedSize)) {
                        continue;
                    }
                    extractZipEntry(zip, entry, outFile, buf);
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Native lib extraction warning for " + apkFile.getName() + ": " + t.getMessage());
        }
    }

    private static void extractZipEntry(ZipFile zip, ZipEntry entry, File outFile, byte[] buf) throws Exception {
        if (outFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            outFile.setWritable(true, false);
        }
        try (InputStream is = zip.getInputStream(entry);
             FileOutputStream fos = new FileOutputStream(outFile, false)) {
            int n;
            while ((n = is.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
            fos.flush();
        }
        // Keep .so files writable so incremental checks/dlopen never hit EACCES
        //noinspection ResultOfMethodCallIgnored
        outFile.setWritable(true, false);
        //noinspection ResultOfMethodCallIgnored
        outFile.setReadable(true, false);
        //noinspection ResultOfMethodCallIgnored
        outFile.setExecutable(true, false);
    }

    private static void copyObbIfPresent(String packageName, File destObbDir) {
        try {
            File extObb = new File(Environment.getExternalStorageDirectory(), "Android/obb/" + packageName);
            if (!extObb.exists() || !extObb.isDirectory() || !extObb.canRead()) {
                return;
            }
            File[] files = extObb.listFiles();
            if (files == null) return;
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".obb") && f.canRead()) {
                    copyFileIfNeeded(f, new File(destObbDir, f.getName()));
                    SandboxLog.i(TAG, "Copied OBB expansion: " + f.getName());
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "OBB copy skipped: " + t.getMessage());
        }
    }

    public static String resolveReadablePath(String primary, String fallback) {
        if (primary != null && !primary.isEmpty()) {
            File f = new File(primary);
            if (f.exists() && f.canRead()) {
                return primary;
            }
        }
        if (fallback != null && !fallback.isEmpty()) {
            File f = new File(fallback);
            if (f.exists() && f.canRead()) {
                return fallback;
            }
        }
        return null;
    }

    public static List<String> resolveReadableSplits(String[] primarySplits, String[] fallbackSplits) {
        List<String> resolved = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int count = Math.max(
                primarySplits != null ? primarySplits.length : 0,
                fallbackSplits != null ? fallbackSplits.length : 0);
        for (int i = 0; i < count; i++) {
            String p = (primarySplits != null && i < primarySplits.length) ? primarySplits[i] : null;
            String fb = (fallbackSplits != null && i < fallbackSplits.length) ? fallbackSplits[i] : null;
            String chosen = resolveReadablePath(p, fb);
            if (chosen != null && seen.add(chosen)) {
                resolved.add(chosen);
            }
        }
        return resolved;
    }

    private static void saveAppIcon(Drawable drawable, File outFile) {
        if (drawable == null || outFile == null) return;
        try {
            Bitmap bmp;
            if (drawable instanceof BitmapDrawable && ((BitmapDrawable) drawable).getBitmap() != null) {
                bmp = ((BitmapDrawable) drawable).getBitmap();
            } else {
                int w = Math.min(Math.max(drawable.getIntrinsicWidth(), 192), 512);
                int h = Math.min(Math.max(drawable.getIntrinsicHeight(), 192), 512);
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                drawable.setBounds(0, 0, w, h);
                drawable.draw(canvas);
            }
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos);
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Failed saving icon: " + t.getMessage());
        }
    }
}
