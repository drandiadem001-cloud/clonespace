package com.example.clonespace.engine;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.os.Process;

import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.log.SandboxLog;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Tracks active :p0..:p9 sandbox processes, independent Android tasks/windows per clone,
 * dirty-process state for pre-warming, and synchronous kill-and-wait helpers.
 */
public final class VirtualProcessTracker {
    private static final String TAG = "VirtualProcTracker";
    private static final String PREFS_SLOTS = "clonespace_slots";

    private VirtualProcessTracker() {}

    public static void markSlotDirty(Context context, int slot, boolean dirty) {
        if (context == null || slot < 0 || slot > 9) return;
        context.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean("dirty_p" + slot, dirty)
                .commit();
    }

    public static boolean isSlotDirty(Context context, int slot) {
        if (context == null || slot < 0 || slot > 9) return false;
        return context.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE)
                .getBoolean("dirty_p" + slot, false);
    }

    public static boolean isSlotOwnedByClone(Context context, int slot, String cloneId) {
        if (context == null || slot < 0 || slot > 9 || cloneId == null || cloneId.isEmpty()) {
            return false;
        }
        String owner = context.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE)
                .getString("slot_" + slot, null);
        return cloneId.equals(owner);
    }

    public static Set<Integer> getRunningSandboxSlots(Context context) {
        Set<Integer> running = new HashSet<>();
        if (context == null) return running;
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return running;
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs == null) return running;
        String hostPkg = context.getPackageName();
        for (ActivityManager.RunningAppProcessInfo p : procs) {
            if (p.processName != null && p.processName.startsWith(hostPkg + ":p")) {
                int slot = ProcessUtils.extractSandboxSlot(p.processName);
                if (slot >= 0) running.add(slot);
            }
        }
        return running;
    }

    public static boolean isSlotRunning(Context context, int slot) {
        if (context == null || slot < 0 || slot > 9) return false;
        return getRunningSandboxSlots(context).contains(slot);
    }

    public static boolean isSlotHostingForegroundActivity(Context context, int slot) {
        if (context == null || slot < 0 || slot > 9) return false;
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return false;
        String targetProc = context.getPackageName() + ":p" + slot;
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs == null) return false;
        for (ActivityManager.RunningAppProcessInfo p : procs) {
            if (targetProc.equals(p.processName)) {
                return p.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
            }
        }
        return false;
    }

    public static boolean isCloneRunning(Context context, VirtualAppInfo info) {
        if (info == null) return false;
        return getRunningSandboxSlots(context).contains(info.processSlot);
    }

    /**
     * Checks whether the cloned app currently has a live Android Activity task in Recents/stack
     * inside its assigned :pN process slot.
     */
    public static boolean hasLiveCloneTask(Context context, VirtualAppInfo info) {
        return findLiveCloneTask(context, info) != null;
    }

    /**
     * Brings an existing live clone task to the foreground without restarting or killing the clone.
     * Returns true if a live task was found and moved to front.
     */
    public static boolean bringLiveCloneTaskToFront(Context context, VirtualAppInfo info) {
        if (context == null || info == null) return false;
        ActivityManager.AppTask task = findLiveCloneTask(context, info);
        if (task == null) {
            return false;
        }
        try {
            task.moveToFront();
            SandboxLog.i(TAG, "Moved live clone task to front for " + info.packageName + " slot=:p" + info.processSlot);
            return true;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "AppTask.moveToFront failed, falling back to moveTaskToFront: " + t.getMessage());
            try {
                ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.RecentTaskInfo ti = task.getTaskInfo();
                if (am != null && ti != null && ti.id > 0) {
                    am.moveTaskToFront(ti.id, 0);
                    return true;
                }
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    private static ActivityManager.AppTask findLiveCloneTask(Context context, VirtualAppInfo info) {
        if (context == null || info == null || info.processSlot < 0 || info.processSlot > 9) {
            return null;
        }
        if (!isSlotRunning(context, info.processSlot) || !isSlotOwnedByClone(context, info.processSlot, info.cloneId)) {
            return null;
        }
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            List<ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null) return null;
            ActivityManager.AppTask fallbackTask = null;
            for (ActivityManager.AppTask task : tasks) {
                ActivityManager.RecentTaskInfo ti = task.getTaskInfo();
                if (ti == null) continue;
                if (doesTaskMatchClone(ti, info.cloneId, info.processSlot)) {
                    if (ti.numActivities > 0) {
                        return task;
                    }
                    if (fallbackTask == null && ti.id > 0) {
                        fallbackTask = task;
                    }
                }
            }
            return fallbackTask;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "findLiveCloneTask warning: " + t.getMessage());
        }
        return null;
    }

    public static void finishCloneTasks(Context context, String cloneId, int slot) {
        if (context == null) return;
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            List<ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null) return;
            for (ActivityManager.AppTask task : tasks) {
                ActivityManager.RecentTaskInfo ti = task.getTaskInfo();
                if (ti != null && doesTaskMatchClone(ti, cloneId, slot)) {
                    task.finishAndRemoveTask();
                    SandboxLog.i(TAG, "Finished and removed task for clone=" + cloneId + " slot=:p" + slot);
                }
            }
        } catch (Throwable t) {
            SandboxLog.w(TAG, "finishCloneTasks warning: " + t.getMessage());
        }
    }

    static boolean doesTaskMatchClone(ActivityManager.RecentTaskInfo ti, String cloneId, int slot) {
        if (ti == null) return false;
        Intent base = ti.baseIntent;
        if (base != null && cloneId != null && !cloneId.isEmpty()) {
            String taskCloneId = base.getStringExtra(StubRouter.EXTRA_CLONE_ID);
            if (cloneId.equals(taskCloneId)) {
                return true;
            }
            if (doesUriMatchClone(base.getDataString(), cloneId)) {
                return true;
            }
        }
        if (slot >= 0 && slot <= 9) {
            String stubMarker = "$P" + slot;
            String baseCls = (base != null && base.getComponent() != null)
                    ? base.getComponent().getClassName() : "";
            String topCls = ti.topActivity != null ? ti.topActivity.getClassName() : "";
            String baseActCls = (android.os.Build.VERSION.SDK_INT >= 23 && ti.baseActivity != null)
                    ? ti.baseActivity.getClassName() : "";
            if (baseCls.contains("StubActivity" + stubMarker)
                    || baseCls.contains("VirtualBrowserActivity" + stubMarker)
                    || topCls.contains("StubActivity" + stubMarker)
                    || topCls.contains("VirtualBrowserActivity" + stubMarker)
                    || baseActCls.contains("StubActivity" + stubMarker)
                    || baseActCls.contains("VirtualBrowserActivity" + stubMarker)) {
                return true;
            }
        }
        return false;
    }

    public static boolean doesUriMatchClone(String uriString, String cloneId) {
        if (uriString == null || cloneId == null || cloneId.isEmpty()) return false;
        return StubRouter.buildCloneTaskUriString(cloneId).equals(uriString);
    }

    public static void stopCloneProcess(Context context, VirtualAppInfo info) {
        if (context == null || info == null) return;
        finishCloneTasks(context, info.cloneId, info.processSlot);
        killSlotProcess(context, info.processSlot, info.appName);
        markSlotDirty(context, info.processSlot, false);
    }

    public static void killSlotProcess(Context context, int slot, String label) {
        if (context == null || slot < 0 || slot > 9) return;
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return;
        String targetProc = context.getPackageName() + ":p" + slot;
        List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
        if (procs == null) return;
        for (ActivityManager.RunningAppProcessInfo p : procs) {
            if (targetProc.equals(p.processName) && p.pid != Process.myPid()) {
                Process.killProcess(p.pid);
                SandboxLog.i(TAG, "Killed sandbox process " + targetProc + " (pid=" + p.pid + ")"
                        + (label != null ? " for " + label : ""));
            }
        }
    }

    public static boolean killCloneAndWait(Context context, VirtualAppInfo info, long timeoutMs) {
        if (context == null || info == null) return true;
        finishCloneTasks(context, info.cloneId, info.processSlot);
        return killSlotAndWait(context, info.processSlot, timeoutMs);
    }

    public static boolean killSlotAndWait(Context context, int slot, long timeoutMs) {
        if (context == null || slot < 0 || slot > 9) return true;
        killSlotProcess(context, slot, null);
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
        while (isSlotRunning(context, slot)) {
            if (System.currentTimeMillis() >= deadline) {
                SandboxLog.w(TAG, "Timed out waiting for :p" + slot + " termination after " + timeoutMs + "ms");
                return false;
            }
            try {
                Thread.sleep(25L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return !isSlotRunning(context, slot);
            }
            if (isSlotRunning(context, slot)) {
                killSlotProcess(context, slot, null);
            }
        }
        markSlotDirty(context, slot, false);
        SandboxLog.i(TAG, "Confirmed sandbox process :p" + slot + " is dead");
        return true;
    }
}
