package com.example.clonespace.perm;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.ResultReceiver;
import android.provider.Settings;
import android.widget.Toast;

import com.example.R;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.log.SandboxLog;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Translucent host Activity executing real system permission dialogs, sequential Free Fire
 * pre-launch permissions (storage/all-files -> location -> microphone), sequential
 * foreground->background location flows, special permission settings, external system/picker
 * Activity launches with startActivityForResult safety, and 2-step GMS auth.
 */
public final class PermissionProxyActivity extends Activity {
    private static final String TAG = "PermProxyActivity";

    public static final String EXTRA_MODE = "clonespace_mode";
    public static final String MODE_PERMISSIONS = "permissions";
    public static final String MODE_SPECIAL_SETTINGS = "special_settings";
    public static final String MODE_FREEFIRE_PRELAUNCH = "freefire_prelaunch";
    public static final String MODE_GMS_AUTH = "gms_auth";
    public static final String MODE_EXTERNAL_ACTIVITY = "external_activity";

    public static final String EXTRA_PERMISSIONS = "clonespace_perms";
    public static final String EXTRA_ASKED_BEFORE = "clonespace_asked_before";
    public static final String EXTRA_ALLOW_SETTINGS_REDIRECT = "clonespace_allow_settings_redirect";
    public static final String EXTRA_GRANT_RESULTS = "clonespace_grants";
    public static final String EXTRA_NEWLY_ASKED = "clonespace_newly_asked";
    public static final String EXTRA_RESULT_RECEIVER = "clonespace_receiver";
    public static final String EXTRA_TARGET_INTENT = "clonespace_target_intent";
    public static final String EXTRA_RESULT_INTENT = "clonespace_result_intent";
    public static final String EXTRA_CLONE_ID = "clonespace_clone_id";
    public static final String EXTRA_CLONE_PKG = "clonespace_clone_pkg";
    public static final String EXTRA_SLOT = "clonespace_slot";

    private static final String BG_LOC = "android.permission.ACCESS_BACKGROUND_LOCATION";
    private static final int REQ_FG_PERMS = 7701;
    private static final int REQ_BG_LOC = 7702;
    private static final int REQ_SETTINGS = 7703;
    private static final int REQ_GMS_STEP2 = 7706;
    private static final int REQ_EXTERNAL_ACTIVITY = 7707;

    private static final int REQ_FF_ALL_FILES = 7801;
    private static final int REQ_FF_STORAGE_PERMS = 7802;
    private static final int REQ_FF_LOCATION = 7803;
    private static final int REQ_FF_MIC = 7804;

    private ResultReceiver receiver;
    private String mode;
    private String cloneId = "";
    private String clonePkg = "";
    private int slot = -1;
    private String[] requestedPerms;
    private Set<String> askedBefore = new HashSet<>();
    private boolean allowSettingsRedirect = false;
    private final List<String> newlyAsked = new ArrayList<>();
    private final Map<String, Integer> collectedGrants = new LinkedHashMap<>();
    private boolean pendingBgLocation = false;
    private boolean freeFireLaunched = false;

    private Intent gmsTargetIntent;
    private boolean gmsFinished = false;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        if (intent == null) {
            finish();
            return;
        }
        mode = intent.getStringExtra(EXTRA_MODE);
        if (mode == null) mode = MODE_PERMISSIONS;
        receiver = intent.getParcelableExtra(EXTRA_RESULT_RECEIVER);
        cloneId = intent.getStringExtra(EXTRA_CLONE_ID);
        if (cloneId == null) cloneId = "";
        clonePkg = intent.getStringExtra(EXTRA_CLONE_PKG);
        if (clonePkg == null) clonePkg = "";
        slot = intent.getIntExtra(EXTRA_SLOT, -1);
        allowSettingsRedirect = intent.getBooleanExtra(EXTRA_ALLOW_SETTINGS_REDIRECT, false);

        if (MODE_FREEFIRE_PRELAUNCH.equals(mode)) {
            startFreeFireStep1AllFilesOrStorage();
            return;
        }
        if (MODE_GMS_AUTH.equals(mode)) {
            gmsTargetIntent = intent.getParcelableExtra(EXTRA_TARGET_INTENT);
            launchGmsStep2OriginalIntent();
            return;
        }
        if (MODE_SPECIAL_SETTINGS.equals(mode)) {
            startSpecialSettings(intent.getParcelableExtra(EXTRA_TARGET_INTENT));
            return;
        }
        if (MODE_EXTERNAL_ACTIVITY.equals(mode)) {
            startExternalActivitySafely(intent.getParcelableExtra(EXTRA_TARGET_INTENT));
            return;
        }

