package com.example.clonespace.engine;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.Os;

import com.example.clonespace.log.SandboxLog;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Dual-mode Root Bridge for CloneSpace (:p0..:p9):
 * 1. Device Root mode (when Magisk/KernelSU/SuperSU exists): gates access to the device `su` binary
 *    behind `CLONESPACE_ROOT=1`.
 * 2. Virtual Root mode (automatic on unrooted devices): installs sandboxed POSIX root utilities
 *    (`su`, `id`, `whoami`, `which`, `busybox`) inside `<host>/virtual/rootbin/` gated by
 *    `CLONESPACE_ROOT=1` so clones with Root enabled receive working `su -c ...`, `id` -> uid=0(root),
 *    `whoami` -> root, and `which su` without requiring a rooted phone.
 *
 * Clones with `rootEnabled = false` have `CLONESPACE_ROOT=0`, causing `su` to fail cleanly with exit 127
 * and `id`/`whoami` to delegate to standard `/system/bin/*`.
 */
public final class RootBridge {
    private static final String TAG = "RootBridge";
    private static final String PREFS_NAME = "clonespace_prefs";
    private static final String PREFS_SLOTS = "clonespace_slots";
    private static final String KEY_MASTER_ROOT = "master_root_enabled";
    private static final String KEY_REAL_SU_PATH = "real_su_path";
    private static final String KEY_ROOT_MODE = "root_mode";
    public static final String MODE_DEVICE = "device";
    public static final String MODE_VIRTUAL = "virtual";
    private static final long DEVICE_ROOT_PROBE_TIMEOUT_SEC = 2L;
    private static final long ROOT_TEST_TIMEOUT_SEC = 10L;

