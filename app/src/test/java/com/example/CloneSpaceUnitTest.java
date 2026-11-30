package com.example;

import android.content.pm.PackageInfo;
import android.content.res.Resources;

import com.example.clonespace.browser.VirtualBrowserActivity;
import com.example.clonespace.compat.ProcessUtils;
import com.example.clonespace.engine.AbiDetector;
import com.example.clonespace.engine.ApkImporter;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.NativeEngine;
import com.example.clonespace.engine.ParsedApkManifest;
import com.example.clonespace.engine.RootBridge;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.VirtualProcessTracker;
import com.example.clonespace.engine.hook.ActivityManagerHook;
import com.example.clonespace.engine.hook.AppOpsManagerHook;
import com.example.clonespace.engine.hook.ContentServiceHook;
import com.example.clonespace.engine.hook.GmsBinderProxy;
import com.example.clonespace.engine.hook.PackageManagerHook;
import com.example.clonespace.engine.hook.ProxyInvocationUtils;
import com.example.clonespace.engine.hook.SystemServiceBinderHook;
import com.example.clonespace.engine.hook.VirtualInstrumentation;
import com.example.clonespace.engine.hook.WindowManagerHook;
import com.example.clonespace.log.ErrorReporter;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.SafStorageHelper;
import com.example.clonespace.perm.VirtualPermissionManager;
import com.example.clonespace.stub.CloneFileProvider;
import com.example.clonespace.stub.StubActivity;
import com.example.clonespace.stub.StubService;

import org.junit.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.UndeclaredThrowableException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;

import static org.junit.Assert.*;

public class CloneSpaceUnitTest {

    public interface SampleProxyApi {
        void declaredChecked() throws IOException;
        void noChecked();
    }

    @Test
    public void processSlotExtractionWorks() {
        assertEquals(0, ProcessUtils.extractSandboxSlot("com.aistudio.clonespace.vbxkrm:p0"));
        assertEquals(9, ProcessUtils.extractSandboxSlot("com.aistudio.clonespace.vbxkrm:p9"));
        assertEquals(-1, ProcessUtils.extractSandboxSlot("com.aistudio.clonespace.vbxkrm"));
        assertEquals(-1, ProcessUtils.extractSandboxSlot("com.aistudio.clonespace.vbxkrm:p12"));
    }

    @Test
    public void stubRouterSelectsCorrectProcessSlotAndMode() {
        assertEquals(StubActivity.P3SingleTask.class, StubRouter.selectStubActivity(3, 2, -1, false));
        assertEquals(StubActivity.P7Translucent.class, StubRouter.selectStubActivity(7, 0, -1, true));
        assertEquals(StubService.P5.class, StubRouter.selectStubService(5));
        assertEquals(VirtualBrowserActivity.P0.class, StubRouter.selectVirtualBrowser(0));
        assertEquals(VirtualBrowserActivity.P9.class, StubRouter.selectVirtualBrowser(9));
    }

    @Test
    public void ssoProvidersRemainVisibleAndPlatformServicesAreNotCloneable() {
        assertTrue(PackageManagerHook.HIDDEN_SSO_PACKAGES.isEmpty());
        assertTrue(PackageManagerHook.NATIVE_SSO_PACKAGES.contains("com.facebook.katana"));
        assertTrue(PackageManagerHook.NATIVE_SSO_PACKAGES.contains("com.twitter.android"));
        assertTrue(ApkImporter.isProtectedPlatformPackage("com.android.vending"));
        assertTrue(ApkImporter.isProtectedPlatformPackage("com.google.android.gms"));
        assertTrue(ApkImporter.isProtectedPlatformPackage("com.google.android.gsf"));
        assertTrue(ApkImporter.isProtectedPlatformPackage("com.android.documentsui"));
        assertFalse(ApkImporter.isProtectedPlatformPackage("com.dts.freefireth"));
        assertTrue(VirtualPermissionManager.FILE_MANAGER_PACKAGES.contains("com.android.documentsui"));
        assertTrue(VirtualPermissionManager.FILE_MANAGER_PACKAGES.contains("com.sec.android.app.myfiles"));
        assertTrue(VirtualPermissionManager.FILE_MANAGER_PACKAGES.contains("com.coloros.filemanager"));
        assertTrue(VirtualPermissionManager.PERMISSION_GROUPS.size() >= 10);
        assertEquals("Display over other apps",
                VirtualPermissionManager.friendlyPermissionName("android.permission.SYSTEM_ALERT_WINDOW"));
        assertFalse(VirtualPermissionManager.isDocumentPickerIntent(null));
        assertFalse(VirtualPermissionManager.isDocumentPickerIntent(null, "com.google.android.documentsui"));
        assertFalse(VirtualPermissionManager.targetsPackage(null, "com.google.android.documentsui"));
        assertFalse(VirtualPermissionManager.isCaptureIntent(null));
        assertFalse(VirtualPermissionManager.isExternalSystemIntent(null, "com.clone", "com.host"));
        assertNull(VirtualPermissionManager.sanitizePickerIntent(null));
        assertNull(VirtualPermissionManager.sanitizePickerIntent(null, "com.google.android.documentsui"));
        assertNull(VirtualPermissionManager.stripNewTaskFlagsForResult(null));
        assertFalse(StubRouter.isSingleInstanceStub(null));
    }

    @Test
    public void virtualAppInfoProcessSuffixAndAbiGuard() {
        VirtualAppInfo info = new VirtualAppInfo();
        info.processSlot = 6;
        info.rootEnabled = true;
        info.installerPackageName = "com.android.vending";
        info.importTimestamp = 1700000000000L;
        info.manifestCachePath = "/data/user/0/pkg/manifest.bin";
        assertEquals(":p6", info.getProcessSuffix());
        assertEquals(EngineFlags.PROFILE_STANDARD, info.engineProfile);
        assertFalse(info.sharedStorage);
        assertTrue(info.rootEnabled);
        assertEquals("com.android.vending", info.installerPackageName);
        assertEquals("/data/user/0/pkg/manifest.bin", info.manifestCachePath);

        AbiDetector.AbiCheckResult res = AbiDetector.inspectApks(
                Collections.singletonList("/nonexistent/missing.apk"));
        assertFalse(res.compatible);
        assertNotNull(res.errorReason);
    }

    @Test
    public void rootBridgeShimScriptEnforcesGateAndForwardsArgs() {
        String deviceScript = RootBridge.buildSuShimScript("/sbin/su");
        assertTrue(deviceScript.startsWith("#!/system/bin/sh\n"));
        assertTrue(deviceScript.contains("if [ \"$CLONESPACE_ROOT\" != \"1\" ]; then echo \"su: not found\" >&2; exit 127; fi"));
        assertTrue(deviceScript.contains("exec \"/sbin/su\" \"$@\""));

        String virtualScript = RootBridge.buildSuShimScript(null);
        assertTrue(virtualScript.startsWith("#!/system/bin/sh\n"));
        assertTrue(virtualScript.contains("if [ \"$CLONESPACE_ROOT\" != \"1\" ]; then echo \"su: not found\" >&2; exit 127; fi"));
        assertTrue(virtualScript.contains("uid=0(root) gid=0(root)"));
        assertTrue(virtualScript.contains("whoami"));
        assertTrue(virtualScript.contains("-c)"));
    }

    @Test
    public void missingLibraryClassifiesAsLibMissing() {
        ParsedApkManifest.MissingLibraryException ex =
                new ParsedApkManifest.MissingLibraryException("Required <uses-library> missing: org.apache.http.legacy");
        assertEquals("LIB_MISSING", VirtualInstrumentation.classifyCode(ex));
        String line = VirtualInstrumentation.formatErrorLine("LIB_MISSING", ex);
        assertTrue(line.startsWith("LIB_MISSING MissingLibraryException:"));
    }

