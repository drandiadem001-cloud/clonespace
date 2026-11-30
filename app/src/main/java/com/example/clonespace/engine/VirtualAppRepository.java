package com.example.clonespace.engine;

import android.content.Context;
import android.content.SharedPreferences;

import com.example.clonespace.log.SandboxLog;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Multi-process-safe JSON repository storing all cloned app records under
 * <host files>/../virtual/registry.json.
 * Never touches external /storage/emulated/0/Android/data or /Android/obb.
 */
public final class VirtualAppRepository {
    private static final String TAG = "VirtualAppRepository";
    private static final String PREFS_SLOTS = "clonespace_slots";
    private static final long SLOT_LEASE_TTL_MS = 8000L;
    private static final Object LOCK = new Object();
    private static volatile VirtualAppRepository instance;

    private final Context appContext;
    private final File virtualRootDir;
    private final File registryFile;
    private List<VirtualAppInfo> cachedClones;
    private Map<String, VirtualAppInfo> cachedCloneMap;
    private long cachedLastModified = -1L;
    private long cachedFileLength = -1L;

    private VirtualAppRepository(Context context) {
        Context app = context.getApplicationContext();
        this.appContext = app != null ? app : context;
        File filesDir = this.appContext.getFilesDir();
        File dataRoot = filesDir != null ? filesDir.getParentFile() : null;
        if (dataRoot == null) dataRoot = filesDir;
        this.virtualRootDir = new File(dataRoot, "virtual");
        if (!virtualRootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            virtualRootDir.mkdirs();
        }
        this.registryFile = new File(virtualRootDir, "registry.json");
    }

    public static VirtualAppRepository getInstance(Context context) {
        if (instance == null) {
            synchronized (VirtualAppRepository.class) {
                if (instance == null) {
                    instance = new VirtualAppRepository(context);
                }
            }
        }
        return instance;
    }

    public File getVirtualRootDir() {
        return virtualRootDir;
    }

    public File getCloneRootDir(String cloneId) {
        return new File(virtualRootDir, sanitizeId(cloneId));
    }

    public static String sanitizeId(String id) {
        return id.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    public List<VirtualAppInfo> getAllClones() {
        synchronized (LOCK) {
            ensureCacheUpToDateLocked();
            return cachedClones != null ? new ArrayList<>(cachedClones) : new ArrayList<>();
        }
    }

    private void ensureCacheUpToDateLocked() {
        if (!registryFile.exists()) {
            cachedClones = new ArrayList<>();
            cachedCloneMap = new HashMap<>();
            cachedLastModified = -1L;
            cachedFileLength = -1L;
            return;
        }
        long mod = registryFile.lastModified();
        long len = registryFile.length();
        if (cachedClones != null && cachedCloneMap != null && mod == cachedLastModified && len == cachedFileLength) {
            return;
        }
        List<VirtualAppInfo> list = new ArrayList<>();
        Map<String, VirtualAppInfo> map = new HashMap<>();
        try (FileInputStream fis = new FileInputStream(registryFile)) {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            String json = new String(baos.toByteArray(), StandardCharsets.UTF_8);
            if (!json.trim().isEmpty()) {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    VirtualAppInfo item = VirtualAppInfo.fromJson(arr.getJSONObject(i));
                    list.add(item);
                    if (item.cloneId != null) {
                        map.put(item.cloneId, item);
                    }
                }
            }
            cachedClones = list;
            cachedCloneMap = map;
            cachedLastModified = mod;
            cachedFileLength = len;
        } catch (Throwable t) {
            SandboxLog.e(TAG, "Failed reading registry.json", t);
        }
    }

    public VirtualAppInfo getCloneById(String cloneId) {
        if (cloneId == null) return null;
        synchronized (LOCK) {
            ensureCacheUpToDateLocked();
            return cachedCloneMap != null ? cachedCloneMap.get(cloneId) : null;
        }
    }

    public int nextVirtualUserId(String packageName) {
        int maxUser = -1;
        for (VirtualAppInfo info : getAllClones()) {
            if (packageName.equals(info.packageName) && info.virtualUserId > maxUser) {
                maxUser = info.virtualUserId;
            }
        }
        return maxUser + 1;
    }

    public int allocateProcessSlot() {
        return allocateProcessSlot(appContext, "", 0);
    }

