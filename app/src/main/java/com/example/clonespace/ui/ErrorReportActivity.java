package com.example.clonespace.ui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.example.R;
import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.log.ErrorReporter;
import com.example.clonespace.log.SecurityMonitor;
import com.example.clonespace.stub.CloneFileProvider;

import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unified single-page Security & Microscopic Error Center displaying all host + :p0..:p9 clone errors
 * and collapsible live system/hook diagnostics with zero-lag recycled ListView scrolling:
 * - No sub-tabs or category splits: all captured errors appear together on ONE page.
 * - Background stamp-checked file reads avoid stalling the main UI thread when opening or polling.
 * - Closing via X or Back marks seen and activates dismissal suppression so no queued error pops up behind it.
 */
public final class ErrorReportActivity extends Activity {
    private static volatile boolean showingInForeground = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CloneSpace-ErrCenter");
        t.setDaemon(true);
        return t;
    });

    private TextView headerTitleView;
    private TextView clearAllButton;
    private EditText searchInput;

    private TextView healthTitleView;
    private TextView healthSummaryView;
    private TextView healthChevronView;
    private ScrollView healthExpandedScroll;
    private TextView healthSnapshotsView;
    private TextView healthAuditView;

    private ListView listView;
    private TextView emptyView;
    private ErrorAdapter adapter;

    private TextView copyAllButton;
    private TextView exportButton;

    private List<ErrorReporter.ErrorEntry> allEntries = Collections.emptyList();
    private List<ErrorReporter.ErrorEntry> filteredEntries = Collections.emptyList();
    private final Set<String> expandedKeys = new HashSet<>();

    private boolean healthExpanded = false;
    private String searchQuery = "";
    private String lastStoreStamp = "";
    private String lastSnapStamp = "";
    private int lastSnapCount = 0;
    private String lastSnapshotsFormatted = "";
    private String lastInspectReport = "";

    private boolean receiverRegistered = false;
    private boolean dismissedExplicitly = false;
    private volatile boolean pendingScrollTop = false;
    private volatile boolean pendingForceReload = false;
    private final AtomicBoolean loadInFlight = new AtomicBoolean(false);
    private final AtomicBoolean reloadQueued = new AtomicBoolean(false);

    private final BroadcastReceiver updatesReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!isFinishing() && !isDestroyed()) {
                refreshIfChanged(false, false);
            }
        }
    };

    private final Runnable livePollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!showingInForeground || isFinishing() || isDestroyed()) return;
            refreshIfChanged(false, false);
            mainHandler.postDelayed(this, 1600L);
        }
    };

    private final Runnable resetCopyLabelRunnable = () -> {
        if (copyAllButton != null && !isFinishing() && !isDestroyed()) {
            copyAllButton.setText(R.string.action_copy_all);
        }
    };

    public static boolean isShowingInForeground() {
        return showingInForeground;
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CompatUtils.enableEdgeToEdge(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(GlassUi.createBackgroundGradient());
        CompatUtils.applySafeInsetsPadding(root, 0, 0, 0, 0);

        // Top header bar (LTR): Shield + Title on LEFT, Clear + Circular X button on RIGHT
        LinearLayout header = new LinearLayout(this);
        header.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 12), GlassUi.dp(this, 16), GlassUi.dp(this, 8));

        ImageView shieldIcon = new ImageView(this);
        shieldIcon.setImageDrawable(GlassUi.createShieldIcon(this, 22, GlassUi.COLOR_ACCENT_BLUE));
        shieldIcon.setContentDescription(null);
        LinearLayout.LayoutParams shieldLp = new LinearLayout.LayoutParams(
                GlassUi.dp(this, 24), GlassUi.dp(this, 24));
        shieldLp.rightMargin = GlassUi.dp(this, 8);
        header.addView(shieldIcon, shieldLp);

        headerTitleView = new TextView(this);
        headerTitleView.setText(R.string.security_center_title);
        headerTitleView.setTextColor(GlassUi.COLOR_WHITE);
        headerTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        headerTitleView.setTypeface(GlassUi.fontBold());
        headerTitleView.setSingleLine(true);
        headerTitleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.rightMargin = GlassUi.dp(this, 8);
        header.addView(headerTitleView, titleLp);

        clearAllButton = new TextView(this);
        clearAllButton.setText(R.string.action_clear);
        clearAllButton.setTextColor(GlassUi.COLOR_WHITE);
        clearAllButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        clearAllButton.setTypeface(GlassUi.fontMedium());
        clearAllButton.setGravity(Gravity.CENTER);
        clearAllButton.setSingleLine(true);
        clearAllButton.setEllipsize(TextUtils.TruncateAt.END);
        clearAllButton.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), 0);
        clearAllButton.setMinimumWidth(GlassUi.dp(this, 56));
        clearAllButton.setMinimumHeight(GlassUi.dp(this, 48));
        clearAllButton.setBackground(GlassUi.createSettingsPillBg(this));
        clearAllButton.setContentDescription(getString(R.string.action_clear));
        GlassUi.applyPressAnimation(clearAllButton);
        clearAllButton.setOnClickListener(v -> clearAllErrorsAsync());
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 48));
        clearLp.rightMargin = GlassUi.dp(this, 8);
        header.addView(clearAllButton, clearLp);

        ImageView closeBtn = new ImageView(this);
        closeBtn.setImageDrawable(GlassUi.createCloseIcon(this, 18, GlassUi.COLOR_WHITE));
        closeBtn.setScaleType(ImageView.ScaleType.CENTER);
        closeBtn.setBackground(GlassUi.createGlassCircle(this));
        closeBtn.setContentDescription(getString(R.string.action_close));
        GlassUi.applyPressAnimation(closeBtn);
        closeBtn.setOnClickListener(v -> markSeenAndClose());
        header.addView(closeBtn, new LinearLayout.LayoutParams(
                GlassUi.dp(this, 48), GlassUi.dp(this, 48)));

        root.addView(header);

        // Search bar filtering all captured errors instantaneously
        searchInput = new EditText(this);
        searchInput.setHint(R.string.security_search_hint);
        searchInput.setHintTextColor(GlassUi.COLOR_WHITE_MUTED);
        searchInput.setTextColor(GlassUi.COLOR_WHITE);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        searchInput.setTypeface(GlassUi.fontRegular());
        searchInput.setSingleLine(true);
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchInput.setBackground(GlassUi.createGlassSurface(this, 16, 0x1AFFFFFF));
        searchInput.setPadding(GlassUi.dp(this, 14), GlassUi.dp(this, 10), GlassUi.dp(this, 14), GlassUi.dp(this, 10));
        searchInput.setMinimumHeight(GlassUi.dp(this, 48));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                searchQuery = s != null ? s.toString().trim().toLowerCase(Locale.US) : "";
                applyFilterAndNotify();
            }
        });
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        searchLp.setMargins(GlassUi.dp(this, 16), 0, GlassUi.dp(this, 16), GlassUi.dp(this, 8));
        root.addView(searchInput, searchLp);

        // Collapsible inline System & Hook Health banner (no separate Inspect tab)
        root.addView(buildCollapsibleHealthBanner());

        // Virtualized single-page ListView for all entries
        FrameLayout listFrame = new FrameLayout(this);
        listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setSelector(android.R.color.transparent);
        listView.setCacheColorHint(Color.TRANSPARENT);
        listView.setVerticalScrollBarEnabled(true);
        listView.setClipToPadding(false);
        int side = GlassUi.dp(this, 16);
        listView.setPadding(side, GlassUi.dp(this, 2), side, GlassUi.dp(this, 8));

        adapter = new ErrorAdapter();
        listView.setAdapter(adapter);

        emptyView = new TextView(this);
        emptyView.setText(R.string.no_errors_recorded);
        emptyView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        emptyView.setTypeface(GlassUi.fontRegular());
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(GlassUi.dp(this, 24), GlassUi.dp(this, 48), GlassUi.dp(this, 24), GlassUi.dp(this, 48));
        listFrame.addView(listView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        listFrame.addView(emptyView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        listView.setEmptyView(emptyView);

        root.addView(listFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom actions row: "Copy all" (primary) + "Export" (secondary)
        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 8), GlassUi.dp(this, 16), GlassUi.dp(this, 20));

        copyAllButton = new TextView(this);
        copyAllButton.setText(R.string.action_copy_all);
        copyAllButton.setTextColor(GlassUi.COLOR_WHITE);
        copyAllButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        copyAllButton.setTypeface(GlassUi.fontMedium());
        copyAllButton.setGravity(Gravity.CENTER);
        copyAllButton.setSingleLine(true);
        copyAllButton.setEllipsize(TextUtils.TruncateAt.END);
        copyAllButton.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), 0);
        copyAllButton.setBackground(GlassUi.createGlassSurface(this, 26, GlassUi.COLOR_GLASS_FILL_STRONG));
        GlassUi.applyPressAnimation(copyAllButton);
        copyAllButton.setOnClickListener(v -> copyAllErrorsAsync());
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 50), 1.6f);
        copyLp.setMarginEnd(GlassUi.dp(this, 10));
        bottomRow.addView(copyAllButton, copyLp);

        exportButton = new TextView(this);
        exportButton.setText(R.string.security_export_btn);
        exportButton.setTextColor(GlassUi.COLOR_WHITE);
        exportButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        exportButton.setTypeface(GlassUi.fontMedium());
        exportButton.setGravity(Gravity.CENTER);
        exportButton.setSingleLine(true);
        exportButton.setEllipsize(TextUtils.TruncateAt.END);
        exportButton.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), 0);
        exportButton.setBackground(GlassUi.createGlassSurface(this, 26, GlassUi.COLOR_SPEC_CARD_FILL));
        GlassUi.applyPressAnimation(exportButton);
        exportButton.setOnClickListener(v -> exportFullReportAsync());
        bottomRow.addView(exportButton, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 50), 1f));

        root.addView(bottomRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
        refreshIfChanged(true, true);
    }

    private LinearLayout buildCollapsibleHealthBanner() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createSpecCardSurface(this, 16));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(GlassUi.dp(this, 16), 0, GlassUi.dp(this, 16), GlassUi.dp(this, 8));
        card.setLayoutParams(cardLp);

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);
        headerRow.setMinimumHeight(GlassUi.dp(this, 48));
        headerRow.setPadding(GlassUi.dp(this, 12), GlassUi.dp(this, 8), GlassUi.dp(this, 12), GlassUi.dp(this, 8));
        GlassUi.applyPressAnimation(headerRow);
        headerRow.setOnClickListener(v -> toggleHealthBanner());

        View statusDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFF34C759);
        statusDot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                GlassUi.dp(this, 8), GlassUi.dp(this, 8));
        dotLp.setMarginEnd(GlassUi.dp(this, 10));
        headerRow.addView(statusDot, dotLp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        healthTitleView = new TextView(this);
        healthTitleView.setText(R.string.security_health_banner_title);
        healthTitleView.setTextColor(GlassUi.COLOR_WHITE);
        healthTitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        healthTitleView.setTypeface(GlassUi.fontBold());
        healthTitleView.setSingleLine(true);
        textCol.addView(healthTitleView);

        healthSummaryView = new TextView(this);
        healthSummaryView.setText(R.string.security_health_loading);
        healthSummaryView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        healthSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        healthSummaryView.setTypeface(GlassUi.fontRegular());
        healthSummaryView.setSingleLine(true);
        healthSummaryView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(healthSummaryView);

        headerRow.addView(textCol, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        healthChevronView = new TextView(this);
        healthChevronView.setText("▸");
        healthChevronView.setTextColor(GlassUi.COLOR_ACCENT_BLUE);
        healthChevronView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        healthChevronView.setTypeface(GlassUi.fontBold());
        healthChevronView.setPadding(GlassUi.dp(this, 8), 0, GlassUi.dp(this, 2), 0);
        headerRow.addView(healthChevronView);

        card.addView(headerRow);

        healthExpandedScroll = new ScrollView(this);
        healthExpandedScroll.setVisibility(View.GONE);
        healthExpandedScroll.setVerticalScrollBarEnabled(true);
        healthExpandedScroll.setNestedScrollingEnabled(true);

        LinearLayout detailCol = new LinearLayout(this);
        detailCol.setOrientation(LinearLayout.VERTICAL);
        detailCol.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), GlassUi.dp(this, 12));

        healthSnapshotsView = new TextView(this);
        healthSnapshotsView.setTextColor(0xB35AC8FA);
        healthSnapshotsView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        healthSnapshotsView.setTypeface(Typeface.MONOSPACE);
        healthSnapshotsView.setTextIsSelectable(true);
        detailCol.addView(healthSnapshotsView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        healthAuditView = new TextView(this);
        healthAuditView.setTextColor(GlassUi.COLOR_WHITE);
        healthAuditView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        healthAuditView.setTypeface(Typeface.MONOSPACE);
        healthAuditView.setTextIsSelectable(true);
        LinearLayout.LayoutParams auditLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        auditLp.topMargin = GlassUi.dp(this, 6);
        detailCol.addView(healthAuditView, auditLp);

        healthExpandedScroll.addView(detailCol, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        card.addView(healthExpandedScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 220)));

        return card;
    }

    private void toggleHealthBanner() {
        healthExpanded = !healthExpanded;
        if (healthChevronView != null) {
            healthChevronView.setText(healthExpanded ? "▾" : "▸");
        }
        if (healthExpandedScroll != null) {
            healthExpandedScroll.setVisibility(healthExpanded ? View.VISIBLE : View.GONE);
        }
        if (healthExpanded) {
            updateHealthBannerText();
            if (TextUtils.isEmpty(lastInspectReport)) {
                refreshIfChanged(false, true);
            }
        }
    }

    private void updateHealthBannerText() {
        if (healthSummaryView != null) {
            if (lastSnapCount <= 0 && TextUtils.isEmpty(lastInspectReport)) {
                healthSummaryView.setText(R.string.security_health_loading);
            } else {
                healthSummaryView.setText(getString(R.string.security_health_summary_format, lastSnapCount));
            }
        }
        if (healthExpanded) {
            if (healthSnapshotsView != null) {
                healthSnapshotsView.setText(lastSnapshotsFormatted);
                healthSnapshotsView.setVisibility(TextUtils.isEmpty(lastSnapshotsFormatted) ? View.GONE : View.VISIBLE);
            }
            if (healthAuditView != null) {
                healthAuditView.setText(lastInspectReport);
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        dismissedExplicitly = false;
        refreshIfChanged(true, true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        showingInForeground = true;
        dismissedExplicitly = false;
        registerUpdatesReceiver();
        refreshIfChanged(false, false);
        mainHandler.removeCallbacks(livePollRunnable);
        mainHandler.postDelayed(livePollRunnable, 1600L);
    }

    @Override
    protected void onPause() {
        showingInForeground = false;
        mainHandler.removeCallbacks(livePollRunnable);
        unregisterUpdatesReceiver();
        if (!dismissedExplicitly) {
            final Context appCtx = getApplicationContext();
            Thread t = new Thread(() -> ErrorReporter.markAllSeen(appCtx), "CloneSpace-MarkSeen");
            t.setDaemon(true);
            t.start();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        showingInForeground = false;
        mainHandler.removeCallbacks(livePollRunnable);
        mainHandler.removeCallbacks(resetCopyLabelRunnable);
        unregisterUpdatesReceiver();
        bgExec.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        markSeenAndClose();
    }

    private void markSeenAndClose() {
        dismissedExplicitly = true;
        ErrorReporter.dismissReport(this);
        finish();
    }

    private void registerUpdatesReceiver() {
        if (receiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter(ErrorReporter.ACTION_ERRORS_UPDATED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(updatesReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(updatesReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    private void unregisterUpdatesReceiver() {
        if (!receiverRegistered) return;
        try {
            unregisterReceiver(updatesReceiver);
        } catch (Throwable ignored) {
        }
        receiverRegistered = false;
    }

    private void clearAllErrorsAsync() {
        final Context appCtx = getApplicationContext();
        clearAllButton.setEnabled(false);
        bgExec.execute(() -> {
            ErrorReporter.clearAllErrors(appCtx);
            lastStoreStamp = "";
            refreshIfChanged(true, true);
        });
    }

    private void refreshIfChanged(boolean scrollTop, boolean forceReload) {
        if (scrollTop) pendingScrollTop = true;
        if (forceReload) pendingForceReload = true;
        if (!loadInFlight.compareAndSet(false, true)) {
            reloadQueued.set(true);
            return;
        }
        final Context appCtx = getApplicationContext();
        final boolean needAuditDetail = healthExpanded;
        bgExec.execute(() -> {
            try {
                do {
                    reloadQueued.set(false);
                    boolean force = pendingForceReload;
                    boolean wantTop = pendingScrollTop;
                    pendingForceReload = false;
                    pendingScrollTop = false;

                    ErrorReporter.setReporterSuspendedForThread(true);
                    try {
                        String storeStamp = ErrorReporter.getStoreStamp(appCtx);
                        String snapStamp = computeSnapshotStamp(appCtx);
                        boolean storeChanged = force || !storeStamp.equals(lastStoreStamp);
                        boolean snapChanged = force || !snapStamp.equals(lastSnapStamp);

                        if (!storeChanged && !snapChanged && (!needAuditDetail || !TextUtils.isEmpty(lastInspectReport))) {
                            continue;
                        }

                        final List<ErrorReporter.ErrorEntry> loaded = storeChanged
                                ? ErrorReporter.readAllErrorsSorted(appCtx)
                                : null;

                        String snapText = null;
                        String inspectText = null;
                        int snapCount = lastSnapCount;
                        if (snapChanged || (needAuditDetail && TextUtils.isEmpty(lastInspectReport))) {
                            List<JSONObject> snaps = SecurityMonitor.readAllProcessSnapshots(appCtx);
                            snapCount = snaps.size();
                            snapText = formatSnapshotsSummary(snaps);
                            if (needAuditDetail || TextUtils.isEmpty(lastInspectReport)) {
                                inspectText = SecurityMonitor.buildSystemInspectReport(appCtx);
                            }
                        }

                        final String finalStoreStamp = storeStamp;
                        final String finalSnapStamp = snapStamp;
                        final int finalSnapCount = snapCount;
                        final String finalSnapText = snapText;
                        final String finalInspectText = inspectText;
                        final boolean finalWantTop = wantTop;

                        mainHandler.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            lastStoreStamp = finalStoreStamp;
                            lastSnapStamp = finalSnapStamp;
                            lastSnapCount = finalSnapCount;
                            if (finalSnapText != null) {
                                lastSnapshotsFormatted = finalSnapText;
                            }
                            if (finalInspectText != null) {
                                lastInspectReport = finalInspectText;
                            }
                            if (loaded != null) {
                                allEntries = loaded;
                                applyFilterAndNotify();
                            }
                            updateHealthBannerText();
                            if (finalWantTop && listView != null && !filteredEntries.isEmpty()) {
                                listView.setSelection(0);
                            }
                        });
                    } finally {
                        ErrorReporter.setReporterSuspendedForThread(false);
                    }
                } while (reloadQueued.get() && !isFinishing() && !isDestroyed());
            } catch (Throwable ignored) {
            } finally {
                loadInFlight.set(false);
                if (reloadQueued.getAndSet(false) && !isFinishing() && !isDestroyed()) {
                    refreshIfChanged(false, false);
                }
            }
        });
    }

    private static String computeSnapshotStamp(Context ctx) {
        if (ctx == null) return "";
        try {
            File filesDir = ctx.getFilesDir();
            if (filesDir == null || !filesDir.exists()) return "0";
            File[] files = filesDir.listFiles((dir, name) ->
                    name != null && name.startsWith("sec_snapshot_") && name.endsWith(".json"));
            if (files == null || files.length == 0) return "0";
            Arrays.sort(files, (a, b) -> a.getName().compareTo(b.getName()));
            StringBuilder sb = new StringBuilder();
            for (File f : files) {
                if (f != null && f.isFile()) {
                    sb.append(f.getName()).append(':').append(f.length()).append(':').append(f.lastModified()).append(';');
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String formatSnapshotsSummary(List<JSONObject> snaps) {
        if (snaps == null || snaps.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.US);
        for (int i = 0; i < snaps.size(); i++) {
            JSONObject s = snaps.get(i);
            long ts = s.optLong("ts", 0L);
            String tStr = ts > 0 ? sdf.format(new Date(ts)) : "-";
            if (i > 0) sb.append("\n\n");
            sb.append(s.optString("proc", "?"))
                    .append(" (pid ").append(s.optInt("pid", -1)).append(") @").append(tStr);
            String clone = s.optString("clonePkg", "");
            if (!TextUtils.isEmpty(clone) && !"-".equals(clone)) {
                sb.append(" • ").append(clone);
            }
            sb.append("\nHeap: ").append(s.optLong("javaHeapUsedMb", 0))
                    .append("/").append(s.optLong("javaHeapMaxMb", 0)).append("MB")
                    .append(" | Native: ").append(s.optLong("nativeHeapMb", 0)).append("MB")
                    .append(" | Threads: ").append(s.optInt("threads", 0))
                    .append(" | FDs: ").append(s.optInt("fds", -1))
                    .append("\nHooks: mH=").append(s.optBoolean("hookMH"))
                    .append(" inst=").append(s.optBoolean("hookInst"))
                    .append(" AMS=").append(s.optBoolean("hookAMS"))
                    .append(" ATM=").append(s.optBoolean("hookATM"))
                    .append(" WM=").append(s.optBoolean("hookWM"))
                    .append(" Binders=").append(s.optInt("sysBinders"))
                    .append(" PLT=").append(s.optInt("pltHooks"))
                    .append(" Rules=").append(s.optInt("ioRules"));
        }
        return sb.toString();
    }

    private void applyFilterAndNotify() {
        headerTitleView.setText(allEntries.isEmpty()
                ? getString(R.string.security_center_title)
                : getString(R.string.security_center_count, allEntries.size()));

        boolean hasErrors = !allEntries.isEmpty();
        if (clearAllButton != null) {
            clearAllButton.setEnabled(hasErrors);
            clearAllButton.setAlpha(hasErrors ? 1f : 0.45f);
        }
        if (copyAllButton != null) {
            copyAllButton.setEnabled(hasErrors || !TextUtils.isEmpty(lastInspectReport));
            copyAllButton.setAlpha((hasErrors || !TextUtils.isEmpty(lastInspectReport)) ? 1f : 0.5f);
        }

        if (TextUtils.isEmpty(searchQuery)) {
            filteredEntries = allEntries;
        } else {
            List<ErrorReporter.ErrorEntry> out = new ArrayList<>();
            for (int i = 0; i < allEntries.size(); i++) {
                ErrorReporter.ErrorEntry e = allEntries.get(i);
                String haystack = (e.code + " " + e.severity + " " + e.category + " "
                        + e.clonePkg + " " + e.process + " " + e.diagnostics + " " + e.body)
                        .toLowerCase(Locale.US);
                if (haystack.contains(searchQuery)) {
                    out.add(e);
                }
            }
            filteredEntries = out;
        }

        if (emptyView != null) {
            emptyView.setText(hasErrors ? R.string.security_no_matches : R.string.no_errors_recorded);
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private final class ErrorAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return filteredEntries.size();
        }

        @Override
        public ErrorReporter.ErrorEntry getItem(int position) {
            return filteredEntries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            ViewHolder vh;
            if (convertView == null) {
                vh = createViewHolder();
                convertView = vh.wrapper;
                convertView.setTag(vh);
            } else {
                vh = (ViewHolder) convertView.getTag();
            }

            final ErrorReporter.ErrorEntry entry = getItem(position);
            final String dedupKey = ErrorReporter.computeDedupKey(entry);
            final boolean expanded = expandedKeys.contains(dedupKey);

            int sevColor = severityColor(entry.severity);
            vh.sevBadge.setText(entry.severity);
            vh.sevBadge.setTextColor(sevColor);
            vh.badgeBg.setColor((sevColor & 0x00FFFFFF) | 0x26000000);
            vh.badgeBg.setStroke(Math.max(1, GlassUi.dp(ErrorReportActivity.this, 1)),
                    (sevColor & 0x00FFFFFF) | 0x66000000);

            String codeText = entry.code + (entry.repeatCount > 1 ? (" ×" + entry.repeatCount) : "");
            vh.codeTv.setText(codeText);

            vh.copyOne.setOnClickListener(v -> copySingleEntryAsync(entry));
            vh.metaTv.setText(entry.headerLine());

            if (TextUtils.isEmpty(entry.diagnostics)) {
                vh.diagTv.setVisibility(View.GONE);
            } else {
                vh.diagTv.setVisibility(View.VISIBLE);
                vh.diagTv.setText(entry.diagnostics);
            }

            vh.bodyTv.setText(entry.body);
            if (expanded) {
                vh.bodyTv.setMaxLines(Integer.MAX_VALUE);
                vh.bodyTv.setEllipsize(null);
                vh.bodyTv.setTextIsSelectable(true);
            } else {
                vh.bodyTv.setMaxLines(4);
                vh.bodyTv.setEllipsize(TextUtils.TruncateAt.END);
                vh.bodyTv.setTextIsSelectable(false);
            }

            View.OnClickListener toggleExpand = v -> {
                if (expandedKeys.contains(dedupKey)) {
                    expandedKeys.remove(dedupKey);
                } else {
                    expandedKeys.add(dedupKey);
                }
                notifyDataSetChanged();
            };
            vh.card.setOnClickListener(toggleExpand);
            vh.bodyTv.setOnClickListener(toggleExpand);

            return convertView;
        }

        private ViewHolder createViewHolder() {
            Context ctx = ErrorReportActivity.this;
            LinearLayout wrapper = new LinearLayout(ctx);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            wrapper.setPadding(0, 0, 0, GlassUi.dp(ctx, 10));
            wrapper.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout card = new LinearLayout(ctx);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(GlassUi.createSpecCardSurface(ctx, 18));
            int pad = GlassUi.dp(ctx, 12);
            card.setPadding(pad, pad, pad, pad);
            wrapper.addView(card, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            LinearLayout topRow = new LinearLayout(ctx);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView sevBadge = new TextView(ctx);
            sevBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            sevBadge.setTypeface(GlassUi.fontBold());
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setCornerRadius(GlassUi.dpf(ctx, 8));
            sevBadge.setBackground(badgeBg);
            sevBadge.setPadding(GlassUi.dp(ctx, 7), GlassUi.dp(ctx, 2), GlassUi.dp(ctx, 7), GlassUi.dp(ctx, 2));
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            badgeLp.setMarginEnd(GlassUi.dp(ctx, 8));
            topRow.addView(sevBadge, badgeLp);

            TextView codeTv = new TextView(ctx);
            codeTv.setTextColor(GlassUi.COLOR_WHITE);
            codeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            codeTv.setTypeface(GlassUi.fontBold());
            codeTv.setSingleLine(true);
            codeTv.setEllipsize(TextUtils.TruncateAt.END);
            topRow.addView(codeTv, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView copyOne = new TextView(ctx);
            copyOne.setText(R.string.action_copy);
            copyOne.setTextColor(GlassUi.COLOR_ACCENT_BLUE);
            copyOne.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            copyOne.setTypeface(GlassUi.fontMedium());
            copyOne.setGravity(Gravity.CENTER);
            copyOne.setSingleLine(true);
            copyOne.setEllipsize(TextUtils.TruncateAt.END);
            copyOne.setMinimumHeight(GlassUi.dp(ctx, 44));
            copyOne.setMinimumWidth(GlassUi.dp(ctx, 52));
            copyOne.setPadding(GlassUi.dp(ctx, 12), GlassUi.dp(ctx, 4), GlassUi.dp(ctx, 12), GlassUi.dp(ctx, 4));
            copyOne.setBackground(GlassUi.createGlassSurface(ctx, 12, 0x1A5AC8FA));
            GlassUi.applyPressAnimation(copyOne);
            topRow.addView(copyOne);
            card.addView(topRow);

            TextView metaTv = new TextView(ctx);
            metaTv.setTextColor(GlassUi.COLOR_WHITE_MUTED);
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            metaTv.setTypeface(Typeface.MONOSPACE);
            LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            metaLp.topMargin = GlassUi.dp(ctx, 6);
            card.addView(metaTv, metaLp);

            TextView diagTv = new TextView(ctx);
            diagTv.setTextColor(0xB35AC8FA);
            diagTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            diagTv.setTypeface(Typeface.MONOSPACE);
            LinearLayout.LayoutParams diagLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            diagLp.topMargin = GlassUi.dp(ctx, 2);
            card.addView(diagTv, diagLp);

            TextView bodyTv = new TextView(ctx);
            bodyTv.setTextColor(GlassUi.COLOR_WHITE);
            bodyTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            bodyTv.setTypeface(Typeface.MONOSPACE);
            bodyTv.setLineSpacing(GlassUi.dpf(ctx, 2), 1.0f);
            LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            bodyLp.topMargin = GlassUi.dp(ctx, 6);
            card.addView(bodyTv, bodyLp);

            ViewHolder vh = new ViewHolder();
            vh.wrapper = wrapper;
            vh.card = card;
            vh.sevBadge = sevBadge;
            vh.badgeBg = badgeBg;
            vh.codeTv = codeTv;
            vh.copyOne = copyOne;
            vh.metaTv = metaTv;
            vh.diagTv = diagTv;
            vh.bodyTv = bodyTv;
            return vh;
        }
    }

    private static final class ViewHolder {
        LinearLayout wrapper;
        LinearLayout card;
        TextView sevBadge;
        GradientDrawable badgeBg;
        TextView codeTv;
        TextView copyOne;
        TextView metaTv;
        TextView diagTv;
        TextView bodyTv;
    }

    private static int severityColor(String severity) {
        if (ErrorReporter.SEVERITY_CRITICAL.equals(severity)) return GlassUi.COLOR_DANGER;
        if (ErrorReporter.SEVERITY_ERROR.equals(severity)) return 0xFFFF9F0A;
        if (ErrorReporter.SEVERITY_WARN.equals(severity)) return 0xFFFFD60A;
        return GlassUi.COLOR_ACCENT_BLUE;
    }

    private void copySingleEntryAsync(final ErrorReporter.ErrorEntry entry) {
        final Context appCtx = getApplicationContext();
        bgExec.execute(() -> {
            final String single = ErrorReporter.buildClipboardHeader(appCtx)
                    + ErrorReporter.formatForClipboard("", Collections.singletonList(entry), ErrorReporter.MAX_CLIPBOARD_BYTES);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ErrorReporter.copyToClipboardSafely(ErrorReportActivity.this, "CloneSpace Error Entry", single)) {
                    Toast.makeText(ErrorReportActivity.this, R.string.security_entry_copied, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(ErrorReportActivity.this, R.string.security_copy_failed, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void copyAllErrorsAsync() {
        final List<ErrorReporter.ErrorEntry> target = new ArrayList<>(
                TextUtils.isEmpty(searchQuery) ? allEntries : filteredEntries);
        final Context appCtx = getApplicationContext();
        copyAllButton.setEnabled(false);
        copyAllButton.setText(R.string.security_copying_progress);
        bgExec.execute(() -> {
            final String payload = ErrorReporter.buildFullMicroscopicReport(
                    appCtx, target, ErrorReporter.MAX_CLIPBOARD_BYTES);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                copyAllButton.setEnabled(true);
                if (ErrorReporter.copyToClipboardSafely(
                        ErrorReportActivity.this, "CloneSpace Security & Error Report", payload)) {
                    mainHandler.removeCallbacks(resetCopyLabelRunnable);
                    copyAllButton.setText(R.string.copied_label);
                    mainHandler.postDelayed(resetCopyLabelRunnable, 1500L);
                } else {
                    copyAllButton.setText(R.string.action_copy_all);
                    Toast.makeText(ErrorReportActivity.this, R.string.security_copy_failed, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void exportFullReportAsync() {
        final List<ErrorReporter.ErrorEntry> snapshot = new ArrayList<>(allEntries);
        final Context appCtx = getApplicationContext();
        exportButton.setEnabled(false);
        bgExec.execute(() -> {
            final String full = ErrorReporter.buildFullMicroscopicReport(appCtx, snapshot, 2 * 1024 * 1024);
            final File saved = ErrorReporter.exportReportToFile(appCtx, full);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                exportButton.setEnabled(true);
                if (saved == null) {
                    Toast.makeText(ErrorReportActivity.this, R.string.security_copy_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
                Toast.makeText(ErrorReportActivity.this,
                        getString(R.string.security_exported_toast, saved.getName()), Toast.LENGTH_LONG).show();
                try {
                    Uri uri = CloneFileProvider.getUriForFile(ErrorReportActivity.this, saved);
                    if (uri != null) {
                        Intent share = new Intent(Intent.ACTION_SEND);
                        share.setType("text/plain");
                        share.putExtra(Intent.EXTRA_STREAM, uri);
                        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(Intent.createChooser(share, getString(R.string.security_export_btn)));
                    }
                } catch (Throwable ignored) {
                }
            });
        });
    }
}