    @Test
    public void errorClassificationAndFullUntruncatedFormattingWork() {
        String longDetail = "No Activity found to handle Intent { act=android.intent.action.GET_CONTENT cat=[android.intent.category.OPENABLE] dat=//com.android.documentsui.launchControl flg=0x10000001 index=2 }";
        assertEquals("ACTIVITY_NOT_FOUND", VirtualInstrumentation.classifyCode(
                new android.content.ActivityNotFoundException(longDetail)));
        // Verify FileNotFoundException classifies accurately as FILE_IO rather than DEX_MISSING
        assertEquals("FILE_IO", VirtualInstrumentation.classifyCode(new FileNotFoundException("/data/app/base.dex")));
        assertNotEquals("DEX_MISSING", VirtualInstrumentation.classifyCode(new IllegalStateException("index=3 zip=false")));

        Throwable appInitWrapped = new VirtualAppRuntime.AppInitException(
                "Failed Application.onCreate", new NullPointerException("late init boom"));
        assertEquals("APP_INIT", VirtualInstrumentation.classifyCode(appInitWrapped));

        // Ensure long messages (> 60 chars) are never truncated
        IllegalStateException longEx = new IllegalStateException(longDetail);
        String formatted = VirtualInstrumentation.formatErrorLine("ACTIVITY_NOT_FOUND", longEx);
        assertTrue(formatted.length() > 100);
        assertTrue(formatted.endsWith("flg=0x10000001 index=2 }"));
    }

    @Test
    public void engineFlagsProfilesExposeExpectedDefaults() {
        EngineFlags std = EngineFlags.STANDARD;
        assertEquals(EngineFlags.PROFILE_STANDARD, std.profile);
        assertFalse(std.isCompat());
        assertTrue(std.eagerProviders);
        assertTrue(std.usesLibraryChain);
        assertTrue(std.sdkIntercept);
        assertTrue(std.pickerBrowserIntercept);
        assertTrue(std.earlyBoot);
        assertTrue(std.postExitKill);
        assertTrue(std.installerSource);
        assertTrue(std.rootGate);

        EngineFlags compat = EngineFlags.COMPAT;
        assertEquals(EngineFlags.PROFILE_COMPAT, compat.profile);
        assertTrue(compat.isCompat());
        assertFalse(compat.eagerProviders);
        assertFalse(compat.usesLibraryChain);
        assertFalse(compat.sdkIntercept);
        assertTrue(compat.pickerBrowserIntercept);
        assertFalse(compat.earlyBoot);
        assertFalse(compat.postExitKill);
        assertFalse(compat.installerSource);
        assertFalse(compat.rootGate);

        assertEquals(EngineFlags.PROFILE_COMPAT, EngineFlags.normalizeProfile("compat"));
        assertEquals(EngineFlags.PROFILE_STANDARD, EngineFlags.normalizeProfile(null));
        assertEquals(EngineFlags.COMPAT, EngineFlags.forProfile("COMPAT"));
        assertEquals(EngineFlags.STANDARD, EngineFlags.forProfile("unknown"));
    }

    @Test
    public void proxyInvocationUtilsUnwrapsAndAdaptsCheckedExceptions() throws Exception {
        Method declaredMethod = SampleProxyApi.class.getMethod("declaredChecked");
        Method noCheckedMethod = SampleProxyApi.class.getMethod("noChecked");

        SampleProxyApi failingTarget = new SampleProxyApi() {
            @Override
            public void declaredChecked() throws IOException {
                throw new IOException("io failure");
            }

            @Override
            public void noChecked() {
            }
        };

        try {
            ProxyInvocationUtils.invokeTarget(failingTarget, declaredMethod, null);
            fail("Expected IOException");
        } catch (Throwable t) {
            assertTrue(t instanceof IOException);
        }

        Throwable adaptedUndeclared = ProxyInvocationUtils.adaptExceptionForMethod(
                noCheckedMethod, new UndeclaredThrowableException(new IOException("wrapped")));
        assertTrue(adaptedUndeclared instanceof RuntimeException);
        assertTrue(adaptedUndeclared.getCause() instanceof IOException);

        Throwable deeplyWrapped = new UndeclaredThrowableException(
                new InvocationTargetException(new NullPointerException("boom")));
        Throwable real = ProxyInvocationUtils.unwrapUndeclared(deeplyWrapped);
        assertTrue(real instanceof NullPointerException);
        assertEquals("boom", real.getMessage());

        assertEquals("NPE", VirtualInstrumentation.classifyCode(deeplyWrapped));
        assertTrue(VirtualInstrumentation.formatErrorLine("NPE", deeplyWrapped).contains("NullPointerException: boom"));

        Throwable wrappedRes = new UndeclaredThrowableException(new Resources.NotFoundException("String resource ID #0x7f120001"));
        assertEquals("RES", VirtualInstrumentation.classifyCode(wrappedRes));
    }

    @Test
    public void errorReporterFiltersCancelsSortsAndCapsClipboard() {
        assertTrue(ErrorReporter.shouldIgnoreError("PERM_DENIED", "denied", null));
        assertTrue(ErrorReporter.shouldIgnoreError("USER_CANCEL", "", null));
        assertTrue(ErrorReporter.shouldIgnoreError("GMS_AUTH", "gmsStatus=12501 aborted", null));
        assertTrue(ErrorReporter.shouldIgnoreError("ERROR", "Cancelled by user", null));
        assertTrue(ErrorReporter.shouldIgnoreError("ERROR", "msg", new CancellationException("canceled")));

        assertFalse(ErrorReporter.shouldIgnoreError("CLONE_CRASH", "NullPointerException", new NullPointerException("bad")));
        assertFalse(ErrorReporter.shouldIgnoreError("RES", "String resource ID", new Resources.NotFoundException("missing")));

        ErrorReporter.ErrorEntry e1 = new ErrorReporter.ErrorEntry(
                1000L, "2026-11-28 01:00:00.000", ":p0", "com.dts.freefireth", ":p0", "APP_INIT", "First failure");
        ErrorReporter.ErrorEntry e2 = new ErrorReporter.ErrorEntry(
                2000L, "2026-11-28 01:00:01.000", "main", "com.dts.freefireth", ":p0", "EARLY_EXIT", "Second failure");
        String combined = ErrorReporter.serializeEntry(e1) + ErrorReporter.serializeEntry(e2);
        List<ErrorReporter.ErrorEntry> parsed = ErrorReporter.parseEntriesFromText(combined);
        assertEquals(2, parsed.size());
        ErrorReporter.sortEntriesNewestFirst(parsed);
        assertEquals(2000L, parsed.get(0).timestampMs);
        assertEquals("EARLY_EXIT", parsed.get(0).code);
        assertEquals(1000L, parsed.get(1).timestampMs);

        // Enforce clipboard UTF-8 limit
        List<ErrorReporter.ErrorEntry> hugeList = new ArrayList<>();
        StringBuilder bigBody = new StringBuilder();
        for (int i = 0; i < 1000; i++) bigBody.append("0123456789ABCDEF");
        for (int i = 0; i < 30; i++) {
            hugeList.add(new ErrorReporter.ErrorEntry(
                    3000L + i, "2026-11-28 01:00:02.000", ":p0", "com.example", ":p0", "CLONE_CRASH", bigBody.toString()));
        }
        String clip = ErrorReporter.formatForClipboard("Header\n", hugeList, ErrorReporter.MAX_CLIPBOARD_BYTES);
        assertTrue(clip.getBytes(StandardCharsets.UTF_8).length <= ErrorReporter.MAX_CLIPBOARD_BYTES);
        assertTrue(clip.contains("[Truncated at " + (ErrorReporter.MAX_CLIPBOARD_BYTES / 1024) + " KB]"));
    }