    public int allocateProcessSlot(Context context, String packageName, int virtualUserId) {
        synchronized (LOCK) {
            Context ctx = context != null ? context : appContext;
            List<VirtualAppInfo> clones = getAllClones();
            for (VirtualAppInfo info : clones) {
                if (packageName.equals(info.packageName) && info.virtualUserId == virtualUserId
                        && info.processSlot >= 0 && info.processSlot < 10) {
                    return info.processSlot;
                }
            }

            Set<Integer> runningSlots = ctx != null
                    ? VirtualProcessTracker.getRunningSandboxSlots(ctx)
                    : java.util.Collections.emptySet();
            Set<Integer> reservedSlots = getReservedSlotsLocked(ctx, null);

            boolean[] assigned = new boolean[10];
            for (VirtualAppInfo info : clones) {
                if (info.processSlot >= 0 && info.processSlot < 10) {
                    assigned[info.processSlot] = true;
                }
            }

            int start = Math.abs((packageName + ":" + virtualUserId).hashCode()) % 10;

            for (int offset = 0; offset < 10; offset++) {
                int slot = (start + offset) % 10;
                if (!assigned[slot] && !runningSlots.contains(slot) && !reservedSlots.contains(slot)) {
                    return slot;
                }
            }
            for (int offset = 0; offset < 10; offset++) {
                int slot = (start + offset) % 10;
                if (!runningSlots.contains(slot) && !reservedSlots.contains(slot)) {
                    return slot;
                }
            }
            return start;
        }
    }

    public int ensureValidProcessSlot(Context context, VirtualAppInfo info) {
        return ensureValidProcessSlotExcluding(context, info, -1);
    }

    public int ensureValidProcessSlotExcluding(Context context, VirtualAppInfo info, int excludeSlot) {
        synchronized (LOCK) {
            Context ctx = context != null ? context : appContext;
            Set<Integer> runningSlots = new LinkedHashSet<>(VirtualProcessTracker.getRunningSandboxSlots(ctx));
            Set<Integer> reservedSlots = getReservedSlotsLocked(ctx, info.cloneId);
            if (excludeSlot >= 0 && excludeSlot < 10) {
                reservedSlots.add(excludeSlot);
            }
            String owner = getSlotOwnerCloneId(ctx, info.processSlot);
            boolean slotInvalid = info.processSlot < 0 || info.processSlot >= 10 || info.processSlot == excludeSlot;
            boolean slotReservedByOther = !slotInvalid && reservedSlots.contains(info.processSlot);
            boolean slotBusyByAnotherClone = !slotInvalid
                    && runningSlots.contains(info.processSlot)
                    && owner != null && !owner.isEmpty() && !owner.equals(info.cloneId);

            // Also avoid assigning a shared slot if another clone is running or reserving this slot
            if (!slotInvalid && !slotBusyByAnotherClone && !slotReservedByOther
                    && (runningSlots.contains(info.processSlot) || reservedSlots.contains(info.processSlot))) {
                for (VirtualAppInfo other : getAllClones()) {
                    if (!info.cloneId.equals(other.cloneId) && other.processSlot == info.processSlot) {
                        if (!info.cloneId.equals(owner)) {
                            slotBusyByAnotherClone = true;
                            break;
                        }
                    }
                }
            }

            if (slotInvalid || slotReservedByOther || slotBusyByAnotherClone) {
                int newSlot = selectBestAvailableSlot(
                        info.cloneId,
                        info.packageName,
                        info.virtualUserId,
                        getAllClones(),
                        runningSlots,
                        reservedSlots);
                SandboxLog.i(TAG, "Reassigned slot for " + info.cloneId + ": :p" + info.processSlot + " -> :p" + newSlot);
                info.processSlot = newSlot;
                updateClone(info);
            }
            reserveProcessSlotLocked(ctx, info.processSlot, info.cloneId);
            return info.processSlot;
        }
    }