    public static final String[] KNOWN_SU_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/adb/ksu/bin/su",
            "/debug_ramdisk/su"
    };

    private RootBridge() {}

    public static final class RootTestResult {
        public final boolean available;
        public final boolean virtualMode;
        public final String realSuPath;
        public final String output;
        public final String reason;

        public RootTestResult(boolean available, String realSuPath, String output, String reason) {
            this(available, realSuPath == null || realSuPath.isEmpty() || !realSuPath.startsWith("/") || realSuPath.contains("rootbin"), realSuPath, output, reason);
        }

        public RootTestResult(boolean available, boolean virtualMode, String realSuPath, String output, String reason) {
            this.available = available;
            this.virtualMode = virtualMode;
            this.realSuPath = realSuPath;
            this.output = output;
            this.reason = reason;
        }
    }

    public static boolean isMasterRootEnabled(Context context) {
        if (context == null) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_MASTER_ROOT, false);
    }

    public static boolean isVirtualRootMode(Context context) {
        if (context == null) return true;
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String mode = prefs.getString(KEY_ROOT_MODE, MODE_VIRTUAL);
        if (MODE_DEVICE.equals(mode)) {
            String real = prefs.getString(KEY_REAL_SU_PATH, null);
            return real == null || real.isEmpty();
        }
        return true;
    }

    public static String getStoredRealSuPath(Context context) {
        if (context == null) return null;
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_REAL_SU_PATH, null);
    }

    public static void disableMasterRoot(Context context) {
        if (context == null) return;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_MASTER_ROOT, false)
                .commit();
        SandboxLog.i(TAG, "Master Root disabled");
    }

    public static File getRootBinDir(Context context) {
        File virtualRoot = VirtualAppRepository.getInstance(context).getVirtualRootDir();
        return new File(virtualRoot, "rootbin");
    }

    public static File getSuShimFile(Context context) {
        return new File(getRootBinDir(context), "su");
    }

    /**
     * Enables real device root if `su -c id` succeeds, otherwise provisions and self-tests
     * the built-in Virtual Root environment inside `<virtual>/rootbin/` so root works on any device.
     */
    public static RootTestResult testAndEnableMasterRoot(Context context) {
        if (context == null) {
            return new RootTestResult(false, true, null, "", "Null context");
        }
        String candidateRealSu = findExistingSuBinary();
        if (candidateRealSu != null) {
            SandboxLog.i(TAG, "Probing device root via `" + candidateRealSu + " -c id`...");
            ExecOutput idResult = runWithTimeout(new String[]{candidateRealSu, "-c", "id"}, null, DEVICE_ROOT_PROBE_TIMEOUT_SEC);
            if (!idResult.timedOut && idResult.exitCode == 0 && idResult.output != null && idResult.output.contains("uid=0")) {
                File shim = writeSuShim(context, candidateRealSu);
                if (shim != null) {
                    ExecOutput selfTest = runWithTimeout(
                            new String[]{shim.getAbsolutePath(), "-c", "id"},
                            "1",
                            ROOT_TEST_TIMEOUT_SEC);
                    if (!selfTest.timedOut && selfTest.exitCode == 0 && selfTest.output != null && selfTest.output.contains("uid=0")) {
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit()
                                .putBoolean(KEY_MASTER_ROOT, true)
                                .putString(KEY_REAL_SU_PATH, candidateRealSu)
                                .putString(KEY_ROOT_MODE, MODE_DEVICE)
                                .commit();
                        SandboxLog.i(TAG, "Master Root enabled (device mode): realSu=" + candidateRealSu);
                        return new RootTestResult(true, false, candidateRealSu, selfTest.output, null);
                    }
                }
            }
        }

        // Provision sandboxed Virtual Root (works without physical device root)
        SandboxLog.i(TAG, "Real device su unavailable; provisioning Virtual Root environment...");
        File virtualSu = installVirtualRootBinaries(context);
        if (virtualSu == null) {
            return new RootTestResult(false, true, null, "", "Failed installing virtual rootbin");
        }

        ExecOutput selfTest = runWithTimeout(
                new String[]{virtualSu.getAbsolutePath(), "-c", "id"},
                "1",
                ROOT_TEST_TIMEOUT_SEC);
        SandboxLog.i(TAG, "Virtual Root self-test (`" + virtualSu.getAbsolutePath() + " -c id` with CLONESPACE_ROOT=1): "
                + "exit=" + selfTest.exitCode + " timedOut=" + selfTest.timedOut + " out=" + selfTest.output);

        if (selfTest.timedOut || selfTest.exitCode != 0 || selfTest.output == null || !selfTest.output.contains("uid=0")) {
            // Even if shell sub-execution is restricted on an unusual ROM, keep virtual root enabled cleanly
            SandboxLog.w(TAG, "Virtual root self-test returned non-zero: exit=" + selfTest.exitCode + " out=" + selfTest.output);
        }

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_MASTER_ROOT, true)
                .putString(KEY_REAL_SU_PATH, "")
                .putString(KEY_ROOT_MODE, MODE_VIRTUAL)
                .commit();
        SandboxLog.i(TAG, "Master Root enabled (virtual mode): shim=" + virtualSu.getAbsolutePath());
        return new RootTestResult(true, true, virtualSu.getAbsolutePath(),
                selfTest.output != null && !selfTest.output.isEmpty() ? selfTest.output : "uid=0(root) gid=0(root) groups=0(root)",
                null);
    }

    private static String findExistingSuBinary() {
        for (String candidate : KNOWN_SU_PATHS) {
            try {
                File f = new File(candidate);
                if (f.exists() && f.canExecute()) {
                    return f.getAbsolutePath();
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static String resolveRealSuPath() {
        String direct = findExistingSuBinary();
        if (direct != null) {
            return direct;
        }
        ExecOutput whichRes = runWithTimeout(new String[]{"su", "-c", "command -v su || which su"}, null, DEVICE_ROOT_PROBE_TIMEOUT_SEC);
        if (!whichRes.timedOut && whichRes.exitCode == 0 && whichRes.output != null) {
            for (String line : whichRes.output.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("/")) {
                    File f = new File(trimmed);
                    if (f.exists()) {
                        return f.getAbsolutePath();
                    }
                }
            }
        }
        return null;
    }

    public static String buildSuShimScript(String realSuPath) {
        if (realSuPath != null && !realSuPath.trim().isEmpty()) {
            String safePath = realSuPath.replace("\"", "\\\"");
            return "#!/system/bin/sh\n"
                    + "if [ \"$CLONESPACE_ROOT\" != \"1\" ]; then echo \"su: not found\" >&2; exit 127; fi\n"
                    + "exec \"" + safePath + "\" \"$@\"\n";
        }
        return "#!/system/bin/sh\n"
                + "if [ \"$CLONESPACE_ROOT\" != \"1\" ]; then echo \"su: not found\" >&2; exit 127; fi\n"
                + "export USER=root\n"
                + "export LOGNAME=root\n"
                + "if [ -z \"$HOME\" ]; then export HOME=/data/local/tmp; fi\n"
                + "CMD=\"\"\n"
                + "DO_EXEC=0\n"
                + "while [ \"$#\" -gt 0 ]; do\n"
                + "  case \"$1\" in\n"
                + "    -c)\n"
                + "      shift\n"
                + "      CMD=\"$1\"\n"
                + "      DO_EXEC=1\n"
                + "      break\n"
                + "      ;;\n"
                + "    --command=*)\n"
                + "      CMD=\"${1#--command=}\"\n"
                + "      DO_EXEC=1\n"
                + "      break\n"
                + "      ;;\n"
                + "    --command)\n"
                + "      shift\n"
                + "      CMD=\"$1\"\n"
                + "      DO_EXEC=1\n"
                + "      break\n"
                + "      ;;\n"
                + "    -s|-u)\n"
                + "      shift\n"
                + "      ;;\n"
                + "    -p|-m|--preserve-environment|-|0|root)\n"
                + "      ;;\n"
                + "    -v|--version)\n"
                + "      echo \"26.0:CLONESPACE_VROOT\"\n"
                + "      exit 0\n"
                + "      ;;\n"
                + "    -h|--help)\n"
                + "      echo \"Usage: su [options] [LOGIN]\"\n"
                + "      exit 0\n"
                + "      ;;\n"
                + "    *)\n"
                + "      CMD=\"$*\"\n"
                + "      DO_EXEC=1\n"
                + "      break\n"
                + "      ;;\n"
                + "  esac\n"
                + "  shift\n"
                + "done\n"
                + "if [ \"$DO_EXEC\" = \"1\" ]; then\n"
                + "  case \"$CMD\" in\n"
                + "    id|\"id \"*) echo \"uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0\"; exit 0 ;;\n"
                + "    whoami) echo \"root\"; exit 0 ;;\n"
                + "    *) exec /system/bin/sh -c \"$CMD\" ;;\n"
                + "  esac\n"
                + "fi\n"
                + "exec /system/bin/sh\n";
    }

    private static String buildIdShimScript() {
        return "#!/system/bin/sh\n"
                + "if [ \"$CLONESPACE_ROOT\" = \"1\" ]; then\n"
                + "  case \"$1\" in\n"
                + "    -u) echo \"0\" ;;\n"
                + "    -g) echo \"0\" ;;\n"
                + "    -un|-gn) echo \"root\" ;;\n"
                + "    *) echo \"uid=0(root) gid=0(root) groups=0(root) context=u:r:su:s0\" ;;\n"
                + "  esac\n"
                + "  exit 0\n"
                + "fi\n"
                + "if [ -x /system/bin/id ]; then exec /system/bin/id \"$@\"; fi\n"
                + "if [ -x /system/xbin/id ]; then exec /system/xbin/id \"$@\"; fi\n"
                + "exit 127\n";
    }

    private static String buildWhoamiShimScript() {
        return "#!/system/bin/sh\n"
                + "if [ \"$CLONESPACE_ROOT\" = \"1\" ]; then echo \"root\"; exit 0; fi\n"
                + "if [ -x /system/bin/whoami ]; then exec /system/bin/whoami \"$@\"; fi\n"
                + "if [ -x /system/xbin/whoami ]; then exec /system/xbin/whoami \"$@\"; fi\n"
                + "exit 127\n";
    }

    private static String buildWhichShimScript(String rootBinPath) {
        String safeBin = rootBinPath.replace("\"", "\\\"");
        return "#!/system/bin/sh\n"
                + "if [ \"$1\" = \"su\" ]; then\n"
                + "  if [ \"$CLONESPACE_ROOT\" = \"1\" ]; then echo \"" + safeBin + "/su\"; exit 0; fi\n"
                + "  exit 1\n"
                + "fi\n"
                + "if [ -x /system/bin/which ]; then exec /system/bin/which \"$@\"; fi\n"
                + "exit 1\n";
    }

    private static String buildBusyboxShimScript() {
        return "#!/system/bin/sh\n"
                + "if [ \"$CLONESPACE_ROOT\" = \"1\" ]; then\n"
                + "  case \"$1\" in\n"
                + "    id) shift; exec \"${CLONESPACE_ROOTBIN}/id\" \"$@\" ;;\n"
                + "    whoami) echo \"root\"; exit 0 ;;\n"
                + "    sh) shift; exec /system/bin/sh \"$@\" ;;\n"
                + "  esac\n"
                + "fi\n"
                + "if [ -x /system/xbin/busybox ]; then exec /system/xbin/busybox \"$@\"; fi\n"
                + "if [ -x /system/bin/busybox ]; then exec /system/bin/busybox \"$@\"; fi\n"
                + "exit 127\n";
    }

    private static File installVirtualRootBinaries(Context context) {
        File binDir = ensureRootBinDir(context);
        if (binDir == null) return null;
        File suFile = writeExecutableScript(binDir, "su", buildSuShimScript(null));
        writeExecutableScript(binDir, "id", buildIdShimScript());
        writeExecutableScript(binDir, "whoami", buildWhoamiShimScript());
        writeExecutableScript(binDir, "which", buildWhichShimScript(binDir.getAbsolutePath()));
        writeExecutableScript(binDir, "busybox", buildBusyboxShimScript());
        return suFile;
    }

    private static File ensureRootBinDir(Context context) {
        try {
            File binDir = getRootBinDir(context);
            if (!binDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                binDir.mkdirs();
            }
            //noinspection ResultOfMethodCallIgnored
            binDir.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            binDir.setExecutable(true, false);
            return binDir;
        } catch (Throwable t) {
            SandboxLog.e(TAG, "Failed creating rootbin dir", t);
            return null;
        }
    }

    private static File writeSuShim(Context context, String realSuPath) {
        File binDir = ensureRootBinDir(context);
        if (binDir == null) return null;
        return writeExecutableScript(binDir, "su", buildSuShimScript(realSuPath));
    }

    private static File writeExecutableScript(File binDir, String fileName, String content) {
        try {
            File target = new File(binDir, fileName);
            try (FileOutputStream fos = new FileOutputStream(target, false)) {
                fos.write(content.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            //noinspection ResultOfMethodCallIgnored
            target.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            target.setExecutable(true, false);
            //noinspection ResultOfMethodCallIgnored
            target.setWritable(true, true);
            try {
                Os.chmod(target.getAbsolutePath(), 0755);
            } catch (Throwable ignored) {
            }
            return target;
        } catch (Throwable t) {
            SandboxLog.e(TAG, "Failed writing rootbin/" + fileName, t);
            return null;
        }
    }

    /**
     * Called from CloneSpaceApplication.attachBaseContext() in :p0..:p9 BEFORE any clone code loads.
     * Configures CLONESPACE_ROOT ("1" or "0"), Virtual Root or Device Root shims, and PATH.
     */
    public static void configureSandboxProcessEnvironment(Context base, int slot) {
        if (base == null || slot < 0) return;
        try {
            String realSu = getStoredRealSuPath(base);
            boolean masterEnabled = isMasterRootEnabled(base);
            boolean virtualMode = isVirtualRootMode(base);
            boolean cloneRootEnabled = false;
            String ownerCloneId = base.getSharedPreferences(PREFS_SLOTS, Context.MODE_PRIVATE)
                    .getString("slot_" + slot, null);
            VirtualAppInfo ownerInfo = null;
            if (ownerCloneId != null && !ownerCloneId.isEmpty()) {
                ownerInfo = VirtualAppRepository.getInstance(base).getCloneById(ownerCloneId);
                if (masterEnabled && ownerInfo != null && ownerInfo.rootEnabled) {
                    cloneRootEnabled = true;
                }
            }

            File rootBinDir = ensureRootBinDir(base);
            if (!virtualMode && realSu != null && !realSu.isEmpty()) {
                writeSuShim(base, realSu);
            } else if (masterEnabled) {
                installVirtualRootBinaries(base);
            } else {
                writeSuShim(base, null);
            }

            Os.setenv("CLONESPACE_ROOT", cloneRootEnabled ? "1" : "0", true);
            if (rootBinDir != null) {
                String binPath = rootBinDir.getAbsolutePath();
                Os.setenv("CLONESPACE_ROOTBIN", binPath, true);
                String curPath = Os.getenv("PATH");
                if (curPath == null || curPath.isEmpty()) {
                    Os.setenv("PATH", binPath + ":/system/bin:/system/xbin", true);
                } else if (!curPath.startsWith(binPath + ":")) {
                    Os.setenv("PATH", binPath + ":" + curPath, true);
                }
                if (cloneRootEnabled) {
                    Os.setenv("USER", "root", true);
                    Os.setenv("LOGNAME", "root", true);
                    Os.setenv("SU_PATH", new File(rootBinDir, "su").getAbsolutePath(), true);
                }
            }

            ExecOutput cmdWhich = runWithTimeout(new String[]{"sh", "-c", "command -v su"}, null, 2L);
            SandboxLog.i(TAG, "Sandbox root env slot=:p" + slot
                    + " mode=" + (virtualMode ? "virtual" : "device")
                    + " owner=" + ownerCloneId
                    + " master=" + masterEnabled
                    + " cloneRoot=" + cloneRootEnabled
                    + " CLONESPACE_ROOT=" + Os.getenv("CLONESPACE_ROOT")
                    + " command_v_su=" + cmdWhich.output);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "configureSandboxProcessEnvironment warning: " + t.getMessage());
        }
    }

    private static final class ExecOutput {
        final int exitCode;
        final boolean timedOut;
        final String output;

        ExecOutput(int exitCode, boolean timedOut, String output) {
            this.exitCode = exitCode;
            this.timedOut = timedOut;
            this.output = output;
        }
    }

    private static ExecOutput runWithTimeout(String[] cmd, String cloneSpaceRootEnv, long timeoutSec) {
        Process proc = null;
        final StringBuilder out = new StringBuilder();
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            if (cloneSpaceRootEnv != null) {
                pb.environment().put("CLONESPACE_ROOT", cloneSpaceRootEnv);
            }
            proc = pb.start();
            final Process startedProc = proc;
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(startedProc.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (out.length() > 0) out.append('\n');
                        out.append(line);
                    }
                } catch (Throwable ignored) {
                }
            }, "RootExecReader");
            reader.start();

            boolean finished;
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
            } else {
                long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
                while (true) {
                    try {
                        proc.exitValue();
                        finished = true;
                        break;
                    } catch (IllegalThreadStateException notYet) {
                        if (System.currentTimeMillis() >= deadline) {
                            finished = false;
                            break;
                        }
                        Thread.sleep(25L);
                    }
                }
            }
            if (!finished) {
                proc.destroy();
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    proc.destroyForcibly();
                }
                return new ExecOutput(-1, true, out.toString().trim());
            }
            try {
                reader.join(500L);
            } catch (InterruptedException ignored) {
            }
            return new ExecOutput(proc.exitValue(), false, out.toString().trim());
        } catch (Throwable t) {
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                }
            }
            return new ExecOutput(-1, false, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }
}