    @Test
    public void nativeEngineRedirectRulesRespectLongestPrefixAndBoundaries() {
        VirtualAppInfo info = new VirtualAppInfo();
        info.packageName = "com.android.vending";
        info.virtualUserId = 1;
        info.dataDir = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/c1/data";
        info.obbDir = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/c1/obb";
        info.sharedStorage = false;

        List<NativeEngine.RedirectRule> rules = NativeEngine.buildRedirectRules(null, info, null, EngineFlags.STANDARD);
        assertFalse(rules.isEmpty());
        // Most specific rule (/storage/emulated/0/Android/data/<pkg>/files) must win over parent rule
        assertEquals(
                info.dataDir + "/external_files/test.bin",
                NativeEngine.relocatePath("/storage/emulated/0/Android/data/com.android.vending/files/test.bin", rules));
        assertEquals(
                info.dataDir + "/shared_prefs/finsky.xml",
                NativeEngine.relocatePath("/data/data/com.android.vending/shared_prefs/finsky.xml", rules));
        assertEquals(
                info.dataDir + "/databases/library.db",
                NativeEngine.relocatePath("/data/user/1/com.android.vending/databases/library.db", rules));
        assertEquals(
                info.obbDir + "/main.1.com.android.vending.obb",
                NativeEngine.relocatePath("/sdcard/Android/obb/com.android.vending/main.1.com.android.vending.obb", rules));

        // Strict slash boundary check: must NOT match another package with shared prefix
        assertEquals(
                "/data/data/com.android.vending.beta/shared_prefs/x.xml",
                NativeEngine.relocatePath("/data/data/com.android.vending.beta/shared_prefs/x.xml", rules));
        assertEquals("/system/lib64/libc.so", NativeEngine.relocatePath("/system/lib64/libc.so", rules));
    }

    @Test
    public void contentServiceHookDefaultsAndPackageInfoDefaultsAreSafe() {
        assertNull(ContentServiceHook.safeDefaultForReturnType(void.class));
        assertEquals(Boolean.FALSE, ContentServiceHook.safeDefaultForReturnType(boolean.class));
        assertEquals(0, ContentServiceHook.safeDefaultForReturnType(int.class));
        assertEquals(0L, ContentServiceHook.safeDefaultForReturnType(long.class));
        assertEquals(Collections.emptyList(), ContentServiceHook.safeDefaultForReturnType(List.class));
        Object emptyArr = ContentServiceHook.safeDefaultForReturnType(String[].class);
        assertTrue(emptyArr instanceof String[]);
        assertEquals(0, ((String[]) emptyArr).length);

        PackageInfo pi = new PackageInfo();
        pi.packageName = "com.android.vending";
        pi.requestedPermissions = new String[]{"android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE"};
        ParsedApkManifest.ensurePackageInfoDefaults(pi);
        assertNotNull(pi.requestedPermissionsFlags);
        assertEquals(2, pi.requestedPermissionsFlags.length);
        assertEquals(PackageInfo.REQUESTED_PERMISSION_GRANTED, pi.requestedPermissionsFlags[0]);
    }

    @Test
    public void concurrentSlotSelectionAvoidsRunningAndOtherAssignedSlots() {
        List<VirtualAppInfo> clones = new ArrayList<>();
        VirtualAppInfo c1 = new VirtualAppInfo();
        c1.cloneId = "clone_ff_0";
        c1.packageName = "com.dts.freefireth";
        c1.processSlot = 2;
        clones.add(c1);

        VirtualAppInfo c2 = new VirtualAppInfo();
        c2.cloneId = "clone_gpt_0";
        c2.packageName = "com.openai.chatgpt";
        c2.processSlot = 2; // Collision on legacy clone
        clones.add(c2);

        java.util.Set<Integer> running = new java.util.HashSet<>();
        running.add(2);

        int reassigned = VirtualAppRepository.selectBestAvailableSlot(
                c2.cloneId, c2.packageName, 0, clones, running);
        assertNotEquals(2, reassigned);
        assertTrue(reassigned >= 0 && reassigned < 10);

        // Task URI matching must uniquely identify each cloneId
        String uri1 = StubRouter.buildCloneTaskUriString("clone_ff_0");
        assertTrue(VirtualProcessTracker.doesUriMatchClone(uri1, "clone_ff_0"));
        assertFalse(VirtualProcessTracker.doesUriMatchClone(uri1, "clone_gpt_0"));
    }

    @Test
    public void nativeEngineMapsGarenaGuestAndNativeLibDirs() {
        VirtualAppInfo info = new VirtualAppInfo();
        info.packageName = "com.dts.freefireth";
        info.virtualUserId = 0;
        info.dataDir = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/ff0/data";
        info.obbDir = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/ff0/obb";
        info.nativeLibDir = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/ff0/lib/arm64";
        info.sharedStorage = false;

        List<NativeEngine.RedirectRule> rules = NativeEngine.buildRedirectRules(null, info, null, EngineFlags.STANDARD);
        assertEquals(
                info.dataDir + "/sdcard/com.garena.msdk/guest100067.dat",
                NativeEngine.relocatePath("/storage/emulated/0/com.garena.msdk/guest100067.dat", rules));
        assertEquals(
                info.nativeLibDir + "/libSPINOX.so",
                NativeEngine.relocatePath("/data/data/com.dts.freefireth/lib/libSPINOX.so", rules));
        assertEquals(
                info.dataDir + "/external_data/cache.dat",
                NativeEngine.relocatePath("/storage/emulated/0/Android/data/com.dts.freefireth/cache.dat", rules));
    }