    /**
     * Reassigns the clone to a clean non-running, non-reserved slot if its current slot is running
     * and dirty from a previous run, avoiding a 1.5s process kill wait on concurrent launches.
     */
    public boolean tryReassignToCleanSlotIfBusy(Context context, VirtualAppInfo info) {
        if (info == null) return false;
        synchronized (LOCK) {
            Context ctx = context != null ? context : appContext;
            Set<Integer> runningSlots = VirtualProcessTracker.getRunningSandboxSlots(ctx);
            Set<Integer> reservedSlots = getReservedSlotsLocked(ctx, info.cloneId);
            if (!runningSlots.contains(info.processSlot) && !reservedSlots.contains(info.processSlot)) {
                reserveProcessSlotLocked(ctx, info.processSlot, info.cloneId);
                return false;
            }
            Set<Integer> combinedBusy = new LinkedHashSet<>(runningSlots);
            combinedBusy.addAll(reservedSlots);
            combinedBusy.add(info.processSlot);

            List<VirtualAppInfo> clones = getAllClones();
            int candidate = selectBestAvailableSlot(
                    info.cloneId, info.packageName, info.virtualUserId, clones, combinedBusy, reservedSlots);
            if (candidate >= 0 && candidate < 10 && !combinedBusy.contains(candidate)) {
                SandboxLog.i(TAG, "Zero-wait slot switch for " + info.cloneId
                        + ": :p" + info.processSlot + " -> :p" + candidate);
                info.processSlot = candidate;
                updateClone(info);
                reserveProcessSlotLocked(ctx, candidate, info.cloneId);
                return true;
            }
            return false;
        }
    }

    public int allocateFreeSlotForClone(Context context, VirtualAppInfo targetInfo) {
        synchronized (LOCK) {
            Context ctx = context != null ? context : appContext;
            List<VirtualAppInfo> clones = getAllClones();
            Set<Integer> runningSlots = ctx != null
                    ? VirtualProcessTracker.getRunningSandboxSlots(ctx)
                    : java.util.Collections.emptySet();
            Set<Integer> reservedSlots = getReservedSlotsLocked(
                    ctx, targetInfo != null ? targetInfo.cloneId : null);
            return selectBestAvailableSlot(
                    targetInfo != null ? targetInfo.cloneId : "",
                    targetInfo != null ? targetInfo.packageName : "",
                    targetInfo != null ? targetInfo.virtualUserId : 0,
                    clones,
                    runningSlots,
                    reservedSlots);
        }
    }

    public static int selectBestAvailableSlot(
            String cloneId,
            String packageName,
            int virtualUserId,
            List<VirtualAppInfo> clones,
            Set<Integer> runningSlots) {
        return selectBestAvailableSlot(cloneId, packageName, virtualUserId, clones, runningSlots, null);
    }

    /**
     * Pure deterministic slot selector avoiding running, actively leased (same-second concurrent
     * launches), and other clones' assigned slots.
     */
    public static int selectBestAvailableSlot(
            String cloneId,
            String packageName,
            int virtualUserId,
            List<VirtualAppInfo> clones,
            Set<Integer> runningSlots,
            Set<Integer> reservedSlots) {
        boolean[] assignedToOther = new boolean[10];
        if (clones != null) {
            for (VirtualAppInfo c : clones) {
                if (c != null && (cloneId == null || !cloneId.equals(c.cloneId))
                        && c.processSlot >= 0 && c.processSlot < 10) {
                    assignedToOther[c.processSlot] = true;
                }
            }
        }
        int start = Math.abs(((packageName != null ? packageName : "") + ":" + virtualUserId).hashCode()) % 10;

        // 1. Prefer unassigned & non-running & non-reserved slot
        for (int offset = 0; offset < 10; offset++) {
            int slot = (start + offset) % 10;
            boolean running = runningSlots != null && runningSlots.contains(slot);
            boolean reserved = reservedSlots != null && reservedSlots.contains(slot);
            if (!assignedToOther[slot] && !running && !reserved) {
                return slot;
            }
        }
        // 2. Next prefer any non-running & non-reserved slot
        for (int offset = 0; offset < 10; offset++) {
            int slot = (start + offset) % 10;
            boolean running = runningSlots != null && runningSlots.contains(slot);
            boolean reserved = reservedSlots != null && reservedSlots.contains(slot);
            if (!running && !reserved) {
                return slot;
            }
        }
        // 3. Avoid actively reserved slots first when running capacity is saturated
        for (int offset = 0; offset < 10; offset++) {
            int slot = (start + offset) % 10;
            boolean reserved = reservedSlots != null && reservedSlots.contains(slot);
            if (!assignedToOther[slot] && !reserved) {
                return slot;
            }
        }
        for (int offset = 0; offset < 10; offset++) {
            int slot = (start + offset) % 10;
            boolean reserved = reservedSlots != null && reservedSlots.contains(slot);
            if (!reserved) {
                return slot;
            }
        }
        // 4. Fallback if all 10 slots are running & leased
        for (int offset = 1; offset <= 10; offset++) {
            int slot = (start + offset) % 10;
            if (!assignedToOther[slot]) {
                return slot;
            }
        }
        return (start + 1) % 10;
    }

