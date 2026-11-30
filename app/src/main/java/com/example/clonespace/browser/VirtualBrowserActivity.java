package com.example.clonespace.browser;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Parcelable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceResponse;

import com.example.R;
import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.engine.ParsedApkManifest;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualAppRuntime;
import com.example.clonespace.engine.hook.VirtualInstrumentation;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.log.SecurityMonitor;
import com.example.clonespace.perm.VirtualPermissionManager;
import com.example.clonespace.ui.GlassUi;

import java.util.ArrayList;
import java.util.List;

/**
 * Sandboxed OAuth/web-login browser hosted inside the clone's own :p0..:p9 process.
 * - Uses per-slot WebView data directory suffix ("p" + slot) on Android 9+.
 * - Leaves default WebView User-Agent untouched; enables JS, DOM storage, mixed content compatibility,
 *   content access, 3rd-party cookies, and cookie flushing.
 * - Captures custom schemes and VIEW+BROWSABLE HTTPS redirects back into the clone safely without
 *   wiping sibling P*Standard activities (fixing Facebook & X/Twitter OAuth infinite loading).
 */
public class VirtualBrowserActivity extends Activity {
    private static final String TAG = "VirtualBrowser";
    private static final int REQ_FILE_CHOOSER = 9101;
    private static final long LOGIN_WATCHDOG_MS = 30_000L;
    private static volatile boolean dataDirConfigured = false;

    public static final class P0 extends VirtualBrowserActivity { @Override protected int getSlot() { return 0; } }
    public static final class P1 extends VirtualBrowserActivity { @Override protected int getSlot() { return 1; } }
    public static final class P2 extends VirtualBrowserActivity { @Override protected int getSlot() { return 2; } }
    public static final class P3 extends VirtualBrowserActivity { @Override protected int getSlot() { return 3; } }
    public static final class P4 extends VirtualBrowserActivity { @Override protected int getSlot() { return 4; } }
    public static final class P5 extends VirtualBrowserActivity { @Override protected int getSlot() { return 5; } }
    public static final class P6 extends VirtualBrowserActivity { @Override protected int getSlot() { return 6; } }
    public static final class P7 extends VirtualBrowserActivity { @Override protected int getSlot() { return 7; } }
    public static final class P8 extends VirtualBrowserActivity { @Override protected int getSlot() { return 8; } }
    public static final class P9 extends VirtualBrowserActivity { @Override protected int getSlot() { return 9; } }

    protected int getSlot() {
        return 0;
    }

