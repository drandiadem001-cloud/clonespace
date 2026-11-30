package com.example.clonespace.engine.hook;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.app.PendingIntent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcelable;
import android.os.PersistableBundle;
import android.os.Process;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.InflateException;
import android.view.WindowManager;

import com.example.R;
import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.compat.ReflectHelper;
import com.example.clonespace.engine.CompatRelaunchActivity;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.ParsedApkManifest;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.VirtualContextWrapper;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.log.ErrorReporter;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.PermissionProxyActivity;
import com.example.clonespace.perm.SafStorageHelper;
import com.example.clonespace.perm.VirtualPermissionManager;
import com.example.clonespace.stub.StubActivity;
import com.example.clonespace.stub.StubService;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Custom Instrumentation installed into ActivityThread.mInstrumentation:
 * - Instantiates virtual clone Activities using the clone's DexClassLoader.
 * - Injects VirtualContextWrapper, isolated Resources/Theme, clone ActivityInfo + ApplicationInfo,
 *   and virtual Application before onCreate.
 * - Attaches LaunchOverlay onto root clone Activity DecorView (2s min + first frame drawn),
 *   removing it immediately on any error/crash.
 * - Logs launch timing milestones (activityOnCreate, firstFrame) and every clone Intent.
 * - Passes file picker Intents directly to system picker on the same tap (no extra Activity hop).
 * - Routes GMS auth/sign-in intents via PermissionProxyActivity.MODE_GMS_AUTH.
 * - Enforces CloneSpace's own launcher icon on TaskDescription in injectVirtualEnvironment,
 *   callActivityOnResume, and callActivityOnPostCreate.
 */
public final class VirtualInstrumentation extends Instrumentation {
    private static final String TAG = "VirtualInstrumentation";
    private static final String ACTION_REQUEST_PERMISSIONS = "android.content.pm.action.REQUEST_PERMISSIONS";
    private static final String EXTRA_REQUEST_PERMISSIONS_NAMES = "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES";
    private static volatile Intent interceptHandledSentinel;
    private static final long IDLE_PROCESS_KILL_DELAY_MS = 700L;

    private static volatile boolean installed = false;
    private static volatile boolean usedVirtualLoader = false;
    private static volatile String newActivityStatus = "Instrumentation.newActivity used virtual loader: no (not invoked)";
    private static volatile Bitmap cachedHostLauncherBitmap;

    private static final AtomicLong activityLifecycleGeneration = new AtomicLong(0L);
    private static final Map<String, WeakReference<Activity>> liveActivities = new ConcurrentHashMap<>();
    private static final Map<String, String> liveStubByVirtualClass = new ConcurrentHashMap<>();
    private static final Map<String, CallerRecord> pendingCallerByTargetClass = new ConcurrentHashMap<>();
    private static final Map<IBinder, CallerRecord> callerByActivityToken =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final List<WeakReference<Activity>> orderedLiveActivities = new ArrayList<>();
    private static final Set<Activity> activeSandboxActivities =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final Set<Activity> cloneActivities =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static volatile Handler idleKillHandler;
    private static Runnable pendingIdleKillRunnable;

    public static final class CallerRecord {
        public final String clonePkg;
        public final String callerClass;
        public final boolean forResult;

        public CallerRecord(String clonePkg, String callerClass, boolean forResult) {
            this.clonePkg = clonePkg;
            this.callerClass = callerClass;
            this.forResult = forResult;
        }
    }

    public static void recordVirtualCaller(Activity callerAct, String clonePkg, String targetVirtualClass, boolean forResult) {
        if (TextUtils.isEmpty(clonePkg) || TextUtils.isEmpty(targetVirtualClass)) return;
        String callerCls = callerAct != null ? callerAct.getClass().getName() : null;
        pendingCallerByTargetClass.put(targetVirtualClass, new CallerRecord(clonePkg, callerCls, forResult));
    }

    public static CallerRecord getCallerRecordForToken(IBinder token) {
        if (token == null) return null;
        synchronized (callerByActivityToken) {
            return callerByActivityToken.get(token);
        }
    }