    @Test
    public void overlayTypesComponentNullSafetyAndFacebookOAuthUrlsWork() {
        assertTrue(WindowManagerHook.isLegacyOverlayType(2002));
        assertTrue(WindowManagerHook.isLegacyOverlayType(2003));
        assertTrue(WindowManagerHook.isLegacyOverlayType(2010));
        assertTrue(WindowManagerHook.isOverlayType(WindowManagerHook.TYPE_APPLICATION_OVERLAY));
        assertFalse(WindowManagerHook.isOverlayType(1));

        assertNull(SystemServiceBinderHook.rewriteComponentNameIfClone(null, "com.clone", "com.host"));

        assertTrue(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://www.facebook.com/connect/login_success.html#access_token=EAABsbCS&expires_in=5000"));
        assertTrue(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://m.facebook.com/v18.0/login/callback?code=AQBx99"));
        assertTrue(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://api.twitter.com/oauth/callback?oauth_token=abc&oauth_verifier=xyz"));
        assertTrue(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://x.com/i/oauth2/callback?state=st1&code=cd2"));
        assertTrue(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://oauth.vk.com/blank.html#access_token=vk123&expires_in=0"));
        assertFalse(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://m.facebook.com/v18.0/dialog/oauth?client_id=123"));
        assertFalse(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://twitter.com/i/oauth2/authorize?client_id=123"));
        assertFalse(VirtualBrowserActivity.isOAuthCompletionUrl(
                "https://accounts.google.com/signin/v2/identifier"));

        assertTrue(VirtualBrowserActivity.hasOAuthCallbackParams("fbconnect://cct.com.dts.freefireth?access_token=123"));
        assertTrue(VirtualBrowserActivity.hasOAuthCallbackParams("twittersdk://callback?oauth_verifier=v1"));
        assertFalse(VirtualBrowserActivity.hasOAuthCallbackParams("market://details?id=com.facebook.katana"));
    }

    @Test
    public void gmsBinderVerificationAndSandboxLogSuppressionWork() {
        assertTrue(GmsBinderProxy.isGmsBinderDescriptor("com.android.vending.billing.IInAppBillingService"));
        SecurityException pkgVerErr = new SecurityException(
                "PackageVerificationRslt: not allowed: pkg=com.aistudio.clonespace.vbxkrm, sha256=[abcd]");
        assertTrue(GmsBinderProxy.isPackageVerificationSecurityException(pkgVerErr));
        assertTrue(GmsBinderProxy.isPackageVerificationSecurityException(
                new UndeclaredThrowableException(new InvocationTargetException(pkgVerErr))));
        assertFalse(GmsBinderProxy.isPackageVerificationSecurityException(new NullPointerException("boom")));

        Thread dgThread = new Thread(() -> {}, "DG");
        Thread workerThread = new Thread(() -> {}, "AsyncTask #1");
        Thread mainNamedThread = new Thread(() -> {}, "main");

        assertTrue(SandboxLog.isRecoverableBackgroundGmsException(workerThread, pkgVerErr));
        assertTrue(SandboxLog.isRecoverableBackgroundGmsException(dgThread, new SecurityException("DroidGuard denied")));
        assertFalse(SandboxLog.isRecoverableBackgroundGmsException(mainNamedThread, pkgVerErr));
        assertFalse(SandboxLog.isRecoverableBackgroundGmsException(workerThread, new NullPointerException("real crash")));
    }

    @Test
    public void platformLoginRoutingResultWhoAndCallerIdentityRewriteWork() {
        // 1. Internal Google SignInHubActivity in clone must NOT be hijacked as external GMS auth
        assertFalse(VirtualPermissionManager.shouldTreatAsGmsAuthIntent(
                "com.google.android.gms.auth.GOOGLE_SIGN_IN",
                null,
                "com.dts.freefireth",
                "com.google.android.gms.auth.api.signin.internal.SignInHubActivity",
                "com.dts.freefireth"));
        // External com.google.android.gms sign-in MUST still go through host GMS proxy
        assertTrue(VirtualPermissionManager.shouldTreatAsGmsAuthIntent(
                "com.google.android.gms.auth.GOOGLE_SIGN_IN",
                "com.google.android.gms",
                null,
                "",
                "com.dts.freefireth"));

        // 2. Activity result who sentinel must normalize to null so Activity.onActivityResult is invoked
        assertNull(VirtualPermissionManager.normalizeResultWho("@android:result:"));
        assertNull(VirtualPermissionManager.normalizeResultWho(""));
        assertNull(VirtualPermissionManager.normalizeResultWho(null));
        assertEquals("androidx:fragment_0", VirtualPermissionManager.normalizeResultWho("androidx:fragment_0"));

        // 3. getCallingPackage / caller class rewrite maps hostPkg -> clonePkg and stub -> virtual caller
        VirtualAppInfo ffInfo = new VirtualAppInfo();
        ffInfo.packageName = "com.dts.freefireth";
        ffInfo.launchActivity = "com.dts.freefireth.FFMainActivity";
        VirtualInstrumentation.CallerRecord rec = new VirtualInstrumentation.CallerRecord(
                "com.dts.freefireth", "com.beetalk.sdk.BTLoginActivity", true);
        assertEquals("com.dts.freefireth",
                ActivityManagerHook.rewriteCallingPackageResult(
                        "com.aistudio.clonespace.vbxkrm",
                        "com.aistudio.clonespace.vbxkrm",
                        "com.dts.freefireth",
                        rec));
        assertEquals("com.dts.freefireth",
                ActivityManagerHook.rewriteCallingPackageResult(
                        null,
                        "com.aistudio.clonespace.vbxkrm",
                        "com.dts.freefireth",
                        rec));
        assertEquals("com.beetalk.sdk.BTLoginActivity",
                ActivityManagerHook.resolveCallingActivityClassName(
                        "com.example.clonespace.stub.StubActivity$P0Standard",
                        ffInfo,
                        rec));

        // 4. Null-safe resource reference string helper
        assertEquals("fbconnect", ParsedApkManifest.resolveResourceReferenceString("fbconnect", null));
        assertNull(ParsedApkManifest.resolveResourceReferenceString(null, null));
    }

    @Test
    public void sameSecondSlotLeaseCrossCloneLookupExpandedRulesAndFileProviderWork() {
        // 1. Same-second slot reservation avoids both runningSlots and reservedSlots
        List<VirtualAppInfo> clones = new ArrayList<>();
        VirtualAppInfo ff = new VirtualAppInfo();
        ff.cloneId = "clone_ff_0";
        ff.packageName = "com.dts.freefireth";
        ff.processSlot = 0;
        clones.add(ff);

        VirtualAppInfo zarch = new VirtualAppInfo();
        zarch.cloneId = "clone_za_0";
        zarch.packageName = "ru.zdevs.zarchiver";
        zarch.processSlot = 1;
        clones.add(zarch);

        VirtualAppInfo fb = new VirtualAppInfo();
        fb.cloneId = "clone_fb_0";
        fb.packageName = "com.facebook.katana";
        fb.processSlot = 3;
        clones.add(fb);

        java.util.Set<Integer> running = new java.util.HashSet<>();
        running.add(0);
        java.util.Set<Integer> reserved = new java.util.HashSet<>();
        reserved.add(1);
        reserved.add(2);
        reserved.add(4);
        int concurrentSlot = VirtualAppRepository.selectBestAvailableSlot(
                "clone_new_0", "com.example.app", 0, clones, running, reserved);
        assertFalse(running.contains(concurrentSlot));
        assertFalse(reserved.contains(concurrentSlot));
        assertTrue(concurrentSlot >= 0 && concurrentSlot < 10);

        // 2. Cross-clone targeting resolves normal cloned siblings but never virtualizes native SSO providers.
        VirtualAppInfo resolvedZa = VirtualAppRepository.findCrossCloneTarget(
                clones, "com.dts.freefireth", "ru.zdevs.zarchiver", null,
                "com.aistudio.clonespace.vbxkrm", PackageManagerHook.HIDDEN_SSO_PACKAGES, true);
        assertNotNull(resolvedZa);
        assertEquals("clone_za_0", resolvedZa.cloneId);

        assertNull(VirtualAppRepository.findCrossCloneTarget(
                clones, "com.dts.freefireth", "com.dts.freefireth", null,
                "com.aistudio.clonespace.vbxkrm", PackageManagerHook.HIDDEN_SSO_PACKAGES, true));
        assertNull(VirtualAppRepository.findCrossCloneTarget(
                clones, "com.dts.freefireth", "com.aistudio.clonespace.vbxkrm", null,
                "com.aistudio.clonespace.vbxkrm", PackageManagerHook.HIDDEN_SSO_PACKAGES, true));
        assertNull(VirtualAppRepository.findCrossCloneTarget(
                clones, "com.dts.freefireth", "com.facebook.katana", null,
                "com.aistudio.clonespace.vbxkrm", PackageManagerHook.NATIVE_SSO_PACKAGES, true));
        assertNotNull(VirtualAppRepository.findCrossCloneTarget(
                clones, "com.dts.freefireth", "com.facebook.katana", null,
                "com.aistudio.clonespace.vbxkrm", PackageManagerHook.NATIVE_SSO_PACKAGES, false));

        // 3. Expanded /mnt/sdcard and Android/media rules relocate Free Fire guest files accurately
        VirtualAppInfo ffInfo = new VirtualAppInfo();
        ffInfo.packageName = "com.dts.freefireth";
        ffInfo.virtualUserId = 0;
        ffInfo.dataDir = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/ff0/data";
        ffInfo.obbDir = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/ff0/obb";
        ffInfo.sharedStorage = false;
        List<NativeEngine.RedirectRule> rules = NativeEngine.buildRedirectRules(null, ffInfo, null, EngineFlags.STANDARD);
        assertEquals(
                ffInfo.dataDir + "/sdcard/com.garena.msdk/guest100067.dat",
                NativeEngine.relocatePath("/mnt/sdcard/com.garena.msdk/guest100067.dat", rules));
        assertEquals(
                ffInfo.dataDir + "/external_files/content.dat",
                NativeEngine.relocatePath("/mnt/sdcard/Android/data/com.dts.freefireth/files/content.dat", rules));
        assertEquals(
                ffInfo.dataDir + "/external_media/clip.mp4",
                NativeEngine.relocatePath("/sdcard/Android/media/com.dts.freefireth/clip.mp4", rules));

        // 4. CloneFileProvider pure-Java hex token roundtrip & path boundary validation
        String origParent = "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual/ff0/data/sdcard/com.garena.msdk";
        String token = CloneFileProvider.encodePathToken(origParent);
        assertFalse(token.isEmpty());
        assertEquals(origParent, CloneFileProvider.decodePathToken(token));
        assertNull(CloneFileProvider.decodePathToken("not-hex!"));

        List<String> allowedRoots = java.util.Arrays.asList(
                "/data/user/0/com.aistudio.clonespace.vbxkrm/virtual",
                "/storage/emulated/0");
        assertTrue(CloneFileProvider.isPathWithinAllowedRoots(origParent + "/guest100067.dat", allowedRoots));
        assertTrue(CloneFileProvider.isPathWithinAllowedRoots("/storage/emulated/0/Download/guest100067.dat", allowedRoots));
        assertFalse(CloneFileProvider.isPathWithinAllowedRoots("/storage/emulated/0/../etc/passwd", allowedRoots));
        assertFalse(CloneFileProvider.isPathWithinAllowedRoots("/data/system/users/0/accounts.db", allowedRoots));
    }

    @Test
    public void safStorageUriParsingAndGrantedTreeSerializationWork() throws Exception {
        String garenaTreeUri = "content://com.android.externalstorage.documents/tree/primary%3Acom.garena.msdk";
        String garenaDocUri = "content://com.android.externalstorage.documents/document/primary%3Acom.garena.msdk";
        String androidDataUri = "content://com.android.externalstorage.documents/tree/primary%3AAndroid%2Fdata%2Fcom.dts.freefireth";
        String plusUri = "content://com.android.externalstorage.documents/tree/primary%3AFolder%2BName";

        assertEquals("com.garena.msdk", SafStorageHelper.extractPrimaryRelativePathFromUriString(garenaTreeUri));
        assertEquals("com.garena.msdk", SafStorageHelper.extractPrimaryRelativePathFromUriString(garenaDocUri));
        assertEquals("Android/data/com.dts.freefireth",
                SafStorageHelper.extractPrimaryRelativePathFromUriString(androidDataUri));
        assertEquals("Folder+Name", SafStorageHelper.extractPrimaryRelativePathFromUriString(plusUri));
        assertEquals("", SafStorageHelper.extractPrimaryRelativePathFromUriString(null));

        assertTrue(SafStorageHelper.isGarenaUriString(garenaTreeUri));
        assertTrue(SafStorageHelper.isGarenaUriString(garenaDocUri));
        assertFalse(SafStorageHelper.isGarenaUriString(androidDataUri));

        VirtualAppInfo ffInfo = new VirtualAppInfo();
        assertNotNull(ffInfo.grantedTreeUris);
        assertTrue(ffInfo.grantedTreeUris.isEmpty());
        ffInfo.cloneId = "clone_ff_saf";
        ffInfo.packageName = "com.dts.freefireth";
        ffInfo.appName = "Free Fire";
        ffInfo.baseApkPath = "/data/local/tmp/ff.apk";
        ffInfo.grantedTreeUris.add(garenaTreeUri);
        assertEquals(1, ffInfo.grantedTreeUris.size());
        assertEquals(garenaTreeUri, ffInfo.grantedTreeUris.get(0));

        assertEquals(SafStorageHelper.REL_GARENA_MSDK,
                SafStorageHelper.recommendedTreeRelativePath(ffInfo, new File("/tmp/guest100067.dat")));
        VirtualAppInfo otherInfo = new VirtualAppInfo();
        otherInfo.packageName = "com.example.other";
        assertEquals(SafStorageHelper.REL_GARENA_MSDK,
                SafStorageHelper.recommendedTreeRelativePath(otherInfo, new File("/tmp/guest100067.dat")));
        assertEquals("",
                SafStorageHelper.recommendedTreeRelativePath(otherInfo, new File("/tmp/notes.txt")));
    }

    @Test
    public void playStoreComponentStateReceiverFilteringAndProcessRewriteWork() {
        // 1. Virtual component & application enabled states persist without hitting system IPm
        PackageManagerHook.clearVirtualEnabledStates();
        String debugCls = "com.google.android.finsky.activities.DebugActivity";
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManagerHook.getVirtualComponentEnabledState("com.android.vending", debugCls));
        PackageManagerHook.setVirtualComponentEnabledState(
                "com.android.vending", debugCls,
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED);
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManagerHook.getVirtualComponentEnabledState("com.android.vending", debugCls));

        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManagerHook.getVirtualApplicationEnabledState("com.android.vending"));
        PackageManagerHook.setVirtualApplicationEnabledState(
                "com.android.vending", android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER);
        assertEquals(android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                PackageManagerHook.getVirtualApplicationEnabledState("com.android.vending"));
        PackageManagerHook.clearVirtualEnabledStates();

        // 2. Manifest receiver filtering skips disabled and secondary-process receivers
        android.content.pm.ActivityInfo mainRec = new android.content.pm.ActivityInfo();
        mainRec.enabled = true;
        mainRec.processName = "com.android.vending";
        assertTrue(com.example.clonespace.engine.VirtualBroadcastManager.shouldRegisterManifestReceiver(
                mainRec, "com.android.vending", "com.android.vending"));

        android.content.pm.ActivityInfo defaultProcRec = new android.content.pm.ActivityInfo();
        defaultProcRec.enabled = true;
        defaultProcRec.processName = "";
        assertTrue(com.example.clonespace.engine.VirtualBroadcastManager.shouldRegisterManifestReceiver(
                defaultProcRec, "com.android.vending", "com.android.vending"));

        android.content.pm.ActivityInfo dlRec = new android.content.pm.ActivityInfo();
        dlRec.enabled = true;
        dlRec.processName = "com.android.vending:download_service";
        assertFalse(com.example.clonespace.engine.VirtualBroadcastManager.shouldRegisterManifestReceiver(
                dlRec, "com.android.vending", "com.android.vending"));

        android.content.pm.ActivityInfo disabledRec = new android.content.pm.ActivityInfo();
        disabledRec.enabled = false;
        disabledRec.processName = "com.android.vending";
        assertFalse(com.example.clonespace.engine.VirtualBroadcastManager.shouldRegisterManifestReceiver(
                disabledRec, "com.android.vending", "com.android.vending"));

        // 3. RunningAppProcessInfo rewriting only updates targetPid
        android.app.ActivityManager.RunningAppProcessInfo selfProc =
                new android.app.ActivityManager.RunningAppProcessInfo();
        selfProc.pid = 8819;
        selfProc.processName = "com.aistudio.clonespace.vbxkrm:p1";
        selfProc.pkgList = new String[]{"com.aistudio.clonespace.vbxkrm"};

        android.app.ActivityManager.RunningAppProcessInfo otherProc =
                new android.app.ActivityManager.RunningAppProcessInfo();
        otherProc.pid = 9001;
        otherProc.processName = "com.aistudio.clonespace.vbxkrm:p2";
        otherProc.pkgList = new String[]{"com.aistudio.clonespace.vbxkrm"};

        ActivityManagerHook.rewriteRunningAppProcesses(
                java.util.Arrays.asList(selfProc, otherProc), "com.android.vending", 8819);
        assertEquals("com.android.vending", selfProc.processName);
        assertArrayEquals(new String[]{"com.android.vending"}, selfProc.pkgList);
        assertEquals("com.aistudio.clonespace.vbxkrm:p2", otherProc.processName);

        // 4. VirtualBroadcastManager PendingResult helpers handle null receivers safely
        assertNull(com.example.clonespace.engine.VirtualBroadcastManager.getPendingResultCompat(null));
        com.example.clonespace.engine.VirtualBroadcastManager.setPendingResultCompat(null, null);
    }

    @Test
    public void gmsSafeParcelHeaderAndCallingPackageRewriteHelpersWork() {
        int objHeader = GmsBinderProxy.encodeSafeParcelShortHeader(
                GmsBinderProxy.SAFE_PARCEL_OBJECT_MAGIC, 148);
        assertTrue(GmsBinderProxy.isSafeParcelObjectHeader(objHeader));
        assertFalse(GmsBinderProxy.isSafeParcelObjectHeader(0x00010004));
        assertEquals(148, GmsBinderProxy.decodeSafeParcelPayloadSize(objHeader));

        int pkgFieldHeader = GmsBinderProxy.encodeSafeParcelShortHeader(
                GmsBinderProxy.FIELD_CALLING_PACKAGE, 44);
        assertEquals(GmsBinderProxy.FIELD_CALLING_PACKAGE,
                GmsBinderProxy.decodeSafeParcelFieldId(pkgFieldHeader));
        assertEquals(44, GmsBinderProxy.decodeSafeParcelPayloadSize(pkgFieldHeader));

        assertEquals(164, GmsBinderProxy.computeUpdatedSafeParcelObjectSize(148, 44, 60));

        assertTrue(GmsBinderProxy.shouldRewriteCallingPackage(
                "com.dts.freefireth", "com.aistudio.clonespace.vbxkrm", "com.dts.freefireth"));
        assertFalse(GmsBinderProxy.shouldRewriteCallingPackage(
                "com.aistudio.clonespace.vbxkrm", "com.aistudio.clonespace.vbxkrm", "com.dts.freefireth"));
        assertFalse(GmsBinderProxy.shouldRewriteCallingPackage(
                "com.other.app", "com.aistudio.clonespace.vbxkrm", "com.dts.freefireth"));
        assertFalse(GmsBinderProxy.shouldRewriteCallingPackage(
                null, "com.aistudio.clonespace.vbxkrm", "com.dts.freefireth"));
    }

    @Test
    public void virtualInstrumentationStubFallbackPreservesProcessSlotAndLogFormatsCleanly() {
        assertEquals("com.example.clonespace.stub.StubActivity$P9Standard",
                VirtualInstrumentation.resolveStubFallbackClassName(
                        "com.example.clonespace.stub.StubActivity$P9Standard", 0));
        assertEquals("com.example.clonespace.stub.StubActivity$P9Standard",
                VirtualInstrumentation.resolveStubFallbackClassName(
                        "com.brave.browser.BraveActivity", 9));
        assertEquals("com.example.clonespace.stub.StubActivity$P4Standard",
                VirtualInstrumentation.resolveStubFallbackClassName(null, 4));
        VirtualInstrumentation.markActivityCalledSafely(null);

        String formatted = SandboxLog.formatLine(
                "I", ":p4", "com.dts.freefireth", "TestTag", "hello");
        assertTrue(formatted.contains(" I/:p4 {com.dts.freefireth} [TestTag] hello\n"));
        SandboxLog.flushAsyncLogs();
    }

    @Test
    public void blockedFallbackLaunchersAreSkippedAndProxyBillingHelpersAreSafe() {
        assertTrue(com.example.clonespace.engine.ParsedApkManifest.isBlockedFallbackLauncher(
                "com.android.billingclient.api.ProxyBillingActivity"));
        assertTrue(com.example.clonespace.engine.ParsedApkManifest.isBlockedFallbackLauncher(
                "com.android.billingclient.api.ProxyBillingActivityV2"));
        assertTrue(com.example.clonespace.engine.ParsedApkManifest.isBlockedFallbackLauncher(
                "com.google.android.gms.common.api.GoogleApiActivity"));
        assertTrue(com.example.clonespace.engine.ParsedApkManifest.isBlockedFallbackLauncher(
                "com.facebook.CustomTabActivity"));
        assertFalse(com.example.clonespace.engine.ParsedApkManifest.isBlockedFallbackLauncher(
                "com.google.android.apps.chrome.Main"));

        android.content.pm.ActivityInfo billingAct = new android.content.pm.ActivityInfo();
        billingAct.name = "com.android.billingclient.api.ProxyBillingActivity";
        billingAct.enabled = true;

        android.content.pm.ActivityInfo disabledAlias = new android.content.pm.ActivityInfo();
        disabledAlias.name = "com.brave.browser.DisabledLauncher";
        disabledAlias.targetActivity = "com.google.android.apps.chrome.Main";
        disabledAlias.enabled = false;

        android.content.pm.ActivityInfo realMain = new android.content.pm.ActivityInfo();
        realMain.name = "com.google.android.apps.chrome.Main";
        realMain.enabled = true;

        assertEquals("com.google.android.apps.chrome.Main",
                com.example.clonespace.engine.ParsedApkManifest.selectSafeFallbackActivity(
                        new android.content.pm.ActivityInfo[]{billingAct, disabledAlias, realMain}));

        assertTrue(VirtualInstrumentation.isProxyBillingClassName(
                "com.android.billingclient.api.ProxyBillingActivity"));
        assertTrue(VirtualInstrumentation.isProxyBillingClassName(
                "com.android.billingclient.api.ProxyBillingActivityV2"));
        assertFalse(VirtualInstrumentation.isProxyBillingClassName(
                "com.google.android.apps.chrome.Main"));

        assertFalse(VirtualInstrumentation.shouldFinishMissingBillingIntent(null, null));
        assertFalse(VirtualInstrumentation.isActivityCalled(null));
        VirtualInstrumentation.dispatchActivityCreatedSafely(null, null);
    }

    @Test
    public void microscopicErrorReporterAndSecurityMonitorHelpersWork() {
        // 1. Severity & category inference
        assertEquals(ErrorReporter.SEVERITY_CRITICAL, ErrorReporter.inferDefaultSeverity("CLONE_CRASH"));
        assertEquals(ErrorReporter.SEVERITY_CRITICAL, ErrorReporter.inferDefaultSeverity("NATIVE_CRASH"));
        assertEquals(ErrorReporter.SEVERITY_WARN, ErrorReporter.inferDefaultSeverity("HOOK_WARN"));
        assertEquals("NATIVE", ErrorReporter.inferDefaultCategory("NATIVE_DLOPEN"));
        assertEquals("WEBVIEW", ErrorReporter.inferDefaultCategory("WEBVIEW_SSL"));
        assertEquals("HOOK_AUDIT", ErrorReporter.inferDefaultCategory("HOOK_WARN"));
        assertTrue(ErrorReporter.isCriticalCode("CLONE_CRASH"));
        assertFalse(ErrorReporter.isCriticalCode("HOOK_WARN"));

        // 2. Native C++ fault_monitor entry parsing (numeric epoch time -> formatted timestamp + extended fields)
        String nativeRaw = "<<<CLONESPACE_ERROR_V1\n"
                + "ts=1732900000123\n"
                + "time=1732900000123\n"
                + "proc=:p4\n"
                + "clone=com.dts.freefireth\n"
                + "slot=:p4\n"
                + "code=NATIVE_SIGSEGV\n"
                + "sev=CRITICAL\n"
                + "cat=NATIVE\n"
                + "cnt=2\n"
                + "diag=sig=11 code=1 fault=0x0\n"
                + "---\n"
                + "SIGSEGV (11) at pc=0x7a1234 module=libil2cpp.so\n"
                + ">>>END_ERROR_V1\n";
        List<ErrorReporter.ErrorEntry> parsed = ErrorReporter.parseEntriesFromText(nativeRaw);
        assertEquals(1, parsed.size());
        ErrorReporter.ErrorEntry e = parsed.get(0);
        assertEquals(1732900000123L, e.timestampMs);
        assertEquals(ErrorReporter.SEVERITY_CRITICAL, e.severity);
        assertEquals("NATIVE", e.category);
        assertEquals(2, e.repeatCount);
        assertEquals("sig=11 code=1 fault=0x0", e.diagnostics);
        assertFalse(e.formattedTime.isEmpty());
        assertNotEquals("1732900000123", e.formattedTime);
        assertTrue(e.headerLine().contains("NATIVE_SIGSEGV (x2)"));

        ErrorReporter.ErrorEntry bumped = e.withIncrementedRepeat(1732900005999L, "updated");
        assertEquals(3, bumped.repeatCount);
        assertEquals(1732900005999L, bumped.lastTimestampMs);
        assertEquals("updated", bumped.diagnostics);

        String formatted = ErrorReporter.formatForClipboard("Header\n", Collections.singletonList(bumped), 64 * 1024);
        assertTrue(formatted.contains("[Diagnostics] updated"));
        assertTrue(formatted.contains("[Window]"));
        assertTrue(formatted.contains("libil2cpp.so"));

        // 3. Null-safe dismissal, clipboard, export, and SecurityMonitor guards
        ErrorReporter.dismissReport(null);
        assertFalse(ErrorReporter.wasRecentlyDismissed(null));
        assertFalse(ErrorReporter.shouldAutoOpenReport(null));
        assertFalse(ErrorReporter.copyToClipboardSafely(null, "lbl", "txt"));
        assertNull(ErrorReporter.exportReportToFile(null, "txt"));

        assertTrue(com.example.clonespace.log.SecurityMonitor.isDeepAuditEnabled(null));
        assertTrue(com.example.clonespace.log.SecurityMonitor.isLiveNotificationEnabled(null));
        com.example.clonespace.log.SecurityMonitor.onHookWarning("TestHook", "foo", new RuntimeException("bar"));
        com.example.clonespace.log.SecurityMonitor.onLogWarning("TestTag", "something failed");
        com.example.clonespace.log.SecurityMonitor.onWebViewAnomaly(null, "com.app", 0, "WEBVIEW_SSL", "https://x", "err");
        com.example.clonespace.log.SecurityMonitor.recordMinorAnomaly(
                null, ErrorReporter.SEVERITY_WARN, "RUNTIME", "MINOR", "msg", null);
        assertEquals("", com.example.clonespace.log.SecurityMonitor.buildSystemInspectReport(null));
    }

    @Test
    public void dedupStackCompactionCallAuditAndPermissionGuardsWork() {
        // 1. Global non-contiguous deduplication merges [A, B, A] across time and processes
        long t1 = 1732900000000L;
        long t2 = t1 + 120_000L;
        long t3 = t1 + 900_000L; // 15 minutes later (beyond old 5-min window)
        ErrorReporter.ErrorEntry a1 = new ErrorReporter.ErrorEntry(
                t1, t1, "2026-11-30 01:00:00.000", ":p4", "com.dts.freefireth", ":p4",
                "STACK_OVERFLOW", ErrorReporter.SEVERITY_ERROR, "HOOK_AUDIT", 1,
                "thread=main(1)", "java.lang.StackOverflowError at foo@1a2b3c pid=100 thread=Binder:1");
        ErrorReporter.ErrorEntry b1 = new ErrorReporter.ErrorEntry(
                t2, t2, "2026-11-30 01:02:00.000", ":p4", "com.dts.freefireth", ":p4",
                "FILE_IO", ErrorReporter.SEVERITY_WARN, "FILE_IO", 1,
                "", "FileNotFoundException: /data/test.bin");
        ErrorReporter.ErrorEntry a2 = new ErrorReporter.ErrorEntry(
                t3, t3, "2026-11-30 01:15:00.000", ":p9", "com.dts.freefireth", ":p9",
                "STACK_OVERFLOW", ErrorReporter.SEVERITY_ERROR, "HOOK_AUDIT", 2,
                "thread=RenderThread(22)", "java.lang.StackOverflowError at foo@ff99aa pid=205 thread=RenderThread");

        assertEquals(ErrorReporter.computeDedupKey(a1), ErrorReporter.computeDedupKey(a2));
        List<ErrorReporter.ErrorEntry> merged = ErrorReporter.deduplicateAndMerge(
                java.util.Arrays.asList(a1, b1, a2));
        assertEquals(2, merged.size());
        ErrorReporter.ErrorEntry mergedA = merged.get(0); // Sorted newest first (t3 > t2)
        assertEquals("STACK_OVERFLOW", mergedA.code);
        assertEquals(3, mergedA.repeatCount);
        assertEquals(t1, mergedA.timestampMs);
        assertEquals(t3, mergedA.lastTimestampMs);
        assertTrue(mergedA.diagnostics.contains("alsoProc=:p9"));

        assertTrue(ErrorReporter.normalizeBodySignature("obj@deadbeef pid=999 heap=10/20MB #42")
                .equals(ErrorReporter.normalizeBodySignature("obj@1234abcd pid=111 heap=99/99MB #7")));
        assertEquals("", ErrorReporter.getStoreStamp(null));
        ErrorReporter.ErrorSummary nullSummary = ErrorReporter.readSummary(null);
        assertEquals(0, nullSummary.total);
        assertEquals(0, nullSummary.critical);
        ErrorReporter.recordAsyncDetailedError(
                null, ErrorReporter.SEVERITY_WARN, "RUNTIME", "ASYNC_TEST", "com.app", 0, "msg", null, null);

        // 2. Compact stack formatting handles deep >150 frame traces cleanly without unbounded output
        StackOverflowError deepErr = new StackOverflowError("recursive boom");
        StackTraceElement[] deepFrames = new StackTraceElement[180];
        for (int i = 0; i < deepFrames.length; i++) {
            deepFrames[i] = new StackTraceElement(
                    "com.example.clonespace.perm.VirtualPermissionManager",
                    "checkHostSelfPermissionRaw",
                    "VirtualPermissionManager.java",
                    214 + (i % 5));
        }
        deepErr.setStackTrace(deepFrames);
        String compacted = SandboxLog.formatThrowableChain(deepErr);
        assertTrue(compacted.contains("Cause #0: java.lang.StackOverflowError"));
        assertTrue(compacted.contains("repeated/deep frames compacted"));
        assertTrue(compacted.length() < 20_000);

        // 3. Call anomaly & permission re-entrancy guards are null-safe in JVM unit tests
        com.example.clonespace.log.SecurityMonitor.onCallAnomaly(
                null, "BINDER_IPC", "IPC_CALL", "IActivityManager.startActivity", "fallback", null);
        assertNotNull(com.example.clonespace.log.SecurityMonitor.extractCloneCallerOrigin());
        assertFalse(VirtualPermissionManager.isCheckingClonePermission());
        assertNull(VirtualPermissionManager.unwrapHostContext(null));
        VirtualPermissionManager.clearPermissionCache();
        assertNull(ActivityManagerHook.checkRawPermissionOrNull("android.permission.INTERNET", 1, 1));
        assertNull(PackageManagerHook.checkRawPermissionOrNull("android.permission.INTERNET", "com.host"));
    }

    @Test
    public void providerFallbackJobSuppressionNoiseFilterAndImportHelpersWork() throws Exception {
        // 1. ProviderInfo fallback sanitization guarantees non-null applicationInfo
        android.content.pm.ProviderInfo pi = new android.content.pm.ProviderInfo();
        android.content.pm.ApplicationInfo hostApp = new android.content.pm.ApplicationInfo();
        hostApp.packageName = "com.aistudio.clonespace.vbxkrm";
        hostApp.uid = 10345;
        ActivityManagerHook.sanitizeFallbackProviderInfo(pi, "com.google.settings", hostApp.packageName, hostApp);
        assertNotNull(pi.applicationInfo);
        assertEquals("com.google.settings", pi.authority);
        assertEquals(hostApp.packageName, pi.packageName);
        assertEquals(hostApp.packageName, pi.applicationInfo.packageName);
        assertEquals(10345, pi.applicationInfo.uid);
        assertTrue(pi.exported);
        assertTrue(pi.enabled);

        // 2. JobScheduler expected isolation anomaly suppression
        assertTrue(SystemServiceBinderHook.shouldSuppressBinderAnomaly(
                "jobscheduler", "schedule", new IllegalArgumentException("No such service")));
        assertTrue(SystemServiceBinderHook.shouldSuppressBinderAnomaly(
                "jobscheduler", "enqueue", new SecurityException("uid mismatch")));
        assertFalse(SystemServiceBinderHook.shouldSuppressBinderAnomaly(
                "notification", "enqueueNotification", new SecurityException("uid mismatch")));
        assertFalse(SystemServiceBinderHook.shouldSuppressBinderAnomaly(
                "jobscheduler", "schedule", new RuntimeException("other")));

        // 3. MIUI MiuiMultiWindowUtils JSONException & ART JIT primary.prof noise filtering
        assertTrue(ErrorReporter.shouldIgnoreError(
                "SYSTEM_ERR",
                "org.json.JSONException: No value for curtana at android.util.MiuiMultiWindowUtils.isForceResizeable",
                null));
        assertTrue(ErrorReporter.shouldIgnoreError(
                "NATIVE_IO",
                "Native open failed errno=13 path=/data/misc/profiles/cur/0/com.dts.freefireth/primary.prof",
                null));
        assertFalse(ErrorReporter.shouldIgnoreError(
                "CLONE_CRASH",
                "java.lang.NullPointerException: Attempt to invoke virtual method",
                null));

        // 4. ApkImporter readable path / split fallbacks and AbiDetector pure-native APK support
        File tmpDir = java.nio.file.Files.createTempDirectory("cs_unit_import").toFile();
        try {
            File publicBase = new File(tmpDir, "public_base.apk");
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                    new java.io.FileOutputStream(publicBase))) {
                zos.putNextEntry(new java.util.zip.ZipEntry("lib/arm64-v8a/libnativeonly.so"));
                zos.write(new byte[]{0x7f, 'E', 'L', 'F', 1, 2, 3, 4});
                zos.closeEntry();
            }
            File missingPrivate = new File(tmpDir, "missing_private.apk");
            assertEquals(publicBase.getAbsolutePath(),
                    ApkImporter.resolveReadablePath(missingPrivate.getAbsolutePath(), publicBase.getAbsolutePath()));

            List<String> resolvedSplits = ApkImporter.resolveReadableSplits(
                    new String[]{missingPrivate.getAbsolutePath()},
                    new String[]{publicBase.getAbsolutePath()});
            assertEquals(1, resolvedSplits.size());
            assertEquals(publicBase.getAbsolutePath(), resolvedSplits.get(0));

            File emptyApk = new File(tmpDir, "empty.apk");
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                    new java.io.FileOutputStream(emptyApk))) {
                zos.putNextEntry(new java.util.zip.ZipEntry("AndroidManifest.xml"));
                zos.write(new byte[]{1, 2, 3, 4});
                zos.closeEntry();
            }
            AbiDetector.AbiCheckResult emptyRes = AbiDetector.inspectApks(
                    Collections.singletonList(emptyApk.getAbsolutePath()));
            assertFalse(emptyRes.compatible);
            assertNotNull(emptyRes.errorReason);
            assertTrue(emptyRes.errorReason.contains("No DEX bytecode or native libraries found"));

            AbiDetector.AbiCheckResult abiRes = AbiDetector.inspectApks(
                    Collections.singletonList(publicBase.getAbsolutePath()));
            assertTrue(abiRes.hasNativeLibs);
            assertFalse(abiRes.hasDex);
            assertTrue(abiRes.errorReason == null || !abiRes.errorReason.contains("No DEX bytecode"));
        } finally {
            VirtualAppRepository.deleteRecursively(tmpDir);
        }
    }

