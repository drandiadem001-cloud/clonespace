package com.example.clonespace.engine;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.log.SandboxLog;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Dynamically registers a virtual app's manifest-declared BroadcastReceivers inside the sandbox
 * process using Android 13+/14 RECEIVER_NOT_EXPORTED flags and delivers intra-sandbox broadcasts
 * directly without leaking to external apps.
 */
public final class VirtualBroadcastManager {
    private static final String TAG = "VirtualBroadcastMgr";
    private static final int PENDING_RESULT_TYPE_UNREGISTERED = 2;
    private static final Field PENDING_RESULT_FIELD =
            ReflectHelper.findFieldByNameInHierarchy(BroadcastReceiver.class, "mPendingResult");
    private static final Method GET_PENDING_RESULT_METHOD =
            ReflectHelper.findMethod(BroadcastReceiver.class, "getPendingResult");
    private static final Method SET_PENDING_RESULT_METHOD =
            ReflectHelper.findMethod(BroadcastReceiver.class, "setPendingResult", BroadcastReceiver.PendingResult.class);

    private final List<RegisteredReceiver> registeredReceivers = new ArrayList<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private static final class RegisteredReceiver {
        final BroadcastReceiver receiver;
        final IntentFilter filter;

        RegisteredReceiver(BroadcastReceiver receiver, IntentFilter filter) {
            this.receiver = receiver;
            this.filter = filter;
        }
    }

    public static boolean shouldRegisterManifestReceiver(ActivityInfo ri, String clonePkg, String targetProcessName) {
        if (ri == null) return true;
        if (!ri.enabled) return false;
        if (ri.processName == null || ri.processName.isEmpty()) return true;
        if (clonePkg != null && clonePkg.equals(ri.processName)) return true;
        return targetProcessName != null && !targetProcessName.isEmpty() && targetProcessName.equals(ri.processName);
    }

