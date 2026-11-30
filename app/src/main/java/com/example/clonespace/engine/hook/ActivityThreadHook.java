package com.example.clonespace.engine.hook;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Handler;
import android.os.Message;

import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hooks ActivityThread.mH Handler.Callback across Android 7-14:
 * - Android 7-8 (API 24-27): LAUNCH_ACTIVITY (100), NEW_INTENT (112), SEND_RESULT (108)
 * - Android 9-14 (API 28-34): EXECUTE_TRANSACTION / ClientTransaction (159), including
 *   LaunchActivityItem, NewIntentItem, and ActivityResultItem
 * - Delivers picker/external ActivityResults cleanly and calls takePersistableUriPermission
 *   whenever offered.
 */
public final class ActivityThreadHook {
    private static final String TAG = "ActivityThreadHook";
    private static final int LAUNCH_ACTIVITY = 100;
    private static final int SEND_RESULT = 108;
    private static final int NEW_INTENT = 112;
    private static final int EXECUTE_TRANSACTION = 159;

    private static volatile boolean installed = false;
    private static volatile String installStatus = "mH hook installed: no (not attempted)";
    private static final AtomicInteger executeTransactionCount = new AtomicInteger(0);
    private static final AtomicInteger launchActivityCount = new AtomicInteger(0);
    private static volatile boolean launchItemFound = false;
    private static volatile String lastLaunchItemReason = "LaunchActivityItem not checked";
    private static volatile String lastSwappedClass = "";
    private static volatile String lastSwapDetail = "stub not swapped";

    private ActivityThreadHook() {}

    public static boolean isInstalled() {
        return installed;
    }

    public static String getInstallStatus() {
        return installStatus;
    }

    public static int getExecuteTransactionCount() {
        return executeTransactionCount.get();
    }

    public static String diagnosePrimarySwapFailure() {
        List<String> failed = new ArrayList<>();
        if (!installed) {
            failed.add("(1) " + installStatus);
        }
        int txCount = executeTransactionCount.get();
        int legacyCount = launchActivityCount.get();
        if (txCount == 0 && legacyCount == 0) {
            failed.add("(2) EXECUTE_TRANSACTION/LAUNCH_ACTIVITY not received (count=0)");
        }
        if (!launchItemFound) {
            failed.add("(3) " + lastLaunchItemReason);
        }
        if (lastSwappedClass == null || lastSwappedClass.isEmpty()) {
            failed.add("(4) " + lastSwapDetail);
        }
        if (!VirtualInstrumentation.hasUsedVirtualLoader()) {
            failed.add("(5) " + VirtualInstrumentation.getNewActivityStatus());
        }
        if (failed.isEmpty()) {
            return "unknown (steps 1-5 passed yet StubActivity still entered)";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < failed.size(); i++) {
            if (i > 0) sb.append("; ");
            sb.append(failed.get(i));
        }
        return sb.toString();
    }