    /**
     * Pure-Java helper locating another cloned app targeted by an outbound Intent package or
     * ComponentName, respecting SDK SSO interception rules.
     */
    public static VirtualAppInfo findCrossCloneTarget(
            List<VirtualAppInfo> allClones,
            String currentClonePkg,
            String intentPkg,
            String componentPkg,
            String hostPkg,
            Set<String> hiddenSsoPackages,
            boolean sdkIntercept) {
        if (allClones == null || allClones.isEmpty()) return null;
        String targetPkg = (componentPkg != null && !componentPkg.isEmpty()) ? componentPkg : intentPkg;
        if (targetPkg == null || targetPkg.isEmpty()) return null;
        if (targetPkg.equals(currentClonePkg) || targetPkg.equals(hostPkg)) return null;
        if (sdkIntercept && hiddenSsoPackages != null && hiddenSsoPackages.contains(targetPkg)) {
            return null;
        }
        for (VirtualAppInfo candidate : allClones) {
            if (candidate != null && targetPkg.equals(candidate.packageName)) {
                return candidate;
            }
        }
        return null;
    }

    private Set<Integer> getReservedSlotsLocked(Context context, String excludeCloneId) {
        Set<Integer> reserved = new LinkedHashSet<>();
        if (context == null) return reserved;
        SharedPreferences prefs = context.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        for (int s = 0; s < 10; s++) {
            long until = prefs.getLong("lease_until_" + s, 0L);
            if (until > now) {
                String leaseClone = prefs.getString("lease_clone_" + s, null);
                if (leaseClone != null && !leaseClone.isEmpty() && !leaseClone.equals(excludeCloneId)) {
                    reserved.add(s);
                }
            }
        }
        return reserved;
    }

