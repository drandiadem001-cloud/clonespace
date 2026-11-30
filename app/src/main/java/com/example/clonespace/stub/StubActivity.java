package com.example.clonespace.stub;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import android.content.Context;
import android.content.res.AssetManager;
import android.content.res.Resources;

import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.hook.ActivityThreadHook;
import com.example.clonespace.engine.hook.VirtualInstrumentation;
import com.example.clonespace.log.SandboxLog;

/**
 * StubActivity across :p0..:p9.
 *
 * When primary swap succeeds (ActivityThreadHook + VirtualInstrumentation), the clone's real
 * Activity is instantiated and StubActivity.onCreate is never entered.
 *
 * If StubActivity.onCreate IS entered:
 * - If silent COMPAT fallback relaunch is underway (EXTRA_COMPAT_SILENT_RETRY), finishes quietly.
 * - If a root error was already captured during runtime loading / Activity creation (already recorded
 *   to ErrorReporter), finishes cleanly.
 * - Otherwise logs SWAP_NOT_APPLIED, runs COMPAT fallback or ErrorReporter, and finishes.
 */
public abstract class StubActivity extends Activity {

    @Override
    protected void attachBaseContext(Context newBase) {
        VirtualAppRuntime.bindLoadedApkResources(newBase, false);
        super.attachBaseContext(newBase);
    }

    @Override
    public Resources getResources() {
        return VirtualAppRuntime.getHostResourcesOrFallback(super.getResources());
    }

    @Override
    public AssetManager getAssets() {
        return VirtualAppRuntime.getHostAssetsOrFallback(super.getAssets());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent stubIntent = getIntent();
        String cloneId = stubIntent != null ? stubIntent.getStringExtra(StubRouter.EXTRA_CLONE_ID) : null;

        if (stubIntent != null && stubIntent.getBooleanExtra(StubRouter.EXTRA_COMPAT_SILENT_RETRY, false)) {
            finish();
            return;
        }

        if (stubIntent != null && stubIntent.hasExtra(StubRouter.EXTRA_PENDING_ERROR_CODE)) {
            finish();
            return;
        }

        String failureReason = ActivityThreadHook.diagnosePrimarySwapFailure();
        String logLine = "StubActivity.onCreate reached (primary swap NOT applied): " + failureReason;
        SandboxLog.diagFailureSilent("SWAP_NOT_APPLIED", "StubActivity.onCreate", logLine, null);

        String shortMsg = failureReason.replace('\n', ' ').replace('\r', ' ').trim();
        String formatted = "SWAP_NOT_APPLIED " + getClass().getSimpleName() + ": " + shortMsg;
        VirtualInstrumentation.handleCloneFailureOrFallback(
                this, cloneId != null ? cloneId : "", "SWAP_NOT_APPLIED", formatted, null);
        finish();
    }

    // :p0
    public static final class P0Standard extends StubActivity {}
    public static final class P0SingleTop extends StubActivity {}
    public static final class P0SingleTask extends StubActivity {}
    public static final class P0SingleInstance extends StubActivity {}
    public static final class P0Translucent extends StubActivity {}
    public static final class P0Landscape extends StubActivity {}
    public static final class P0Portrait extends StubActivity {}
    public static final class P0Fullscreen extends StubActivity {}

    // :p1
    public static final class P1Standard extends StubActivity {}
    public static final class P1SingleTop extends StubActivity {}
    public static final class P1SingleTask extends StubActivity {}
    public static final class P1SingleInstance extends StubActivity {}
    public static final class P1Translucent extends StubActivity {}
    public static final class P1Landscape extends StubActivity {}

    // :p2
    public static final class P2Standard extends StubActivity {}
    public static final class P2SingleTop extends StubActivity {}
    public static final class P2SingleTask extends StubActivity {}
    public static final class P2SingleInstance extends StubActivity {}
    public static final class P2Translucent extends StubActivity {}
    public static final class P2Landscape extends StubActivity {}

    // :p3
    public static final class P3Standard extends StubActivity {}
    public static final class P3SingleTop extends StubActivity {}
    public static final class P3SingleTask extends StubActivity {}
    public static final class P3SingleInstance extends StubActivity {}
    public static final class P3Translucent extends StubActivity {}
    public static final class P3Landscape extends StubActivity {}

    // :p4
    public static final class P4Standard extends StubActivity {}
    public static final class P4SingleTop extends StubActivity {}
    public static final class P4SingleTask extends StubActivity {}
    public static final class P4SingleInstance extends StubActivity {}
    public static final class P4Translucent extends StubActivity {}
    public static final class P4Landscape extends StubActivity {}

    // :p5
    public static final class P5Standard extends StubActivity {}
    public static final class P5SingleTop extends StubActivity {}
    public static final class P5SingleTask extends StubActivity {}
    public static final class P5SingleInstance extends StubActivity {}
    public static final class P5Translucent extends StubActivity {}
    public static final class P5Landscape extends StubActivity {}

    // :p6
    public static final class P6Standard extends StubActivity {}
    public static final class P6SingleTop extends StubActivity {}
    public static final class P6SingleTask extends StubActivity {}
    public static final class P6SingleInstance extends StubActivity {}
    public static final class P6Translucent extends StubActivity {}
    public static final class P6Landscape extends StubActivity {}

    // :p7
    public static final class P7Standard extends StubActivity {}
    public static final class P7SingleTop extends StubActivity {}
    public static final class P7SingleTask extends StubActivity {}
    public static final class P7SingleInstance extends StubActivity {}
    public static final class P7Translucent extends StubActivity {}
    public static final class P7Landscape extends StubActivity {}

    // :p8
    public static final class P8Standard extends StubActivity {}
    public static final class P8SingleTop extends StubActivity {}
    public static final class P8SingleTask extends StubActivity {}
    public static final class P8SingleInstance extends StubActivity {}
    public static final class P8Translucent extends StubActivity {}
    public static final class P8Landscape extends StubActivity {}

    // :p9
    public static final class P9Standard extends StubActivity {}
    public static final class P9SingleTop extends StubActivity {}
    public static final class P9SingleTask extends StubActivity {}
    public static final class P9SingleInstance extends StubActivity {}
    public static final class P9Translucent extends StubActivity {}
    public static final class P9Landscape extends StubActivity {}
}
