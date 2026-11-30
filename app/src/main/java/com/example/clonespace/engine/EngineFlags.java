package com.example.clonespace.engine;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Per-clone engine compatibility feature flags with two built-in profiles:
 * - STANDARD: full virtualization hooks and eager provider startup.
 * - COMPAT: strips optional/aggressive hooks (eagerProviders, usesLibraryChain, sdkIntercept,
 *   earlyBoot, postExitKill, installerSource, rootGate) while preserving picker/browser
 *   interception, isolating resources/contexts, and core activity/service routing.
 */
public final class EngineFlags {
    public static final String PROFILE_STANDARD = "STANDARD";
    public static final String PROFILE_COMPAT = "COMPAT";
    private static final String PREFS_SLOTS = "clonespace_slots";

    public final String profile;
    public final boolean eagerProviders;
    public final boolean usesLibraryChain;
    public final boolean sdkIntercept;
    public final boolean pickerBrowserIntercept;
    public final boolean earlyBoot;
    public final boolean postExitKill;
    public final boolean installerSource;
    public final boolean rootGate;

    private EngineFlags(
            String profile,
            boolean eagerProviders,
            boolean usesLibraryChain,
            boolean sdkIntercept,
            boolean pickerBrowserIntercept,
            boolean earlyBoot,
            boolean postExitKill,
            boolean installerSource,
            boolean rootGate) {
        this.profile = profile;
        this.eagerProviders = eagerProviders;
        this.usesLibraryChain = usesLibraryChain;
        this.sdkIntercept = sdkIntercept;
        this.pickerBrowserIntercept = pickerBrowserIntercept;
        this.earlyBoot = earlyBoot;
        this.postExitKill = postExitKill;
        this.installerSource = installerSource;
        this.rootGate = rootGate;
    }

    public static final EngineFlags STANDARD = new EngineFlags(
            PROFILE_STANDARD,
            true,  // eagerProviders
            true,  // usesLibraryChain
            true,  // sdkIntercept
            true,  // pickerBrowserIntercept
            true,  // earlyBoot
            true,  // postExitKill
            true,  // installerSource
            true   // rootGate
    );

    public static final EngineFlags COMPAT = new EngineFlags(
            PROFILE_COMPAT,
            false, // eagerProviders
            false, // usesLibraryChain
            false, // sdkIntercept
            true,  // pickerBrowserIntercept
            false, // earlyBoot
            false, // postExitKill
            false, // installerSource
            false  // rootGate
    );

    public static String normalizeProfile(String profile) {
        if (PROFILE_COMPAT.equalsIgnoreCase(profile)) {
            return PROFILE_COMPAT;
        }
        return PROFILE_STANDARD;
    }

    public static EngineFlags forProfile(String profile) {
        return PROFILE_COMPAT.equalsIgnoreCase(profile) ? COMPAT : STANDARD;
    }

    public static EngineFlags forClone(VirtualAppInfo info) {
        return info != null ? forProfile(info.engineProfile) : STANDARD;
    }

    public static EngineFlags forRuntime(VirtualAppRuntime runtime) {
        return runtime != null ? forClone(runtime.getAppInfo()) : STANDARD;
    }

    public static EngineFlags forSlot(Context context, int slot) {
        if (context == null || slot < 0 || slot >= 10) {
            return STANDARD;
        }
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE);
            String ownerCloneId = prefs.getString("slot_" + slot, null);
            if (ownerCloneId != null && !ownerCloneId.isEmpty()) {
                VirtualAppInfo info = VirtualAppRepository.getInstance(context).getCloneById(ownerCloneId);
                return forClone(info);
            }
        } catch (Throwable ignored) {
        }
        return STANDARD;
    }

    public boolean isCompat() {
        return PROFILE_COMPAT.equals(profile);
    }
}