        requestedPerms = intent.getStringArrayExtra(EXTRA_PERMISSIONS);
        String[] prevAsked = intent.getStringArrayExtra(EXTRA_ASKED_BEFORE);
        if (prevAsked != null) {
            askedBefore.addAll(Arrays.asList(prevAsked));
        }

        if (requestedPerms == null || requestedPerms.length == 0) {
            deliverPermissionsAndFinish(new String[0], new int[0]);
            return;
        }

        startPermissionFlow();
    }

    // ==================== External System Activity / Picker Proxy ====================
    private void startExternalActivitySafely(Intent rawTarget) {
        if (rawTarget == null) {
            deliverActivityResultAndFinish(RESULT_CANCELED, null);
            return;
        }
        Intent sanitized = VirtualPermissionManager.sanitizePickerIntent(rawTarget, clonePkg);
        Intent contentSafe = VirtualPermissionManager.rewriteFileUrisToContent(this, sanitized, clonePkg);
        Intent launchIntent = VirtualPermissionManager.stripNewTaskFlagsForResult(contentSafe);
        if (launchIntent == null) {
            deliverActivityResultAndFinish(RESULT_CANCELED, null);
            return;
        }
        SafStorageHelper.ensureInitialUriDirExists(this, launchIntent, clonePkg);
        try {
            SandboxLog.i(TAG, "Launching external Activity action=" + launchIntent.getAction()
                    + " pkg=" + launchIntent.getPackage() + " clone=" + clonePkg + " slot=:p" + slot);
            startActivityForResult(launchIntent, REQ_EXTERNAL_ACTIVITY);
            return;
        } catch (ActivityNotFoundException | SecurityException firstErr) {
            SandboxLog.w(TAG, "Primary external launch failed (" + firstErr.getClass().getSimpleName()
                    + "), trying stripped fallback: " + firstErr.getMessage());
        }

        // Fallback 1: strip explicit component/package while preserving action/type/data/extras
        if ((launchIntent.getComponent() != null || launchIntent.getPackage() != null)
                && !VirtualPermissionManager.targetsPackage(launchIntent, clonePkg)) {
            Intent stripped = new Intent(launchIntent);
            stripped.setComponent(null);
            stripped.setPackage(null);
            try {
                startActivityForResult(stripped, REQ_EXTERNAL_ACTIVITY);
                return;
            } catch (ActivityNotFoundException | SecurityException secondErr) {
                SandboxLog.w(TAG, "Stripped external launch failed: " + secondErr.getMessage());
            }
        }

        // Fallback 2: unwrap ACTION_CHOOSER if inner target can resolve directly
        if (Intent.ACTION_CHOOSER.equals(launchIntent.getAction())) {
            Parcelable inner = launchIntent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (inner instanceof Intent) {
                Intent unwrapped = VirtualPermissionManager.stripNewTaskFlagsForResult(
                        VirtualPermissionManager.rewriteFileUrisToContent(
                                this, VirtualPermissionManager.sanitizePickerIntent((Intent) inner, clonePkg), clonePkg));
                if (unwrapped != null && !VirtualPermissionManager.targetsPackage(unwrapped, clonePkg)) {
                    unwrapped.setComponent(null);
                    unwrapped.setPackage(null);
                    try {
                        startActivityForResult(unwrapped, REQ_EXTERNAL_ACTIVITY);
                        return;
                    } catch (Throwable thirdErr) {
                        SandboxLog.w(TAG, "Unwrapped chooser launch failed: " + thirdErr.getMessage());
                    }
                }
            }
        }

        // Fallback 3: broad GET_CONTENT / stripped INITIAL_URI fallback
        Intent broadFallback = VirtualPermissionManager.buildPickerFallbackIntent(launchIntent);
        if (broadFallback != null && !VirtualPermissionManager.targetsPackage(broadFallback, clonePkg)) {
            try {
                startActivityForResult(broadFallback, REQ_EXTERNAL_ACTIVITY);
                return;
            } catch (Throwable fourthErr) {
                SandboxLog.w(TAG, "Broad picker fallback failed: " + fourthErr.getMessage());
            }
        }

        deliverActivityResultAndFinish(RESULT_CANCELED, null);
    }

    // ==================== Direct Google / GMS Sign-In ====================
    private void launchGmsStep2OriginalIntent() {
        if (gmsTargetIntent == null) {
            deliverActivityResultAndFinish(RESULT_CANCELED, null);
            return;
        }
        try {
            SandboxLog.i(TAG, "GMS Auth: launching GMS intent action="
                    + gmsTargetIntent.getAction() + " clone=" + clonePkg + " slot=:p" + slot);
            startActivityForResult(VirtualPermissionManager.stripNewTaskFlagsForResult(gmsTargetIntent), REQ_GMS_STEP2);
        } catch (Throwable t) {
            gmsFinished = true;
            SandboxLog.diagFailure("GMS_AUTH", "PermissionProxy.gmsStep2",
                    "Failed launching GMS intent clone=" + clonePkg, t);
            Intent failed = new Intent();
            failed.putExtra("errorCode", 12500);
            failed.putExtra("statusCode", 12500);
            deliverActivityResultAndFinish(RESULT_CANCELED, failed);
        }
    }

    private void handleGmsStep2Result(int resultCode, Intent data) {
        if (gmsFinished) return;
        gmsFinished = true;

        int detectedStatus = extractGmsStatusCode(data);
        if (detectedStatus == 12501 || (resultCode == RESULT_CANCELED && detectedStatus == -1)) {
            SandboxLog.i(TAG, "GMS sign-in canceled by user clone=" + clonePkg + " slot=:p" + slot
                    + " resultCode=" + resultCode + " gmsStatus=" + detectedStatus);
            deliverActivityResultAndFinish(RESULT_CANCELED, data);
            return;
        }
        if (resultCode != RESULT_OK || detectedStatus == 10 || detectedStatus == 12500) {
            SandboxLog.diagFailure("GMS_AUTH", "PermissionProxy.gmsStep2Result",
                    "GMS auth failed clone=" + clonePkg + " slot=:p" + slot
                            + " resultCode=" + resultCode + " gmsStatus=" + detectedStatus, null);
            deliverActivityResultAndFinish(RESULT_CANCELED, data);
            return;
        }
        SandboxLog.i(TAG, "GMS Auth Step 2 succeeded clone=" + clonePkg + " slot=:p" + slot);
        deliverActivityResultAndFinish(resultCode, data);
    }

    private static int extractGmsStatusCode(Intent data) {
        if (data == null || data.getExtras() == null) return -1;
        Bundle extras = data.getExtras();
        if (extras.containsKey("statusCode")) {
            return extras.getInt("statusCode", -1);
        }
        if (extras.containsKey("errorCode")) {
            return extras.getInt("errorCode", -1);
        }
        try {
            Object signInStatus = extras.get("googleSignInStatus");
            if (signInStatus != null) {
                Method getCode = signInStatus.getClass().getMethod("getStatusCode");
                Object res = getCode.invoke(signInStatus);
                if (res instanceof Integer) {
                    return (Integer) res;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    // ==================== Free Fire First-Launch Sequence ====================
    private void startFreeFireStep1AllFilesOrStorage() {
        SandboxLog.i(TAG, "Starting Free Fire first-launch permission sequence for " + clonePkg);
        // Keep Android 11+ Scoped Storage intact so Free Fire's Guest button naturally invokes DocumentsUI
        startFreeFireStep1bStorageRuntime();
    }

    private void startFreeFireStep1bStorageRuntime() {
        List<String> storagePerms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            addIfUngranted(storagePerms, VirtualPermissionManager.PERM_READ_MEDIA_IMAGES);
            addIfUngranted(storagePerms, VirtualPermissionManager.PERM_READ_MEDIA_VIDEO);
            addIfUngranted(storagePerms, VirtualPermissionManager.PERM_READ_MEDIA_AUDIO);
        } else {
            addIfUngranted(storagePerms, Manifest.permission.READ_EXTERNAL_STORAGE);
            addIfUngranted(storagePerms, Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (!storagePerms.isEmpty()) {
            recordPromptedInRepo(storagePerms);
            requestPermissions(storagePerms.toArray(new String[0]), REQ_FF_STORAGE_PERMS);
        } else {
            startFreeFireStep2Location();
        }
    }

    private void startFreeFireStep2Location() {
        List<String> locPerms = new ArrayList<>();
        addIfUngranted(locPerms, Manifest.permission.ACCESS_FINE_LOCATION);
        addIfUngranted(locPerms, Manifest.permission.ACCESS_COARSE_LOCATION);
        if (!locPerms.isEmpty()) {
            recordPromptedInRepo(locPerms);
            requestPermissions(locPerms.toArray(new String[0]), REQ_FF_LOCATION);
        } else {
            startFreeFireStep3Microphone();
        }
    }

    private void startFreeFireStep3Microphone() {
        List<String> micPerms = new ArrayList<>();
        addIfUngranted(micPerms, Manifest.permission.RECORD_AUDIO);
        if (!micPerms.isEmpty()) {
            recordPromptedInRepo(micPerms);
            requestPermissions(micPerms.toArray(new String[0]), REQ_FF_MIC);
        } else {
            finishFreeFireSequenceAndLaunch();
        }
    }

    private void addIfUngranted(List<String> list, String perm) {
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            list.add(perm);
        }
    }

    private void recordPromptedInRepo(List<String> perms) {
        if (cloneId.isEmpty() || perms.isEmpty()) return;
        VirtualAppRepository repo = VirtualAppRepository.getInstance(this);
        VirtualAppInfo info = repo.getCloneById(cloneId);
        if (info != null) {
            info.askedPermissions.addAll(perms);
            repo.updateClone(info);
        }
    }

    private void finishFreeFireSequenceAndLaunch() {
        if (freeFireLaunched) return;
        freeFireLaunched = true;
        SandboxLog.i(TAG, "Finished Free Fire pre-launch permission sequence for " + clonePkg);
        VirtualLauncher.launchAfterPrelaunch(this, cloneId);
        finish();
        overridePendingTransition(0, 0);
    }

    // ==================== Special Settings ====================
    private void startSpecialSettings(Intent settingsIntent) {
        if (settingsIntent == null) {
            deliverActivityResultAndFinish(RESULT_CANCELED, null);
            return;
        }
        try {
            SandboxLog.i(TAG, "Launching special permission settings action=" + settingsIntent.getAction()
                    + " clone=" + clonePkg + " slot=:p" + slot);
            startActivityForResult(VirtualPermissionManager.stripNewTaskFlagsForResult(settingsIntent), REQ_SETTINGS);
        } catch (Throwable t) {
            SandboxLog.e(TAG, "Special settings launch failed, falling back to app details", t);
            openHostAppDetailsSettings();
        }
    }

    // ==================== Runtime Permissions Flow ====================
    private void startPermissionFlow() {
        List<String> fgBatch = new ArrayList<>();
        boolean wantsBgLoc = false;

        for (String p : requestedPerms) {
            if (p == null) continue;
            if (BG_LOC.equals(p)) {
                wantsBgLoc = true;
            } else if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) {
                collectedGrants.put(p, PackageManager.PERMISSION_GRANTED);
            } else {
                fgBatch.add(p);
            }
        }
        pendingBgLocation = wantsBgLoc;

        if (!fgBatch.isEmpty()) {
            if (allowSettingsRedirect && areAllPermanentlyDenied(fgBatch)) {
                SandboxLog.i(TAG, "Permanently denied permission(s) for " + clonePkg
                        + " slot=:p" + slot + " -> opening host Settings");
                Toast.makeText(this, R.string.perm_settings_redirect, Toast.LENGTH_SHORT).show();
                openHostAppDetailsSettings();
                return;
            }
            for (String p : fgBatch) {
                if (!askedBefore.contains(p)) {
                    newlyAsked.add(p);
                }
            }
            try {
                requestPermissions(fgBatch.toArray(new String[0]), REQ_FG_PERMS);
            } catch (Throwable t) {
                SandboxLog.e(TAG, "requestPermissions failed", t);
                finishWithCurrentHostState();
            }
            return;
        }

        if (pendingBgLocation) {
            handleBackgroundLocationStep();
        } else {
            finishWithCurrentHostState();
        }
    }

    private boolean areAllPermanentlyDenied(List<String> perms) {
        if (perms.isEmpty()) return false;
        for (String p : perms) {
            if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) return false;
            if (!askedBefore.contains(p) || shouldShowRequestPermissionRationale(p)) {
                return false;
            }
        }
        return true;
    }

    private void handleBackgroundLocationStep() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            boolean fgGranted = isForegroundLocationGranted();
            collectedGrants.put(BG_LOC, fgGranted ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED);
            finishWithCurrentHostState();
            return;
        }
        if (checkSelfPermission(BG_LOC) == PackageManager.PERMISSION_GRANTED) {
            collectedGrants.put(BG_LOC, PackageManager.PERMISSION_GRANTED);
            finishWithCurrentHostState();
            return;
        }
        if (!isForegroundLocationGranted()) {
            collectedGrants.put(BG_LOC, PackageManager.PERMISSION_DENIED);
            finishWithCurrentHostState();
            return;
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            if (!askedBefore.contains(BG_LOC) && !newlyAsked.contains(BG_LOC)) {
                newlyAsked.add(BG_LOC);
            }
            SandboxLog.i(TAG, "Android 10 separate background location request clone=" + clonePkg + " slot=:p" + slot);
            requestPermissions(new String[]{BG_LOC}, REQ_BG_LOC);
        } else {
            SandboxLog.i(TAG, "Android 11+ background location redirect to host Settings clone=" + clonePkg + " slot=:p" + slot);
            Toast.makeText(this, R.string.perm_settings_redirect, Toast.LENGTH_SHORT).show();
            openHostAppDetailsSettings();
        }
    }

    private boolean isForegroundLocationGranted() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void openHostAppDetailsSettings() {
        try {
            Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            settings.setData(Uri.parse("package:" + getPackageName()));
            startActivityForResult(settings, REQ_SETTINGS);
        } catch (Throwable t) {
            SandboxLog.e(TAG, "Failed opening app details settings", t);
            if (MODE_SPECIAL_SETTINGS.equals(mode)) {
                deliverActivityResultAndFinish(RESULT_CANCELED, null);
            } else {
                finishWithCurrentHostState();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_FF_STORAGE_PERMS) {
            startFreeFireStep2Location();
            return;
        } else if (requestCode == REQ_FF_LOCATION) {
            startFreeFireStep3Microphone();
            return;
        } else if (requestCode == REQ_FF_MIC) {
            finishFreeFireSequenceAndLaunch();
            return;
        }

        if (permissions != null && grantResults != null) {
            for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
                collectedGrants.put(permissions[i], grantResults[i]);
            }
        }
        if (requestCode == REQ_FG_PERMS) {
            if (pendingBgLocation) {
                pendingBgLocation = false;
                handleBackgroundLocationStep();
                return;
            }
            finishWithCurrentHostState();
        } else if (requestCode == REQ_BG_LOC) {
            finishWithCurrentHostState();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_EXTERNAL_ACTIVITY) {
            if (resultCode == RESULT_OK && data != null) {
                data.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                VirtualPermissionManager.takePersistableUriPermissionsIfOffered(this, data, cloneId, clonePkg, slot);
            }
            deliverActivityResultAndFinish(resultCode, data);
            return;
        }
        if (requestCode == REQ_FF_ALL_FILES) {
            startFreeFireStep1bStorageRuntime();
            return;
        }
        if (requestCode == REQ_GMS_STEP2) {
            handleGmsStep2Result(resultCode, data);
            return;
        }
        if (requestCode == REQ_SETTINGS) {
            if (MODE_SPECIAL_SETTINGS.equals(mode)) {
                deliverActivityResultAndFinish(RESULT_OK, data);
            } else {
                if (pendingBgLocation) {
                    pendingBgLocation = false;
                }
                finishWithCurrentHostState();
            }
        }
    }

    private void finishWithCurrentHostState() {
        if (requestedPerms == null) {
            deliverPermissionsAndFinish(new String[0], new int[0]);
            return;
        }
        int[] outGrants = new int[requestedPerms.length];
        for (int i = 0; i < requestedPerms.length; i++) {
            String p = requestedPerms[i];
            if (p == null) {
                outGrants[i] = PackageManager.PERMISSION_DENIED;
                continue;
            }
            if (BG_LOC.equals(p) && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                outGrants[i] = isForegroundLocationGranted()
                        ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
            } else {
                Integer recorded = collectedGrants.get(p);
                int live = checkSelfPermission(p);
                outGrants[i] = (live == PackageManager.PERMISSION_GRANTED)
                        ? PackageManager.PERMISSION_GRANTED
                        : (recorded != null ? recorded : live);
            }
        }
        deliverPermissionsAndFinish(requestedPerms, outGrants);
    }

    private void deliverPermissionsAndFinish(String[] permissions, int[] grantResults) {
        if (receiver != null) {
            Bundle data = new Bundle();
            data.putStringArray(EXTRA_PERMISSIONS, permissions);
            data.putIntArray(EXTRA_GRANT_RESULTS, grantResults);
            data.putStringArray(EXTRA_NEWLY_ASKED, newlyAsked.toArray(new String[0]));
            receiver.send(RESULT_OK, data);
        }
        finish();
        overridePendingTransition(0, 0);
    }

    private void deliverActivityResultAndFinish(int resultCode, Intent resultIntent) {
        if (receiver != null) {
            Bundle data = new Bundle();
            if (resultIntent != null) {
                data.putParcelable(EXTRA_RESULT_INTENT, resultIntent);
            }
            receiver.send(resultCode, data);
        }
        finish();
        overridePendingTransition(0, 0);
    }

    @Override
    protected void onDestroy() {
        if (MODE_FREEFIRE_PRELAUNCH.equals(mode) && !freeFireLaunched && isFinishing()) {
            finishFreeFireSequenceAndLaunch();
        }
        super.onDestroy();
    }
}