    @Test
    public void regressionFixesForPrefsStorageGmsAndExtrasWork() throws Exception {
        // 1. VirtualSharedPreferences XML-illegal characters (U+0000, control chars, lone surrogates)
        String normal = "hello_clonespace";
        assertFalse(com.example.clonespace.engine.VirtualSharedPreferences.needsXmlBase64Encoding(normal));
        String withNul = "brave\u0000cookie\u0001\t\n\uFFFF";
        assertTrue(com.example.clonespace.engine.VirtualSharedPreferences.needsXmlBase64Encoding(withNul));
        String encoded = com.example.clonespace.engine.VirtualSharedPreferences.encodeXmlSafeValue(withNul);
        assertFalse(com.example.clonespace.engine.VirtualSharedPreferences.needsXmlBase64Encoding(encoded));
        assertEquals(withNul,
                com.example.clonespace.engine.VirtualSharedPreferences.decodeXmlSafeValue(encoded, "base64"));
        assertEquals(normal,
                com.example.clonespace.engine.VirtualSharedPreferences.decodeXmlSafeValue(normal, null));

        // 2. VirtualAppInfo isolated storage default & StubRouter null-safe extra stripping
        VirtualAppInfo fresh = new VirtualAppInfo();
        fresh.cloneId = "com.test_u0";
        fresh.packageName = "com.test";
        fresh.appName = "Test";
        fresh.baseApkPath = "/tmp/base.apk";
        assertFalse(fresh.sharedStorage);
        assertNull(StubRouter.stripInternalStubExtras(null));

        // 3. Realistic sandbox folder hierarchy + NativeEngine Garena & sdcard redirects
        File sandboxTmp = java.nio.file.Files.createTempDirectory("cs_unit_sandbox").toFile();
        try {
            File dataDir = new File(sandboxTmp, "data");
            VirtualAppRepository.ensureSandboxSubdirs(dataDir, "com.dts.freefireth");
            assertTrue(new File(dataDir, "app_webview").isDirectory());
            assertTrue(new File(dataDir, "sdcard/Android/data/com.dts.freefireth/files").isDirectory());
            assertTrue(new File(dataDir, "sdcard/Android/obb/com.dts.freefireth").isDirectory());
            assertTrue(new File(dataDir, "sdcard/Download").isDirectory());
            assertTrue(new File(dataDir, "sdcard/DCIM/Camera").isDirectory());
            assertTrue(new File(dataDir, "sdcard/com.garena.msdk").isDirectory());

            VirtualAppInfo ff = new VirtualAppInfo();
            ff.packageName = "com.dts.freefireth";
            ff.dataDir = dataDir.getAbsolutePath();
            ff.obbDir = new File(sandboxTmp, "obb").getAbsolutePath();
            ff.sharedStorage = false;
            List<NativeEngine.RedirectRule> rules = NativeEngine.buildRedirectRules(null, ff, null, null);
            assertEquals(
                    new File(dataDir, "sdcard/com.garena.msdk/guest100067.dat").getAbsolutePath(),
                    NativeEngine.relocatePath("/storage/emulated/0/com.garena.msdk/guest100067.dat", rules));
            assertEquals(
                    new File(dataDir, "sdcard/Download/patch.zip").getAbsolutePath(),
                    NativeEngine.relocatePath("/sdcard/Download/patch.zip", rules));
        } finally {
            VirtualAppRepository.deleteRecursively(sandboxTmp);
        }

        // 4. GMS signature rejection messages + ContentService authority rewrite
        assertTrue(GmsBinderProxy.isPackageVerificationErrorMessage("SecurityException: Caller isn't signed with recognized keys!"));
        assertTrue(GmsBinderProxy.isPackageVerificationErrorMessage("GoogleCertificatesRslt: not allowed"));
        assertTrue(GmsBinderProxy.isPackageVerificationSecurityException(
                new SecurityException("Caller isn't signed with recognized keys!")));
        assertEquals(
                "com.aistudio.clonespace.vbxkrm.virtual.provider.p0",
                ContentServiceHook.rewriteVirtualAuthorityIfNeeded(
                        "com.example.clone.provider",
                        Collections.singletonMap("com.example.clone.provider", Boolean.TRUE),
                        "com.aistudio.clonespace.vbxkrm.virtual.provider.p0"));
        assertEquals(
                "media",
                ContentServiceHook.rewriteVirtualAuthorityIfNeeded(
                        "media",
                        Collections.singletonMap("com.example.clone.provider", Boolean.TRUE),
                        "com.aistudio.clonespace.vbxkrm.virtual.provider.p0"));

        // 5. Garena OAuth web completion URL detection
        assertTrue(VirtualBrowserActivity.isOAuthCompletionUrl("https://auth.garena.com/oauth/callback?code=abc123"));
        assertFalse(VirtualBrowserActivity.isOAuthCompletionUrl("https://auth.garena.com/oauth/authorize?code=abc123"));
    }