    public static BroadcastReceiver.PendingResult getPendingResultCompat(BroadcastReceiver receiver) {
        if (receiver == null) return null;
        if (PENDING_RESULT_FIELD != null) {
            try {
                Object val = PENDING_RESULT_FIELD.get(receiver);
                return val instanceof BroadcastReceiver.PendingResult
                        ? (BroadcastReceiver.PendingResult) val : null;
            } catch (Throwable ignored) {
            }
        }
        if (GET_PENDING_RESULT_METHOD != null) {
            try {
                Object val = GET_PENDING_RESULT_METHOD.invoke(receiver);
                return val instanceof BroadcastReceiver.PendingResult
                        ? (BroadcastReceiver.PendingResult) val : null;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static void setPendingResultCompat(BroadcastReceiver receiver, BroadcastReceiver.PendingResult pendingResult) {
        if (receiver == null) return;
        if (PENDING_RESULT_FIELD != null) {
            try {
                PENDING_RESULT_FIELD.set(receiver, pendingResult);
                return;
            } catch (Throwable ignored) {
            }
        }
        if (SET_PENDING_RESULT_METHOD != null) {
            try {
                SET_PENDING_RESULT_METHOD.invoke(receiver, pendingResult);
            } catch (Throwable ignored) {
            }
        }
    }

    public static BroadcastReceiver.PendingResult createSyntheticPendingResult() {
        try {
            Class<?> prClass = BroadcastReceiver.PendingResult.class;
            for (Constructor<?> c : prClass.getDeclaredConstructors()) {
                c.setAccessible(true);
                Class<?>[] pts = c.getParameterTypes();
                Object[] args = new Object[pts.length];
                int intIdx = 0;
                for (int i = 0; i < pts.length; i++) {
                    Class<?> pt = pts[i];
                    if (pt == int.class || pt == Integer.class) {
                        // Param 0 = resultCode (0), Param 1 = type (2 = TYPE_UNREGISTERED), others = 0
                        args[i] = (intIdx == 1) ? PENDING_RESULT_TYPE_UNREGISTERED : 0;
                        intIdx++;
                    } else if (pt == boolean.class || pt == Boolean.class) {
                        args[i] = Boolean.FALSE;
                    } else if (pt == IBinder.class) {
                        args[i] = new Binder();
                    } else {
                        args[i] = null;
                    }
                }
                try {
                    Object instance = c.newInstance(args);
                    if (instance instanceof BroadcastReceiver.PendingResult) {
                        return (BroadcastReceiver.PendingResult) instance;
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public void registerManifestReceivers(Context virtualContext, ClassLoader classLoader, ParsedApkManifest manifest) {
        if (manifest == null || manifest.receiverFilters.isEmpty()) return;
        String clonePkg = virtualContext != null ? virtualContext.getPackageName() : null;
        ApplicationInfo appInfo = virtualContext != null ? virtualContext.getApplicationInfo() : null;
        String mainProc = appInfo != null ? appInfo.processName : clonePkg;
        int count = 0;
        for (ParsedApkManifest.ComponentFilter cf : manifest.receiverFilters) {
            try {
                ActivityInfo ri = manifest.receiverMap.get(cf.className);
                if (!shouldRegisterManifestReceiver(ri, clonePkg, mainProc)) {
                    continue;
                }
                Class<?> cls = classLoader.loadClass(cf.className);
                Object instance = ReflectHelper.newInstance(cls);
                if (instance instanceof BroadcastReceiver) {
                    BroadcastReceiver br = (BroadcastReceiver) instance;
                    CompatUtils.registerNotExportedReceiver(virtualContext, br, cf.filter);
                    if (!(virtualContext instanceof VirtualContextWrapper)) {
                        registerDynamicReceiver(br, cf.filter);
                    }
                    count++;
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Skipped receiver " + cf.className + ": " + t.getMessage());
            }
        }
        if (count > 0) {
            SandboxLog.i(TAG, "Registered " + count + " sandbox manifest receivers (RECEIVER_NOT_EXPORTED)");
        }
    }

    public void registerDynamicReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        if (receiver == null || filter == null) return;
        synchronized (registeredReceivers) {
            registeredReceivers.add(new RegisteredReceiver(receiver, filter));
        }
    }

    public void unregisterDynamicReceiver(BroadcastReceiver receiver) {
        if (receiver == null) return;
        synchronized (registeredReceivers) {
            for (int i = registeredReceivers.size() - 1; i >= 0; i--) {
                if (registeredReceivers.get(i).receiver == receiver) {
                    registeredReceivers.remove(i);
                }
            }
        }
    }

    public boolean dispatchSandboxBroadcast(Context context, Intent intent) {
        if (intent == null) return false;
        ComponentName comp = intent.getComponent();
        String clonePkg = context != null ? context.getPackageName() : null;
        if (comp != null && clonePkg != null && !clonePkg.equals(comp.getPackageName())) {
            return false;
        }
        String action = intent.getAction();
        Set<BroadcastReceiver> matched = new LinkedHashSet<>();
        synchronized (registeredReceivers) {
            for (RegisteredReceiver rr : registeredReceivers) {
                if (comp != null) {
                    if (rr.receiver.getClass().getName().equals(comp.getClassName())) {
                        matched.add(rr.receiver);
                    }
                } else if (action != null && rr.filter.hasAction(action)) {
                    matched.add(rr.receiver);
                }
            }
        }
        if (matched.isEmpty()) return false;
        for (BroadcastReceiver br : matched) {
            mainHandler.post(() -> {
                if (context != null && context.getClassLoader() != null) {
                    try {
                        intent.setExtrasClassLoader(context.getClassLoader());
                    } catch (Throwable ignored) {
                    }
                }
                BroadcastReceiver.PendingResult syntheticPr = null;
                if (getPendingResultCompat(br) == null) {
                    syntheticPr = createSyntheticPendingResult();
                    if (syntheticPr != null) {
                        setPendingResultCompat(br, syntheticPr);
                    }
                }
                try {
                    br.onReceive(context, intent);
                } catch (Throwable t) {
                    SandboxLog.e(TAG, "Sandbox receiver error: " + br.getClass().getName(), t);
                } finally {
                    if (syntheticPr != null && getPendingResultCompat(br) == syntheticPr) {
                        setPendingResultCompat(br, null);
                    }
                }
            });
        }
        return true;
    }

    public void clear(Context context) {
        synchronized (registeredReceivers) {
            for (RegisteredReceiver rr : registeredReceivers) {
                try {
                    context.unregisterReceiver(rr.receiver);
                } catch (Throwable ignored) {
                }
            }
            registeredReceivers.clear();
        }
    }
}