    @SuppressLint("PrivateApi")
    public static void install(Context hostContext) {
        if (installed) {
            SandboxLog.i(TAG, installStatus);
            return;
        }
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object activityThread = obtainActivityThread(activityThreadClass);
            if (activityThread == null) {
                installStatus = "mH hook installed: no (sCurrentActivityThread is null)";
                SandboxLog.diagFailure("HOOK_MH", "ActivityThreadHook", installStatus, null);
                return;
            }

            Field mHField = ReflectHelper.findFieldByType(activityThread.getClass(), Handler.class, "mH");
            if (mHField == null) {
                installStatus = "mH hook installed: no (Handler mH field not found)";
                SandboxLog.diagFailure("HOOK_MH", "ActivityThreadHook", installStatus, null);
                return;
            }
            Handler mH = (Handler) mHField.get(activityThread);
            if (mH == null) {
                installStatus = "mH hook installed: no (ActivityThread.mH instance is null)";
                SandboxLog.diagFailure("HOOK_MH", "ActivityThreadHook", installStatus, null);
                return;
            }

            Field mCallbackField = ReflectHelper.findFieldByType(mH.getClass(), Handler.Callback.class, "mCallback");
            if (mCallbackField == null) {
                installStatus = "mH hook installed: no (Handler.Callback mCallback field not found)";
                SandboxLog.diagFailure("HOOK_MH", "ActivityThreadHook", installStatus, null);
                return;
            }
            Handler.Callback existing = (Handler.Callback) mCallbackField.get(mH);
            if (existing instanceof HCallback) {
                installed = true;
                installStatus = "mH hook installed: yes (already hooked via " + mHField.getName() + ")";
                SandboxLog.i(TAG, installStatus);
                return;
            }

            Context appCtx = hostContext.getApplicationContext();
            mCallbackField.set(mH, new HCallback(appCtx != null ? appCtx : hostContext, existing));
            installed = true;
            installStatus = "mH hook installed: yes (field=" + mHField.getName() + ", callback=" + mCallbackField.getName() + ")";
            SandboxLog.i(TAG, installStatus);
        } catch (Throwable t) {
            installStatus = "mH hook installed: no (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")";
            SandboxLog.diagFailure("HOOK_MH", "ActivityThreadHook", installStatus, t);
        }
    }

    private static Object obtainActivityThread(Class<?> activityThreadClass) {
        try {
            Method current = ReflectHelper.findMethod(activityThreadClass, "currentActivityThread");
            if (current != null) {
                Object at = current.invoke(null);
                if (at != null) return at;
            }
        } catch (Throwable ignored) {
        }
        try {
            Field staticAt = ReflectHelper.findStaticFieldByType(activityThreadClass, activityThreadClass, "sCurrentActivityThread");
            if (staticAt != null) return staticAt.get(null);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final class HCallback implements Handler.Callback {
        private final Context hostContext;
        private final Handler.Callback delegate;

        HCallback(Context hostContext, Handler.Callback delegate) {
            this.hostContext = hostContext;
            this.delegate = delegate;
        }

        @Override
        public boolean handleMessage(Message msg) {
            try {
                if (msg.what == LAUNCH_ACTIVITY && msg.obj != null) {
                    int n = launchActivityCount.incrementAndGet();
                    SandboxLog.i(TAG, "LAUNCH_ACTIVITY received: " + n);
                    handleLaunchActivityRecord(msg.obj);
                } else if (msg.what == SEND_RESULT && msg.obj != null) {
                    handleResultContainer(msg.obj);
                } else if (msg.what == NEW_INTENT && msg.obj != null) {
                    handleLegacyNewIntent(msg.obj);
                } else if (msg.what == EXECUTE_TRANSACTION && msg.obj != null) {
                    int n = executeTransactionCount.incrementAndGet();
                    SandboxLog.i(TAG, "EXECUTE_TRANSACTION received: " + n);
                    handleClientTransaction(msg.obj);
                }
            } catch (Throwable t) {
                String code = VirtualInstrumentation.classifyCode(t);
                SandboxLog.diagFailure(code, "ActivityThreadHook.handleMessage", "what=" + msg.what, t);
            }
            return delegate != null && delegate.handleMessage(msg);
        }

        private void handleResultContainer(Object container) {
            if (container == null) return;
            try {
                for (Field lf : ReflectHelper.findAllFieldsByType(container.getClass(), List.class)) {
                    Object val = lf.get(container);
                    if (val instanceof List) {
                        for (Object elem : (List<?>) val) {
                            processSingleResultInfo(elem);
                        }
                    }
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "handleResultContainer warning: " + t.getMessage());
            }
        }

        private void processSingleResultInfo(Object resultInfo) {
            if (resultInfo == null) return;
            try {
                Field codeField = ReflectHelper.findFieldByNameInHierarchy(resultInfo.getClass(), "mResultCode");
                Field dataField = ReflectHelper.findFieldByType(resultInfo.getClass(), Intent.class, "mData");
                if (codeField == null || dataField == null) return;

                int resultCode = codeField.getInt(resultInfo);
                Intent data = (Intent) dataField.get(resultInfo);

                VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
                String clonePkg = runtime != null ? runtime.getAppInfo().packageName : "";
                int slot = runtime != null ? runtime.getAppInfo().processSlot : -1;

                if (data != null && runtime != null) {
                    data.setExtrasClassLoader(runtime.getClassLoader());
                }
                SandboxLog.logIntentTrace(clonePkg, slot, data, "ActivityThread.ResultInfo", String.valueOf(resultCode));

                String cloneId = (runtime != null && runtime.getAppInfo() != null)
                        ? runtime.getAppInfo().cloneId : null;
                if (resultCode == android.app.Activity.RESULT_OK && data != null) {
                    VirtualPermissionManager.takePersistableUriPermissionsIfOffered(
                            hostContext, data, cloneId, clonePkg, slot);
                }
            } catch (Throwable ignored) {
            }
        }

        private void handleLaunchActivityRecord(Object record) {
            Field intentField = ReflectHelper.findFieldByType(record.getClass(), Intent.class, "intent", "mIntent");
            if (intentField == null) {
                launchItemFound = false;
                lastLaunchItemReason = "LaunchActivityItem found: no (no Intent field on ActivityClientRecord)";
                SandboxLog.i(TAG, lastLaunchItemReason);
                return;
            }
            try {
                launchItemFound = true;
                lastLaunchItemReason = "LaunchActivityItem found: yes (ActivityClientRecord)";
                SandboxLog.i(TAG, lastLaunchItemReason);

                Intent stubIntent = (Intent) intentField.get(record);
                Field infoField = ReflectHelper.findFieldByType(record.getClass(), ActivityInfo.class, "activityInfo", "mInfo");
                ActivityInfo stubInfo = infoField != null ? (ActivityInfo) infoField.get(record) : null;

                Intent swapped = unwrapAndPrepareRuntime(stubIntent, stubInfo);
                if (swapped != null) {
                    intentField.set(record, swapped);
                }
            } catch (Throwable t) {
                lastSwapDetail = "swap error: " + t.getClass().getSimpleName() + ": " + t.getMessage();
                SandboxLog.diagFailure("HOOK_MH", "ActivityThreadHook.handleLaunchActivityRecord", lastSwapDetail, t);
            }
        }

        private void handleLegacyNewIntent(Object newIntentData) {
            try {
                for (Field lf : ReflectHelper.findAllFieldsByType(newIntentData.getClass(), List.class)) {
                    Object val = lf.get(newIntentData);
                    if (val instanceof List) {
                        for (Object elem : (List<?>) val) {
                            if (elem instanceof Intent) {
                                unwrapIntentInPlace((Intent) elem);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "handleLegacyNewIntent warning: " + t.getMessage());
            }
        }

        private void handleClientTransaction(Object transaction) {
            Set<Object> items = new LinkedHashSet<>();
            collectTransactionList(transaction, "getCallbacks", items);
            collectTransactionList(transaction, "getTransactionItems", items);

            try {
                for (Field lf : ReflectHelper.findAllFieldsByType(transaction.getClass(), List.class)) {
                    Object val = lf.get(transaction);
                    if (val instanceof List) {
                        for (Object item : (List<?>) val) {
                            if (item != null) items.add(item);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            boolean foundLaunchInThisTx = false;
            StringBuilder itemNames = new StringBuilder();

            for (Object item : items) {
                if (item == null) continue;
                String itemClassName = item.getClass().getSimpleName();
                if (itemNames.length() > 0) itemNames.append(',');
                itemNames.append(itemClassName);

                if (itemClassName.contains("ActivityResultItem")) {
                    handleResultContainer(item);
                    continue;
                }

                Field intentField = ReflectHelper.findFieldByType(item.getClass(), Intent.class, "mIntent", "intent");
                if (intentField != null) {
                    foundLaunchInThisTx = true;
                    launchItemFound = true;
                    lastLaunchItemReason = "LaunchActivityItem found: yes (" + itemClassName + ")";
                    SandboxLog.i(TAG, lastLaunchItemReason);

                    try {
                        Intent stubIntent = (Intent) intentField.get(item);
                        Field infoField = ReflectHelper.findFieldByType(item.getClass(), ActivityInfo.class, "mInfo", "activityInfo");
                        ActivityInfo stubInfo = infoField != null ? (ActivityInfo) infoField.get(item) : null;
                        Intent swapped = unwrapAndPrepareRuntime(stubIntent, stubInfo);
                        if (swapped != null) {
                            intentField.set(item, swapped);
                        }
                    } catch (Throwable t) {
                        lastSwapDetail = "swap error: " + t.getClass().getSimpleName() + ": " + t.getMessage();
                        SandboxLog.diagFailure("HOOK_MH", "ActivityThreadHook.handleClientTransaction", lastSwapDetail, t);
                    }
                    continue;
                }

                // Handle NewIntentItem: mutate ReferrerIntent elements in place to preserve type
                try {
                    for (Field lf : ReflectHelper.findAllFieldsByType(item.getClass(), List.class)) {
                        Object val = lf.get(item);
                        if (val instanceof List) {
                            for (Object elem : (List<?>) val) {
                                if (elem instanceof Intent) {
                                    unwrapIntentInPlace((Intent) elem);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }

            if (!foundLaunchInThisTx) {
                String summary = "LaunchActivityItem found: no (items=[" + itemNames + "])";
                if (!launchItemFound) {
                    lastLaunchItemReason = summary;
                }
                SandboxLog.i(TAG, summary);
            }
        }

        private void collectTransactionList(Object transaction, String methodName, Set<Object> out) {
            Method m = ReflectHelper.findZeroArgMethodByReturnType(transaction.getClass(), List.class, methodName);
            if (m == null) return;
            try {
                Object val = m.invoke(transaction);
                if (val instanceof List) {
                    for (Object item : (List<?>) val) {
                        if (item != null) out.add(item);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        private Intent unwrapAndPrepareRuntime(Intent stubIntent, ActivityInfo stubInfo) {
            if (stubIntent == null) {
                lastSwapDetail = "stubIntent is null";
                return null;
            }
            if (!stubIntent.hasExtra(StubRouter.EXTRA_CLONE_ID)) {
                VirtualAppRuntime.bindLoadedApkResources(hostContext, false);
                lastSwapDetail = "intent has no CLONE_ID (" + stubIntent.getComponent() + ")";
                return null;
            }
            String stubTarget = stubIntent.getComponent() != null ? stubIntent.getComponent().getClassName() : "";
            if (stubTarget.contains("VirtualBrowserActivity")) {
                VirtualAppRuntime.bindLoadedApkResources(hostContext, false);
                lastSwapDetail = "VirtualBrowserActivity uses host resources";
                return null;
            }
            String cloneId = stubIntent.getStringExtra(StubRouter.EXTRA_CLONE_ID);
            if (cloneId == null || cloneId.isEmpty()) {
                VirtualAppRuntime.bindLoadedApkResources(hostContext, false);
                lastSwapDetail = "CLONE_ID is empty";
                return null;
            }

            if (!VirtualInstrumentation.isInstalled()) {
                VirtualInstrumentation.install(hostContext);
            }

            VirtualInstrumentation.markActivityLifecycleActive();

            int launchNum = stubIntent.getIntExtra(StubRouter.EXTRA_LAUNCH_NUM, -1);
            long tapTimeMs = stubIntent.getLongExtra(StubRouter.EXTRA_TAP_TIME_MS, 0L);

            VirtualAppRuntime runtime;
            try {
                runtime = VirtualAppRuntime.ensureLoaded(hostContext, cloneId, launchNum, tapTimeMs);
            } catch (Throwable t) {
                VirtualAppRuntime.bindLoadedApkResources(hostContext, false);
                String code = VirtualInstrumentation.classifyCode(t);
                String formatted = VirtualInstrumentation.formatErrorLine(code, t);
                lastSwapDetail = "ensureLoaded failed: " + formatted;
                SandboxLog.diagFailureSilent(code, "ActivityThreadHook.unwrapAndPrepareRuntime", "cloneId=" + cloneId, t);
                SandboxLog.recordSandboxCrashMarker(hostContext, cloneId, formatted);
                boolean silentCompat = VirtualInstrumentation.handleCloneFailureOrFallback(
                        hostContext, cloneId, code, formatted, t);
                if (silentCompat) {
                    stubIntent.putExtra(StubRouter.EXTRA_COMPAT_SILENT_RETRY, true);
                } else {
                    stubIntent.putExtra(StubRouter.EXTRA_PENDING_ERROR_CODE, code);
                    stubIntent.putExtra(StubRouter.EXTRA_PENDING_ERROR_DETAIL, formatted);
                }
                return null;
            }

            String stubClassName = stubTarget;
            Intent realIntent = stubIntent.getParcelableExtra(StubRouter.EXTRA_TARGET_INTENT);
            String virtualClass = stubIntent.getStringExtra(StubRouter.EXTRA_VIRTUAL_CLASS);
            if (realIntent == null) {
                realIntent = new Intent(stubIntent);
            }
            if (virtualClass == null || virtualClass.isEmpty()) {
                virtualClass = runtime.getAppInfo().launchActivity;
            }
            if (virtualClass == null || virtualClass.isEmpty()) {
                VirtualAppRuntime.bindLoadedApkResources(hostContext, false);
                lastSwapDetail = "no target virtual Activity class";
                return null;
            }

            ActivityInfo vInfo = runtime.findActivityInfo(virtualClass);
            if (vInfo != null && vInfo.targetActivity != null && !vInfo.targetActivity.isEmpty()) {
                ActivityInfo resolvedTarget = runtime.findActivityInfo(vInfo.targetActivity);
                if (resolvedTarget != null) {
                    vInfo = resolvedTarget;
                }
            }

            VirtualAppRuntime.bindLoadedApkResources(hostContext, true);

            realIntent.setExtrasClassLoader(runtime.getClassLoader());
            realIntent.setComponent(new ComponentName(runtime.getAppInfo().packageName, virtualClass));
            realIntent.putExtra(StubRouter.EXTRA_CLONE_ID, cloneId);
            realIntent.putExtra(StubRouter.EXTRA_VIRTUAL_CLASS, virtualClass);
            if (launchNum > 0) {
                realIntent.putExtra(StubRouter.EXTRA_LAUNCH_NUM, launchNum);
            }
            if (tapTimeMs > 0) {
                realIntent.putExtra(StubRouter.EXTRA_TAP_TIME_MS, tapTimeMs);
            }
            if (!stubClassName.isEmpty()) {
                realIntent.putExtra(StubRouter.EXTRA_STUB_CLASS, stubClassName);
            }
            if (stubInfo != null) {
                stubInfo.name = virtualClass;
                if (vInfo != null) {
                    if (vInfo.theme != 0) {
                        stubInfo.theme = vInfo.theme;
                    } else if (runtime.getCloneApplicationInfo() != null && runtime.getCloneApplicationInfo().theme != 0) {
                        stubInfo.theme = runtime.getCloneApplicationInfo().theme;
                    }
                    stubInfo.configChanges = vInfo.configChanges;
                    stubInfo.flags = vInfo.flags;
                    stubInfo.softInputMode = vInfo.softInputMode;
                    if (vInfo.labelRes != 0) {
                        stubInfo.labelRes = vInfo.labelRes;
                    }
                    if (vInfo.nonLocalizedLabel != null) {
                        stubInfo.nonLocalizedLabel = vInfo.nonLocalizedLabel;
                    }
                } else if (runtime.getCloneApplicationInfo() != null && runtime.getCloneApplicationInfo().theme != 0) {
                    stubInfo.theme = runtime.getCloneApplicationInfo().theme;
                }
            }
            lastSwappedClass = virtualClass;
            lastSwapDetail = "stub swapped to " + virtualClass;
            SandboxLog.i(TAG, "stub swapped to " + virtualClass);
            return realIntent;
        }

        private void unwrapIntentInPlace(Intent stubOrReferrerIntent) {
            if (stubOrReferrerIntent == null || !stubOrReferrerIntent.hasExtra(StubRouter.EXTRA_CLONE_ID)) {
                return;
            }
            String cloneId = stubOrReferrerIntent.getStringExtra(StubRouter.EXTRA_CLONE_ID);
            String virtualClass = stubOrReferrerIntent.getStringExtra(StubRouter.EXTRA_VIRTUAL_CLASS);
            Intent realIntent = stubOrReferrerIntent.getParcelableExtra(StubRouter.EXTRA_TARGET_INTENT);
            if (realIntent == null) return;

            VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
            ClassLoader cl = runtime != null ? runtime.getClassLoader() : hostContext.getClassLoader();
            realIntent.setExtrasClassLoader(cl);
            stubOrReferrerIntent.setAction(realIntent.getAction());
            stubOrReferrerIntent.setDataAndType(realIntent.getData(), realIntent.getType());
            if (realIntent.getComponent() != null) {
                stubOrReferrerIntent.setComponent(realIntent.getComponent());
            } else if (runtime != null && virtualClass != null) {
                stubOrReferrerIntent.setComponent(new ComponentName(runtime.getAppInfo().packageName, virtualClass));
            }
            stubOrReferrerIntent.setFlags(realIntent.getFlags());
            if (stubOrReferrerIntent.getCategories() != null) {
                for (String c : new ArrayList<>(stubOrReferrerIntent.getCategories())) {
                    stubOrReferrerIntent.removeCategory(c);
                }
            }
            if (realIntent.getCategories() != null) {
                for (String c : realIntent.getCategories()) {
                    stubOrReferrerIntent.addCategory(c);
                }
            }
            android.os.Bundle realExtras = realIntent.getExtras();
            stubOrReferrerIntent.replaceExtras(realExtras != null ? new android.os.Bundle(realExtras) : new android.os.Bundle());
            stubOrReferrerIntent.putExtra(StubRouter.EXTRA_CLONE_ID, cloneId);
            if (virtualClass != null) {
                stubOrReferrerIntent.putExtra(StubRouter.EXTRA_VIRTUAL_CLASS, virtualClass);
            }
            stubOrReferrerIntent.setExtrasClassLoader(cl);
        }
    }
}