    private static IBinder getActivityTokenSafely(Activity activity) {
        if (activity == null) return null;
        try {
            Method m = ReflectHelper.findMethod(Activity.class, "getActivityToken");
            if (m != null) {
                Object res = m.invoke(activity);
                if (res instanceof IBinder) return (IBinder) res;
            }
            Field f = ReflectHelper.findFieldByNameInHierarchy(Activity.class, "mToken");
            if (f != null) {
                Object res = f.get(activity);
                if (res instanceof IBinder) return (IBinder) res;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Intent getInterceptHandledSentinel() {
        Intent sentinel = interceptHandledSentinel;
        if (sentinel == null) {
            sentinel = new Intent("__CLONESPACE_INTERCEPT_HANDLED__");
            interceptHandledSentinel = sentinel;
        }
        return sentinel;
    }

    private static Handler getIdleKillHandler() {
        Handler h = idleKillHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            idleKillHandler = h;
        }
        return h;
    }

    private final Context hostContext;
    private final Instrumentation base;

    private VirtualInstrumentation(Context hostContext, Instrumentation base) {
        this.hostContext = hostContext;
        this.base = base;
    }

    public static boolean isInstalled() {
        return installed;
    }

    public static boolean hasUsedVirtualLoader() {
        return usedVirtualLoader;
    }

    public static String getNewActivityStatus() {
        return newActivityStatus;
    }

    public static long markActivityLifecycleActive() {
        cancelPendingIdleKill();
        StubService.cancelPrewarmKill();
        return activityLifecycleGeneration.incrementAndGet();
    }

    public static long getActivityLifecycleGeneration() {
        return activityLifecycleGeneration.get();
    }

    public static boolean hasAnyActiveActivities() {
        pruneDestroyedActivities();
        return !activeSandboxActivities.isEmpty();
    }

    public static void cancelPendingIdleKill() {
        synchronized (VirtualInstrumentation.class) {
            if (pendingIdleKillRunnable != null) {
                getIdleKillHandler().removeCallbacks(pendingIdleKillRunnable);
                pendingIdleKillRunnable = null;
            }
        }
    }

    public static void registerAuxiliaryActivity(Activity activity) {
        if (activity == null) return;
        markActivityLifecycleActive();
        activeSandboxActivities.add(activity);
    }

    public static void unregisterAuxiliaryActivity(Activity activity, Context context) {
        if (activity != null) {
            activeSandboxActivities.remove(activity);
        }
        scheduleIdleKillIfEmpty(context);
    }

    public static void scheduleIdleKillIfEmpty(Context context) {
        if (context == null || !ProcessUtils.isSandboxProcess(context)) return;
        EngineFlags flags = EngineFlags.forRuntime(VirtualAppRuntime.getActive());
        if (!flags.postExitKill) {
            return;
        }
        pruneDestroyedActivities();
        if (!activeSandboxActivities.isEmpty() || StubService.hasActiveServices()) {
            return;
        }
        final long scheduledGen = activityLifecycleGeneration.get();
        synchronized (VirtualInstrumentation.class) {
            Handler handler = getIdleKillHandler();
            if (pendingIdleKillRunnable != null) {
                handler.removeCallbacks(pendingIdleKillRunnable);
            }
            pendingIdleKillRunnable = () -> {
                pruneDestroyedActivities();
                if (scheduledGen == activityLifecycleGeneration.get()
                        && activeSandboxActivities.isEmpty()
                        && !StubService.hasActiveServices()) {
                    SandboxLog.i(TAG, "Last clone Activity destroyed and no services left; killing sandbox process pid=" + Process.myPid());
                    Process.killProcess(Process.myPid());
                }
            };
            handler.postDelayed(pendingIdleKillRunnable, IDLE_PROCESS_KILL_DELAY_MS);
        }
    }

    private static void pruneDestroyedActivities() {
        synchronized (activeSandboxActivities) {
            Iterator<Activity> it = activeSandboxActivities.iterator();
            while (it.hasNext()) {
                Activity a = it.next();
                if (a == null || a.isDestroyed()) {
                    it.remove();
                }
            }
        }
    }

    public static String findLiveStubForVirtualClass(String virtualClass) {
        if (TextUtils.isEmpty(virtualClass)) return null;
        Activity act = findLiveActivityForVirtualClass(virtualClass);
        if (act == null) {
            return null;
        }
        return liveStubByVirtualClass.get(virtualClass);
    }

    public static Activity findLiveActivityForVirtualClass(String virtualClass) {
        if (TextUtils.isEmpty(virtualClass)) return null;
        WeakReference<Activity> ref = liveActivities.get(virtualClass);
        Activity act = ref != null ? ref.get() : null;
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            liveActivities.remove(virtualClass);
            liveStubByVirtualClass.remove(virtualClass);
            return null;
        }
        return act;
    }

    private static boolean sharesStubWithOtherLiveActivity(Activity target) {
        if (target == null || target.getComponentName() == null) return false;
        String stubName = target.getComponentName().getClassName();
        synchronized (orderedLiveActivities) {
            for (WeakReference<Activity> ref : orderedLiveActivities) {
                Activity a = ref != null ? ref.get() : null;
                if (a != null && a != target && !a.isFinishing() && !a.isDestroyed()
                        && a.getComponentName() != null
                        && stubName.equals(a.getComponentName().getClassName())) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean deliverRedirectToLiveActivity(Activity target, Intent newIntent) {
        if (target == null || target.isFinishing() || target.isDestroyed() || newIntent == null) {
            return false;
        }
        final List<Activity> toFinishAbove = new ArrayList<>();
        synchronized (orderedLiveActivities) {
            int idx = -1;
            for (int i = 0; i < orderedLiveActivities.size(); i++) {
                Activity a = orderedLiveActivities.get(i).get();
                if (a == target) {
                    idx = i;
                    break;
                }
            }
            if (idx >= 0) {
                for (int j = idx + 1; j < orderedLiveActivities.size(); j++) {
                    Activity above = orderedLiveActivities.get(j).get();
                    if (above != null && above != target && !above.isFinishing() && !above.isDestroyed()) {
                        toFinishAbove.add(above);
                    }
                }
            }
        }
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        Intent prepared = new Intent(newIntent);
        if (runtime != null) {
            prepared.setExtrasClassLoader(runtime.getClassLoader());
        }
        final Runnable deliverTask = () -> {
            for (Activity above : toFinishAbove) {
                try {
                    if (!above.isFinishing() && !above.isDestroyed()) {
                        above.finish();
                    }
                } catch (Throwable ignored) {
                }
            }
            if (target.isFinishing() || target.isDestroyed()) {
                return;
            }
            try {
                target.setIntent(prepared);
                Method performNewIntent = ReflectHelper.findMethod(Activity.class, "performNewIntent", Intent.class);
                if (performNewIntent != null) {
                    performNewIntent.invoke(target, prepared);
                } else {
                    Method onNewIntent = ReflectHelper.findMethod(target.getClass(), "onNewIntent", Intent.class);
                    if (onNewIntent != null) {
                        onNewIntent.invoke(target, prepared);
                    }
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "deliverRedirectToLiveActivity failed: " + t.getMessage());
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            deliverTask.run();
        } else {
            getIdleKillHandler().post(deliverTask);
        }
        return true;
    }

    private static Activity getTopLiveActivity() {
        synchronized (orderedLiveActivities) {
            for (int i = orderedLiveActivities.size() - 1; i >= 0; i--) {
                Activity act = orderedLiveActivities.get(i).get();
                if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                    return act;
                }
            }
        }
        for (WeakReference<Activity> ref : liveActivities.values()) {
            Activity act = ref != null ? ref.get() : null;
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                return act;
            }
        }
        return null;
    }

    @SuppressLint("PrivateApi")
    public static void install(Context hostContext) {
        if (installed) return;
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentActivityThread = ReflectHelper.findMethod(activityThreadClass, "currentActivityThread");
            Object activityThread = currentActivityThread != null ? currentActivityThread.invoke(null) : null;
            if (activityThread == null) {
                Field f = ReflectHelper.findStaticFieldByType(activityThreadClass, activityThreadClass, "sCurrentActivityThread");
                if (f != null) activityThread = f.get(null);
            }
            if (activityThread == null) {
                SandboxLog.diagFailure("HOOK_INST", "VirtualInstrumentation", "ActivityThread instance null", null);
                return;
            }

            Field mInstField = ReflectHelper.findFieldByType(activityThread.getClass(), Instrumentation.class, "mInstrumentation");
            if (mInstField == null) {
                SandboxLog.diagFailure("HOOK_INST", "VirtualInstrumentation", "mInstrumentation field not found", null);
                return;
            }
            Instrumentation current = (Instrumentation) mInstField.get(activityThread);
            if (current instanceof VirtualInstrumentation) {
                installed = true;
                return;
            }
            Context appCtx = hostContext.getApplicationContext();
            VirtualInstrumentation hooked = new VirtualInstrumentation(appCtx != null ? appCtx : hostContext, current);
            mInstField.set(activityThread, hooked);
            installed = true;
            SandboxLog.i(TAG, "VirtualInstrumentation installed via " + mInstField.getName());
        } catch (Throwable t) {
            SandboxLog.diagFailure("HOOK_INST", "VirtualInstrumentation", "Failed installing Instrumentation", t);
        }
    }

    // Hidden framework overloads
    public ActivityResult execStartActivity(
            Context who, IBinder contextThread, IBinder token, Activity target,
            Intent intent, int requestCode, Bundle options) {
        Intent rewritten = interceptOrRewriteIntent(target, null, intent, requestCode);
        if (rewritten == getInterceptHandledSentinel()) {
            return null;
        }
        Intent finalIntent = rewritten != null ? rewritten : intent;
        return invokeBaseExecStartActivity(
                new Class<?>[]{Context.class, IBinder.class, IBinder.class, Activity.class, Intent.class, int.class, Bundle.class},
                who, contextThread, token, target, finalIntent, requestCode, options);
    }

    public ActivityResult execStartActivity(
            Context who, IBinder contextThread, IBinder token, String resultWho,
            Intent intent, int requestCode, Bundle options) {
        Activity target = (who instanceof Activity) ? (Activity) who : getTopLiveActivity();
        Intent rewritten = interceptOrRewriteIntent(target, resultWho, intent, requestCode);
        if (rewritten == getInterceptHandledSentinel()) {
            return null;
        }
        Intent finalIntent = rewritten != null ? rewritten : intent;
        return invokeBaseExecStartActivity(
                new Class<?>[]{Context.class, IBinder.class, IBinder.class, String.class, Intent.class, int.class, Bundle.class},
                who, contextThread, token, resultWho, finalIntent, requestCode, options);
    }

    @SuppressWarnings("deprecation")
    public ActivityResult execStartActivity(
            Context who, IBinder contextThread, IBinder token, android.app.Fragment target,
            Intent intent, int requestCode, Bundle options) {
        Activity act = target != null ? target.getActivity() : null;
        String fWho = extractFragmentWho(target);
        Intent rewritten = interceptOrRewriteIntent(act, fWho, intent, requestCode);
        if (rewritten == getInterceptHandledSentinel()) {
            return null;
        }
        Intent finalIntent = rewritten != null ? rewritten : intent;
        return invokeBaseExecStartActivity(
                new Class<?>[]{Context.class, IBinder.class, IBinder.class, android.app.Fragment.class, Intent.class, int.class, Bundle.class},
                who, contextThread, token, target, finalIntent, requestCode, options);
    }

    @SuppressWarnings("deprecation")
    private String extractFragmentWho(android.app.Fragment fragment) {
        if (fragment == null) return null;
        try {
            Field f = ReflectHelper.findFieldByNameInHierarchy(fragment.getClass(), "mWho");
            if (f != null) {
                Object val = f.get(fragment);
                if (val instanceof String) return (String) val;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private ActivityResult invokeBaseExecStartActivity(Class<?>[] paramTypes, Object... args) {
        Object target = base != null ? base : this;
        try {
            Method m = Instrumentation.class.getDeclaredMethod("execStartActivity", paramTypes);
            m.setAccessible(true);
            return (ActivityResult) m.invoke(target, args);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException();
            if ((cause instanceof android.content.ActivityNotFoundException
                    || (android.os.Build.VERSION.SDK_INT >= 24 && cause instanceof android.os.FileUriExposedException))
                    && args != null && args.length > 4 && args[4] instanceof Intent) {
                Intent orig = (Intent) args[4];
                com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                        hostContext,
                        "INTENT_AUDIT",
                        "EXEC_START_ACTIVITY_FALLBACK",
                        "Instrumentation.execStartActivity action=" + orig.getAction() + " pkg=" + orig.getPackage(),
                        cause.getClass().getSimpleName() + ": " + cause.getMessage(),
                        cause);
                if (!StubRouter.isAlreadyWrappedStubIntent(hostContext, orig)) {
                    ActivityResult fallbackRes = tryFallbackExecStartActivity(target, paramTypes, args, orig);
                    if (fallbackRes != null) {
                        return fallbackRes;
                    }
                }
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new RuntimeException(cause != null ? cause : ite);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "execStartActivity invoke failed: " + t.getMessage());
            com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                    hostContext,
                    "INTENT_AUDIT",
                    "EXEC_START_ACTIVITY_ERR",
                    "Instrumentation.execStartActivity",
                    t.getMessage(),
                    t);
            return null;
        }
    }

    private ActivityResult tryFallbackExecStartActivity(Object target, Class<?>[] paramTypes, Object[] args, Intent orig) {
        try {
            VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
            String clonePkg = (runtime != null && runtime.getAppInfo() != null)
                    ? runtime.getAppInfo().packageName : null;
            if (VirtualPermissionManager.targetsPackage(orig, clonePkg)) {
                return null;
            }
            Method m = Instrumentation.class.getDeclaredMethod("execStartActivity", paramTypes);
            m.setAccessible(true);

            // Rewrite any exposed file:// URIs to CloneFileProvider content:// URIs first
            Intent uriSafe = VirtualPermissionManager.rewriteFileUrisToContent(hostContext, orig, clonePkg);
            if (uriSafe != orig) {
                Object[] retryArgs = args.clone();
                retryArgs[4] = uriSafe;
                try {
                    return (ActivityResult) m.invoke(target, retryArgs);
                } catch (Throwable ignored) {
                }
            }

            if (uriSafe.getComponent() != null || uriSafe.getPackage() != null) {
                Intent stripped = new Intent(uriSafe);
                stripped.setComponent(null);
                stripped.setPackage(null);
                Object[] retryArgs = args.clone();
                retryArgs[4] = stripped;
                try {
                    return (ActivityResult) m.invoke(target, retryArgs);
                } catch (Throwable ignored) {
                }
            }
            if (Intent.ACTION_CHOOSER.equals(uriSafe.getAction())) {
                Object inner = uriSafe.getParcelableExtra(Intent.EXTRA_INTENT);
                if (inner instanceof Intent) {
                    Intent unwrapped = VirtualPermissionManager.rewriteFileUrisToContent(
                            hostContext,
                            VirtualPermissionManager.sanitizePickerIntent((Intent) inner, clonePkg),
                            clonePkg);
                    if (unwrapped != null && !VirtualPermissionManager.targetsPackage(unwrapped, clonePkg)) {
                        unwrapped.setComponent(null);
                        unwrapped.setPackage(null);
                        Object[] retryArgs = args.clone();
                        retryArgs[4] = unwrapped;
                        try {
                            return (ActivityResult) m.invoke(target, retryArgs);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
            Intent broadPicker = VirtualPermissionManager.buildPickerFallbackIntent(uriSafe);
            if (broadPicker != null && !VirtualPermissionManager.targetsPackage(broadPicker, clonePkg)) {
                Object[] retryArgs = args.clone();
                retryArgs[4] = broadPicker;
                try {
                    return (ActivityResult) m.invoke(target, retryArgs);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Intent interceptOrRewriteIntent(Activity targetActivity, String resultWho, Intent intent, int requestCode) {
        if (intent == null) return null;
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        if (runtime == null) return null;
        VirtualAppInfo info = runtime.getAppInfo();
        EngineFlags flags = EngineFlags.forClone(info);
        Activity hostAct = targetActivity != null ? targetActivity : getTopLiveActivity();

        // Runtime permission requests
        if (ACTION_REQUEST_PERMISSIONS.equals(intent.getAction())) {
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "Inst.runtimePerms", null);
            String[] perms = intent.getStringArrayExtra(EXTRA_REQUEST_PERMISSIONS_NAMES);
            if (hostAct != null && perms != null && perms.length > 0) {
                VirtualPermissionManager.requestPermissionsFromClone(
                        hostAct, info.cloneId, resultWho, perms, requestCode);
                return getInterceptHandledSentinel();
            }
        }

        // File Picker / SAF / ACTION_CHOOSER / Capture: launch directly on same tap or proxy if SingleInstance/NEW_TASK needs result
        if (flags.pickerBrowserIntercept && (VirtualPermissionManager.isDocumentPickerIntent(intent, info.packageName)
                || Intent.ACTION_CHOOSER.equals(intent.getAction())
                || VirtualPermissionManager.isCaptureIntent(intent))) {
            Intent sanitized = VirtualPermissionManager.rewriteFileUrisToContent(
                    hostContext,
                    VirtualPermissionManager.sanitizePickerIntent(intent, info.packageName),
                    info.packageName);
            SafStorageHelper.ensureInitialUriDirExists(hostContext, sanitized, info.packageName);
            boolean needsResultProxy = requestCode >= 0 && hostAct != null
                    && (StubRouter.isSingleInstanceStub(hostAct)
                    || (sanitized.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
            if (needsResultProxy) {
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, sanitized,
                        "Inst.pickerProxy(req=" + requestCode + ")", null);
                VirtualPermissionManager.forwardProxyActivityResult(
                        hostAct, info.cloneId, PermissionProxyActivity.MODE_EXTERNAL_ACTIVITY,
                        resultWho, sanitized, requestCode);
                return getInterceptHandledSentinel();
            }
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, sanitized,
                    "Inst.pickerImmediate(req=" + requestCode + ")", null);
            return sanitized;
        }

        // Google / GMS Auth & Account Picker -> 2-step PermissionProxyActivity.MODE_GMS_AUTH
        if (VirtualPermissionManager.isGmsAuthIntent(intent, info.packageName)) {
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent,
                    "Inst.gmsAuth(req=" + requestCode + ")", null);
            if (hostAct != null) {
                VirtualPermissionManager.forwardProxyActivityResult(
                        hostAct, info.cloneId, PermissionProxyActivity.MODE_GMS_AUTH,
                        resultWho, new Intent(intent), requestCode);
                return getInterceptHandledSentinel();
            }
            return null;
        }

        // Special Permission Settings
        if (VirtualPermissionManager.isSpecialPermissionSettingsIntent(intent)) {
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "Inst.specialSettings", null);
            Intent hostSettings = VirtualPermissionManager.rewriteSpecialSettingsIntentForHost(hostContext, intent);
            if (hostAct != null) {
                VirtualPermissionManager.forwardProxyActivityResult(
                        hostAct, info.cloneId, PermissionProxyActivity.MODE_SPECIAL_SETTINGS,
                        resultWho, hostSettings, requestCode);
                return getInterceptHandledSentinel();
            }
            return hostSettings;
        }

        if (StubRouter.isAlreadyWrappedStubIntent(hostContext, intent)) {
            return null;
        }

        // Web / Custom Tabs / Web Search -> VirtualBrowserActivity
        if (flags.pickerBrowserIntercept && ActivityManagerHook.isBrowserInterceptCandidate(intent, info.packageName)) {
            String url = ActivityManagerHook.extractBrowserUrl(intent);
            if (!TextUtils.isEmpty(url)) {
                Intent browserIntent = StubRouter.wrapBrowserIntent(hostContext, info, url);
                boolean needsResultProxy = requestCode >= 0 && hostAct != null
                        && (StubRouter.isSingleInstanceStub(hostAct)
                        || (intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
                if (needsResultProxy) {
                    SandboxLog.logIntentTrace(info.packageName, info.processSlot, browserIntent,
                            "Inst.virtualBrowserProxy(req=" + requestCode + ")", null);
                    VirtualPermissionManager.forwardProxyActivityResult(
                            hostAct, info.cloneId, PermissionProxyActivity.MODE_EXTERNAL_ACTIVITY,
                            resultWho, browserIntent, requestCode);
                    return getInterceptHandledSentinel();
                }
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, browserIntent, "Inst.virtualBrowser", null);
                return browserIntent;
            }
        }

        ComponentName comp = intent.getComponent();
        if (comp != null && hostContext.getPackageName().equals(comp.getPackageName())) {
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "Inst.hostPassthrough", null);
            return null;
        }

        // Cross-clone launch: one cloned app opening another cloned app in its own :pN slot
        VirtualAppInfo crossClone = VirtualLauncher.findCrossCloneTargetForIntent(
                hostContext, info, intent, flags.sdkIntercept);
        if (crossClone != null) {
            Intent safeOutbound = VirtualPermissionManager.rewriteFileUrisToContent(
                    hostContext, intent, crossClone.packageName);
            Intent crossStub = VirtualLauncher.prepareCrossCloneStubIntent(
                    hostContext, crossClone, safeOutbound, info.processSlot);
            if (crossStub != null) {
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, crossStub,
                        "Inst.crossClone->" + crossClone.packageName, null);
                return crossStub;
            }
        }

        // Other external system Intents requesting a result from SingleInstance/NEW_TASK or carrying file:// URIs
        if (VirtualPermissionManager.isExternalSystemIntent(intent, info.packageName, hostContext.getPackageName())) {
            Intent contentSafe = VirtualPermissionManager.rewriteFileUrisToContent(
                    hostContext, intent, info.packageName);
            if (requestCode >= 0 && hostAct != null
                    && (StubRouter.isSingleInstanceStub(hostAct)
                    || (contentSafe.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0)) {
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, contentSafe,
                        "Inst.externalProxy(req=" + requestCode + ")", null);
                VirtualPermissionManager.forwardProxyActivityResult(
                        hostAct, info.cloneId, PermissionProxyActivity.MODE_EXTERNAL_ACTIVITY,
                        resultWho, contentSafe, requestCode);
                return getInterceptHandledSentinel();
            }
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, contentSafe, "Inst.externalSystem", null);
            return contentSafe;
        }

        // Internal clone Activity routing
        ParsedApkManifest manifest = runtime.getParsedManifest();
        boolean targetsVirtual = (comp != null && info.packageName.equals(comp.getPackageName()))
                || info.packageName.equals(intent.getPackage())
                || (comp == null && manifest != null && manifest.resolveActivityForIntent(intent) != null);
        if (targetsVirtual && manifest != null) {
            String targetClass = comp != null ? comp.getClassName() : manifest.resolveActivityForIntent(intent);
            if (TextUtils.isEmpty(targetClass)) targetClass = info.launchActivity;
            Intent realCopy = StubRouter.stripInternalStubExtras(new Intent(intent));
            if (!TextUtils.isEmpty(targetClass)) {
                realCopy.setComponent(new ComponentName(info.packageName, targetClass));
            }
            Activity existing = findLiveActivityForVirtualClass(targetClass);
            boolean wantsClearOrSingleTop = (intent.getFlags() & (Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)) != 0;
            if (existing != null && wantsClearOrSingleTop
                    && (existing == hostAct || sharesStubWithOtherLiveActivity(existing))) {
                SandboxLog.logIntentTrace(info.packageName, info.processSlot, realCopy,
                        "Inst.virtualClearTopDirect(" + targetClass + ")", null);
                if (deliverRedirectToLiveActivity(existing, realCopy)) {
                    return getInterceptHandledSentinel();
                }
            }
            recordVirtualCaller(hostAct, info.packageName, targetClass, requestCode >= 0);
            ActivityInfo targetInfo = manifest.activityMap.get(targetClass);
            String liveStub = findLiveStubForVirtualClass(targetClass);
            String callerClass = hostAct != null ? hostAct.getClass().getName() : null;
            SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "Inst.virtualActivity", null);
            return StubRouter.wrapActivityIntent(hostContext, info, realCopy, targetInfo, liveStub, callerClass);
        }

        SandboxLog.logIntentTrace(info.packageName, info.processSlot, intent, "Inst.systemPassthrough", null);
        return null;
    }

    public static String resolveStubFallbackClassName(String className, Intent intent) {
        if (className != null && className.contains(".stub.StubActivity$")) {
            return className;
        }
        if (intent != null) {
            String extraStub = intent.getStringExtra(StubRouter.EXTRA_STUB_CLASS);
            if (extraStub != null && extraStub.contains(".stub.StubActivity$")) {
                return extraStub;
            }
            ComponentName comp = intent.getComponent();
            if (comp != null && comp.getClassName() != null
                    && comp.getClassName().contains(".stub.StubActivity$")) {
                return comp.getClassName();
            }
        }
        int slot = ProcessUtils.extractSandboxSlot(ProcessUtils.getShortProcessLabel());
        if (slot < 0) {
            slot = Math.max(0, SandboxLog.getActiveSlot());
        }
        return resolveStubFallbackClassName(className, slot);
    }

    public static String resolveStubFallbackClassName(String className, int slot) {
        if (className != null && className.contains(".stub.StubActivity$")) {
            return className;
        }
        int clamped = Math.max(0, Math.min(9, slot));
        return StubRouter.selectStubActivity(
                clamped,
                ActivityInfo.LAUNCH_MULTIPLE,
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                false).getName();
    }

    public static boolean isActivityCalled(Activity activity) {
        if (activity == null) return false;
        try {
            Field mCalledField = ReflectHelper.findFieldByNameInHierarchy(Activity.class, "mCalled");
            if (mCalledField != null) {
                return mCalledField.getBoolean(activity);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    public static void dispatchActivityCreatedSafely(Activity activity, Bundle icicle) {
        if (activity == null || isActivityCalled(activity)) return;
        try {
            Application app = activity.getApplication();
            if (app == null) return;
            Method dispatch = ReflectHelper.findMethod(
                    Application.class, "dispatchActivityCreated", Activity.class, Bundle.class);
            if (dispatch != null) {
                dispatch.invoke(app, activity, icicle);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void markActivityCalledSafely(Activity activity) {
        if (activity == null) return;
        try {
            Field mCalledField = ReflectHelper.findFieldByNameInHierarchy(Activity.class, "mCalled");
            if (mCalledField != null) {
                mCalledField.setBoolean(activity, true);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public Activity newActivity(ClassLoader cl, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        if (intent != null && (intent.hasExtra(StubRouter.EXTRA_PENDING_ERROR_CODE)
                || intent.getBooleanExtra(StubRouter.EXTRA_COMPAT_SILENT_RETRY, false))) {
            VirtualAppRuntime.bindLoadedApkResources(hostContext, false);
            usedVirtualLoader = false;
            String pendingDetail = intent.getStringExtra(StubRouter.EXTRA_PENDING_ERROR_DETAIL);
            newActivityStatus = "Instrumentation.newActivity used virtual loader: no (" + pendingDetail + ")";
            SandboxLog.i(TAG, newActivityStatus);
            return super.newActivity(cl, resolveStubFallbackClassName(className, intent), intent);
        }

        if (intent != null && intent.hasExtra(StubRouter.EXTRA_CLONE_ID)
                && (className == null || !className.contains("VirtualBrowserActivity"))) {
            markActivityLifecycleActive();
            String cloneId = intent.getStringExtra(StubRouter.EXTRA_CLONE_ID);
            String targetClass = intent.getStringExtra(StubRouter.EXTRA_VIRTUAL_CLASS);
            int launchNum = intent.getIntExtra(StubRouter.EXTRA_LAUNCH_NUM, -1);
            long tapTimeMs = intent.getLongExtra(StubRouter.EXTRA_TAP_TIME_MS, 0L);
            try {
                VirtualAppRuntime runtime = VirtualAppRuntime.ensureLoaded(hostContext, cloneId, launchNum, tapTimeMs);
                VirtualAppRuntime.bindLoadedApkResources(hostContext, true);
                if (targetClass == null || targetClass.isEmpty()) {
                    Intent real = intent.getParcelableExtra(StubRouter.EXTRA_TARGET_INTENT);
                    if (real != null && real.getComponent() != null) {
                        targetClass = real.getComponent().getClassName();
                    }
                }
                if (targetClass == null || targetClass.isEmpty()) {
                    targetClass = runtime.getAppInfo().launchActivity;
                }
                if (targetClass != null && !targetClass.isEmpty()) {
                    ActivityInfo aliasInfo = runtime.findActivityInfo(targetClass);
                    if (aliasInfo != null && !TextUtils.isEmpty(aliasInfo.targetActivity)) {
                        targetClass = aliasInfo.targetActivity;
                    }
                    if (!intent.hasExtra(StubRouter.EXTRA_STUB_CLASS)) {
                        if (className != null && className.contains("StubActivity")) {
                            intent.putExtra(StubRouter.EXTRA_STUB_CLASS, className);
                        } else if (intent.getComponent() != null
                                && intent.getComponent().getClassName().contains("StubActivity")) {
                            intent.putExtra(StubRouter.EXTRA_STUB_CLASS, intent.getComponent().getClassName());
                        }
                    }
                    ComponentName currentComp = intent.getComponent();
                    if ((currentComp == null || currentComp.getClassName().contains("StubActivity"))
                            && !TextUtils.isEmpty(runtime.getAppInfo().packageName)) {
                        intent.setComponent(new ComponentName(runtime.getAppInfo().packageName, targetClass));
                    }
                    Class<?> cls = runtime.getClassLoader().loadClass(targetClass);
                    Activity instance = (Activity) ReflectHelper.newInstance(cls);
                    usedVirtualLoader = true;
                    newActivityStatus = "Instrumentation.newActivity used virtual loader: yes";
                    SandboxLog.i(TAG, newActivityStatus + " (" + targetClass + ")");
                    return instance;
                }
                throw new ClassNotFoundException("No target Activity class resolved for " + cloneId);
            } catch (Throwable t) {
                VirtualAppRuntime.bindLoadedApkResources(hostContext, false);
                usedVirtualLoader = false;
                String code = classifyCode(t);
                String formatted = formatErrorLine(code, t);
                newActivityStatus = "Instrumentation.newActivity used virtual loader: no (" + formatted + ")";
                SandboxLog.i(TAG, newActivityStatus);
                SandboxLog.diagFailureSilent(code, "VirtualInstrumentation.newActivity", "target=" + targetClass, t);
                SandboxLog.recordSandboxCrashMarker(hostContext, cloneId, formatted);
                boolean silentCompat = handleCloneFailureOrFallback(hostContext, cloneId, code, formatted, t);
                if (silentCompat) {
                    intent.putExtra(StubRouter.EXTRA_COMPAT_SILENT_RETRY, true);
                } else {
                    intent.putExtra(StubRouter.EXTRA_PENDING_ERROR_CODE, code);
                    intent.putExtra(StubRouter.EXTRA_PENDING_ERROR_DETAIL, formatted);
                }
                return super.newActivity(cl, resolveStubFallbackClassName(className, intent), intent);
            }
        }

        VirtualAppRuntime.bindLoadedApkResources(hostContext, false);

        if (className != null && className.contains("StubActivity")) {
            usedVirtualLoader = false;
            newActivityStatus = "Instrumentation.newActivity used virtual loader: no (CLONE_ID extra absent on stub " + className + ")";
            SandboxLog.i(TAG, newActivityStatus);
        }

        if (base != null) {
            return base.newActivity(cl, className, intent);
        }
        return super.newActivity(cl, className, intent);
    }

    private static boolean isCloneActivity(Activity activity) {
        if (activity == null || activity instanceof StubActivity) return false;
        if (activity.getClass().getName().contains("VirtualBrowserActivity")) return false;
        if (cloneActivities.contains(activity)) return true;
        Intent intent = activity.getIntent();
        return intent != null && intent.hasExtra(StubRouter.EXTRA_CLONE_ID);
    }

    @Override
    public void callActivityOnCreate(Activity activity, Bundle icicle) {
        if (isCloneActivity(activity)) {
            markActivityLifecycleActive();
            Intent intent = activity.getIntent();
            String cloneId = intent != null ? intent.getStringExtra(StubRouter.EXTRA_CLONE_ID) : null;
            if (TextUtils.isEmpty(cloneId)) {
                VirtualAppRuntime activeRt = VirtualAppRuntime.getActive();
                if (activeRt != null && activeRt.getAppInfo() != null) {
                    cloneId = activeRt.getAppInfo().cloneId;
                }
            }
            int launchNum = intent != null ? intent.getIntExtra(StubRouter.EXTRA_LAUNCH_NUM, -1) : -1;
            long tapTimeMs = intent != null ? intent.getLongExtra(StubRouter.EXTRA_TAP_TIME_MS, 0L) : 0L;

            String actName = activity.getClass().getName();
            cloneActivities.add(activity);
            liveActivities.put(actName, new WeakReference<>(activity));
            activeSandboxActivities.add(activity);
            synchronized (orderedLiveActivities) {
                Iterator<WeakReference<Activity>> it = orderedLiveActivities.iterator();
                while (it.hasNext()) {
                    Activity existing = it.next().get();
                    if (existing == null || existing == activity || existing.isDestroyed()) {
                        it.remove();
                    }
                }
                orderedLiveActivities.add(new WeakReference<>(activity));
            }
            String stubClass = intent.getStringExtra(StubRouter.EXTRA_STUB_CLASS);
            if (TextUtils.isEmpty(stubClass) && activity.getComponentName() != null) {
                stubClass = activity.getComponentName().getClassName();
            }
            if (!TextUtils.isEmpty(stubClass)) {
                liveStubByVirtualClass.put(actName, stubClass);
            }
            CallerRecord callerRec = pendingCallerByTargetClass.remove(actName);
            if (callerRec == null) {
                String callerExtra = intent.getStringExtra(StubRouter.EXTRA_CALLER_VIRTUAL_CLASS);
                VirtualAppRuntime activeRt = VirtualAppRuntime.getActive();
                String cPkg = (activeRt != null && activeRt.getAppInfo() != null)
                        ? activeRt.getAppInfo().packageName : null;
                if (!TextUtils.isEmpty(callerExtra) && !TextUtils.isEmpty(cPkg)) {
                    callerRec = new CallerRecord(cPkg, callerExtra, activity.getCallingPackage() != null);
                }
            }
            IBinder actToken = getActivityTokenSafely(activity);
            if (actToken != null && callerRec != null) {
                synchronized (callerByActivityToken) {
                    callerByActivityToken.put(actToken, callerRec);
                }
            }

            try {
                injectVirtualEnvironment(hostContext, activity, cloneId);
            } catch (Throwable t) {
                SandboxLog.logFileExceptionChainIfPresent(hostContext, actName, t);
                String code = classifyCode(t);
                String formatted = formatErrorLine(code, t);
                SandboxLog.diagFailureSilent(code, "VirtualInstrumentation.injectVirtualEnvironment", actName, t);
                SandboxLog.recordSandboxCrashMarker(hostContext, cloneId, formatted);
                handleCloneFailureOrFallback(hostContext, cloneId, code, formatted, t);
                dispatchActivityCreatedSafely(activity, icicle);
                markActivityCalledSafely(activity);
                ensureComponentActivityCreatedState(activity);
                activity.finish();
                return;
            }

            if (shouldFinishMissingBillingIntent(activity, icicle)) {
                SandboxLog.w(TAG, "ProxyBillingActivity started without PendingIntent extra; returning RESULT_CANCELED cleanly");
                com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                        hostContext,
                        "BILLING_AUDIT",
                        "PROXY_BILLING_MISSING_INTENT",
                        actName,
                        "ProxyBillingActivity launched without PendingIntent extra; returned RESULT_CANCELED",
                        null);
                dispatchActivityCreatedSafely(activity, icicle);
                markActivityCalledSafely(activity);
                ensureComponentActivityCreatedState(activity);
                deliverBillingCanceledAndFinish(activity);
                return;
            }

            // Strip CloneSpace-internal routing extras before the cloned SDK reads activity.getIntent()
            StubRouter.stripInternalStubExtras(intent);

            long tCreate = SystemClock.elapsedRealtime();
            try {
                if (base != null) {
                    base.callActivityOnCreate(activity, icicle);
                } else {
                    super.callActivityOnCreate(activity, icicle);
                }
                if (tapTimeMs > 0 && launchNum > 0) {
                    SandboxLog.logLaunchPhase(cloneId, launchNum, "activityOnCreate",
                            SystemClock.elapsedRealtime() - tapTimeMs,
                            "dt=" + (SystemClock.elapsedRealtime() - tCreate) + "ms act=" + activity.getClass().getSimpleName());
                }
                return;
            } catch (Throwable t) {
                if (isProxyBillingNullPendingIntentCrash(activity, t)) {
                    SandboxLog.w(TAG, "Recovered ProxyBillingActivity null PendingIntent NPE cleanly");
                    com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                            hostContext,
                            "BILLING_AUDIT",
                            "PROXY_BILLING_NULL_PI_RECOVERED",
                            actName,
                            t.getMessage(),
                            t);
                    dispatchActivityCreatedSafely(activity, icicle);
                    markActivityCalledSafely(activity);
                    ensureComponentActivityCreatedState(activity);
                    deliverBillingCanceledAndFinish(activity);
                    return;
                }
                SandboxLog.logFileExceptionChainIfPresent(hostContext, actName, t);
                String code = classifyCode(t);
                String formatted = formatErrorLine(code, t);
                SandboxLog.diagFailureSilent(code, "VirtualInstrumentation.callActivityOnCreate", actName, t);
                SandboxLog.recordSandboxCrashMarker(hostContext, cloneId, formatted);
                handleCloneFailureOrFallback(hostContext, cloneId, code, formatted, t);
                dispatchActivityCreatedSafely(activity, icicle);
                markActivityCalledSafely(activity);
                ensureComponentActivityCreatedState(activity);
                activity.finish();
                return;
            }
        }
        if (base != null) {
            base.callActivityOnCreate(activity, icicle);
        } else {
            super.callActivityOnCreate(activity, icicle);
        }
    }

    public static boolean isProxyBillingClassName(String clsName) {
        return clsName != null && clsName.startsWith("com.android.billingclient.api.ProxyBillingActivity");
    }

    public static boolean shouldFinishMissingBillingIntent(Activity activity, Bundle icicle) {
        if (activity == null || icicle != null) return false;
        String clsName = activity.getClass().getName();
        if (!isProxyBillingClassName(clsName)) {
            return false;
        }
        Intent intent = activity.getIntent();
        if (intent == null) return true;
        return !hasNonNullPendingIntentExtra(intent, "BUY_INTENT")
                && !hasNonNullPendingIntentExtra(intent, "SUBS_MANAGEMENT_INTENT")
                && !hasNonNullPendingIntentExtra(intent, "IN_APP_MESSAGE_INTENT")
                && !hasNonNullPendingIntentExtra(intent, "KEY_PENDING_INTENT")
                && !hasNonNullPendingIntentExtra(intent, "ALTERNATIVE_BILLING_ONLY_DIALOG_INTENT")
                && !hasNonNullPendingIntentExtra(intent, "EXTERNAL_PAYMENT_DIALOG_INTENT")
                && !hasNonNullPendingIntentExtra(intent, "pending_intent");
    }

    private static boolean hasNonNullPendingIntentExtra(Intent intent, String key) {
        try {
            if (!intent.hasExtra(key)) return false;
            Parcelable p = intent.getParcelableExtra(key);
            return p instanceof PendingIntent;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isProxyBillingNullPendingIntentCrash(Activity activity, Throwable t) {
        if (activity == null || t == null) return false;
        if (!isProxyBillingClassName(activity.getClass().getName())) {
            return false;
        }
        Throwable root = ProxyInvocationUtils.unwrapUndeclared(t);
        if (!(root instanceof NullPointerException)) return false;
        String msg = root.getMessage();
        return msg != null && msg.contains("PendingIntent.getIntentSender()");
    }

    private static void deliverBillingCanceledAndFinish(Activity activity) {
        try {
            Intent intent = activity.getIntent();
            if (intent != null) {
                for (String key : new String[]{"result_receiver", "in_app_message_result_receiver"}) {
                    try {
                        Parcelable rr = intent.getParcelableExtra(key);
                        if (rr instanceof ResultReceiver) {
                            Bundle b = new Bundle();
                            b.putInt("RESPONSE_CODE", 3); // BillingResponseCode.BILLING_UNAVAILABLE
                            b.putString("DEBUG_MESSAGE", "Billing unavailable in virtual environment");
                            ((ResultReceiver) rr).send(Activity.RESULT_CANCELED, b);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            activity.setResult(Activity.RESULT_CANCELED);
        } catch (Throwable ignored) {
        }
        try {
            activity.finish();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void callActivityOnCreate(Activity activity, Bundle icicle, PersistableBundle persistentState) {
        callActivityOnCreate(activity, icicle);
    }

    @Override
    public void callActivityOnStart(Activity activity) {
        if (isCloneActivity(activity)) {
            markActivityLifecycleActive();
        }
        if (base != null) {
            base.callActivityOnStart(activity);
        } else {
            super.callActivityOnStart(activity);
        }
    }

    @Override
    public void callActivityOnPostCreate(Activity activity, Bundle savedInstanceState) {
        if (base != null) {
            base.callActivityOnPostCreate(activity, savedInstanceState);
        } else {
            super.callActivityOnPostCreate(activity, savedInstanceState);
        }
        reapplyHostTaskDescriptionIfClone(activity);
    }

    @Override
    public void callActivityOnPostCreate(Activity activity, Bundle savedInstanceState, PersistableBundle persistentState) {
        if (base != null) {
            base.callActivityOnPostCreate(activity, savedInstanceState, persistentState);
        } else {
            super.callActivityOnPostCreate(activity, savedInstanceState, persistentState);
        }
        reapplyHostTaskDescriptionIfClone(activity);
    }

    @Override
    public void callActivityOnResume(Activity activity) {
        if (isCloneActivity(activity)) {
            markActivityLifecycleActive();
        }
        if (base != null) {
            base.callActivityOnResume(activity);
        } else {
            super.callActivityOnResume(activity);
        }
        reapplyHostTaskDescriptionIfClone(activity);
    }

    private void reapplyHostTaskDescriptionIfClone(Activity activity) {
        if (!isCloneActivity(activity)) return;
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        if (runtime != null && runtime.getAppInfo() != null) {
            applyHostTaskDescription(hostContext, activity, runtime.getAppInfo());
        }
    }

    @Override
    public void callActivityOnNewIntent(Activity activity, Intent intent) {
        Intent delivered = intent;
        if (intent != null && intent.hasExtra(StubRouter.EXTRA_TARGET_INTENT)) {
            Intent real = intent.getParcelableExtra(StubRouter.EXTRA_TARGET_INTENT);
            if (real != null) {
                delivered = real;
            }
        }
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        if (runtime != null && delivered != null) {
            delivered.setExtrasClassLoader(runtime.getClassLoader());
        }
        StubRouter.stripInternalStubExtras(delivered);
        if (base != null) {
            base.callActivityOnNewIntent(activity, delivered);
        } else {
            super.callActivityOnNewIntent(activity, delivered);
        }
    }

    @Override
    public void callActivityOnDestroy(Activity activity) {
        if (activity != null) {
            cloneActivities.remove(activity);
            activeSandboxActivities.remove(activity);
            synchronized (orderedLiveActivities) {
                Iterator<WeakReference<Activity>> it = orderedLiveActivities.iterator();
                while (it.hasNext()) {
                    Activity existing = it.next().get();
                    if (existing == null || existing == activity) {
                        it.remove();
                    }
                }
            }
            String actName = activity.getClass().getName();
            WeakReference<Activity> ref = liveActivities.get(actName);
            if (ref != null && ref.get() == activity) {
                liveActivities.remove(actName);
                liveStubByVirtualClass.remove(actName);
            }
        }
        try {
            if (base != null) {
                base.callActivityOnDestroy(activity);
            } else {
                super.callActivityOnDestroy(activity);
            }
        } catch (IllegalStateException ise) {
            String msg = ise.getMessage();
            if (msg != null && msg.contains("State must be at least 'CREATED'")) {
                SandboxLog.w(TAG, "Recovered aborted-onCreate LifecycleRegistry destroy state: " + msg);
            } else {
                throw ise;
            }
        }
        scheduleIdleKillIfEmpty(hostContext);
    }

    private static void ensureComponentActivityCreatedState(Activity activity) {
        if (activity == null) return;
        try {
            Method getLifecycle = ReflectHelper.findMethod(activity.getClass(), "getLifecycle");
            if (getLifecycle == null) return;
            Object lifecycle = getLifecycle.invoke(activity);
            if (lifecycle == null) return;
            Method getCurrentState = ReflectHelper.findMethod(lifecycle.getClass(), "getCurrentState");
            if (getCurrentState == null) return;
            Object currentState = getCurrentState.invoke(lifecycle);
            if (currentState != null && "INITIALIZED".equals(currentState.toString())) {
                for (Method m : lifecycle.getClass().getMethods()) {
                    if ("handleLifecycleEvent".equals(m.getName()) && m.getParameterTypes().length == 1) {
                        Class<?> eventCls = m.getParameterTypes()[0];
                        if (eventCls.isEnum()) {
                            Object onCreate = Enum.valueOf(eventCls.asSubclass(Enum.class), "ON_CREATE");
                            m.invoke(lifecycle, onCreate);
                            return;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean onException(Object obj, Throwable e) {
        String name = obj != null ? obj.getClass().getSimpleName() : "Clone";
        SandboxLog.logFileExceptionChainIfPresent(hostContext, name, e);
        String code = classifyCode(e);
        String formatted = formatErrorLine(code, e);
        SandboxLog.diagFailureSilent(code, "VirtualInstrumentation.onException", name, e);
        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        String cloneId = runtime != null ? runtime.getAppInfo().cloneId : SandboxLog.getActiveCloneId();
        SandboxLog.recordSandboxCrashMarker(hostContext, cloneId, formatted);
        handleCloneFailureOrFallback(hostContext, cloneId, code, formatted, e);
        if (obj instanceof Activity) {
            try {
                ((Activity) obj).finish();
            } catch (Throwable ignored) {
            }
            return true;
        }
        return false;
    }

    public static void injectVirtualEnvironment(Context hostContext, Activity activity, String cloneId) throws Exception {
        VirtualAppRuntime runtime = VirtualAppRuntime.ensureLoaded(hostContext, cloneId);
        VirtualAppInfo info = runtime.getAppInfo();
        ApplicationInfo cloneAppInfo = runtime.getCloneApplicationInfo();
        Context baseCtx = activity.getBaseContext();
        if (baseCtx == null) baseCtx = hostContext;

        VirtualContextWrapper wrappedBase = new VirtualContextWrapper(baseCtx, runtime);
        Field mBaseField = ReflectHelper.findFieldByType(ContextWrapper.class, Context.class, "mBase");
        if (mBaseField != null) mBaseField.set(activity, wrappedBase);

        Field mResField = ReflectHelper.findFieldByType(ContextThemeWrapper.class, Resources.class, "mResources");
        if (mResField != null) mResField.set(activity, runtime.getResources());

        Field mThemeField = ReflectHelper.findFieldByType(ContextThemeWrapper.class, Resources.Theme.class, "mTheme");
        if (mThemeField != null) mThemeField.set(activity, null);

        ActivityInfo vActivityInfo = runtime.findActivityInfo(activity.getClass().getName());
        if (vActivityInfo == null) {
            vActivityInfo = new ActivityInfo();
            vActivityInfo.name = activity.getClass().getName();
            vActivityInfo.packageName = info.packageName;
        }
        vActivityInfo.applicationInfo = cloneAppInfo;

        Field mInfoField = ReflectHelper.findFieldByType(Activity.class, ActivityInfo.class, "mActivityInfo");
        if (mInfoField != null) mInfoField.set(activity, vActivityInfo);

        Field mThemeResField = ReflectHelper.findFieldByType(ContextThemeWrapper.class, int.class, "mThemeResource");
        if (mThemeResField != null) {
            try {
                mThemeResField.setInt(activity, 0);
            } catch (Throwable ignored) {
            }
        }

        int themeRes = vActivityInfo.getThemeResource();
        if (themeRes == 0 && cloneAppInfo != null) {
            themeRes = cloneAppInfo.theme;
        }
        if (themeRes == 0 && info != null && info.launchActivity != null) {
            ActivityInfo launchAi = runtime.findActivityInfo(info.launchActivity);
            if (launchAi != null) {
                themeRes = launchAi.getThemeResource();
            }
        }
        if (themeRes == 0) {
            int targetSdk = cloneAppInfo != null ? cloneAppInfo.targetSdkVersion : android.os.Build.VERSION_CODES.P;
            themeRes = VirtualContextWrapper.selectDefaultTheme(targetSdk);
        }
        if (themeRes != 0) {
            activity.setTheme(themeRes);
        }

        Application vApp = runtime.getVirtualApplication();
        if (vApp != null) {
            Field mAppField = ReflectHelper.findFieldByType(Activity.class, Application.class, "mApplication");
            if (mAppField != null) mAppField.set(activity, vApp);
        }

        if (activity.getWindow() != null) {
            WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
            lp.packageName = hostContext.getPackageName();
            activity.getWindow().setAttributes(lp);
        }

        applyHostTaskDescription(hostContext, activity, info);
    }

    @SuppressWarnings("deprecation")
    public static void applyHostTaskDescription(Context hostContext, Activity activity, VirtualAppInfo info) {
        if (hostContext == null || activity == null || info == null) return;
        try {
            Bitmap hostIcon = getHostLauncherBitmap(hostContext);
            activity.setTaskDescription(new ActivityManager.TaskDescription(info.appName, hostIcon));
        } catch (Throwable ignored) {
        }
    }

    private static Bitmap getHostLauncherBitmap(Context hostContext) {
        Bitmap existing = cachedHostLauncherBitmap;
        if (existing != null && !existing.isRecycled()) {
            return existing;
        }
        Drawable d = null;
        try {
            d = hostContext.getResources().getDrawable(R.mipmap.ic_launcher, hostContext.getTheme());
        } catch (Throwable ignored) {
        }
        if (d == null) {
            try {
                d = hostContext.getPackageManager().getApplicationIcon(hostContext.getPackageName());
            } catch (Throwable ignored) {
            }
        }
        if (d == null) return null;
        if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) {
            cachedHostLauncherBitmap = ((BitmapDrawable) d).getBitmap();
            return cachedHostLauncherBitmap;
        }
        int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : 192;
        int h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : 192;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        d.setBounds(0, 0, w, h);
        d.draw(canvas);
        cachedHostLauncherBitmap = bmp;
        return bmp;
    }

    public static boolean handleCloneFailureOrFallback(
            Context hostCtx,
            String cloneId,
            String code,
            String formattedLine,
            Throwable t) {
        if (hostCtx == null) return false;
        if (ErrorReporter.shouldIgnoreError(code, formattedLine, t)) {
            return false;
        }
        VirtualAppInfo info = null;
        if (cloneId != null && !cloneId.isEmpty()) {
            info = VirtualAppRepository.getInstance(hostCtx).getCloneById(cloneId);
        }
        boolean canCompatFallback = info != null
                && !EngineFlags.forClone(info).isCompat()
                && SandboxLog.isWithinEarlyLaunchWindow(hostCtx, cloneId, 5_000L);
        if (canCompatFallback) {
            ErrorReporter.savePendingStandardError(
                    hostCtx, info.cloneId, info.packageName, info.processSlot, code, formattedLine, t);
            try {
                Intent relaunch = new Intent(hostCtx, CompatRelaunchActivity.class);
                relaunch.putExtra(CompatRelaunchActivity.EXTRA_CLONE_ID, info.cloneId);
                relaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
                hostCtx.startActivity(relaunch);
                return true;
            } catch (Throwable startErr) {
                SandboxLog.w(TAG, "CompatRelaunchActivity start failed: " + startErr.getMessage());
            }
        }
        if (cloneId != null && !cloneId.isEmpty()) {
            ErrorReporter.flushPendingStandardErrorIfPresent(hostCtx, cloneId, false);
        }
        String pkg = info != null ? info.packageName : SandboxLog.getActiveClonePackage();
        int slot = info != null ? info.processSlot : SandboxLog.getActiveSlot();
        ErrorReporter.recordError(hostCtx, code, pkg, slot, formattedLine, t, true);
        return false;
    }

    public static String classifyCode(Throwable t) {
        if (t == null) return "CLONE_CRASH";

        Throwable cur = t;
        int depth = 0;
        boolean hasAppInit = false;
        while (cur != null && depth++ < 16) {
            Throwable un = ProxyInvocationUtils.unwrapUndeclared(cur);
            if (un != null && un != cur) {
                cur = un;
                continue;
            }
            if (isGmsAuthFailure(cur)) {
                return "GMS_AUTH";
            }
            if (cur instanceof ParsedApkManifest.MissingLibraryException) {
                return "LIB_MISSING";
            }
            if (cur instanceof VirtualAppRuntime.AppInitException) {
                hasAppInit = true;
            } else if (cur instanceof android.content.ActivityNotFoundException) {
                return hasAppInit ? "APP_INIT" : "ACTIVITY_NOT_FOUND";
            } else if (cur instanceof java.io.FileNotFoundException || cur instanceof android.system.ErrnoException) {
                return hasAppInit ? "APP_INIT" : "FILE_IO";
            } else if (cur instanceof UnsatisfiedLinkError) {
                return hasAppInit ? "APP_INIT" : "LINK";
            } else if (cur instanceof Resources.NotFoundException || cur instanceof InflateException) {
                return hasAppInit ? "APP_INIT" : "RES";
            } else if (cur instanceof ClassNotFoundException || cur instanceof NoClassDefFoundError) {
                return hasAppInit ? "APP_INIT" : "CLASS";
            } else if (cur instanceof NullPointerException) {
                return hasAppInit ? "APP_INIT" : "NPE";
            } else if (cur instanceof SecurityException) {
                return hasAppInit ? "APP_INIT" : "SECURITY";
            } else if (cur instanceof IllegalStateException || cur instanceof IllegalArgumentException) {
                return hasAppInit ? "APP_INIT" : "ILLEGAL_STATE";
            }
            cur = cur.getCause();
        }
        if (hasAppInit) {
            return "APP_INIT";
        }

        StringBuilder allText = new StringBuilder();
        cur = t;
        depth = 0;
        while (cur != null && depth++ < 16) {
            allText.append(cur.getClass().getSimpleName()).append(' ');
            if (cur.getMessage() != null) allText.append(cur.getMessage()).append(' ');
            cur = cur.getCause();
        }
        String combined = allText.toString().toLowerCase();

        if (combined.contains("activitynotfound") || combined.contains("no activity found to handle")) return "ACTIVITY_NOT_FOUND";
        if (combined.contains("dlopen")) return "LINK";
        if (combined.contains("abi mismatch") || combined.contains("incompatible abi") || combined.contains("no compatible abi")) return "ABI";
        if (combined.contains("theme") && (combined.contains("attribute") || combined.contains("appcompat") || combined.contains("style"))) return "RES";
        if (combined.contains("dexpathlist") || combined.contains(".dex")
                || combined.contains("zipexception") || combined.contains("error in opening zip")
                || combined.contains("filenotfound") || combined.contains("nosuchfile")) return "DEX_MISSING";
        if (combined.contains("gms") || combined.contains("googleplayservices") || combined.contains("play services")) return "GMS_MISSING";
        if (combined.contains("integrity") || combined.contains("safetynet") || combined.contains("signature") || combined.contains("tamper")) return "ANTI_CLONE";
        if (combined.contains("stub")) return "NO_STUB";
        return "CLONE_CRASH";
    }

    private static boolean isGmsAuthFailure(Throwable t) {
        if (t == null) return false;
        String clsName = t.getClass().getName();
        String msg = t.getMessage() != null ? t.getMessage().toLowerCase() : "";
        if ("com.google.android.gms.common.api.ApiException".equals(clsName)) {
            try {
                Method getCode = t.getClass().getMethod("getStatusCode");
                int code = (Integer) getCode.invoke(t);
                if (code == 10 || code == 12500) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            if (msg.contains("10:") || msg.contains("12500") || msg.contains("sign_in") || msg.contains("developer_error")) {
                return true;
            }
        }
        if (t instanceof SecurityException && (msg.contains("com.google.android.gms")
                || msg.contains("googlesignin") || msg.contains("google auth")
                || msg.contains("caller package")
                || msg.contains("recognized keys")
                || msg.contains("googlecertificatesrslt")
                || msg.contains("packageverificationrslt"))) {
            return true;
        }
        for (StackTraceElement ste : t.getStackTrace()) {
            String sc = ste.getClassName();
            if (sc.contains("com.google.android.gms.auth") && (msg.contains("10") || msg.contains("12500") || t instanceof SecurityException)) {
                return true;
            }
        }
        return false;
    }

    public static String formatErrorLine(String code, Throwable t) {
        String safeCode = (code != null && !code.trim().isEmpty()) ? code.trim() : "CLONE_CRASH";
        if (t == null) {
            return safeCode;
        }
        Throwable root = unwrapRelevantThrowable(t);
        String exName = root.getClass().getSimpleName();
        String msg = root.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return safeCode + " " + exName;
        }
        String clean = msg.replace('\n', ' ').replace('\r', ' ').trim();
        return safeCode + " " + exName + ": " + clean;
    }

    private static Throwable unwrapRelevantThrowable(Throwable t) {
        Throwable cur = ProxyInvocationUtils.unwrapUndeclared(t);
        int depth = 0;
        while (cur != null && depth++ < 12) {
            Throwable nextUn = ProxyInvocationUtils.unwrapUndeclared(cur);
            if (nextUn != null && nextUn != cur) {
                cur = nextUn;
                continue;
            }
            if (cur.getCause() != null && (cur instanceof VirtualAppRuntime.AppInitException
                    || (cur.getClass() == RuntimeException.class))) {
                cur = cur.getCause();
                continue;
            }
            break;
        }
        if (cur != null && "ExecutionException".equals(cur.getClass().getSimpleName()) && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur != null ? cur : t;
    }
}
