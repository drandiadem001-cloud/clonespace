package com.example.clonespace.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.example.R;
import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.engine.RootBridge;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualProcessTracker;
import com.example.clonespace.log.ErrorReporter;
import com.example.clonespace.log.SecurityMonitor;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Global CloneSpace Settings screen:
 * - Back chevron (40dp glass circle) at top-right
 * - "Settings" title
 * - "English | العربية" glass segmented control (persisted via LocaleHelper, applied immediately)
 * - "Enable Root" switch card with single status line backed by RootBridge.testAndEnableMasterRoot(),
 *   plus conditional inline per-app Root Access selector when Master Root is enabled
 */
public final class GlobalSettingsActivity extends Activity {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private GlassUi.GlassSwitch rootSwitch;
    private TextView rootStatusView;
    private LinearLayout rootAppsCard;
    private LinearLayout rootAppsContainer;
    private TextView securitySummaryView;
    private GlassUi.GlassSwitch deepAuditSwitch;
    private GlassUi.GlassSwitch liveNotifySwitch;
    private TextView englishSegment;
    private TextView arabicSegment;
    private boolean rootCheckInFlight = false;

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

        // Top header bar: title on left (weight 1), 48dp glass back chevron on top-right
        LinearLayout header = new LinearLayout(this);
        header.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 12), GlassUi.dp(this, 16), GlassUi.dp(this, 12));

        TextView titleView = new TextView(this);
        titleView.setText(R.string.action_settings);
        titleView.setTextColor(GlassUi.COLOR_WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        titleView.setTypeface(GlassUi.fontBold());
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setGravity((LocaleHelper.isArabic(this) ? Gravity.RIGHT : Gravity.LEFT) | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.leftMargin = GlassUi.dp(this, 8);
        titleLp.rightMargin = GlassUi.dp(this, 12);
        header.addView(titleView, titleLp);

        ImageView backBtn = new ImageView(this);
        backBtn.setImageDrawable(GlassUi.createBackIcon(this, 18, GlassUi.COLOR_WHITE));
        backBtn.setScaleType(ImageView.ScaleType.CENTER);
        backBtn.setBackground(GlassUi.createGlassCircle(this));
        backBtn.setContentDescription(getString(R.string.action_back));
        GlassUi.applyPressAnimation(backBtn);
        backBtn.setOnClickListener(v -> finish());
        header.addView(backBtn, new LinearLayout.LayoutParams(
                GlassUi.dp(this, 48), GlassUi.dp(this, 48)));

        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int side = GlassUi.dp(this, 16);
        content.setPadding(side, GlassUi.dp(this, 8), side, GlassUi.dp(this, 24));

        content.addView(buildLanguageCard());
        content.addView(buildSecurityMonitorCard());
        content.addView(buildRootCard());
        content.addView(buildPerAppRootCard());

        scroll.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        updateLanguageSegmentVisuals();
        updateSecurityMonitorVisuals();
        updateRootVisuals();
        refreshPerAppRootRows();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateLanguageSegmentVisuals();
        updateSecurityMonitorVisuals();
        updateRootVisuals();
        refreshPerAppRootRows();
    }

    private LinearLayout buildLanguageCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createSpecCardSurface(this, 22));
        int pad = GlassUi.dp(this, 16);
        card.setPadding(pad, pad, pad, pad);

        TextView label = new TextView(this);
        label.setText(R.string.settings_language);
        label.setTextColor(GlassUi.COLOR_WHITE);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        label.setTypeface(GlassUi.fontMedium());
        card.addView(label);

        LinearLayout segmented = new LinearLayout(this);
        segmented.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        segmented.setOrientation(LinearLayout.HORIZONTAL);
        segmented.setBackground(GlassUi.createGlassSurface(this, 14, 0x1AFFFFFF));
        int segPad = GlassUi.dp(this, 4);
        segmented.setPadding(segPad, segPad, segPad, segPad);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 48));
        segLp.topMargin = GlassUi.dp(this, 12);

        englishSegment = createSegmentButton(getString(R.string.lang_english));
        englishSegment.setOnClickListener(v -> applyLanguageSelection(LocaleHelper.LANG_EN));
        segmented.addView(englishSegment, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        arabicSegment = createSegmentButton(getString(R.string.lang_arabic));
        arabicSegment.setOnClickListener(v -> applyLanguageSelection(LocaleHelper.LANG_AR));
        segmented.addView(arabicSegment, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));

        card.addView(segmented, segLp);
        return card;
    }

    private TextView createSegmentButton(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(GlassUi.COLOR_WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(GlassUi.fontMedium());
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setMinHeight(GlassUi.dp(this, 40));
        GlassUi.applyPressAnimation(tv);
        return tv;
    }

    private void applyLanguageSelection(String lang) {
        if (lang.equals(LocaleHelper.getLanguage(this))) {
            return;
        }
        LocaleHelper.setLanguage(this, lang);
        recreate();
    }

    private void updateLanguageSegmentVisuals() {
        boolean isAr = LocaleHelper.isArabic(this);
        applySegmentStyle(englishSegment, !isAr);
        applySegmentStyle(arabicSegment, isAr);
    }

    private void applySegmentStyle(TextView tv, boolean active) {
        if (tv == null) return;
        if (active) {
            GradientDrawable activeBg = new GradientDrawable();
            activeBg.setShape(GradientDrawable.RECTANGLE);
            activeBg.setColor(0x38FFFFFF);
            activeBg.setStroke(Math.max(1, GlassUi.dp(this, 1)), 0x47FFFFFF);
            activeBg.setCornerRadius(GlassUi.dpf(this, 11));
            tv.setBackground(activeBg);
            tv.setTextColor(GlassUi.COLOR_WHITE);
        } else {
            tv.setBackground(null);
            tv.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        }
    }

    private LinearLayout buildSecurityMonitorCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createSpecCardSurface(this, 22));
        int hPad = GlassUi.dp(this, 16);
        int vPad = GlassUi.dp(this, 12);
        card.setPadding(hPad, vPad, hPad, vPad);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = GlassUi.dp(this, 12);
        card.setLayoutParams(cardLp);

        TextView header = new TextView(this);
        header.setText(R.string.security_settings_card_title);
        header.setTextColor(GlassUi.COLOR_WHITE);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        header.setTypeface(GlassUi.fontMedium());
        card.addView(header);

        // Action row to open unified Security & Error Center
        LinearLayout openRow = new LinearLayout(this);
        openRow.setOrientation(LinearLayout.HORIZONTAL);
        openRow.setGravity(Gravity.CENTER_VERTICAL);
        openRow.setMinimumHeight(GlassUi.dp(this, 52));
        openRow.setPadding(0, GlassUi.dp(this, 8), 0, GlassUi.dp(this, 8));
        GlassUi.applyPressAnimation(openRow);
        openRow.setOnClickListener(v -> ErrorReporter.openReportForce(GlobalSettingsActivity.this));

        ImageView shieldIv = new ImageView(this);
        shieldIv.setImageDrawable(GlassUi.createShieldIcon(this, 20, GlassUi.COLOR_ACCENT_BLUE));
        shieldIv.setContentDescription(null);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(
                GlassUi.dp(this, 22), GlassUi.dp(this, 22));
        ivLp.setMarginEnd(GlassUi.dp(this, 12));
        openRow.addView(shieldIv, ivLp);

        LinearLayout openCol = new LinearLayout(this);
        openCol.setOrientation(LinearLayout.VERTICAL);

        TextView openTitle = new TextView(this);
        openTitle.setText(R.string.security_open_center_title);
        openTitle.setTextColor(GlassUi.COLOR_WHITE);
        openTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        openTitle.setTypeface(GlassUi.fontMedium());
        openCol.addView(openTitle);

        securitySummaryView = new TextView(this);
        securitySummaryView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        securitySummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        securitySummaryView.setTypeface(GlassUi.fontRegular());
        openCol.addView(securitySummaryView);

        openRow.addView(openCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(openRow);

        card.addView(GlassUi.createHairlineDivider(this, 0));

        // Toggle 1: Microscopic Deep Audit
        deepAuditSwitch = new GlassUi.GlassSwitch(this, SecurityMonitor.isDeepAuditEnabled(this));
        deepAuditSwitch.setOnSwitchChangedListener(checked ->
                SecurityMonitor.setDeepAuditEnabled(GlobalSettingsActivity.this, checked));
        card.addView(buildSecurityToggleRow(
                R.string.security_deep_audit_title,
                R.string.security_deep_audit_sub,
                deepAuditSwitch));

        card.addView(GlassUi.createHairlineDivider(this, 0));

        // Toggle 2: Live Error Alerts
        liveNotifySwitch = new GlassUi.GlassSwitch(this, SecurityMonitor.isLiveNotificationEnabled(this));
        liveNotifySwitch.setOnSwitchChangedListener(checked ->
                SecurityMonitor.setLiveNotificationEnabled(GlobalSettingsActivity.this, checked));
        card.addView(buildSecurityToggleRow(
                R.string.security_live_notify_title,
                R.string.security_live_notify_sub,
                liveNotifySwitch));

        return card;
    }

    private LinearLayout buildSecurityToggleRow(int titleRes, int subRes, GlassUi.GlassSwitch toggle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(GlassUi.dp(this, 56));
        row.setPadding(0, GlassUi.dp(this, 8), 0, GlassUi.dp(this, 8));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(titleRes);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTypeface(GlassUi.fontMedium());
        textCol.addView(title);

        TextView sub = new TextView(this);
        sub.setText(subRes);
        sub.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setTypeface(GlassUi.fontRegular());
        textCol.addView(sub);

        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textLp.setMarginEnd(GlassUi.dp(this, 12));
        row.addView(textCol, textLp);
        row.addView(toggle);
        return row;
    }

    private void updateSecurityMonitorVisuals() {
        if (deepAuditSwitch != null) {
            deepAuditSwitch.setChecked(SecurityMonitor.isDeepAuditEnabled(this), false);
        }
        if (liveNotifySwitch != null) {
            liveNotifySwitch.setChecked(SecurityMonitor.isLiveNotificationEnabled(this), false);
        }
        if (securitySummaryView != null) {
            executor.execute(() -> {
                ErrorReporter.ErrorSummary summary = ErrorReporter.readSummary(getApplicationContext());
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed() || securitySummaryView == null) return;
                    if (summary.total == 0) {
                        securitySummaryView.setText(R.string.security_open_center_sub_clean);
                        securitySummaryView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
                    } else {
                        securitySummaryView.setText(getString(
                                R.string.security_open_center_sub_count, summary.total, summary.critical));
                        securitySummaryView.setTextColor(
                                summary.critical > 0 ? GlassUi.COLOR_DANGER : 0xFFFF9F0A);
                    }
                });
            });
        }
    }

    private LinearLayout buildRootCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createSpecCardSurface(this, 22));
        int hPad = GlassUi.dp(this, 16);
        int vPad = GlassUi.dp(this, 12);
        card.setPadding(hPad, vPad, hPad, vPad);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = GlassUi.dp(this, 12);
        card.setLayoutParams(cardLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(GlassUi.dp(this, 48));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(R.string.root_enable_title);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(GlassUi.fontMedium());
        textCol.addView(title);

        rootStatusView = new TextView(this);
        rootStatusView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        rootStatusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        rootStatusView.setTypeface(GlassUi.fontRegular());
        rootStatusView.setSingleLine(true);
        rootStatusView.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(rootStatusView);

        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textLp.setMarginEnd(GlassUi.dp(this, 12));
        row.addView(textCol, textLp);

        boolean masterEnabled = RootBridge.isMasterRootEnabled(this);
        rootSwitch = new GlassUi.GlassSwitch(this, masterEnabled);
        rootSwitch.setOnSwitchChangedListener(this::onRootSwitchChanged);
        row.addView(rootSwitch);

        card.addView(row);
        return card;
    }

    private LinearLayout buildPerAppRootCard() {
        rootAppsCard = new LinearLayout(this);
        rootAppsCard.setOrientation(LinearLayout.VERTICAL);
        rootAppsCard.setBackground(GlassUi.createSpecCardSurface(this, 22));
        int hPad = GlassUi.dp(this, 16);
        int vPad = GlassUi.dp(this, 12);
        rootAppsCard.setPadding(hPad, vPad, hPad, vPad);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = GlassUi.dp(this, 12);
        rootAppsCard.setLayoutParams(cardLp);

        TextView title = new TextView(this);
        title.setText(R.string.root_apps_title);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setTypeface(GlassUi.fontMedium());
        rootAppsCard.addView(title);

        rootAppsContainer = new LinearLayout(this);
        rootAppsContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams contLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        contLp.topMargin = GlassUi.dp(this, 8);
        rootAppsCard.addView(rootAppsContainer, contLp);

        rootAppsCard.setVisibility(RootBridge.isMasterRootEnabled(this) ? View.VISIBLE : View.GONE);
        return rootAppsCard;
    }

    private void refreshPerAppRootRows() {
        if (rootAppsCard == null || rootAppsContainer == null) return;
        boolean masterEnabled = RootBridge.isMasterRootEnabled(this);
        rootAppsCard.setVisibility(masterEnabled ? View.VISIBLE : View.GONE);
        rootAppsContainer.removeAllViews();
        if (!masterEnabled) return;

        VirtualAppRepository repo = VirtualAppRepository.getInstance(this);
        List<VirtualAppInfo> clones = repo.getAllClones();
        if (clones.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.root_apps_empty);
            empty.setTextColor(GlassUi.COLOR_WHITE_MUTED);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setTypeface(GlassUi.fontRegular());
            empty.setPadding(0, GlassUi.dp(this, 6), 0, GlassUi.dp(this, 6));
            rootAppsContainer.addView(empty);
            return;
        }

        for (int i = 0; i < clones.size(); i++) {
            final VirtualAppInfo clone = clones.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(GlassUi.dp(this, 56));
            row.setPadding(0, GlassUi.dp(this, 6), 0, GlassUi.dp(this, 6));

            SquircleIconView icon = new SquircleIconView(this);
            Bitmap bmp = clone.iconPath != null ? BitmapFactory.decodeFile(clone.iconPath) : null;
            icon.setIconBitmap(bmp);
            icon.setContentDescription(clone.appName);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                    GlassUi.dp(this, 36), GlassUi.dp(this, 36));
            iconLp.setMarginEnd(GlassUi.dp(this, 10));
            row.addView(icon, iconLp);

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView nameView = new TextView(this);
            nameView.setText(clone.appName);
            nameView.setTextColor(GlassUi.COLOR_WHITE);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            nameView.setTypeface(GlassUi.fontMedium());
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(nameView);

            TextView subView = new TextView(this);
            subView.setText(clone.rootEnabled ? R.string.clone_root_on_sub : R.string.clone_root_off_sub);
            subView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            subView.setTypeface(GlassUi.fontRegular());
            subView.setSingleLine(true);
            textCol.addView(subView);

            LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            textLp.setMarginEnd(GlassUi.dp(this, 8));
            row.addView(textCol, textLp);

            GlassUi.GlassSwitch sw = new GlassUi.GlassSwitch(this, clone.rootEnabled);
            sw.setOnSwitchChangedListener(checked -> {
                clone.rootEnabled = checked;
                repo.updateClone(clone);
                VirtualProcessTracker.stopCloneProcess(GlobalSettingsActivity.this, clone);
                subView.setText(checked ? R.string.clone_root_on_sub : R.string.clone_root_off_sub);
            });
            row.addView(sw);

            rootAppsContainer.addView(row);
            if (i < clones.size() - 1) {
                rootAppsContainer.addView(GlassUi.createHairlineDivider(this, 0));
            }
        }
    }

    private void onRootSwitchChanged(boolean isChecked) {
        if (rootCheckInFlight) {
            rootSwitch.setChecked(!isChecked, false);
            return;
        }
        if (!isChecked) {
            RootBridge.disableMasterRoot(this);
            rootStatusView.setText("");
            rootStatusView.setVisibility(View.GONE);
            refreshPerAppRootRows();
            return;
        }

        rootCheckInFlight = true;
        rootSwitch.setEnabled(false);
        rootStatusView.setVisibility(View.VISIBLE);
        rootStatusView.setText(R.string.root_status_waiting);
        rootStatusView.setTextColor(GlassUi.COLOR_WHITE_MUTED);

        executor.execute(() -> {
            RootBridge.RootTestResult res = RootBridge.testAndEnableMasterRoot(getApplicationContext());
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                rootCheckInFlight = false;
                rootSwitch.setEnabled(true);
                if (res.available) {
                    rootSwitch.setChecked(true, true);
                    rootStatusView.setVisibility(View.VISIBLE);
                    rootStatusView.setText(res.virtualMode
                            ? R.string.root_status_virtual
                            : R.string.root_status_available);
                    rootStatusView.setTextColor(0xFF34C759);
                } else {
                    rootSwitch.setChecked(false, true);
                    rootStatusView.setVisibility(View.GONE);
                }
                refreshPerAppRootRows();
            });
        });
    }

    private void updateRootVisuals() {
        boolean masterEnabled = RootBridge.isMasterRootEnabled(this);
        if (rootSwitch != null) {
            rootSwitch.setChecked(masterEnabled, false);
        }
        if (rootStatusView != null) {
            if (masterEnabled) {
                rootStatusView.setVisibility(View.VISIBLE);
                rootStatusView.setText(RootBridge.isVirtualRootMode(this)
                        ? R.string.root_status_virtual
                        : R.string.root_status_available);
                rootStatusView.setTextColor(0xFF34C759);
            } else {
                rootStatusView.setVisibility(View.GONE);
            }
        }
        refreshPerAppRootRows();
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
