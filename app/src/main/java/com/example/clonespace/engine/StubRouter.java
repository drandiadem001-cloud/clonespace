package com.example.clonespace.engine;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.net.Uri;

import com.example.clonespace.browser.VirtualBrowserActivity;
import com.example.clonespace.stub.StubActivity;
import com.example.clonespace.stub.StubService;

/**
 * Maps virtualized intents and process slots (:p0..:p9) to the declared StubActivity,
 * VirtualBrowserActivity, StubService, and StubProvider components inside CloneSpace's manifest.
 */
public final class StubRouter {
    public static final String EXTRA_CLONE_ID = "com.aistudio.clonespace.vbxkrm.CLONE_ID";
    public static final String EXTRA_TARGET_INTENT = "com.aistudio.clonespace.vbxkrm.REAL_TARGET_INTENT";
    public static final String EXTRA_VIRTUAL_CLASS = "com.aistudio.clonespace.vbxkrm.VIRTUAL_CLASS";
    public static final String EXTRA_PENDING_ERROR_CODE = "com.aistudio.clonespace.vbxkrm.PENDING_ERROR_CODE";
    public static final String EXTRA_PENDING_ERROR_DETAIL = "com.aistudio.clonespace.vbxkrm.PENDING_ERROR_DETAIL";
    public static final String EXTRA_BROWSER_URL = "com.aistudio.clonespace.vbxkrm.BROWSER_URL";
    public static final String EXTRA_CLONE_PKG = "com.aistudio.clonespace.vbxkrm.CLONE_PKG";
    public static final String EXTRA_STUB_CLASS = "com.aistudio.clonespace.vbxkrm.STUB_CLASS";
    public static final String EXTRA_LAUNCH_NUM = "com.aistudio.clonespace.vbxkrm.LAUNCH_NUM";
    public static final String EXTRA_TAP_TIME_MS = "com.aistudio.clonespace.vbxkrm.TAP_TIME_MS";
    public static final String EXTRA_PREWARM = "clonespace_prewarm";
    public static final String EXTRA_COMPAT_SILENT_RETRY = "com.aistudio.clonespace.vbxkrm.COMPAT_SILENT_RETRY";
    public static final String EXTRA_CALLER_VIRTUAL_CLASS = "com.aistudio.clonespace.vbxkrm.CALLER_VIRTUAL_CLASS";

    private StubRouter() {}

    public static String buildCloneTaskUriString(String cloneId) {
        String safe = cloneId != null ? VirtualAppRepository.sanitizeId(cloneId) : "default";
        return "clonespace://clone/" + safe;
    }

    public static Uri buildCloneTaskUri(String cloneId) {
        return Uri.parse(buildCloneTaskUriString(cloneId));
    }

    public static Intent wrapActivityIntent(Context hostContext, VirtualAppInfo info, Intent realIntent, ActivityInfo targetInfo) {
        return wrapActivityIntent(hostContext, info, realIntent, targetInfo, null);
    }

    public static Intent wrapActivityIntent(
            Context hostContext,
            VirtualAppInfo info,
            Intent realIntent,
            ActivityInfo targetInfo,
            String explicitStubClassName) {
        return wrapActivityIntent(hostContext, info, realIntent, targetInfo, explicitStubClassName, null);
    }

    public static Intent wrapActivityIntent(
            Context hostContext,
            VirtualAppInfo info,
            Intent realIntent,
            ActivityInfo targetInfo,
            String explicitStubClassName,
            String callerVirtualClass) {
        int slot = Math.max(0, Math.min(9, info.processSlot));
        int launchMode = targetInfo != null ? targetInfo.launchMode : ActivityInfo.LAUNCH_MULTIPLE;
        int orientation = targetInfo != null ? targetInfo.screenOrientation : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        boolean translucent = isTranslucentTheme(targetInfo);

        String stubName = (explicitStubClassName != null && !explicitStubClassName.isEmpty())
                ? explicitStubClassName
                : selectStubActivity(slot, launchMode, orientation, translucent).getName();

        Intent stub = new Intent();
        stub.setComponent(new ComponentName(hostContext.getPackageName(), stubName));
        stub.putExtra(EXTRA_CLONE_ID, info.cloneId);
        stub.putExtra(EXTRA_TARGET_INTENT, realIntent);
        stub.putExtra(EXTRA_STUB_CLASS, stubName);
        if (callerVirtualClass != null && !callerVirtualClass.isEmpty()) {
            stub.putExtra(EXTRA_CALLER_VIRTUAL_CLASS, callerVirtualClass);
        }
        String targetClass = realIntent.getComponent() != null
                ? realIntent.getComponent().getClassName()
                : info.launchActivity;
        stub.putExtra(EXTRA_VIRTUAL_CLASS, targetClass);
        stub.addFlags(realIntent.getFlags());
        return stub;
    }

