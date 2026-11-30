package com.example.clonespace.engine.hook;

import android.content.Context;

import com.example.clonespace.compat.HiddenApiBypass;
import com.example.clonespace.log.SandboxLog;

/**
 * Installs all virtualization hooks inside a :p0..:p9 sandbox process, wrapping each hook point
 * separately so one failure never disables the remaining hooks or fallback strategies.
 */
public final class HookManager {
    private static final String TAG = "HookManager";
    private static volatile boolean initialized = false;

    private HookManager() {}

    public static void installSandboxHooks(Context context) {
        if (initialized) return;
        try {
            HiddenApiBypass.bypass();
        } catch (Throwable t) {
            SandboxLog.diagFailure("HIDDEN_API", "HookManager.bypass", "HiddenApiBypass failed", t);
        }
        try {
            ActivityThreadHook.install(context);
        } catch (Throwable t) {
            SandboxLog.diagFailure("HOOK_MH", "HookManager.mH", "ActivityThreadHook failed", t);
        }
        try {
            VirtualInstrumentation.install(context);
        } catch (Throwable t) {
            SandboxLog.diagFailure("HOOK_INST", "HookManager.inst", "VirtualInstrumentation failed", t);
        }
        try {
            ActivityManagerHook.install(context);
        } catch (Throwable t) {
            SandboxLog.diagFailure("HOOK_AMS", "HookManager.ams", "ActivityManagerHook failed", t);
        }
        try {
            PackageManagerHook.install(context);
        } catch (Throwable t) {
            SandboxLog.diagFailure("HOOK_PM", "HookManager.pm", "PackageManagerHook failed", t);
        }
        try {
            AccountManagerHook.install(context);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "AccountManagerHook skipped: " + t.getMessage());
        }
        try {
            AppOpsManagerHook.install(context);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "AppOpsManagerHook skipped: " + t.getMessage());
        }
        try {
            ContentServiceHook.install(context);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "ContentServiceHook skipped: " + t.getMessage());
        }
        try {
            WindowManagerHook.install(context);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "WindowManagerHook skipped: " + t.getMessage());
        }
        try {
            SystemServiceBinderHook.installAll(context);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "SystemServiceBinderHook skipped: " + t.getMessage());
        }
        initialized = true;
        SandboxLog.i(TAG, "Hook summary: mH=" + ActivityThreadHook.isInstalled()
                + " inst=" + VirtualInstrumentation.isInstalled()
                + " ams=" + ActivityManagerHook.isAmsInstalled()
                + " atm=" + ActivityManagerHook.isAtmInstalled()
                + " acct=" + AccountManagerHook.isInstalled()
                + " appOps=" + AppOpsManagerHook.isInstalled()
                + " content=" + ContentServiceHook.isInstalled()
                + " wm=" + WindowManagerHook.isInstalled()
                + " sysBinders=" + SystemServiceBinderHook.getHookedCount());
    }
}
