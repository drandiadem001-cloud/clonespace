package com.example.clonespace.engine;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.example.clonespace.log.SandboxLog;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Translucent main-process trampoline used once per clone when a STANDARD launch fails
 * within 5 seconds: kills the sandbox slot cleanly, persists EngineFlags.PROFILE_COMPAT,
 * and silently relaunches the clone without exposing any error UI unless COMPAT also fails.
 */
public final class CompatRelaunchActivity extends Activity {
    public static final String EXTRA_CLONE_ID = "compat_relaunch_clone_id";
    private static final String TAG = "CompatRelaunch";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String cloneId = getIntent() != null ? getIntent().getStringExtra(EXTRA_CLONE_ID) : null;
        if (cloneId == null || cloneId.isEmpty()) {
            finish();
            overridePendingTransition(0, 0);
            return;
        }

        final Context appCtx = getApplicationContext();
        executor.execute(() -> {
            VirtualAppRepository repo = VirtualAppRepository.getInstance(appCtx);
            VirtualAppInfo info = repo.getCloneById(cloneId);
            if (info == null) {
                mainHandler.post(() -> {
                    finish();
                    overridePendingTransition(0, 0);
                });
                return;
            }
            if (!EngineFlags.PROFILE_COMPAT.equals(info.engineProfile)) {
                info.engineProfile = EngineFlags.PROFILE_COMPAT;
                repo.updateClone(info);
            }
            VirtualProcessTracker.killCloneAndWait(appCtx, info, 2000L);
            SandboxLog.i(TAG, "Silent fallback relaunching clone=" + info.packageName + " with COMPAT profile");
            mainHandler.post(() -> {
                try {
                    VirtualLauncher.launch(appCtx, info);
                } catch (Throwable t) {
                    SandboxLog.e(TAG, "COMPAT relaunch dispatch error", t);
                } finally {
                    finish();
                    overridePendingTransition(0, 0);
                }
            });
        });
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
