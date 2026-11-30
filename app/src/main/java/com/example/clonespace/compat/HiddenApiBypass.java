package com.example.clonespace.compat;

import android.annotation.SuppressLint;
import android.os.Build;
import android.os.Handler;

import com.example.clonespace.log.SandboxLog;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Hidden API bypass executed at Application.attachBaseContext BEFORE any hook is installed.
 *
 * <p>Strategy order:
 * 1. Pure-Java meta-reflection: resolves Class.forName and Class.getDeclaredMethod via
 *    java.lang.Class itself, loads dalvik.system.VMRuntime, and invokes
 *    setHiddenApiExemptions(new String[]{"L"}).
 * 2. Fallback to org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("L") if
 *    meta-reflection fails or verification indicates hidden fields remain blocked (Android 11-14/MIUI).
 * 3. Verifies exemption by reading known hidden fields (Handler.mCallback and ActivityThread's
 *    Handler/sCurrentActivityThread) and logs the outcome.
 */
public final class HiddenApiBypass {
    private static final String TAG = "HiddenApiBypass";
    private static volatile boolean bypassed = false;

    private HiddenApiBypass() {}

    public static boolean bypass() {
        if (bypassed) return true;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            bypassed = true;
            SandboxLog.i(TAG, "API " + Build.VERSION.SDK_INT + " < 28: no hidden API restriction");
            return true;
        }

        boolean metaOk = tryMetaReflection();
        boolean verified = verifyHiddenAccess();
        if (metaOk && verified) {
            bypassed = true;
            SandboxLog.i(TAG, "Meta-reflection bypass PASS & verified | " + SandboxLog.getDeviceEnvironmentSummary());
            return true;
        }

        SandboxLog.w(TAG, "Meta-reflection bypass metaOk=" + metaOk + ", verified=" + verified + "; trying lsposed fallback");
        boolean lspOk = tryLsposedFallback();
        verified = verifyHiddenAccess();
        bypassed = verified;
        if (verified) {
            SandboxLog.i(TAG, "LSPosed HiddenApiBypass PASS & verified (lspOk=" + lspOk + ") | " + SandboxLog.getDeviceEnvironmentSummary());
        } else {
            SandboxLog.w(TAG, "Hidden API verification FAILED (metaOk=" + metaOk + ", lspOk=" + lspOk + ") | "
                    + SandboxLog.getDeviceEnvironmentSummary());
        }
        return verified;
    }

    private static boolean tryMetaReflection() {
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod("getDeclaredMethod", String.class, Class[].class);

            Class<?> vmRuntimeClass = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            if (vmRuntimeClass == null) return false;

            Method getRuntime = (Method) getDeclaredMethod.invoke(vmRuntimeClass, "getRuntime", new Class[0]);
            Method setHiddenApiExemptions = (Method) getDeclaredMethod.invoke(
                    vmRuntimeClass, "setHiddenApiExemptions", new Class[]{String[].class});
            if (getRuntime == null || setHiddenApiExemptions == null) return false;

            getRuntime.setAccessible(true);
            setHiddenApiExemptions.setAccessible(true);

            Object runtime = getRuntime.invoke(null);
            setHiddenApiExemptions.invoke(runtime, new Object[]{new String[]{"L"}});
            return true;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "Meta-reflection threw " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    private static boolean tryLsposedFallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return true;
        }
        try {
            boolean ok = org.lsposed.hiddenapibypass.HiddenApiBypass.addHiddenApiExemptions("L");
            if (!ok) {
                org.lsposed.hiddenapibypass.HiddenApiBypass.setHiddenApiExemptions("L");
            }
            return true;
        } catch (Throwable t) {
            SandboxLog.e(TAG, "LSPosed HiddenApiBypass fallback failed", t);
            return false;
        }
    }

    @SuppressLint("PrivateApi")
    public static boolean verifyHiddenAccess() {
        try {
            // 1. Read Handler.mCallback (greylisted/hidden on Android 9+)
            Field cbField = ReflectHelper.findFieldByType(Handler.class, Handler.Callback.class, "mCallback");
            if (cbField == null) return false;

            // 2. Read ActivityThread.sCurrentActivityThread & Handler field
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Field atField = ReflectHelper.findStaticFieldByType(atClass, atClass, "sCurrentActivityThread");
            if (atField == null) return false;
            Object at = atField.get(null);
            if (at == null) {
                Method cur = ReflectHelper.findMethod(atClass, "currentActivityThread");
                if (cur != null) at = cur.invoke(null);
            }
            if (at == null) return false;

            Field mhField = ReflectHelper.findFieldByType(at.getClass(), Handler.class, "mH");
            if (mhField == null) return false;
            Object mh = mhField.get(at);
            return mh instanceof Handler;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "verifyHiddenAccess failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }
}
