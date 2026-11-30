package com.example.clonespace.engine;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Metadata record representing one sandboxed clone instance inside CloneSpace.
 * Multiple clones of the same package are distinguished by cloneId and virtualUserId.
 */
public final class VirtualAppInfo {
    public String cloneId;
    public String packageName;
    public String appName;
    public int virtualUserId;
    public int processSlot; // 0..9 -> :p0..:p9
    public String baseApkPath;
    public List<String> splitApkPaths = new ArrayList<>();
    public String nativeLibDir;
    public String primaryAbi;
    public String dataDir;
    public String obbDir;
    public String iconPath;
    public String launchActivity;
    public String applicationClassName;
    public String versionName;
    public long versionCode;
    public String installerPackageName;
    public String manifestCachePath;
    public boolean sharedStorage = false;
    public boolean rootEnabled;
    public boolean hasProtectedSplit;
    public boolean permissionsPrompted;
    public String compatWarning;
    public String engineProfile = EngineFlags.PROFILE_STANDARD;
    public long createdAt;
    public long importTimestamp;
    public long lastLaunchedAt;
    public int launchCount;
    public List<String> declaredPermissions = new ArrayList<>();
    public Map<String, Boolean> permissionOverrides = new ConcurrentHashMap<>();
    public Set<String> askedPermissions = ConcurrentHashMap.newKeySet();
    public List<String> grantedTreeUris = new ArrayList<>();

    public String getProcessSuffix() {
        return ":p" + processSlot;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("cloneId", cloneId);
        obj.put("packageName", packageName);
        obj.put("appName", appName);
        obj.put("virtualUserId", virtualUserId);
        obj.put("processSlot", processSlot);
        obj.put("baseApkPath", baseApkPath);

        JSONArray splits = new JSONArray();
        for (String s : splitApkPaths) splits.put(s);
        obj.put("splitApkPaths", splits);

        obj.put("nativeLibDir", nativeLibDir);
        obj.put("primaryAbi", primaryAbi != null ? primaryAbi : "");
        obj.put("dataDir", dataDir);
        obj.put("obbDir", obbDir);
        obj.put("iconPath", iconPath);
        obj.put("launchActivity", launchActivity != null ? launchActivity : "");
        obj.put("applicationClassName", applicationClassName != null ? applicationClassName : "");
        obj.put("versionName", versionName != null ? versionName : "");
        obj.put("versionCode", versionCode);
        if (installerPackageName != null && !installerPackageName.isEmpty()) {
            obj.put("installerPackageName", installerPackageName);
        } else {
            obj.put("installerPackageName", JSONObject.NULL);
        }
        obj.put("manifestCachePath", manifestCachePath != null ? manifestCachePath : "");
        obj.put("sharedStorage", sharedStorage);
        obj.put("rootEnabled", rootEnabled);
        obj.put("hasProtectedSplit", hasProtectedSplit);
        obj.put("permissionsPrompted", permissionsPrompted);
        obj.put("compatWarning", compatWarning != null ? compatWarning : "");
        obj.put("engineProfile", EngineFlags.normalizeProfile(engineProfile));
        obj.put("createdAt", createdAt);
        obj.put("importTimestamp", importTimestamp > 0 ? importTimestamp : createdAt);
        obj.put("lastLaunchedAt", lastLaunchedAt);
        obj.put("launchCount", launchCount);

        JSONArray declPerms = new JSONArray();
        for (String p : declaredPermissions) declPerms.put(p);
        obj.put("declaredPermissions", declPerms);

        JSONObject permMap = new JSONObject();
        for (Map.Entry<String, Boolean> entry : permissionOverrides.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                permMap.put(entry.getKey(), entry.getValue());
            }
        }
        obj.put("permissionOverrides", permMap);

        JSONArray askedArr = new JSONArray();
        for (String p : askedPermissions) askedArr.put(p);
        obj.put("askedPermissions", askedArr);

        JSONArray treeArr = new JSONArray();
        for (String u : grantedTreeUris) {
            if (u != null && !u.isEmpty()) treeArr.put(u);
        }
        obj.put("grantedTreeUris", treeArr);
        return obj;
    }

    public static VirtualAppInfo fromJson(JSONObject obj) throws JSONException {
        VirtualAppInfo info = new VirtualAppInfo();
        info.cloneId = obj.getString("cloneId");
        info.packageName = obj.getString("packageName");
        info.appName = obj.getString("appName");
        info.virtualUserId = obj.optInt("virtualUserId", 0);
        info.processSlot = obj.optInt("processSlot", 0);
        info.baseApkPath = obj.getString("baseApkPath");

        JSONArray splits = obj.optJSONArray("splitApkPaths");
        if (splits != null) {
            for (int i = 0; i < splits.length(); i++) {
                info.splitApkPaths.add(splits.getString(i));
            }
        }

        info.nativeLibDir = obj.optString("nativeLibDir", "");
        info.primaryAbi = obj.optString("primaryAbi", "");
        info.dataDir = obj.optString("dataDir", "");
        info.obbDir = obj.optString("obbDir", "");
        info.iconPath = obj.optString("iconPath", "");
        info.launchActivity = obj.optString("launchActivity", "");
        info.applicationClassName = obj.optString("applicationClassName", "");
        info.versionName = obj.optString("versionName", "");
        info.versionCode = obj.optLong("versionCode", 1L);
        if (obj.isNull("installerPackageName")) {
            info.installerPackageName = null;
        } else {
            String inst = obj.optString("installerPackageName", "");
            info.installerPackageName = inst.isEmpty() ? null : inst;
        }
        info.manifestCachePath = obj.optString("manifestCachePath", "");
        info.sharedStorage = obj.optBoolean("sharedStorage", false);
        info.rootEnabled = obj.optBoolean("rootEnabled", false);
        info.hasProtectedSplit = obj.optBoolean("hasProtectedSplit", false);
        info.permissionsPrompted = obj.optBoolean("permissionsPrompted", false);
        info.compatWarning = obj.optString("compatWarning", "");
        info.engineProfile = EngineFlags.normalizeProfile(obj.optString("engineProfile", EngineFlags.PROFILE_STANDARD));
        info.createdAt = obj.optLong("createdAt", System.currentTimeMillis());
        info.importTimestamp = obj.optLong("importTimestamp", info.createdAt);
        info.lastLaunchedAt = obj.optLong("lastLaunchedAt", 0L);
        info.launchCount = obj.optInt("launchCount", 0);

        JSONArray declPerms = obj.optJSONArray("declaredPermissions");
        if (declPerms != null) {
            for (int i = 0; i < declPerms.length(); i++) {
                info.declaredPermissions.add(declPerms.getString(i));
            }
        }

        JSONObject permMap = obj.optJSONObject("permissionOverrides");
        if (permMap != null) {
            JSONArray names = permMap.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String k = names.getString(i);
                    if (k != null) {
                        info.permissionOverrides.put(k, permMap.optBoolean(k, true));
                    }
                }
            }
        }

        JSONArray askedArr = obj.optJSONArray("askedPermissions");
        if (askedArr != null) {
            for (int i = 0; i < askedArr.length(); i++) {
                String p = askedArr.getString(i);
                if (p != null) {
                    info.askedPermissions.add(p);
                }
            }
        }

        JSONArray treeArr = obj.optJSONArray("grantedTreeUris");
        if (treeArr != null) {
            for (int i = 0; i < treeArr.length(); i++) {
                String u = treeArr.optString(i, "");
                if (!u.isEmpty() && !info.grantedTreeUris.contains(u)) {
                    info.grantedTreeUris.add(u);
                }
            }
        }
        return info;
    }
}