    private void reserveProcessSlotLocked(Context context, int slot, String cloneId) {
        if (context == null || slot < 0 || slot >= 10) return;
        long now = System.currentTimeMillis();
        context.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE)
                .edit()
                .putString("slot_" + slot, cloneId)
                .putString("lease_clone_" + slot, cloneId)
                .putLong("lease_until_" + slot, now + SLOT_LEASE_TTL_MS)
                .commit();
    }

    private String getSlotOwnerCloneId(Context context, int slot) {
        if (context == null || slot < 0 || slot >= 10) return null;
        return context.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE)
                .getString("slot_" + slot, null);
    }

    public void clearSlotOwner(Context context, String cloneId, int slotHint) {
        Context ctx = context != null ? context : appContext;
        if (ctx == null) return;
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        boolean changed = false;
        for (int s = 0; s < 10; s++) {
            String key = "slot_" + s;
            String owner = prefs.getString(key, null);
            String leaseClone = prefs.getString("lease_clone_" + s, null);
            if ((cloneId != null && (cloneId.equals(owner) || cloneId.equals(leaseClone)))
                    || (s == slotHint && owner != null)) {
                editor.remove(key);
                editor.remove("lease_clone_" + s);
                editor.remove("lease_until_" + s);
                editor.remove("dirty_p" + s);
                changed = true;
            }
        }
        if (changed) {
            editor.commit();
        }
    }

    public void addClone(VirtualAppInfo info) {
        synchronized (LOCK) {
            List<VirtualAppInfo> all = getAllClones();
            all.add(info);
            writeAllLocked(all);
        }
    }

    public void updateClone(VirtualAppInfo updated) {
        if (updated == null) return;
        synchronized (LOCK) {
            List<VirtualAppInfo> all = getAllClones();
            boolean found = false;
            for (int i = 0; i < all.size(); i++) {
                if (updated.cloneId.equals(all.get(i).cloneId)) {
                    all.set(i, updated);
                    found = true;
                    break;
                }
            }
            if (!found) {
                all.add(updated);
            }
            writeAllLocked(all);
        }
    }

    public void removeClone(String cloneId) {
        if (cloneId == null || cloneId.isEmpty()) return;
        synchronized (LOCK) {
            List<VirtualAppInfo> all = getAllClones();
            VirtualAppInfo targetInfo = null;
            List<VirtualAppInfo> remaining = new ArrayList<>();
            for (VirtualAppInfo info : all) {
                if (cloneId.equals(info.cloneId)) {
                    targetInfo = info;
                } else {
                    remaining.add(info);
                }
            }

            Set<Integer> slotsToStop = new LinkedHashSet<>();
            if (targetInfo != null && targetInfo.processSlot >= 0 && targetInfo.processSlot < 10) {
                slotsToStop.add(targetInfo.processSlot);
            }
            SharedPreferences slotPrefs = appContext.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE);
            for (int s = 0; s < 10; s++) {
                String owner = slotPrefs.getString("slot_" + s, null);
                if (cloneId.equals(owner)) {
                    slotsToStop.add(s);
                }
            }

            // (1) Finish tasks & kill the clone's sandbox process(es) and WAIT (max 1.5s, 25ms poll) until dead
            for (int slot : slotsToStop) {
                VirtualProcessTracker.finishCloneTasks(appContext, cloneId, slot);
                VirtualProcessTracker.killSlotAndWait(appContext, slot, 1500L);
            }

            // (2) Clear its slot owner and dirty flags in "clonespace_slots"
            clearSlotOwner(appContext, cloneId, targetInfo != null ? targetInfo.processSlot : -1);

            // (3) Delete clone root, isolated data, WebView dir, runtime cache, and per-clone logs
            deleteCloneArtifacts(cloneId, targetInfo, slotsToStop);
            File cloneRoot = getCloneRootDir(cloneId);
            if (cloneRoot.exists()) {
                SandboxLog.w(TAG, "Clone root still existed after delete; retrying once for " + cloneId);
                deleteRecursively(cloneRoot);
            }
            SandboxLog.removeCloneLogs(appContext, cloneId, targetInfo != null ? targetInfo.packageName : null);
            VirtualAppRuntime.invalidateCache(cloneId);

            // (4) Remove from registry and flush to disk
            writeAllLocked(remaining);
            SandboxLog.i(TAG, "Fully removed clone " + cloneId + " (slots=" + slotsToStop
                    + ", rootGone=" + !cloneRoot.exists() + ")");
        }
    }

    private void deleteCloneArtifacts(String cloneId, VirtualAppInfo targetInfo, Set<Integer> slots) {
        File cloneRoot = getCloneRootDir(cloneId);
        if (targetInfo != null && targetInfo.dataDir != null && !targetInfo.dataDir.isEmpty()) {
            File dataDir = new File(targetInfo.dataDir);
            deleteRecursively(new File(dataDir, "code_cache/oat"));
            deleteRecursively(new File(dataDir, "external_files"));
            deleteRecursively(new File(dataDir, "external_cache"));
            deleteRecursively(new File(dataDir, "external_data"));
            deleteRecursively(new File(dataDir, "external_media"));
            deleteRecursively(new File(dataDir, "sdcard"));
            deleteRecursively(dataDir);
        }
        if (targetInfo != null && targetInfo.obbDir != null && !targetInfo.obbDir.isEmpty()) {
            deleteRecursively(new File(targetInfo.obbDir));
        }
        if (targetInfo != null && targetInfo.manifestCachePath != null && !targetInfo.manifestCachePath.isEmpty()) {
            deleteRecursively(new File(targetInfo.manifestCachePath));
        }
        deleteRecursively(cloneRoot);

        try {
            File hostCodeCache = appContext.getCodeCacheDir();
            if (hostCodeCache != null) {
                deleteRecursively(new File(hostCodeCache, sanitizeId(cloneId)));
            }
        } catch (Throwable ignored) {
        }
        try {
            File hostExtFiles = appContext.getExternalFilesDir(null);
            if (hostExtFiles != null) {
                deleteRecursively(new File(hostExtFiles, sanitizeId(cloneId)));
            }
            File hostExtCache = appContext.getExternalCacheDir();
            if (hostExtCache != null) {
                deleteRecursively(new File(hostExtCache, sanitizeId(cloneId)));
            }
        } catch (Throwable ignored) {
        }

        deleteWebViewDirsForSlots(slots);
    }

    private void deleteWebViewDirsForSlots(Set<Integer> slots) {
        File filesDir = appContext.getFilesDir();
        File dataRoot = filesDir != null ? filesDir.getParentFile() : null;
        File cacheDir = appContext.getCacheDir();
        for (int slot : slots) {
            String suffix = "p" + slot;
            if (dataRoot != null) {
                deleteRecursively(new File(dataRoot, "app_webview_" + suffix));
                File[] rootChildren = dataRoot.listFiles();
                if (rootChildren != null) {
                    for (File child : rootChildren) {
                        String n = child.getName();
                        if (n.startsWith("app_webview_" + suffix)) {
                            deleteRecursively(child);
                        }
                    }
                }
            }
            if (cacheDir != null) {
                deleteRecursively(new File(cacheDir, "WebView/" + suffix));
                deleteRecursively(new File(cacheDir, "webview_" + suffix));
            }
        }
    }

    public void clearCloneData(String cloneId) {
        VirtualAppInfo info = getCloneById(cloneId);
        if (info == null) return;
        VirtualProcessTracker.killCloneAndWait(appContext, info, 1500L);
        File dataDir = new File(info.dataDir);
        if (dataDir.exists()) {
            deleteRecursively(dataDir);
        }
        ensureSandboxSubdirs(dataDir, info.packageName);
        if (info.processSlot >= 0 && info.processSlot < 10) {
            Set<Integer> s = new LinkedHashSet<>();
            s.add(info.processSlot);
            deleteWebViewDirsForSlots(s);
            VirtualProcessTracker.markSlotDirty(appContext, info.processSlot, false);
        }
        VirtualAppRuntime.invalidateCache(cloneId);
        SandboxLog.i(TAG, "Cleared isolated sandbox data for " + cloneId);
    }

    public static void ensureSandboxSubdirs(File dataDir) {
        ensureSandboxSubdirs(dataDir, null);
    }

    public static void ensureSandboxSubdirs(File dataDir, String packageName) {
        if (dataDir == null) return;
        if (!dataDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dataDir.mkdirs();
        }
        //noinspection ResultOfMethodCallIgnored
        dataDir.setWritable(true, false);
        //noinspection ResultOfMethodCallIgnored
        dataDir.setReadable(true, false);
        //noinspection ResultOfMethodCallIgnored
        dataDir.setExecutable(true, false);

        String[] subdirs = {
                "files", "cache", "databases", "shared_prefs",
                "code_cache", "code_cache/oat", "no_backup",
                "app_webview", "app_textures", "app_fallback",
                "external_files", "external_cache", "external_data", "external_media",
                "sdcard",
                "sdcard/Android", "sdcard/Android/data", "sdcard/Android/obb", "sdcard/Android/media",
                "sdcard/Download", "sdcard/Documents", "sdcard/Pictures",
                "sdcard/DCIM", "sdcard/DCIM/Camera", "sdcard/Movies", "sdcard/Music",
                "sdcard/Alarms", "sdcard/Notifications", "sdcard/Ringtones", "sdcard/Podcasts",
                "sdcard/com.garena.msdk"
        };
        for (String sub : subdirs) {
            createSandboxDir(new File(dataDir, sub));
        }
        if (packageName != null && !packageName.isEmpty()) {
            createSandboxDir(new File(dataDir, "sdcard/Android/data/" + packageName + "/files"));
            createSandboxDir(new File(dataDir, "sdcard/Android/data/" + packageName + "/cache"));
            createSandboxDir(new File(dataDir, "sdcard/Android/obb/" + packageName));
            createSandboxDir(new File(dataDir, "sdcard/Android/media/" + packageName));
        }
    }

    private static void createSandboxDir(File f) {
        if (!f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.mkdirs();
        }
        //noinspection ResultOfMethodCallIgnored
        f.setWritable(true, false);
        //noinspection ResultOfMethodCallIgnored
        f.setReadable(true, false);
        //noinspection ResultOfMethodCallIgnored
        f.setExecutable(true, false);
    }

    private void writeAllLocked(List<VirtualAppInfo> list) {
        try {
            JSONArray arr = new JSONArray();
            for (VirtualAppInfo info : list) {
                arr.put(info.toJson());
            }
            File tmp = new File(virtualRootDir, "registry.json.tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            if (!tmp.renameTo(registryFile)) {
                try (FileOutputStream fos = new FileOutputStream(registryFile, false)) {
                    fos.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
                    fos.getFD().sync();
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            cachedClones = new ArrayList<>(list);
            Map<String, VirtualAppInfo> map = new HashMap<>(list.size());
            for (VirtualAppInfo info : list) {
                if (info != null && info.cloneId != null) {
                    map.put(info.cloneId, info);
                }
            }
            cachedCloneMap = map;
            cachedLastModified = registryFile.lastModified();
            cachedFileLength = registryFile.length();
        } catch (Throwable t) {
            cachedClones = null;
            cachedCloneMap = null;
            cachedLastModified = -1L;
            cachedFileLength = -1L;
            SandboxLog.e(TAG, "Failed writing registry.json", t);
        }
    }

    public static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(true, false);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