    public static Intent wrapBrowserIntent(Context hostContext, VirtualAppInfo info, String url) {
        int slot = Math.max(0, Math.min(9, info.processSlot));
        Class<?> browserClass = selectVirtualBrowser(slot);
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(hostContext.getPackageName(), browserClass.getName()));
        intent.putExtra(EXTRA_CLONE_ID, info.cloneId);
        intent.putExtra(EXTRA_CLONE_PKG, info.packageName);
        intent.putExtra(EXTRA_BROWSER_URL, url);
        return intent;
    }

    public static Intent wrapServiceIntent(Context hostContext, VirtualAppInfo info, Intent realIntent) {
        int slot = Math.max(0, Math.min(9, info.processSlot));
        Class<?> stubClass = selectStubService(slot);
        Intent stub = new Intent();
        stub.setComponent(new ComponentName(hostContext.getPackageName(), stubClass.getName()));
        stub.putExtra(EXTRA_CLONE_ID, info.cloneId);
        stub.putExtra(EXTRA_TARGET_INTENT, realIntent);
        if (realIntent.getComponent() != null) {
            stub.putExtra(EXTRA_VIRTUAL_CLASS, realIntent.getComponent().getClassName());
        }
        return stub;
    }

    public static Intent createPrewarmServiceIntent(Context hostContext, VirtualAppInfo info) {
        int slot = Math.max(0, Math.min(9, info.processSlot));
        Class<?> stubClass = selectStubService(slot);
        Intent stub = new Intent();
        stub.setComponent(new ComponentName(hostContext.getPackageName(), stubClass.getName()));
        stub.putExtra(EXTRA_PREWARM, true);
        stub.putExtra(EXTRA_CLONE_ID, info.cloneId);
        return stub;
    }

    public static String getStubProviderAuthority(Context hostContext, int slot) {
        int clamped = Math.max(0, Math.min(9, slot));
        return hostContext.getPackageName() + ".virtual.provider.p" + clamped;
    }

    public static boolean isAlreadyWrappedStubIntent(Context hostContext, Intent intent) {
        if (intent == null) return false;
        ComponentName comp = intent.getComponent();
        if (comp == null || hostContext == null) return false;
        if (!hostContext.getPackageName().equals(comp.getPackageName())) return false;
        return intent.hasExtra(EXTRA_CLONE_ID) || intent.hasExtra(EXTRA_BROWSER_URL);
    }

    public static Intent stripInternalStubExtras(Intent intent) {
        if (intent == null) return null;
        try {
            intent.removeExtra(EXTRA_CLONE_ID);
            intent.removeExtra(EXTRA_TARGET_INTENT);
            intent.removeExtra(EXTRA_VIRTUAL_CLASS);
            intent.removeExtra(EXTRA_PENDING_ERROR_CODE);
            intent.removeExtra(EXTRA_PENDING_ERROR_DETAIL);
            intent.removeExtra(EXTRA_BROWSER_URL);
            intent.removeExtra(EXTRA_CLONE_PKG);
            intent.removeExtra(EXTRA_STUB_CLASS);
            intent.removeExtra(EXTRA_LAUNCH_NUM);
            intent.removeExtra(EXTRA_TAP_TIME_MS);
            intent.removeExtra(EXTRA_PREWARM);
            intent.removeExtra(EXTRA_COMPAT_SILENT_RETRY);
            intent.removeExtra(EXTRA_CALLER_VIRTUAL_CLASS);
        } catch (Throwable ignored) {
        }
        return intent;
    }

    public static boolean isSingleInstanceStub(android.app.Activity activity) {
        if (activity == null) return false;
        ComponentName cn = activity.getComponentName();
        return cn != null && cn.getClassName().contains("SingleInstance");
    }

    private static boolean isTranslucentTheme(ActivityInfo info) {
        if (info == null) return false;
        return (info.flags & 0x00000001) != 0 && info.theme != 0 && String.valueOf(info.name).toLowerCase().contains("translucent");
    }

    public static Class<?> selectVirtualBrowser(int slot) {
        switch (slot) {
            case 0: return VirtualBrowserActivity.P0.class;
            case 1: return VirtualBrowserActivity.P1.class;
            case 2: return VirtualBrowserActivity.P2.class;
            case 3: return VirtualBrowserActivity.P3.class;
            case 4: return VirtualBrowserActivity.P4.class;
            case 5: return VirtualBrowserActivity.P5.class;
            case 6: return VirtualBrowserActivity.P6.class;
            case 7: return VirtualBrowserActivity.P7.class;
            case 8: return VirtualBrowserActivity.P8.class;
            default: return VirtualBrowserActivity.P9.class;
        }
    }

    public static Class<?> selectStubActivity(int slot, int launchMode, int orientation, boolean translucent) {
        if (translucent) {
            switch (slot) {
                case 0: return StubActivity.P0Translucent.class;
                case 1: return StubActivity.P1Translucent.class;
                case 2: return StubActivity.P2Translucent.class;
                case 3: return StubActivity.P3Translucent.class;
                case 4: return StubActivity.P4Translucent.class;
                case 5: return StubActivity.P5Translucent.class;
                case 6: return StubActivity.P6Translucent.class;
                case 7: return StubActivity.P7Translucent.class;
                case 8: return StubActivity.P8Translucent.class;
                default: return StubActivity.P9Translucent.class;
            }
        }
        if (orientation == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                || orientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                || orientation == ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE) {
            switch (slot) {
                case 0: return StubActivity.P0Landscape.class;
                case 1: return StubActivity.P1Landscape.class;
                case 2: return StubActivity.P2Landscape.class;
                case 3: return StubActivity.P3Landscape.class;
                case 4: return StubActivity.P4Landscape.class;
                case 5: return StubActivity.P5Landscape.class;
                case 6: return StubActivity.P6Landscape.class;
                case 7: return StubActivity.P7Landscape.class;
                case 8: return StubActivity.P8Landscape.class;
                default: return StubActivity.P9Landscape.class;
            }
        }
        if (launchMode == ActivityInfo.LAUNCH_SINGLE_TOP) {
            switch (slot) {
                case 0: return StubActivity.P0SingleTop.class;
                case 1: return StubActivity.P1SingleTop.class;
                case 2: return StubActivity.P2SingleTop.class;
                case 3: return StubActivity.P3SingleTop.class;
                case 4: return StubActivity.P4SingleTop.class;
                case 5: return StubActivity.P5SingleTop.class;
                case 6: return StubActivity.P6SingleTop.class;
                case 7: return StubActivity.P7SingleTop.class;
                case 8: return StubActivity.P8SingleTop.class;
                default: return StubActivity.P9SingleTop.class;
            }
        }
        if (launchMode == ActivityInfo.LAUNCH_SINGLE_TASK) {
            switch (slot) {
                case 0: return StubActivity.P0SingleTask.class;
                case 1: return StubActivity.P1SingleTask.class;
                case 2: return StubActivity.P2SingleTask.class;
                case 3: return StubActivity.P3SingleTask.class;
                case 4: return StubActivity.P4SingleTask.class;
                case 5: return StubActivity.P5SingleTask.class;
                case 6: return StubActivity.P6SingleTask.class;
                case 7: return StubActivity.P7SingleTask.class;
                case 8: return StubActivity.P8SingleTask.class;
                default: return StubActivity.P9SingleTask.class;
            }
        }
        if (launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE) {
            switch (slot) {
                case 0: return StubActivity.P0SingleInstance.class;
                case 1: return StubActivity.P1SingleInstance.class;
                case 2: return StubActivity.P2SingleInstance.class;
                case 3: return StubActivity.P3SingleInstance.class;
                case 4: return StubActivity.P4SingleInstance.class;
                case 5: return StubActivity.P5SingleInstance.class;
                case 6: return StubActivity.P6SingleInstance.class;
                case 7: return StubActivity.P7SingleInstance.class;
                case 8: return StubActivity.P8SingleInstance.class;
                default: return StubActivity.P9SingleInstance.class;
            }
        }
        switch (slot) {
            case 0: return StubActivity.P0Standard.class;
            case 1: return StubActivity.P1Standard.class;
            case 2: return StubActivity.P2Standard.class;
            case 3: return StubActivity.P3Standard.class;
            case 4: return StubActivity.P4Standard.class;
            case 5: return StubActivity.P5Standard.class;
            case 6: return StubActivity.P6Standard.class;
            case 7: return StubActivity.P7Standard.class;
            case 8: return StubActivity.P8Standard.class;
            default: return StubActivity.P9Standard.class;
        }
    }

    public static Class<?> selectStubService(int slot) {
        switch (slot) {
            case 0: return StubService.P0.class;
            case 1: return StubService.P1.class;
            case 2: return StubService.P2.class;
            case 3: return StubService.P3.class;
            case 4: return StubService.P4.class;
            case 5: return StubService.P5.class;
            case 6: return StubService.P6.class;
            case 7: return StubService.P7.class;
            case 8: return StubService.P8.class;
            default: return StubService.P9.class;
        }
    }
}
