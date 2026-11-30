package com.example;

import android.app.Application;
import android.content.Context;
import android.os.StrictMode;

import com.example.clonespace.browser.VirtualBrowserActivity;
import com.example.clonespace.compat.HiddenApiBypass;
import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.NativeEngine;
import com.example.clonespace.engine.RootBridge;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.hook.HookManager;
import com.example.clonespace.log.ErrorReporter;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.log.SecurityMonitor;

/**
 * Host and sandbox-process Application entry point.
 * - Runs HiddenApiBypass FIRST inside attachBaseContext before any reflection or hook runs.
 * - Installs global crash handler in BOTH main and sandbox processes.
 * - Relaxes StrictMode VmPolicy in sandbox processes so file:// URI intents from clones work.
 * - Configures WebView per-slot data directory suffix in :p0..:p9.
 * - Configures per-clone root bridge environment (device or virtual root).
 */
public final class CloneSpaceApplication extends Application {
    private static final String TAG = "CloneSpaceApp";

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        try {
            SandboxLog.installCrashHandler(base);
            SecurityMonitor.initAndStart(base);
            HiddenApiBypass.bypass();

            String procName = ProcessUtils.getCurrentProcessName(base);
            if (ProcessUtils.isSandboxProcess(base)) {
                try {
                    StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder().build());
                } catch (Throwable ignored) {
                }
                int slot = ProcessUtils.extractSandboxSlot(procName);
                if (EngineFlags.forSlot(base, slot).rootGate || RootBridge.isMasterRootEnabled(base)) {
                    RootBridge.configureSandboxProcessEnvironment(base, slot);
                }
                VirtualBrowserActivity.ensureWebViewDataDirSuffix(slot);
                NativeEngine.preloadLibrary();
                HookManager.installSandboxHooks(base);
                SandboxLog.i(TAG, "Sandbox process initialized: " + procName);
            }
        } catch (Throwable t) {
            SandboxLog.e(TAG, "attachBaseContext error", t);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            SandboxLog.installCrashHandler(this);
            SecurityMonitor.initAndStart(this);
            SecurityMonitor.ensureCrashHandlerGuard();
            if (ProcessUtils.isSandboxProcess(this)) {
                int slot = ProcessUtils.extractSandboxSlot(ProcessUtils.getCurrentProcessName(this));
                VirtualBrowserActivity.ensureWebViewDataDirSuffix(slot);
                HookManager.installSandboxHooks(this);
            } else {
                ErrorReporter.clearOldErrorsIfApkUpdated(this);
                SandboxLog.logPreviousProcessExitReasons(this);
                VirtualAppRepository.getInstance(this);
            }
        } catch (Throwable t) {
            SandboxLog.e(TAG, "onCreate error", t);
        }
    }
}