    public static void ensureWebViewDataDirSuffix(int slot) {
        if (dataDirConfigured) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && slot >= 0) {
            try {
                WebView.setDataDirectorySuffix("p" + slot);
                dataDirConfigured = true;
            } catch (Throwable t) {
                SandboxLog.w(TAG, "setDataDirectorySuffix skipped: " + t.getMessage());
            }
        }
    }

    private String cloneId;
    private String clonePkg = "";
    private int slot;
    private VirtualAppInfo appInfo;
    private ParsedApkManifest parsedManifest;

    private FrameLayout webContainer;
    private WebView mainWebView;
    private WebView popupWebView;
    private ProgressBar loadingProgressBar;
    private TextView addressPill;
    private TextView warningBanner;
    private ValueCallback<Uri[]> filePathCallback;
    private boolean redirectHandled = false;

    private final Handler watchdogHandler = new Handler(Looper.getMainLooper());
    private volatile boolean isPageLoading = false;
    private volatile String currentLoadingUrl = "";
    private volatile String lastRedirectUrl = "";
    private final Runnable loginTimeoutWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!isPageLoading || redirectHandled || isFinishing() || isDestroyed()) {
                return;
            }
            String activeUrl = currentLoadingUrl;
            try {
                WebView activeWv = popupWebView != null ? popupWebView : mainWebView;
                if (activeWv != null && !TextUtils.isEmpty(activeWv.getUrl())) {
                    activeUrl = activeWv.getUrl();
                }
            } catch (Throwable ignored) {
            }
            SandboxLog.diagFailure(
                    "LOGIN_TIMEOUT",
                    "VirtualBrowser.watchdog",
                    "30s watchdog triggered clone=" + clonePkg
                            + " slot=:p" + slot
                            + " currentUrl=" + activeUrl
                            + " lastRedirect=" + lastRedirectUrl,
                    null);
        }
    };

    private void armWatchdog(String url) {
        if (url != null && !url.isEmpty()) {
            if (isPageLoading && !url.equals(currentLoadingUrl)) {
                lastRedirectUrl = url;
            }
            currentLoadingUrl = url;
        }
        isPageLoading = true;
        watchdogHandler.removeCallbacks(loginTimeoutWatchdog);
        watchdogHandler.postDelayed(loginTimeoutWatchdog, LOGIN_WATCHDOG_MS);
    }

    private void disarmWatchdog() {
        isPageLoading = false;
        watchdogHandler.removeCallbacks(loginTimeoutWatchdog);
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        VirtualAppRuntime.bindLoadedApkResources(newBase, false);
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    public android.content.res.Resources getResources() {
        return VirtualAppRuntime.getHostResourcesOrFallback(super.getResources());
    }

    @Override
    public android.content.res.AssetManager getAssets() {
        return VirtualAppRuntime.getHostAssetsOrFallback(super.getAssets());
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        slot = getSlot();
        ensureWebViewDataDirSuffix(slot);
        super.onCreate(savedInstanceState);
        VirtualInstrumentation.registerAuxiliaryActivity(this);
        CompatUtils.enableEdgeToEdge(this);

        Intent intent = getIntent();
        cloneId = intent != null ? intent.getStringExtra(StubRouter.EXTRA_CLONE_ID) : null;
        clonePkg = intent != null ? intent.getStringExtra(StubRouter.EXTRA_CLONE_PKG) : "";
        String startUrl = intent != null ? intent.getStringExtra(StubRouter.EXTRA_BROWSER_URL) : null;
        if (startUrl == null && intent != null && intent.getData() != null) {
            startUrl = intent.getData().toString();
        }
        if (TextUtils.isEmpty(startUrl)) {
            SandboxLog.w(TAG, "B3 browser opened without start URL; finishing");
            finish();
            return;
        }

        VirtualAppRuntime runtime = VirtualAppRuntime.getActive();
        if (runtime != null) {
            appInfo = runtime.getAppInfo();
            parsedManifest = runtime.getParsedManifest();
        } else if (!TextUtils.isEmpty(cloneId)) {
            appInfo = VirtualAppRepository.getInstance(this).getCloneById(cloneId);
            if (appInfo != null) {
                parsedManifest = ParsedApkManifest.parse(this, appInfo.baseApkPath, appInfo.splitApkPaths, appInfo);
            }
        }
        if (appInfo != null) {
            clonePkg = appInfo.packageName != null ? appInfo.packageName : clonePkg;
            slot = appInfo.processSlot;
        }

        buildUi(startUrl);
        SandboxLog.i(TAG, "Opened VirtualBrowser clone=" + clonePkg + " slot=:p" + slot + " initialUrl=" + startUrl);
        if (!maybeCaptureRedirect(startUrl, "initial")) {
            armWatchdog(startUrl);
            mainWebView.loadUrl(startUrl);
        }
    }

    private void buildUi(String initialUrl) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(GlassUi.createBackgroundGradient());
        CompatUtils.applySafeInsetsPadding(root, 0, 0, 0, 0);

        // Minimal glass top bar: Back + Address Pill + Close
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        int hPad = GlassUi.dp(this, 12);
        int vPad = GlassUi.dp(this, 8);
        topBar.setPadding(hPad, vPad, hPad, vPad);

        ImageView backBtn = new ImageView(this);
        backBtn.setImageDrawable(GlassUi.createBackIcon(this, 18, GlassUi.COLOR_WHITE));
        backBtn.setScaleType(ImageView.ScaleType.CENTER);
        backBtn.setBackground(GlassUi.createGlassCircle(this));
        backBtn.setContentDescription(getString(R.string.action_back));
        GlassUi.applyPressAnimation(backBtn);
        backBtn.setOnClickListener(v -> handleBackAction());
        topBar.addView(backBtn, new LinearLayout.LayoutParams(GlassUi.dp(this, 40), GlassUi.dp(this, 40)));

        addressPill = new TextView(this);
        addressPill.setText(formatDisplayUrl(initialUrl));
        addressPill.setTextColor(GlassUi.COLOR_WHITE);
        addressPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        addressPill.setTypeface(GlassUi.fontMedium());
        addressPill.setSingleLine(true);
        addressPill.setEllipsize(TextUtils.TruncateAt.END);
        addressPill.setGravity(Gravity.CENTER_VERTICAL);
        addressPill.setBackground(GlassUi.createGlassSurface(this, 20));
        addressPill.setPadding(GlassUi.dp(this, 14), 0, GlassUi.dp(this, 14), 0);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 40), 1f);
        pillLp.leftMargin = GlassUi.dp(this, 8);
        pillLp.rightMargin = GlassUi.dp(this, 8);
        topBar.addView(addressPill, pillLp);

        TextView closeBtn = new TextView(this);
        closeBtn.setText(R.string.action_close);
        closeBtn.setTextColor(GlassUi.COLOR_WHITE);
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        closeBtn.setTypeface(GlassUi.fontMedium());
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackground(GlassUi.createGlassSurface(this, 20));
        closeBtn.setPadding(GlassUi.dp(this, 14), 0, GlassUi.dp(this, 14), 0);
        GlassUi.applyPressAnimation(closeBtn);
        closeBtn.setOnClickListener(v -> finish());
        topBar.addView(closeBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 40)));

        root.addView(topBar);

        loadingProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loadingProgressBar.setMax(100);
        ClipDrawable progressFill = new ClipDrawable(new ColorDrawable(GlassUi.COLOR_ACCENT_BLUE), Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new android.graphics.drawable.Drawable[]{
                new ColorDrawable(0x14FFFFFF),
                progressFill
        });
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        loadingProgressBar.setProgressDrawable(layers);
        loadingProgressBar.setVisibility(View.GONE);
        root.addView(loadingProgressBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 2)));

        warningBanner = new TextView(this);
        warningBanner.setVisibility(View.GONE);
        warningBanner.setBackgroundColor(0xD93B1A22);
        warningBanner.setTextColor(Color.WHITE);
        warningBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        warningBanner.setTypeface(GlassUi.fontMedium());
        warningBanner.setPadding(GlassUi.dp(this, 14), GlassUi.dp(this, 8), GlassUi.dp(this, 14), GlassUi.dp(this, 8));
        root.addView(warningBanner, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        webContainer = new FrameLayout(this);
        mainWebView = createConfiguredWebView(false);
        webContainer.addView(mainWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(webContainer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView createConfiguredWebView(boolean isPopup) {
        WebView wv = new WebView(this);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowContentAccess(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        ws.setJavaScriptCanOpenWindowsAutomatically(true);
        ws.setSupportMultipleWindows(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        // User-Agent deliberately left as the system WebView default (no spoofing).

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(wv, true);

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                if (uri == null) return false;
                String url = uri.toString();
                lastRedirectUrl = url;
                SandboxLog.i(TAG, "URL intercepted (shouldOverrideUrlLoading) clone=" + clonePkg
                        + " slot=:p" + slot + " isRedirect=" + request.isRedirect() + " url=" + url);
                return maybeCaptureRedirect(url, "shouldOverrideUrlLoading");
            }

            @SuppressWarnings("deprecation")
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url == null) return false;
                lastRedirectUrl = url;
                SandboxLog.i(TAG, "URL intercepted (shouldOverrideUrlLoadingLegacy) clone=" + clonePkg
                        + " slot=:p" + slot + " url=" + url);
                return maybeCaptureRedirect(url, "shouldOverrideLegacy");
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                super.onPageStarted(view, url, favicon);
                if (url != null) {
                    SandboxLog.i(TAG, "URL loading started clone=" + clonePkg + " slot=:p" + slot + " url=" + url);
                    if (maybeCaptureRedirect(url, "onPageStarted")) {
                        return;
                    }
                    armWatchdog(url);
                    if (addressPill != null) {
                        addressPill.setText(formatDisplayUrl(url));
                    }
                    checkGoogleDisallowedUa(url);
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                disarmWatchdog();
                if (loadingProgressBar != null) {
                    loadingProgressBar.setVisibility(View.GONE);
                }
                try {
                    CookieManager.getInstance().flush();
                } catch (Throwable ignored) {
                }
                SandboxLog.i(TAG, "URL loading finished clone=" + clonePkg + " slot=:p" + slot + " url=" + url);
                if (url != null && url.contains("accounts.google.com")) {
                    view.evaluateJavascript(
                            "(function(){return document.body ? document.body.innerText : '';})()",
                            value -> {
                                if (value != null && value.toLowerCase().contains("disallowed_useragent")) {
                                    showSingleLineWarning(getString(R.string.browser_google_disallowed_ua));
                                    SandboxLog.w(TAG, "accounts.google.com disallowed_useragent clone=" + clonePkg + " slot=:p" + slot);
                                }
                            });
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (request == null || request.isForMainFrame()) {
                    disarmWatchdog();
                    String errUrl = (request != null && request.getUrl() != null) ? request.getUrl().toString() : currentLoadingUrl;
                    String desc = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && error != null)
                            ? error.getDescription() + " (" + error.getErrorCode() + ")"
                            : "WebResourceError";
                    SandboxLog.w(TAG, "Main frame load error clone=" + clonePkg + " url=" + errUrl + " err=" + desc);
                    SecurityMonitor.onWebViewAnomaly(
                            VirtualBrowserActivity.this, clonePkg, slot, "WEBVIEW_LOAD_ERROR", errUrl, desc);
                }
            }

            @Override
            public void onReceivedHttpError(
                    WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
                super.onReceivedHttpError(view, request, errorResponse);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        && (request == null || request.isForMainFrame())
                        && errorResponse != null
                        && errorResponse.getStatusCode() >= 400) {
                    String errUrl = (request != null && request.getUrl() != null) ? request.getUrl().toString() : currentLoadingUrl;
                    String detail = "HTTP " + errorResponse.getStatusCode() + " " + errorResponse.getReasonPhrase();
                    SecurityMonitor.onWebViewAnomaly(
                            VirtualBrowserActivity.this, clonePkg, slot,
                            "WEBVIEW_HTTP_" + errorResponse.getStatusCode(), errUrl, detail);
                }
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                disarmWatchdog();
                if (handler != null) {
                    handler.cancel();
                }
                showSingleLineWarning(getString(R.string.browser_ssl_blocked));
                String sslUrl = error != null ? error.getUrl() : "";
                SandboxLog.w(TAG, "SSL error canceled clone=" + clonePkg + " slot=:p" + slot + " url=" + sslUrl);
                SecurityMonitor.onWebViewAnomaly(
                        VirtualBrowserActivity.this, clonePkg, slot,
                        "WEBVIEW_SSL", sslUrl,
                        "SSL primaryError=" + (error != null ? error.getPrimaryError() : -1));
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    disarmWatchdog();
                    boolean didCrash = detail != null && detail.didCrash();
                    SandboxLog.w(TAG, "WebView render process gone didCrash=" + didCrash + " clone=" + clonePkg);
                    SecurityMonitor.onWebViewAnomaly(
                            VirtualBrowserActivity.this, clonePkg, slot,
                            "WEBVIEW_RENDER_GONE", currentLoadingUrl, "didCrash=" + didCrash);
                    if (view == popupWebView) {
                        closePopupWebView();
                        return true;
                    }
                    if (view != null && webContainer != null) {
                        webContainer.removeView(view);
                        try {
                            view.destroy();
                        } catch (Throwable ignored) {
                        }
                        if (view == mainWebView) {
                            mainWebView = null;
                        }
                    }
                    return true;
                }
                return super.onRenderProcessGone(view, detail);
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                super.onProgressChanged(view, newProgress);
                if (loadingProgressBar != null) {
                    if (newProgress >= 100) {
                        loadingProgressBar.setVisibility(View.GONE);
                    } else {
                        loadingProgressBar.setVisibility(View.VISIBLE);
                        loadingProgressBar.setProgress(newProgress);
                    }
                }
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                if (resultMsg == null || !(resultMsg.obj instanceof WebView.WebViewTransport)) {
                    return false;
                }
                closePopupWebView();
                popupWebView = createConfiguredWebView(true);
                webContainer.addView(popupWebView, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(popupWebView);
                resultMsg.sendToTarget();
                return true;
            }

            @Override
            public void onCloseWindow(WebView window) {
                if (window == popupWebView) {
                    closePopupWebView();
                }
            }

            @Override
            public boolean onShowFileChooser(
                    WebView webView,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams fileChooserParams) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                Intent chooser = fileChooserParams != null
                        ? fileChooserParams.createIntent()
                        : new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
                chooser = VirtualPermissionManager.stripNewTaskFlagsForResult(
                        VirtualPermissionManager.sanitizePickerIntent(chooser));
                try {
                    startActivityForResult(chooser, REQ_FILE_CHOOSER);
                    return true;
                } catch (ActivityNotFoundException | SecurityException firstErr) {
                    try {
                        Intent stripped = new Intent(chooser);
                        stripped.setComponent(null);
                        stripped.setPackage(null);
                        if (Intent.ACTION_CHOOSER.equals(stripped.getAction())) {
                            Parcelable inner = stripped.getParcelableExtra(Intent.EXTRA_INTENT);
                            if (inner instanceof Intent) {
                                stripped = VirtualPermissionManager.stripNewTaskFlagsForResult(
                                        VirtualPermissionManager.sanitizePickerIntent((Intent) inner));
                                if (stripped != null) {
                                    stripped.setComponent(null);
                                    stripped.setPackage(null);
                                }
                            }
                        }
                        if (stripped != null) {
                            startActivityForResult(stripped, REQ_FILE_CHOOSER);
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                    filePathCallback = null;
                    return false;
                } catch (Throwable t) {
                    filePathCallback = null;
                    return false;
                }
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                if (request == null) return;
                List<String> needed = new ArrayList<>();
                for (String res : request.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) {
                        needed.add(Manifest.permission.CAMERA);
                    } else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) {
                        needed.add(Manifest.permission.RECORD_AUDIO);
                    }
                }
                if (needed.isEmpty()) {
                    request.deny();
                    return;
                }
                VirtualPermissionManager.requestPermissionsForBrowser(
                        VirtualBrowserActivity.this,
                        cloneId,
                        needed.toArray(new String[0]),
                        granted -> {
                            if (granted) {
                                request.grant(request.getResources());
                            } else {
                                request.deny();
                            }
                        });
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (callback == null) return;
                VirtualPermissionManager.requestPermissionsForBrowser(
                        VirtualBrowserActivity.this,
                        cloneId,
                        new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION},
                        granted -> callback.invoke(origin, granted, false));
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                if (consoleMessage != null
                        && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    SecurityMonitor.onWebViewAnomaly(
                            VirtualBrowserActivity.this,
                            clonePkg,
                            slot,
                            "WEBVIEW_CONSOLE_ERROR",
                            consoleMessage.sourceId() + ":" + consoleMessage.lineNumber(),
                            consoleMessage.message());
                }
                return super.onConsoleMessage(consoleMessage);
            }
        });

        return wv;
    }

    private void checkGoogleDisallowedUa(String url) {
        if (url.contains("accounts.google.com") && url.toLowerCase().contains("disallowed_useragent")) {
            showSingleLineWarning(getString(R.string.browser_google_disallowed_ua));
            SandboxLog.w(TAG, "accounts.google.com disallowed_useragent clone=" + clonePkg + " slot=:p" + slot);
        }
    }

    private void showSingleLineWarning(String text) {
        runOnUiThread(() -> {
            if (warningBanner != null) {
                warningBanner.setText(text);
                warningBanner.setSingleLine(true);
                warningBanner.setEllipsize(TextUtils.TruncateAt.END);
                warningBanner.setVisibility(View.VISIBLE);
            }
        });
    }

    private String findFallbackOAuthActivity() {
        if (parsedManifest == null) return null;
        String[] candidates = {
                "com.facebook.CustomTabActivity",
                "com.facebook.CustomTabMainActivity",
                "com.twitter.sdk.android.core.identity.OAuthActivity",
                "com.twitter.sdk.android.core.identity.TwitterAuthActivity"
        };
        for (String c : candidates) {
            if (parsedManifest.activityMap.containsKey(c)
                    && VirtualInstrumentation.findLiveActivityForVirtualClass(c) != null) {
                return c;
            }
        }
        for (String name : parsedManifest.activityMap.keySet()) {
            if (name != null && (name.endsWith("CustomTabActivity")
                    || name.endsWith("CustomTabMainActivity")
                    || name.endsWith("TwitterAuthActivity")
                    || name.endsWith("OAuthActivity"))) {
                return name;
            }
        }
        return null;
    }

    private boolean maybeCaptureRedirect(String rawUrl, String stage) {
        if (redirectHandled || TextUtils.isEmpty(rawUrl)) return false;
        Uri uri;
        try {
            uri = Uri.parse(rawUrl);
        } catch (Throwable t) {
            return false;
        }
        String scheme = uri.getScheme();
        if (TextUtils.isEmpty(scheme)) return false;
        String lowerScheme = scheme.toLowerCase(java.util.Locale.US);
        if ("about".equals(lowerScheme) || "javascript".equals(lowerScheme)
                || "data".equals(lowerScheme) || "blob".equals(lowerScheme)) {
            return false;
        }

        // Unwrap Chrome intent:// URLs without bouncing non-callback app promos into game Activity
        if ("intent".equals(lowerScheme)) {
            try {
                Intent parsedIntent = Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME);
                String targetPkg = parsedIntent.getPackage();
                String fallback = parsedIntent.getStringExtra("browser_fallback_url");
                Uri parsedData = parsedIntent.getData();
                boolean cloneIsTarget = appInfo != null && appInfo.packageName != null
                        && appInfo.packageName.equals(targetPkg);
                boolean manifestHandlesData = parsedData != null && parsedManifest != null
                        && parsedManifest.resolveBrowsableActivityForUrl(parsedData) != null;
                if (parsedData != null && (cloneIsTarget || manifestHandlesData
                        || hasOAuthCallbackParams(parsedData.toString()))) {
                    uri = parsedData;
                    scheme = uri.getScheme();
                    lowerScheme = scheme != null ? scheme.toLowerCase(java.util.Locale.US) : "";
                    rawUrl = uri.toString();
                    lastRedirectUrl = rawUrl;
                    SandboxLog.i(TAG, "Unwrapped intent:// callback URL stage=" + stage
                            + " clone=" + clonePkg + " data=" + uri);
                } else if (!TextUtils.isEmpty(fallback)) {
                    WebView activeWv = popupWebView != null ? popupWebView : mainWebView;
                    if (activeWv != null) {
                        SandboxLog.i(TAG, "Using browser_fallback_url clone=" + clonePkg + " fallback=" + fallback);
                        armWatchdog(fallback);
                        activeWv.loadUrl(fallback);
                        return true;
                    }
                } else if (parsedData != null && !isExternalAppLaunchScheme(parsedData.getScheme())) {
                    uri = parsedData;
                    scheme = uri.getScheme();
                    lowerScheme = scheme != null ? scheme.toLowerCase(java.util.Locale.US) : "";
                    rawUrl = uri.toString();
                    lastRedirectUrl = rawUrl;
                    SandboxLog.i(TAG, "Unwrapped intent:// URL stage=" + stage + " clone=" + clonePkg + " data=" + uri);
                } else {
                    SandboxLog.w(TAG, "Ignored non-callback intent:// URL stage=" + stage + " url=" + rawUrl);
                    return true;
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Failed parsing intent:// URI url=" + rawUrl + " err=" + t.getMessage());
                return true;
            }
        }

        boolean isHttp = "http".equals(lowerScheme) || "https".equals(lowerScheme);
        boolean isOAuthSuccessHttp = isHttp && isOAuthCompletionUrl(rawUrl);
        String matchedActivity = parsedManifest != null ? parsedManifest.resolveBrowsableActivityForUrl(uri) : null;

        if (isHttp && matchedActivity == null && !isOAuthSuccessHttp) {
            return false;
        }
        if (isOAuthSuccessHttp && matchedActivity == null) {
            matchedActivity = findFallbackOAuthActivity();
            if (matchedActivity == null && appInfo != null && !TextUtils.isEmpty(appInfo.launchActivity)) {
                matchedActivity = appInfo.launchActivity;
            }
        }

        if (matchedActivity == null && !isHttp && parsedManifest != null) {
            Intent viewProbe = new Intent(Intent.ACTION_VIEW, uri);
            matchedActivity = parsedManifest.resolveActivityForIntent(viewProbe);
        }

        boolean hasCallbackParams = hasOAuthCallbackParams(rawUrl);
        if (matchedActivity == null && !isHttp && hasCallbackParams) {
            matchedActivity = findFallbackOAuthActivity();
            if (matchedActivity == null && appInfo != null && !TextUtils.isEmpty(appInfo.launchActivity)) {
                matchedActivity = appInfo.launchActivity;
            }
        }

        if (matchedActivity == null && !isHttp) {
            SandboxLog.w(TAG, "Ignored non-callback custom scheme stage=" + stage + " url=" + rawUrl);
            return true;
        }

        if (matchedActivity == null || appInfo == null) {
            return !isHttp;
        }

        redirectHandled = true;
        disarmWatchdog();
        lastRedirectUrl = rawUrl;

        Intent callbackIntent = new Intent(Intent.ACTION_VIEW, uri);
        callbackIntent.addCategory(Intent.CATEGORY_BROWSABLE);
        callbackIntent.addCategory(Intent.CATEGORY_DEFAULT);
        callbackIntent.setComponent(new ComponentName(appInfo.packageName, matchedActivity));

        Intent resultPayload = new Intent();
        resultPayload.setData(uri);
        resultPayload.putExtra("CustomTabMainActivity.extra_url", rawUrl);
        resultPayload.putExtra("url", rawUrl);
        setResult(Activity.RESULT_OK, resultPayload);

        boolean launchedForResult = getCallingActivity() != null;
        if (launchedForResult) {
            SandboxLog.i(TAG, "Returning OAuth result directly via finish() stage=" + stage
                    + " clone=" + clonePkg + " slot=:p" + slot + " uri=" + uri);
            finish();
            return true;
        }

        Activity liveAct = VirtualInstrumentation.findLiveActivityForVirtualClass(matchedActivity);
        String liveStubClass = VirtualInstrumentation.findLiveStubForVirtualClass(matchedActivity);
        if (liveAct != null && VirtualInstrumentation.deliverRedirectToLiveActivity(liveAct, callbackIntent)) {
            SandboxLog.i(TAG, "Delivered OAuth redirect directly to live Activity stage=" + stage
                    + " clone=" + clonePkg + " slot=:p" + slot
                    + " target=" + matchedActivity + " uri=" + uri);
            finish();
            return true;
        }

        ActivityInfo targetInfo = parsedManifest != null ? parsedManifest.activityMap.get(matchedActivity) : null;
        Intent stubIntent = StubRouter.wrapActivityIntent(this, appInfo, callbackIntent, targetInfo, liveStubClass);
        int flags = Intent.FLAG_ACTIVITY_NEW_TASK;
        if (liveStubClass != null) {
            flags |= Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP;
        }
        stubIntent.addFlags(flags);

        String stubName = stubIntent.getComponent() != null ? stubIntent.getComponent().getClassName() : "<null>";
        SandboxLog.i(TAG, "Delivering OAuth redirect Intent stage=" + stage
                + " clone=" + clonePkg + " slot=:p" + slot
                + " target=" + matchedActivity + " stub=" + stubName
                + " live=" + (liveStubClass != null) + " url=" + rawUrl);
        try {
            startActivity(stubIntent);
            SandboxLog.i(TAG, "Redirect Intent delivery SUCCESS clone=" + clonePkg
                    + " target=" + matchedActivity + " stub=" + stubName + " uri=" + uri);
        } catch (Throwable t) {
            SandboxLog.e(TAG, "Redirect Intent delivery FAILURE clone=" + clonePkg
                    + " target=" + matchedActivity + " stub=" + stubName
                    + " reason=" + t.getClass().getSimpleName() + ": " + t.getMessage()
                    + " uri=" + uri, t);
        }
        finish();
        return true;
    }

    private void handleBackAction() {
        if (popupWebView != null) {
            if (popupWebView.canGoBack()) {
                popupWebView.goBack();
            } else {
                closePopupWebView();
            }
            return;
        }
        if (mainWebView != null && mainWebView.canGoBack()) {
            mainWebView.goBack();
        } else {
            finish();
        }
    }

    @Override
    public void onBackPressed() {
        handleBackAction();
    }

    private void closePopupWebView() {
        if (popupWebView != null) {
            webContainer.removeView(popupWebView);
            popupWebView.destroy();
            popupWebView = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER && filePathCallback != null) {
            Uri[] result = null;
            try {
                if (resultCode == RESULT_OK && data != null) {
                    VirtualPermissionManager.takePersistableUriPermissionsIfOffered(this, data, clonePkg, slot);
                }
                result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            } catch (Throwable ignored) {
            }
            filePathCallback.onReceiveValue(result);
            filePathCallback = null;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            CookieManager.getInstance().flush();
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onDestroy() {
        disarmWatchdog();
        VirtualInstrumentation.unregisterAuxiliaryActivity(this, getApplicationContext());
        closePopupWebView();
        if (mainWebView != null) {
            webContainer.removeView(mainWebView);
            mainWebView.destroy();
            mainWebView = null;
        }
        super.onDestroy();
    }

    private static boolean isExternalAppLaunchScheme(String scheme) {
        if (scheme == null) return false;
        String lower = scheme.toLowerCase(java.util.Locale.US);
        return "fb".equals(lower) || "fbauth".equals(lower) || "fbauth2".equals(lower)
                || "fb-messenger".equals(lower) || "twitter".equals(lower) || "x".equals(lower)
                || "market".equals(lower) || "mailto".equals(lower) || "tel".equals(lower)
                || "sms".equals(lower) || "smsto".equals(lower) || "geo".equals(lower);
    }

    public static boolean hasOAuthCallbackParams(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase(java.util.Locale.US);
        return lower.contains("access_token=")
                || lower.contains("code=")
                || lower.contains("oauth_verifier=")
                || lower.contains("oauth_token=")
                || lower.contains("id_token=")
                || lower.contains("session_key=")
                || lower.contains("error_code=")
                || lower.contains("error_reason=")
                || lower.contains("error=")
                || lower.contains("ticket=")
                || lower.contains("gop=")
                || lower.startsWith("fbconnect://")
                || lower.startsWith("twittersdk://");
    }

    public static boolean isOAuthCompletionUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase(java.util.Locale.US);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return false;
        }
        if (lower.contains("connect/login_success.html")) {
            return true;
        }
        boolean isFacebookHost = lower.contains("://m.facebook.com/")
                || lower.contains("://www.facebook.com/")
                || lower.contains("://facebook.com/");
        if (isFacebookHost && !lower.contains("/dialog/oauth")) {
            if (lower.contains("#access_token=") || lower.contains("?access_token=")
                    || lower.contains("&access_token=")
                    || lower.contains("?code=") || lower.contains("&code=") || lower.contains("#code=")) {
                return true;
            }
        }
        boolean isTwitterOrXHost = lower.contains("://twitter.com/")
                || lower.contains("://x.com/")
                || lower.contains("://api.twitter.com/")
                || lower.contains("://api.x.com/");
        if (isTwitterOrXHost && !lower.contains("/oauth/authenticate")
                && !lower.contains("/oauth/authorize")
                && !lower.contains("/i/oauth2/authorize")) {
            if (lower.contains("oauth_verifier=")
                    || ((lower.contains("callback") || lower.contains("oauth_callback"))
                    && (lower.contains("?code=") || lower.contains("&code=")))) {
                return true;
            }
        }
        if ((lower.contains("://oauth.vk.com/blank.html") || lower.contains("://api.vk.com/blank.html"))
                && (lower.contains("#access_token=") || lower.contains("#code=") || lower.contains("error="))) {
            return true;
        }
        boolean isGarenaHost = lower.contains(".garena.com/")
                || lower.contains("://garena.com/")
                || lower.contains(".garenanow.com/");
        if (isGarenaHost && !lower.contains("/oauth/authorize")
                && !lower.contains("/oauth/login")
                && !lower.contains("/login?")
                && hasOAuthCallbackParams(url)) {
            return true;
        }
        return false;
    }

    private static String formatDisplayUrl(String url) {
        try {
            Uri u = Uri.parse(url);
            if (u.getHost() != null) {
                return u.getHost() + (u.getPath() != null ? u.getPath() : "");
            }
        } catch (Throwable ignored) {
        }
        return url;
    }
}