    @Test
    public void securityMonitorCrashGuardBridgeAvoidsLoopsAndRewrapsSdkHandlers() {
        Thread.UncaughtExceptionHandler originalDefault = Thread.getDefaultUncaughtExceptionHandler();
        try {
            com.example.clonespace.log.SecurityMonitor.resetCrashHandlerGuardForTest(null);
            final int[] primaryCalls = {0};
            final int[] sdkCalls = {0};

            Thread.UncaughtExceptionHandler primary = (t, e) -> primaryCalls[0]++;
            Thread.setDefaultUncaughtExceptionHandler(primary);
            com.example.clonespace.log.SecurityMonitor.ensureCrashHandlerGuard();
            assertTrue(Thread.getDefaultUncaughtExceptionHandler()
                    instanceof com.example.clonespace.log.SecurityMonitor.CrashGuardBridge);

            // Simulate third-party SDK (e.g. G6.I) wrapping current handler and delegating back to it
            final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
            Thread.UncaughtExceptionHandler sdkHandler = (t, e) -> {
                sdkCalls[0]++;
                if (previous != null) {
                    previous.uncaughtException(t, e);
                }
            };
            Thread.setDefaultUncaughtExceptionHandler(sdkHandler);

            com.example.clonespace.log.SecurityMonitor.ensureCrashHandlerGuard();
            Thread.UncaughtExceptionHandler active = Thread.getDefaultUncaughtExceptionHandler();
            assertTrue(active instanceof com.example.clonespace.log.SecurityMonitor.CrashGuardBridge);

            active.uncaughtException(Thread.currentThread(), new RuntimeException("test crash"));
            assertEquals(1, primaryCalls[0]);
            assertEquals(1, sdkCalls[0]);
        } finally {
            com.example.clonespace.log.SecurityMonitor.resetCrashHandlerGuardForTest(originalDefault);
        }
    }
}
