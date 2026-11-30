package com.example.clonespace.engine;

import android.os.Build;
import android.os.Process;

import java.io.File;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Inspects APK native libraries and checks 32-bit/64-bit ABI compatibility against the running host process.
 * Prevents UnsatisfiedLinkError crashes when importing armeabi-v7a-only apps into a 64-bit process or vice versa.
 */
public final class AbiDetector {
    private AbiDetector() {}

    public static final class AbiCheckResult {
        public final boolean compatible;
        public final String selectedAbi;
        public final boolean hasNativeLibs;
        public final boolean hasDex;
        public final String errorReason;

        public AbiCheckResult(boolean compatible, String selectedAbi, boolean hasNativeLibs, boolean hasDex, String errorReason) {
            this.compatible = compatible;
            this.selectedAbi = selectedAbi;
            this.hasNativeLibs = hasNativeLibs;
            this.hasDex = hasDex;
            this.errorReason = errorReason;
        }
    }

    public static boolean isHostProcess64Bit() {
        try {
            return Process.is64Bit();
        } catch (Throwable ignored) {
            String arch = System.getProperty("os.arch", "");
            return arch.contains("64");
        }
    }

    public static AbiCheckResult inspectApks(List<String> apkPaths) {
        if (apkPaths == null || apkPaths.isEmpty()) {
            return new AbiCheckResult(false, "", false, false, "No APK paths provided");
        }
        Set<String> foundAbis = new HashSet<>();
        boolean hasDex = false;

        for (String path : apkPaths) {
            if (path == null || path.isEmpty()) continue;
            File file = new File(path);
            if (!file.exists() || !file.canRead()) {
                return new AbiCheckResult(false, "", false, false,
                        "Protected or unreadable APK split: " + file.getName());
            }
            try (ZipFile zip = new ZipFile(file)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry == null) continue;
                    String name = entry.getName();
                    if (name == null) continue;
                    if (!name.contains("/") && name.startsWith("classes") && name.endsWith(".dex")) {
                        hasDex = true;
                    } else if (name.startsWith("lib/") && name.endsWith(".so")) {
                        String[] parts = name.split("/");
                        if (parts.length >= 3 && !parts[1].isEmpty()) {
                            foundAbis.add(parts[1]);
                        }
                    }
                }
            } catch (Throwable t) {
                return new AbiCheckResult(false, "", false, false,
                        "Protected or unreadable APK archive: " + t.getMessage());
            }
        }

        if (!hasDex && foundAbis.isEmpty()) {
            return new AbiCheckResult(false, "", false, false,
                    "No DEX bytecode or native libraries found (protected or encrypted split)");
        }

        if (foundAbis.isEmpty()) {
            // Pure Java/Kotlin APK with no native .so files runs in both 32-bit and 64-bit processes.
            return new AbiCheckResult(true, isHostProcess64Bit() ? "arm64-v8a" : "armeabi-v7a", false, hasDex, null);
        }

        boolean host64 = isHostProcess64Bit();
        List<String> preferred = new ArrayList<>();
        String[] supportedAbis = Build.SUPPORTED_ABIS;
        if (supportedAbis != null && supportedAbis.length > 0) {
            for (String abi : supportedAbis) {
                if (host64 && ("arm64-v8a".equals(abi) || "x86_64".equals(abi))) {
                    preferred.add(abi);
                } else if (!host64 && ("armeabi-v7a".equals(abi) || "armeabi".equals(abi) || "x86".equals(abi))) {
                    preferred.add(abi);
                }
            }
        } else if (host64) {
            preferred.add("arm64-v8a");
            preferred.add("x86_64");
        } else {
            preferred.add("armeabi-v7a");
            preferred.add("armeabi");
            preferred.add("x86");
        }

        for (String candidate : preferred) {
            if (foundAbis.contains(candidate)) {
                return new AbiCheckResult(true, candidate, true, hasDex, null);
            }
        }

        String hostBitness = host64 ? "64-bit" : "32-bit";
        return new AbiCheckResult(
                false,
                "",
                true,
                hasDex,
                "ABI mismatch: host runs in " + hostBitness + " mode, app only provides " + foundAbis
        );
    }
}
