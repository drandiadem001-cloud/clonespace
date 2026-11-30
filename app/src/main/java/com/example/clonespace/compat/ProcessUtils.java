package com.example.clonespace.compat;

import android.app.Application;
import android.content.Context;
import android.os.Build;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * Process naming and slot detection helpers for :p0..:p9 sandbox isolation.
 */
public final class ProcessUtils {
    private static volatile String cachedProcessName;

    private ProcessUtils() {}

    public static String getCurrentProcessName(Context context) {
        if (cachedProcessName != null && !cachedProcessName.isEmpty()) {
            return cachedProcessName;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            String p = Application.getProcessName();
            if (p != null && !p.isEmpty()) {
                cachedProcessName = p;
                return p;
            }
        }
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/self/cmdline"))) {
            String line = br.readLine();
            if (line != null) {
                cachedProcessName = line.trim();
                return cachedProcessName;
            }
        } catch (Throwable ignored) {
        }
        if (context != null) {
            cachedProcessName = context.getPackageName();
        }
        return cachedProcessName != null ? cachedProcessName : "";
    }

    public static int extractSandboxSlot(String processName) {
        if (processName == null) return -1;
        int idx = processName.lastIndexOf(":p");
        if (idx < 0 || idx + 2 >= processName.length()) return -1;
        try {
            int slot = Integer.parseInt(processName.substring(idx + 2));
            return (slot >= 0 && slot <= 9) ? slot : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    public static boolean isSandboxProcess(Context context) {
        return extractSandboxSlot(getCurrentProcessName(context)) >= 0;
    }

    public static String getShortProcessLabel() {
        String p = cachedProcessName;
        if (p == null || p.isEmpty()) return "main";
        int idx = p.indexOf(':');
        return idx >= 0 ? p.substring(idx + 1) : "main";
    }
}
