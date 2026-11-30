package com.example.clonespace.perm;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.PowerManager;
import android.os.ResultReceiver;
import android.provider.MediaStore;
import android.provider.Settings;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.NativeEngine;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.stub.CloneFileProvider;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Complete Android 7-14 permission, file-picker, external system UI, and GMS auth coordinator
 * for cloned apps:
 * - Per-group Allow/Deny switches defaulting to Allow (explicit Deny forces PERMISSION_DENIED)
 * - Immediate GRANTED resolution when host holds permission (no UI, no delay)
 * - Single system dialog batching all permissions in the same group when host does not hold P
 * - Recognizes system SAF / Pick / Photo Picker / ACTION_CHOOSER / capture / external system Intents
 *   and sanitizes explicit OEM/AOSP file-manager targets so native system pickers open reliably
 * - Recognizes GMS Sign-In / Account Picker Intents for PermissionProxyActivity.MODE_GMS_AUTH
 */
public final class VirtualPermissionManager {
    private static final String TAG = "VirtualPermMgr";

    public static final String PERM_BG_LOCATION = "android.permission.ACCESS_BACKGROUND_LOCATION";
    public static final String PERM_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";
    public static final String PERM_MANAGE_EXTERNAL_STORAGE = "android.permission.MANAGE_EXTERNAL_STORAGE";
    public static final String PERM_READ_MEDIA_IMAGES = "android.permission.READ_MEDIA_IMAGES";
    public static final String PERM_READ_MEDIA_VIDEO = "android.permission.READ_MEDIA_VIDEO";
    public static final String PERM_READ_MEDIA_AUDIO = "android.permission.READ_MEDIA_AUDIO";
    public static final String PERM_READ_MEDIA_VISUAL_USER_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";
    public static final String PERM_ACCESS_MEDIA_LOCATION = "android.permission.ACCESS_MEDIA_LOCATION";
    public static final String PERM_SCHEDULE_EXACT_ALARM = "android.permission.SCHEDULE_EXACT_ALARM";
    public static final String PERM_REQUEST_IGNORE_BATTERY = "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS";

    public static final String ACTION_PICK_IMAGES = "android.provider.action.PICK_IMAGES";
    public static final String ACTION_IMAGE_CAPTURE_SECURE = "android.media.action.IMAGE_CAPTURE_SECURE";

    public static final Set<String> FILE_MANAGER_PACKAGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.google.android.apps.nbu.files",
            "com.mi.android.globalFileexplorer",
            "com.android.fileexplorer",
            "com.sec.android.app.myfiles",
            "com.coloros.filemanager",
            "com.oplus.filemanager",
            "com.oneplus.filemanager",
            "com.huawei.hidisk",
            "com.vivo.filemanager",
            "com.lenovo.FileBrowser",
            "com.asus.filemanager"
    )));

    private static final Set<String> EXTERNAL_SCHEMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "content", "file", "mailto", "tel", "sms", "smsto", "geo", "market"
    )));

    public static final class PermissionGroupSpec {
        public final String title;
        public final List<String> permissions;

        public PermissionGroupSpec(String title, List<String> permissions) {
            this.title = title;
            this.permissions = permissions;
        }
    }

    public static final List<PermissionGroupSpec> PERMISSION_GROUPS = Arrays.asList(
            new PermissionGroupSpec("Location", Arrays.asList(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    PERM_BG_LOCATION
            )),
            new PermissionGroupSpec("Camera", Arrays.asList(
                    Manifest.permission.CAMERA
            )),
            new PermissionGroupSpec("Microphone", Arrays.asList(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.MODIFY_AUDIO_SETTINGS
            )),
            new PermissionGroupSpec("Storage & Media", Arrays.asList(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    PERM_READ_MEDIA_IMAGES,
                    PERM_READ_MEDIA_VIDEO,
                    PERM_READ_MEDIA_AUDIO,
                    PERM_READ_MEDIA_VISUAL_USER_SELECTED,
                    PERM_ACCESS_MEDIA_LOCATION
            )),
            new PermissionGroupSpec("Contacts & Accounts", Arrays.asList(
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.WRITE_CONTACTS,
                    Manifest.permission.GET_ACCOUNTS
            )),
            new PermissionGroupSpec("Phone & Call Log", Arrays.asList(
                    Manifest.permission.READ_PHONE_STATE,
                    "android.permission.READ_PHONE_NUMBERS",
                    Manifest.permission.CALL_PHONE,
                    "android.permission.ANSWER_PHONE_CALLS",
                    Manifest.permission.READ_CALL_LOG,
                    Manifest.permission.WRITE_CALL_LOG
            )),
            new PermissionGroupSpec("SMS", Arrays.asList(
                    Manifest.permission.READ_SMS,
                    Manifest.permission.SEND_SMS,
                    Manifest.permission.RECEIVE_SMS
            )),
            new PermissionGroupSpec("Calendar", Arrays.asList(
                    Manifest.permission.READ_CALENDAR,
                    Manifest.permission.WRITE_CALENDAR
            )),
            new PermissionGroupSpec("Nearby & Bluetooth", Arrays.asList(
                    "android.permission.BLUETOOTH_SCAN",
                    "android.permission.BLUETOOTH_CONNECT",
                    "android.permission.BLUETOOTH_ADVERTISE",
                    "android.permission.NEARBY_WIFI_DEVICES"
            )),
            new PermissionGroupSpec("Notifications", Arrays.asList(
                    PERM_POST_NOTIFICATIONS
            )),
            new PermissionGroupSpec("Sensors & Activity", Arrays.asList(
                    Manifest.permission.BODY_SENSORS,
                    "android.permission.ACTIVITY_RECOGNITION"
            ))
    );

    public static final List<String> SPECIAL_PERMISSIONS = Arrays.asList(
            Manifest.permission.SYSTEM_ALERT_WINDOW,
            Manifest.permission.WRITE_SETTINGS,
            PERM_SCHEDULE_EXACT_ALARM,
            PERM_MANAGE_EXTERNAL_STORAGE,
            PERM_REQUEST_IGNORE_BATTERY
    );

    private static final long PERM_CACHE_TTL_MS = 1500L;
    private static final ThreadLocal<Boolean> IN_CHECK_CLONE_PERM = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_ALL_FILES_CHECK = new ThreadLocal<>();
    private static final ConcurrentHashMap<String, CachedPermEntry> PERM_CACHE = new ConcurrentHashMap<>();
    private static volatile boolean cachedAllFilesResult = false;
    private static volatile long cachedAllFilesTs = 0L;

    private static final class CachedPermEntry {
        final int result;
        final long ts;

        CachedPermEntry(int result, long ts) {
            this.result = result;
            this.ts = ts;
        }
    }

    private VirtualPermissionManager() {}

    public static boolean isCheckingClonePermission() {
        return Boolean.TRUE.equals(IN_CHECK_CLONE_PERM.get());
    }

    public static Context unwrapHostContext(Context context) {
        Context cur = context;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof com.example.clonespace.engine.VirtualContextWrapper) {
                cur = ((com.example.clonespace.engine.VirtualContextWrapper) cur).getBaseContext();
                continue;
            }
            if (cur instanceof android.content.ContextWrapper) {
                Context base = ((android.content.ContextWrapper) cur).getBaseContext();
                if (base != null && base != cur
                        && !(cur instanceof android.app.Application)) {
                    cur = base;
                    continue;
                }
            }
            break;
        }
        return cur != null ? cur : context;
    }

    public static int checkHostSelfPermissionRaw(Context context, String permission) {
        if (context == null || permission == null) return PackageManager.PERMISSION_DENIED;
        Context hostCtx = unwrapHostContext(context);
        Context appCtx = hostCtx.getApplicationContext();
        if (appCtx == null) appCtx = hostCtx;
        String hostPkg = appCtx.getPackageName();

        Integer pmRes = com.example.clonespace.engine.hook.PackageManagerHook
                .checkRawPermissionOrNull(permission, hostPkg);
        if (pmRes != null) {
            return pmRes;
        }
        Integer amRes = com.example.clonespace.engine.hook.ActivityManagerHook
                .checkRawPermissionOrNull(permission, android.os.Process.myPid(), android.os.Process.myUid());
        if (amRes != null) {
            return amRes;
        }
        boolean wasInCheck = Boolean.TRUE.equals(IN_CHECK_CLONE_PERM.get());
        if (!wasInCheck) {
            IN_CHECK_CLONE_PERM.set(Boolean.TRUE);
        }
        try {
            return appCtx.checkSelfPermission(permission);
        } catch (Throwable ignored) {
            return PackageManager.PERMISSION_DENIED;
        } finally {
            if (!wasInCheck) {
                IN_CHECK_CLONE_PERM.remove();
            }
        }
    }

    public static void clearPermissionCache() {
        PERM_CACHE.clear();
        cachedAllFilesTs = 0L;
    }

    public static boolean isPermissionSwitchAllowed(VirtualAppInfo info, String permission) {
        if (info == null || permission == null) return true;
        Boolean allowed = info.permissionOverrides.get(permission);
        return allowed == null || allowed;
    }

    public static List<String> getPermissionGroupRuntimePeers(String permission) {
        List<String> peers = new ArrayList<>();
        if (permission == null) return peers;
        PermissionGroupSpec matched = null;
        for (PermissionGroupSpec g : PERMISSION_GROUPS) {
            if (g.permissions.contains(permission)) {
                matched = g;
                break;
            }
        }
        if (matched == null) {
            peers.add(permission);
            return peers;
        }
        for (String candidate : matched.permissions) {
            if (candidate == null) continue;
            if (candidate.equals(permission) || isRuntimePeerApplicable(candidate, permission)) {
                peers.add(candidate);
            }
        }
        return peers;
    }

    public static boolean isPermissionApplicableOnDevice(String candidate) {
        if (candidate == null) return false;
        if (PERM_BG_LOCATION.equals(candidate) || Manifest.permission.MODIFY_AUDIO_SETTINGS.equals(candidate)) {
            return false;
        }
        if (PERM_POST_NOTIFICATIONS.equals(candidate)) {
            return Build.VERSION.SDK_INT >= 33;
        }
        if (PERM_READ_MEDIA_IMAGES.equals(candidate)
                || PERM_READ_MEDIA_VIDEO.equals(candidate)
                || PERM_READ_MEDIA_AUDIO.equals(candidate)) {
            return Build.VERSION.SDK_INT >= 33;
        }
        if (PERM_READ_MEDIA_VISUAL_USER_SELECTED.equals(candidate)) {
            return Build.VERSION.SDK_INT >= 34;
        }
        if (PERM_ACCESS_MEDIA_LOCATION.equals(candidate)) {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        }
        if (Manifest.permission.READ_EXTERNAL_STORAGE.equals(candidate)
                || Manifest.permission.WRITE_EXTERNAL_STORAGE.equals(candidate)) {
            return Build.VERSION.SDK_INT < 33;
        }
        if ("android.permission.BLUETOOTH_SCAN".equals(candidate)
                || "android.permission.BLUETOOTH_CONNECT".equals(candidate)
                || "android.permission.BLUETOOTH_ADVERTISE".equals(candidate)) {
            return Build.VERSION.SDK_INT >= 31;
        }
        if ("android.permission.NEARBY_WIFI_DEVICES".equals(candidate)) {
            return Build.VERSION.SDK_INT >= 33;
        }
        if ("android.permission.ACTIVITY_RECOGNITION".equals(candidate)) {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        }
        if ("android.permission.ANSWER_PHONE_CALLS".equals(candidate)
                || "android.permission.READ_PHONE_NUMBERS".equals(candidate)) {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O;
        }
        return true;
    }

    public static boolean isGroupPermissionGranted(Context context, VirtualAppInfo info, PermissionGroupSpec group) {
        if (context == null || info == null || group == null || group.permissions == null) {
            return false;
        }
        if ("Storage & Media".equals(group.title)) {
            for (String p : group.permissions) {
                if (!isPermissionSwitchAllowed(info, p)) {
                    return false;
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isAllFilesAccessGranted()) {
                return true;
            }
            for (String p : group.permissions) {
                if (isPermissionApplicableOnDevice(p)
                        && checkClonePermission(context, info, p) == PackageManager.PERMISSION_GRANTED) {
                    return true;
                }
            }
            return false;
        }
        if ("Location".equals(group.title)) {
            boolean fineOk = checkClonePermission(context, info, Manifest.permission.ACCESS_FINE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            boolean coarseOk = checkClonePermission(context, info, Manifest.permission.ACCESS_COARSE_LOCATION)
                    == PackageManager.PERMISSION_GRANTED;
            return fineOk || coarseOk;
        }
        boolean checkedAny = false;
        for (String p : group.permissions) {
            if (!isPermissionApplicableOnDevice(p)) continue;
            checkedAny = true;
            if (checkClonePermission(context, info, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        if (!checkedAny && !group.permissions.isEmpty()) {
            return checkClonePermission(context, info, group.permissions.get(0)) == PackageManager.PERMISSION_GRANTED;
        }
        return checkedAny;
    }

    private static boolean isRuntimePeerApplicable(String candidate, String triggerPerm) {
        if (PERM_BG_LOCATION.equals(candidate)) {
            return PERM_BG_LOCATION.equals(triggerPerm);
        }
        return isPermissionApplicableOnDevice(candidate);
    }

    public static int checkClonePermission(Context hostContext, VirtualAppInfo info, String permission) {
        if (hostContext == null || info == null || permission == null) {
            return PackageManager.PERMISSION_DENIED;
        }
        Context unwrapped = unwrapHostContext(hostContext);
        Context appCtx = unwrapped.getApplicationContext();
        if (appCtx == null) appCtx = unwrapped;

        if (!isPermissionSwitchAllowed(info, permission)) {
            return PackageManager.PERMISSION_DENIED;
        }

        if (Boolean.TRUE.equals(IN_CHECK_CLONE_PERM.get())) {
            return checkHostSelfPermissionRaw(appCtx, permission);
        }

        String cacheKey = (info.cloneId != null ? info.cloneId : info.packageName) + "|" + permission;
        long now = System.currentTimeMillis();
        CachedPermEntry cached = PERM_CACHE.get(cacheKey);
        if (cached != null && (now - cached.ts) < PERM_CACHE_TTL_MS) {
            return cached.result;
        }

        IN_CHECK_CLONE_PERM.set(Boolean.TRUE);
        int result;
        try {
            result = checkClonePermissionInternal(appCtx, info, permission);
        } finally {
            IN_CHECK_CLONE_PERM.remove();
        }
        if (PERM_CACHE.size() > 512) {
            PERM_CACHE.clear();
        }
        PERM_CACHE.put(cacheKey, new CachedPermEntry(result, now));
        return result;
    }

    private static int checkClonePermissionInternal(Context appCtx, VirtualAppInfo info, String permission) {
        if (Manifest.permission.SYSTEM_ALERT_WINDOW.equals(permission)) {
            return Settings.canDrawOverlays(appCtx)
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        if (Manifest.permission.WRITE_SETTINGS.equals(permission)) {
            return Settings.System.canWrite(appCtx)
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        if (PERM_SCHEDULE_EXACT_ALARM.equals(permission)) {
            return isExactAlarmGranted(appCtx)
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        if (PERM_MANAGE_EXTERNAL_STORAGE.equals(permission)) {
            return isAllFilesAccessGranted()
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        if (PERM_REQUEST_IGNORE_BATTERY.equals(permission)) {
            return isIgnoringBatteryOptimizations(appCtx)
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }
        if (PERM_POST_NOTIFICATIONS.equals(permission)) {
            if (Build.VERSION.SDK_INT >= 33) {
                return checkHostSelfPermissionRaw(appCtx, permission);
            }
            return areNotificationsEnabled(appCtx)
                    ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }

        if (PERM_BG_LOCATION.equals(permission) && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            boolean fg = checkClonePermissionInternal(appCtx, info, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || checkClonePermissionInternal(appCtx, info, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            return fg ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
        }

        if (Build.VERSION.SDK_INT >= 33
                && (Manifest.permission.READ_EXTERNAL_STORAGE.equals(permission)
                || Manifest.permission.WRITE_EXTERNAL_STORAGE.equals(permission))) {
            if (checkHostSelfPermissionRaw(appCtx, permission) == PackageManager.PERMISSION_GRANTED) {
                return PackageManager.PERMISSION_GRANTED;
            }
            if (isAllFilesAccessGranted()
                    || checkHostSelfPermissionRaw(appCtx, PERM_READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    || checkHostSelfPermissionRaw(appCtx, PERM_READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
                    || checkHostSelfPermissionRaw(appCtx, PERM_READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
                    || checkHostSelfPermissionRaw(appCtx, PERM_READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED) {
                return PackageManager.PERMISSION_GRANTED;
            }
            return PackageManager.PERMISSION_DENIED;
        }
        if (Build.VERSION.SDK_INT < 33
                && (PERM_READ_MEDIA_IMAGES.equals(permission)
                || PERM_READ_MEDIA_VIDEO.equals(permission)
                || PERM_READ_MEDIA_AUDIO.equals(permission)
                || PERM_READ_MEDIA_VISUAL_USER_SELECTED.equals(permission))) {
            return checkClonePermissionInternal(appCtx, info, Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 34 && PERM_READ_MEDIA_VISUAL_USER_SELECTED.equals(permission)) {
            if (checkHostSelfPermissionRaw(appCtx, permission) == PackageManager.PERMISSION_GRANTED
                    || checkHostSelfPermissionRaw(appCtx, PERM_READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    || checkHostSelfPermissionRaw(appCtx, PERM_READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED) {
                return PackageManager.PERMISSION_GRANTED;
            }
            return PackageManager.PERMISSION_DENIED;
        }

        return checkHostSelfPermissionRaw(appCtx, permission);
    }

    public static void setClonePermission(Context context, String cloneId, String permission, boolean allowed) {
        if (permission == null) return;
        VirtualAppRepository repo = VirtualAppRepository.getInstance(context);
        VirtualAppInfo info = repo.getCloneById(cloneId);
        if (info == null) return;
        info.permissionOverrides.put(permission, allowed);
        if (allowed) {
            info.askedPermissions.remove(permission);
        }
        repo.updateClone(info);
        clearPermissionCache();
        SandboxLog.i(TAG, "Permission " + permission + " pkg=" + info.packageName
                + " slot=:p" + info.processSlot + " -> " + (allowed ? "ALLOW" : "DENY"));
    }

    public static void setGroupPermission(Context context, String cloneId, PermissionGroupSpec group, boolean allowed) {
        VirtualAppRepository repo = VirtualAppRepository.getInstance(context);
        VirtualAppInfo info = repo.getCloneById(cloneId);
        if (info == null || group == null) return;
        for (String p : group.permissions) {
            if (p != null) {
                info.permissionOverrides.put(p, allowed);
                if (allowed) {
                    info.askedPermissions.remove(p);
                }
            }
        }
        repo.updateClone(info);
        clearPermissionCache();
        SandboxLog.i(TAG, "Group " + group.title + " pkg=" + info.packageName
                + " slot=:p" + info.processSlot + " -> " + (allowed ? "ALLOW" : "DENY"));
    }

    public static boolean isAllFilesAccessGranted() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return true;
        }
        long now = System.currentTimeMillis();
        if ((now - cachedAllFilesTs) < PERM_CACHE_TTL_MS) {
            return cachedAllFilesResult;
        }
        if (Boolean.TRUE.equals(IN_ALL_FILES_CHECK.get())) {
            return cachedAllFilesResult;
        }
        IN_ALL_FILES_CHECK.set(Boolean.TRUE);
        try {
            boolean res = Environment.isExternalStorageManager();
            cachedAllFilesResult = res;
            cachedAllFilesTs = now;
            return res;
        } catch (Throwable ignored) {
            return cachedAllFilesResult;
        } finally {
            IN_ALL_FILES_CHECK.remove();
        }
    }

    public static boolean isExactAlarmGranted(Context context) {
        if (Build.VERSION.SDK_INT >= 31) {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        }
        return true;
    }

    public static boolean isIgnoringBatteryOptimizations(Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    public static boolean areNotificationsEnabled(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    @SuppressLint("BatteryLife")
    public static Intent buildSpecialPermissionSettingsIntent(Context hostContext, String permission) {
        String pkgUri = "package:" + hostContext.getPackageName();
        if (Manifest.permission.SYSTEM_ALERT_WINDOW.equals(permission)) {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
            i.setData(Uri.parse(pkgUri));
            return i;
        }
        if (Manifest.permission.WRITE_SETTINGS.equals(permission)) {
            Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
            i.setData(Uri.parse(pkgUri));
            return i;
        }
        if (PERM_SCHEDULE_EXACT_ALARM.equals(permission) && Build.VERSION.SDK_INT >= 31) {
            Intent i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
            i.setData(Uri.parse(pkgUri));
            return i;
        }
        if (PERM_MANAGE_EXTERNAL_STORAGE.equals(permission) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            i.setData(Uri.parse(pkgUri));
            return i;
        }
        if (PERM_REQUEST_IGNORE_BATTERY.equals(permission)) {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse(pkgUri));
            return i;
        }
        if (PERM_POST_NOTIFICATIONS.equals(permission) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, hostContext.getPackageName());
            return i;
        }
        Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        details.setData(Uri.parse(pkgUri));
        return details;
    }

    public static void openAllFilesAccessSettings(Activity activity) {
        try {
            activity.startActivity(buildSpecialPermissionSettingsIntent(activity, PERM_MANAGE_EXTERNAL_STORAGE));
        } catch (Throwable t) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        }
    }

    public static boolean targetsPackage(Intent intent, String packageName) {
        if (intent == null || packageName == null || packageName.isEmpty()) return false;
        ComponentName comp = intent.getComponent();
        if (comp != null && packageName.equals(comp.getPackageName())) {
            return true;
        }
        return packageName.equals(intent.getPackage());
    }

    public static boolean isExplicitFileManagerTarget(Intent intent) {
        return isExplicitFileManagerTarget(intent, null);
    }

    public static boolean isExplicitFileManagerTarget(Intent intent, String clonePkg) {
        if (intent == null) return false;
        if (targetsPackage(intent, clonePkg)) {
            return false;
        }
        String pkg = intent.getPackage();
        if (pkg != null && FILE_MANAGER_PACKAGES.contains(pkg)) {
            return true;
        }
        ComponentName comp = intent.getComponent();
        if (comp != null && FILE_MANAGER_PACKAGES.contains(comp.getPackageName())) {
            return true;
        }
        if (Intent.ACTION_CHOOSER.equals(intent.getAction())) {
            try {
                Parcelable inner = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (inner instanceof Intent && isExplicitFileManagerTarget((Intent) inner, clonePkg)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    public static boolean isCaptureIntent(Intent intent) {
        if (intent == null) return false;
        String action = intent.getAction();
        return MediaStore.ACTION_IMAGE_CAPTURE.equals(action)
                || ACTION_IMAGE_CAPTURE_SECURE.equals(action)
                || MediaStore.ACTION_VIDEO_CAPTURE.equals(action)
                || MediaStore.Audio.Media.RECORD_SOUND_ACTION.equals(action);
    }

    public static boolean isDocumentPickerIntent(Intent intent) {
        return isDocumentPickerIntent(intent, null);
    }

    public static boolean isDocumentPickerIntent(Intent intent, String clonePkg) {
        if (intent == null) return false;
        if (targetsPackage(intent, clonePkg)) {
            return false;
        }
        if (clonePkg != null && clonePkg.contains("documentsui")) {
            String dataStr = intent.getDataString();
            if (dataStr != null && dataStr.contains("documentsui.launchControl")) {
                return false;
            }
        }
        String action = intent.getAction();
        if (Intent.ACTION_OPEN_DOCUMENT.equals(action)
                || Intent.ACTION_CREATE_DOCUMENT.equals(action)
                || Intent.ACTION_GET_CONTENT.equals(action)
                || Intent.ACTION_OPEN_DOCUMENT_TREE.equals(action)
                || Intent.ACTION_PICK.equals(action)
                || ACTION_PICK_IMAGES.equals(action)) {
            return true;
        }
        if (Intent.ACTION_CHOOSER.equals(action)) {
            try {
                Parcelable inner = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (inner instanceof Intent && isDocumentPickerIntent((Intent) inner, clonePkg)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return isExplicitFileManagerTarget(intent, clonePkg);
    }

    public static boolean isExternalSystemIntent(Intent intent, String clonePkg, String hostPkg) {
        if (intent == null) return false;
        if (targetsPackage(intent, clonePkg) || targetsPackage(intent, hostPkg)) {
            return false;
        }
        if (isDocumentPickerIntent(intent, clonePkg) || isCaptureIntent(intent)
                || isGmsAuthIntent(intent) || isSpecialPermissionSettingsIntent(intent)) {
            return true;
        }
        String action = intent.getAction();
        if (Intent.ACTION_CHOOSER.equals(action)
                || Intent.ACTION_SEND.equals(action)
                || Intent.ACTION_SEND_MULTIPLE.equals(action)
                || Intent.ACTION_DIAL.equals(action)
                || Intent.ACTION_CALL.equals(action)
                || Intent.ACTION_SENDTO.equals(action)) {
            return true;
        }
        if (action != null && action.startsWith("android.settings.")) {
            return true;
        }
        ComponentName comp = intent.getComponent();
        if (comp != null) {
            String cPkg = comp.getPackageName();
            if (clonePkg != null && clonePkg.equals(cPkg)) return false;
            if (hostPkg != null && hostPkg.equals(cPkg)) return false;
            return true;
        }
        String pkg = intent.getPackage();
        if (pkg != null) {
            if (clonePkg != null && clonePkg.equals(pkg)) return false;
            if (hostPkg != null && hostPkg.equals(pkg)) return false;
            return true;
        }
        String scheme = intent.getScheme();
        if (scheme != null && EXTERNAL_SCHEMES.contains(scheme.toLowerCase())) {
            return true;
        }
        if ((Intent.ACTION_VIEW.equals(action) || Intent.ACTION_EDIT.equals(action)
                || Intent.ACTION_INSERT.equals(action) || Intent.ACTION_INSERT_OR_EDIT.equals(action))) {
            Uri dataUri = intent.getData();
            if (dataUri != null && dataUri.getScheme() != null
                    && EXTERNAL_SCHEMES.contains(dataUri.getScheme().toLowerCase())) {
                return true;
            }
            ClipData clip = intent.getClipData();
            if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0) != null) {
                Uri clipUri = clip.getItemAt(0).getUri();
                if (clipUri != null && clipUri.getScheme() != null
                        && EXTERNAL_SCHEMES.contains(clipUri.getScheme().toLowerCase())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Strips explicit file-manager package/component targets from picker Intents and recursively
     * inside ACTION_CHOOSER payloads while preserving MIME type, extras, categories, data, and
     * URI grant flags so Android's native picker resolves cleanly on every device/OEM.
     */
    public static Intent sanitizePickerIntent(Intent intent) {
        return sanitizePickerIntent(intent, null);
    }

    public static Intent sanitizePickerIntent(Intent intent, String clonePkg) {
        if (intent == null) return null;
        Intent copy = new Intent(intent);
        if (Intent.ACTION_CHOOSER.equals(copy.getAction())) {
            try {
                Parcelable inner = copy.getParcelableExtra(Intent.EXTRA_INTENT);
                if (inner instanceof Intent) {
                    copy.putExtra(Intent.EXTRA_INTENT, sanitizePickerIntent((Intent) inner, clonePkg));
                }
                Parcelable[] alt = copy.getParcelableArrayExtra(Intent.EXTRA_ALTERNATE_INTENTS);
                if (alt != null && alt.length > 0) {
                    Intent[] sanitizedAlt = new Intent[alt.length];
                    for (int i = 0; i < alt.length; i++) {
                        sanitizedAlt[i] = alt[i] instanceof Intent
                                ? sanitizePickerIntent((Intent) alt[i], clonePkg)
                                : null;
                    }
                    copy.putExtra(Intent.EXTRA_ALTERNATE_INTENTS, sanitizedAlt);
                }
                Parcelable[] init = copy.getParcelableArrayExtra(Intent.EXTRA_INITIAL_INTENTS);
                if (init != null && init.length > 0) {
                    Intent[] sanitizedInit = new Intent[init.length];
                    for (int i = 0; i < init.length; i++) {
                        sanitizedInit[i] = init[i] instanceof Intent
                                ? sanitizePickerIntent((Intent) init[i], clonePkg)
                                : null;
                    }
                    copy.putExtra(Intent.EXTRA_INITIAL_INTENTS, sanitizedInit);
                }
            } catch (Throwable ignored) {
            }
            return copy;
        }
        if (isExplicitFileManagerTarget(copy, clonePkg)) {
            copy.setComponent(null);
            copy.setPackage(null);
            if (copy.getAction() == null) {
                copy.setAction(Intent.ACTION_GET_CONTENT);
                if (copy.getType() == null && copy.getData() == null) {
                    copy.setType("*/*");
                }
                copy.addCategory(Intent.CATEGORY_OPENABLE);
            }
        }
        copy.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (Intent.ACTION_OPEN_DOCUMENT_TREE.equals(copy.getAction())) {
            copy.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && VirtualLauncher.isFreeFirePackage(clonePkg)
                    && copy.getParcelableExtra("android.provider.extra.INITIAL_URI") == null) {
                copy.putExtra("android.provider.extra.INITIAL_URI",
                        android.provider.DocumentsContract.buildDocumentUri(
                                "com.android.externalstorage.documents",
                                "primary:" + SafStorageHelper.REL_GARENA_MSDK));
            }
        }
        return copy;
    }

    public static Intent stripNewTaskFlagsForResult(Intent intent) {
        if (intent == null) return null;
        Intent copy = new Intent(intent);
        int flags = copy.getFlags();
        flags &= ~(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        copy.setFlags(flags);
        return copy;
    }

    /**
     * Converts any exposed file:// URIs (data, EXTRA_STREAM, ClipData, or nested CHOOSER intents)
     * into CloneFileProvider content:// URIs with read/write grant flags so external viewers,
     * editors, file managers, and share sheets never fail with FileUriExposedException on Android 7+.
     */
    public static Intent rewriteFileUrisToContent(Context context, Intent intent, String clonePkg) {
        if (intent == null || context == null) return intent;
        if (targetsPackage(intent, clonePkg)) return intent;
        Intent copy = new Intent(intent);
        boolean modified = false;

        if (Intent.ACTION_CHOOSER.equals(copy.getAction())) {
            try {
                Parcelable inner = copy.getParcelableExtra(Intent.EXTRA_INTENT);
                if (inner instanceof Intent) {
                    Intent rewrittenInner = rewriteFileUrisToContent(context, (Intent) inner, clonePkg);
                    copy.putExtra(Intent.EXTRA_INTENT, rewrittenInner);
                    modified = true;
                }
                Parcelable[] alt = copy.getParcelableArrayExtra(Intent.EXTRA_ALTERNATE_INTENTS);
                if (alt != null && alt.length > 0) {
                    Intent[] rewrittenAlt = new Intent[alt.length];
                    for (int i = 0; i < alt.length; i++) {
                        rewrittenAlt[i] = alt[i] instanceof Intent
                                ? rewriteFileUrisToContent(context, (Intent) alt[i], clonePkg)
                                : null;
                    }
                    copy.putExtra(Intent.EXTRA_ALTERNATE_INTENTS, rewrittenAlt);
                    modified = true;
                }
                Parcelable[] init = copy.getParcelableArrayExtra(Intent.EXTRA_INITIAL_INTENTS);
                if (init != null && init.length > 0) {
                    Intent[] rewrittenInit = new Intent[init.length];
                    for (int i = 0; i < init.length; i++) {
                        rewrittenInit[i] = init[i] instanceof Intent
                                ? rewriteFileUrisToContent(context, (Intent) init[i], clonePkg)
                                : null;
                    }
                    copy.putExtra(Intent.EXTRA_INITIAL_INTENTS, rewrittenInit);
                    modified = true;
                }
            } catch (Throwable ignored) {
            }
        }

        Uri data = copy.getData();
        if (data != null && "file".equalsIgnoreCase(data.getScheme())) {
            Uri converted = convertFileUriToContent(context, data);
            if (converted != null) {
                String mimeType = copy.getType();
                if (mimeType != null && !mimeType.isEmpty()) {
                    copy.setDataAndType(converted, mimeType);
                } else {
                    copy.setData(converted);
                }
                modified = true;
            }
        }

        try {
            Object streamObj = copy.getExtras() != null ? copy.getExtras().get(Intent.EXTRA_STREAM) : null;
            if (streamObj instanceof Uri) {
                Uri streamUri = (Uri) streamObj;
                if ("file".equalsIgnoreCase(streamUri.getScheme())) {
                    Uri converted = convertFileUriToContent(context, streamUri);
                    if (converted != null) {
                        copy.putExtra(Intent.EXTRA_STREAM, converted);
                        modified = true;
                    }
                }
            } else if (streamObj instanceof ArrayList<?>) {
                ArrayList<?> list = (ArrayList<?>) streamObj;
                ArrayList<Parcelable> rewrittenList = new ArrayList<>();
                boolean listChanged = false;
                for (Object item : list) {
                    if (item instanceof Uri && "file".equalsIgnoreCase(((Uri) item).getScheme())) {
                        Uri converted = convertFileUriToContent(context, (Uri) item);
                        if (converted != null) {
                            rewrittenList.add(converted);
                            listChanged = true;
                            continue;
                        }
                    }
                    if (item instanceof Parcelable) {
                        rewrittenList.add((Parcelable) item);
                    }
                }
                if (listChanged) {
                    copy.putParcelableArrayListExtra(Intent.EXTRA_STREAM, rewrittenList);
                    modified = true;
                }
            }
        } catch (Throwable ignored) {
        }

        ClipData clip = copy.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            ClipData newClip = null;
            boolean clipChanged = false;
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                if (item == null) continue;
                Uri itemUri = item.getUri();
                ClipData.Item outItem = item;
                if (itemUri != null && "file".equalsIgnoreCase(itemUri.getScheme())) {
                    Uri converted = convertFileUriToContent(context, itemUri);
                    if (converted != null) {
                        outItem = new ClipData.Item(item.getText(), item.getHtmlText(), item.getIntent(), converted);
                        clipChanged = true;
                    }
                }
                if (newClip == null) {
                    newClip = new ClipData(clip.getDescription(), outItem);
                } else {
                    newClip.addItem(outItem);
                }
            }
            if (clipChanged && newClip != null) {
                copy.setClipData(newClip);
                modified = true;
            }
        }

        if (modified) {
            copy.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        }
        return copy;
    }

    private static Uri convertFileUriToContent(Context context, Uri fileUri) {
        if (context == null || fileUri == null || !"file".equalsIgnoreCase(fileUri.getScheme())) {
            return null;
        }
        String rawPath = fileUri.getPath();
        if (rawPath == null || rawPath.isEmpty()) return null;
        String relocated = NativeEngine.relocateActivePath(rawPath);
        File target = new File(relocated);
        if (!target.exists() && !relocated.equals(rawPath)) {
            File rawFile = new File(rawPath);
            if (rawFile.exists()) {
                target = rawFile;
            }
        }
        return CloneFileProvider.getUriForFile(context, target);
    }

    /**
     * Builds a broader picker/viewer fallback when an explicit component, INITIAL_URI, or
     * OPEN_DOCUMENT intent fails to resolve on restricted/OEM ROMs.
     */
    public static Intent buildPickerFallbackIntent(Intent orig) {
        if (orig == null) return null;
        Intent fallback = new Intent(orig);
        fallback.setComponent(null);
        fallback.setPackage(null);
        fallback.removeExtra("android.provider.extra.INITIAL_URI");
        fallback.removeExtra("EXTRA_INITIAL_URI");
        String action = fallback.getAction();
        if (Intent.ACTION_OPEN_DOCUMENT.equals(action)
                || Intent.ACTION_GET_CONTENT.equals(action)
                || Intent.ACTION_PICK.equals(action)
                || ACTION_PICK_IMAGES.equals(action)) {
            fallback.setAction(Intent.ACTION_GET_CONTENT);
            fallback.addCategory(Intent.CATEGORY_OPENABLE);
            fallback.setDataAndType(null, "*/*");
            fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return fallback;
        }
        if (Intent.ACTION_OPEN_DOCUMENT_TREE.equals(action)) {
            Intent tree = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            tree.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            return tree;
        }
        return fallback;
    }

    public static void takePersistableUriPermissionsIfOffered(Context context, Intent data, String clonePkg, int slot) {
        takePersistableUriPermissionsIfOffered(context, data, null, clonePkg, slot);
    }

    public static void takePersistableUriPermissionsIfOffered(
            Context context, Intent data, String cloneId, String clonePkg, int slot) {
        if (context == null || data == null) return;
        int rawFlags = data.getFlags();
        int takeFlags = rawFlags & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        Uri single = data.getData();
        if (single != null && "content".equalsIgnoreCase(single.getScheme())) {
            if (single.toString().contains("/tree/")) {
                SafStorageHelper.handleTreeResultIntent(context, data, cloneId, clonePkg, slot);
            } else if (takeFlags != 0) {
                tryTakePersistable(context, single, takeFlags, clonePkg, slot);
            }
        }
        ClipData clip = data.getClipData();
        if (clip != null && takeFlags != 0) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                if (item != null && item.getUri() != null && "content".equalsIgnoreCase(item.getUri().getScheme())) {
                    tryTakePersistable(context, item.getUri(), takeFlags, clonePkg, slot);
                }
            }
        }
    }

    private static void tryTakePersistable(Context context, Uri uri, int takeFlags, String clonePkg, int slot) {
        try {
            context.getContentResolver().takePersistableUriPermission(uri, takeFlags);
            SandboxLog.i(TAG, "Persisted URI permission flags=" + takeFlags + " uri=" + uri
                    + " clone=" + clonePkg + " slot=:p" + slot);
        } catch (Throwable ignored) {
        }
    }

    public static boolean isGmsAuthIntent(Intent intent) {
        return isGmsAuthIntent(intent, null);
    }

    public static boolean isGmsAuthIntent(Intent intent, String clonePkg) {
        if (intent == null) return false;
        String pkg = intent.getPackage();
        ComponentName comp = intent.getComponent();
        String compPkg = comp != null ? comp.getPackageName() : null;
        String compCls = comp != null ? comp.getClassName() : "";
        String action = intent.getAction() != null ? intent.getAction() : "";
        return shouldTreatAsGmsAuthIntent(action, pkg, compPkg, compCls, clonePkg);
    }

    public static boolean shouldTreatAsGmsAuthIntent(
            String action, String pkg, String compPkg, String compCls, String clonePkg) {
        if (clonePkg != null && !clonePkg.isEmpty()) {
            if (clonePkg.equals(pkg) || clonePkg.equals(compPkg)) {
                // Never hijack clone-internal Activities (e.g. bundled SignInHubActivity) to host proxy
                return false;
            }
        }
        String safeAction = action != null ? action : "";
        String safeCompCls = compCls != null ? compCls : "";
        boolean isGmsPkg = "com.google.android.gms".equals(pkg) || "com.google.android.gms".equals(compPkg);
        boolean isGmsAction = safeAction.startsWith("com.google.android.gms.auth")
                || safeAction.startsWith("com.google.android.gms.signin")
                || safeAction.startsWith("com.google.android.gms.common.account");
        if (!isGmsPkg && !isGmsAction) {
            return false;
        }
        String lowerAction = safeAction.toLowerCase();
        String lowerCls = safeCompCls.toLowerCase();
        return isGmsAction
                || lowerAction.contains("sign_in")
                || lowerAction.contains("signin")
                || lowerAction.contains("auth")
                || lowerAction.contains("account")
                || lowerAction.contains("credential")
                || lowerCls.contains("signin")
                || lowerCls.contains("auth")
                || lowerCls.contains("account")
                || lowerCls.contains("credential")
                || lowerCls.contains("token");
    }

    public static boolean isSpecialPermissionSettingsIntent(Intent intent) {
        if (intent == null || intent.getAction() == null) return false;
        String action = intent.getAction();
        return Settings.ACTION_MANAGE_OVERLAY_PERMISSION.equals(action)
                || Settings.ACTION_MANAGE_WRITE_SETTINGS.equals(action)
                || "android.settings.REQUEST_SCHEDULE_EXACT_ALARM".equals(action)
                || Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION.equals(action)
                || Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION.equals(action)
                || Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS.equals(action)
                || Settings.ACTION_APP_NOTIFICATION_SETTINGS.equals(action)
                || Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(action);
    }

    public static Intent rewriteSpecialSettingsIntentForHost(Context hostContext, Intent cloneIntent) {
        Intent copy = new Intent(cloneIntent);
        String action = copy.getAction();
        String pkgUri = "package:" + hostContext.getPackageName();
        if (Settings.ACTION_APP_NOTIFICATION_SETTINGS.equals(action)) {
            copy.putExtra("android.provider.extra.APP_PACKAGE", hostContext.getPackageName());
            copy.putExtra("app_package", hostContext.getPackageName());
        } else if (!Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION.equals(action)) {
            copy.setData(Uri.parse(pkgUri));
        }
        return copy;
    }

    public static String friendlyPermissionName(String perm) {
        if (perm == null) return "";
        if (Manifest.permission.SYSTEM_ALERT_WINDOW.equals(perm)) return "Display over other apps";
        if (Manifest.permission.WRITE_SETTINGS.equals(perm)) return "Modify system settings";
        if (PERM_SCHEDULE_EXACT_ALARM.equals(perm)) return "Schedule exact alarms";
        if (PERM_MANAGE_EXTERNAL_STORAGE.equals(perm)) return "All files access";
        if (PERM_REQUEST_IGNORE_BATTERY.equals(perm)) return "Unrestricted battery";
        if (PERM_POST_NOTIFICATIONS.equals(perm)) return "Notifications";
        int dot = perm.lastIndexOf('.');
        String shortName = dot >= 0 ? perm.substring(dot + 1) : perm;
        return shortName.replace('_', ' ');
    }

    public static void requestPermissionsFromClone(
            Activity cloneActivity,
            String cloneId,
            String resultWho,
            String[] permissions,
            int requestCode) {
        if (cloneActivity == null || permissions == null || permissions.length == 0) return;
        VirtualAppRepository repo = VirtualAppRepository.getInstance(cloneActivity);
        VirtualAppInfo freshInfo = repo.getCloneById(cloneId);
        String clonePkg = freshInfo != null ? freshInfo.packageName : "";
        int slot = freshInfo != null ? freshInfo.processSlot : -1;

        Set<String> toPromptSet = new LinkedHashSet<>();
        int[] immediateResults = new int[permissions.length];

        for (int i = 0; i < permissions.length; i++) {
            String p = permissions[i];
            if (p == null) {
                immediateResults[i] = PackageManager.PERMISSION_DENIED;
                continue;
            }
            if (!isPermissionSwitchAllowed(freshInfo, p)) {
                immediateResults[i] = PackageManager.PERMISSION_DENIED;
            } else if (checkClonePermission(cloneActivity, freshInfo, p) == PackageManager.PERMISSION_GRANTED) {
                immediateResults[i] = PackageManager.PERMISSION_GRANTED;
            } else if (freshInfo != null && freshInfo.askedPermissions.contains(p)) {
                immediateResults[i] = PackageManager.PERMISSION_DENIED;
            } else {
                immediateResults[i] = PackageManager.PERMISSION_DENIED;
                for (String peer : getPermissionGroupRuntimePeers(p)) {
                    if (isPermissionSwitchAllowed(freshInfo, peer)
                            && checkClonePermission(cloneActivity, freshInfo, peer) != PackageManager.PERMISSION_GRANTED) {
                        toPromptSet.add(peer);
                    }
                }
            }
        }

        if (toPromptSet.isEmpty()) {
            SandboxLog.i(TAG, "Permissions immediate result clone=" + clonePkg + " slot=:p" + slot
                    + " req=" + requestCode + " perms=" + Arrays.toString(permissions)
                    + " grants=" + Arrays.toString(immediateResults));
            dispatchPermissionsResult(cloneActivity, resultWho, requestCode, permissions, immediateResults);
            return;
        }

        List<String> toPrompt = new ArrayList<>(toPromptSet);
        ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                String[] respPerms = resultData != null
                        ? resultData.getStringArray(PermissionProxyActivity.EXTRA_PERMISSIONS)
                        : permissions;
                int[] respGrants = resultData != null
                        ? resultData.getIntArray(PermissionProxyActivity.EXTRA_GRANT_RESULTS)
                        : immediateResults;
                String[] newlyAsked = resultData != null
                        ? resultData.getStringArray(PermissionProxyActivity.EXTRA_NEWLY_ASKED)
                        : null;
                if (respPerms == null) respPerms = permissions;
                if (respGrants == null) respGrants = immediateResults;

                VirtualAppRepository r = VirtualAppRepository.getInstance(cloneActivity);
                VirtualAppInfo info = r.getCloneById(cloneId);
                if (info != null) {
                    if (newlyAsked != null) {
                        for (String a : newlyAsked) {
                            if (a != null) info.askedPermissions.add(a);
                        }
                    }
                    for (String p : toPrompt) {
                        if (p != null) info.askedPermissions.add(p);
                    }
                    r.updateClone(info);
                }

                Map<String, Integer> respMap = new LinkedHashMap<>();
                for (int i = 0; i < respPerms.length && i < respGrants.length; i++) {
                    if (respPerms[i] != null) {
                        respMap.put(respPerms[i], respGrants[i]);
                    }
                }
                int[] finalResults = new int[permissions.length];
                for (int i = 0; i < permissions.length; i++) {
                    String p = permissions[i];
                    if (p == null || !isPermissionSwitchAllowed(info, p)) {
                        finalResults[i] = PackageManager.PERMISSION_DENIED;
                    } else if (checkClonePermission(cloneActivity, info, p) == PackageManager.PERMISSION_GRANTED) {
                        finalResults[i] = PackageManager.PERMISSION_GRANTED;
                    } else if (respMap.containsKey(p)) {
                        finalResults[i] = respMap.get(p);
                    } else {
                        finalResults[i] = PackageManager.PERMISSION_DENIED;
                    }
                }
                SandboxLog.i(TAG, "Permissions dialog result clone=" + clonePkg + " slot=:p" + slot
                        + " req=" + requestCode + " perms=" + Arrays.toString(permissions)
                        + " grants=" + Arrays.toString(finalResults));
                dispatchPermissionsResult(cloneActivity, resultWho, requestCode, permissions, finalResults);
            }
        };

        Intent proxy = new Intent(cloneActivity, PermissionProxyActivity.class);
        proxy.putExtra(PermissionProxyActivity.EXTRA_MODE, PermissionProxyActivity.MODE_PERMISSIONS);
        proxy.putExtra(PermissionProxyActivity.EXTRA_PERMISSIONS, toPrompt.toArray(new String[0]));
        if (freshInfo != null) {
            proxy.putExtra(PermissionProxyActivity.EXTRA_ASKED_BEFORE,
                    freshInfo.askedPermissions.toArray(new String[0]));
        }
        proxy.putExtra(PermissionProxyActivity.EXTRA_ALLOW_SETTINGS_REDIRECT, false);
        proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_ID, cloneId);
        proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_PKG, clonePkg);
        proxy.putExtra(PermissionProxyActivity.EXTRA_SLOT, slot);
        proxy.putExtra(PermissionProxyActivity.EXTRA_RESULT_RECEIVER, receiver);
        proxy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        cloneActivity.startActivity(proxy);
    }

    public static void forwardProxyActivityResult(
            Activity cloneActivity,
            String cloneId,
            String mode,
            String resultWho,
            Intent targetIntent,
            int requestCode) {
        if (cloneActivity == null || targetIntent == null) return;
        VirtualAppInfo info = VirtualAppRepository.getInstance(cloneActivity).getCloneById(cloneId);
        String clonePkg = info != null ? info.packageName : "";
        int slot = info != null ? info.processSlot : -1;

        ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                Intent data = resultData != null
                        ? resultData.getParcelable(PermissionProxyActivity.EXTRA_RESULT_INTENT)
                        : null;
                if (data != null && resultCode == Activity.RESULT_OK) {
                    data.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    takePersistableUriPermissionsIfOffered(cloneActivity, data, cloneId, clonePkg, slot);
                }
                SandboxLog.i(TAG, "ProxyActivityResult mode=" + mode + " clone=" + clonePkg
                        + " slot=:p" + slot + " req=" + requestCode + " res=" + resultCode);
                if (requestCode >= 0) {
                    dispatchActivityResultToClone(cloneActivity, resultWho, requestCode, resultCode, data);
                }
            }
        };

        Intent proxy = new Intent(cloneActivity, PermissionProxyActivity.class);
        proxy.putExtra(PermissionProxyActivity.EXTRA_MODE, mode);
        proxy.putExtra(PermissionProxyActivity.EXTRA_TARGET_INTENT, targetIntent);
        proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_ID, cloneId);
        proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_PKG, clonePkg);
        proxy.putExtra(PermissionProxyActivity.EXTRA_SLOT, slot);
        proxy.putExtra(PermissionProxyActivity.EXTRA_RESULT_RECEIVER, receiver);
        proxy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        cloneActivity.startActivity(proxy);
    }

    public static void requestPermissionsForBrowser(
            Activity browserActivity,
            String cloneId,
            String[] permissions,
            PermissionCallback callback) {
        VirtualAppRepository repo = VirtualAppRepository.getInstance(browserActivity);
        VirtualAppInfo info = repo.getCloneById(cloneId);
        List<String> needed = new ArrayList<>();
        for (String p : permissions) {
            if (!isPermissionSwitchAllowed(info, p)) {
                if (callback != null) callback.onResult(false);
                return;
            }
            if (checkClonePermission(browserActivity, info, p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p);
            }
        }
        if (needed.isEmpty()) {
            if (callback != null) callback.onResult(true);
            return;
        }
        ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                int[] grants = resultData != null
                        ? resultData.getIntArray(PermissionProxyActivity.EXTRA_GRANT_RESULTS)
                        : null;
                boolean allOk = grants != null && grants.length > 0;
                if (allOk) {
                    for (int g : grants) {
                        if (g != PackageManager.PERMISSION_GRANTED) {
                            allOk = false;
                            break;
                        }
                    }
                }
                if (callback != null) callback.onResult(allOk);
            }
        };
        Intent proxy = new Intent(browserActivity, PermissionProxyActivity.class);
        proxy.putExtra(PermissionProxyActivity.EXTRA_MODE, PermissionProxyActivity.MODE_PERMISSIONS);
        proxy.putExtra(PermissionProxyActivity.EXTRA_PERMISSIONS, needed.toArray(new String[0]));
        proxy.putExtra(PermissionProxyActivity.EXTRA_ALLOW_SETTINGS_REDIRECT, false);
        if (info != null) {
            proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_ID, info.cloneId);
            proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_PKG, info.packageName);
            proxy.putExtra(PermissionProxyActivity.EXTRA_SLOT, info.processSlot);
            proxy.putExtra(PermissionProxyActivity.EXTRA_ASKED_BEFORE,
                    info.askedPermissions.toArray(new String[0]));
        }
        proxy.putExtra(PermissionProxyActivity.EXTRA_RESULT_RECEIVER, receiver);
        proxy.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        browserActivity.startActivity(proxy);
    }

    public interface PermissionCallback {
        void onResult(boolean granted);
    }

    private static void dispatchPermissionsResult(
            Activity activity,
            String resultWho,
            int requestCode,
            String[] permissions,
            int[] grantResults) {
        Intent data = new Intent();
        data.putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", permissions);
        data.putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", grantResults);
        String who = (resultWho != null && !resultWho.isEmpty())
                ? resultWho : "@android:requestPermissions:";
        if (!tryInvokeDispatchActivityResult(activity, who, requestCode, Activity.RESULT_OK, data)) {
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing()) {
                    activity.onRequestPermissionsResult(requestCode, permissions, grantResults);
                }
            });
        }
    }

    public static String normalizeResultWho(String resultWho) {
        if (resultWho == null || resultWho.isEmpty() || "@android:result:".equals(resultWho)) {
            return null;
        }
        return resultWho;
    }

    public static void dispatchActivityResultToClone(
            Activity activity,
            String resultWho,
            int requestCode,
            int resultCode,
            Intent data) {
        if (activity == null) return;
        String normalizedWho = normalizeResultWho(resultWho);
        if (data != null && activity.getClassLoader() != null) {
            data.setExtrasClassLoader(activity.getClassLoader());
        }
        if (!tryInvokeDispatchActivityResult(activity, normalizedWho, requestCode, resultCode, data)) {
            activity.runOnUiThread(() -> {
                if (activity.isFinishing()) return;
                try {
                    Method m = ReflectHelper.findMethod(
                            activity.getClass(), "onActivityResult", int.class, int.class, Intent.class);
                    if (m != null) {
                        m.invoke(activity, requestCode, resultCode, data);
                    }
                } catch (Throwable t) {
                    SandboxLog.w(TAG, "Fallback onActivityResult failed: " + t.getMessage());
                }
            });
        }
    }

    private static boolean tryInvokeDispatchActivityResult(
            Activity activity,
            String who,
            int requestCode,
            int resultCode,
            Intent data) {
        final String effectiveWho = "@android:result:".equals(who) ? null : who;
        Method m5 = ReflectHelper.findMethod(
                Activity.class, "dispatchActivityResult",
                String.class, int.class, int.class, Intent.class, String.class);
        Method m4 = ReflectHelper.findMethod(
                Activity.class, "dispatchActivityResult",
                String.class, int.class, int.class, Intent.class);
        if (m5 == null && m4 == null) {
            return false;
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing()) return;
            try {
                if (data != null && activity.getClassLoader() != null) {
                    data.setExtrasClassLoader(activity.getClassLoader());
                }
                if (m5 != null) {
                    m5.invoke(activity, effectiveWho, requestCode, resultCode, data, "CLONESPACE_RESULT");
                } else {
                    m4.invoke(activity, effectiveWho, requestCode, resultCode, data);
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "dispatchActivityResult invoke failed: " + t.getMessage());
            }
        });
        return true;
    }
}
