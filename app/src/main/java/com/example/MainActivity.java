package com.example;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.engine.ApkImporter;
import com.example.clonespace.engine.EngineFlags;
import com.example.clonespace.engine.StubRouter;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.engine.VirtualProcessTracker;
import com.example.clonespace.log.ErrorReporter;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.log.SecurityMonitor;
import com.example.clonespace.ui.AppPickerSheet;
import com.example.clonespace.ui.CloneFilesActivity;
import com.example.clonespace.ui.GlassUi;
import com.example.clonespace.ui.GlobalSettingsActivity;
import com.example.clonespace.ui.LaunchOverlay;
import com.example.clonespace.ui.LogActivity;
import com.example.clonespace.ui.PermissionsActivity;
import com.example.clonespace.ui.SquircleIconView;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * CloneSpace Home Screen:
 * - Vertical gradient #0B1220 -> #1B2A4A
 * - Explicit LTR header layout so "CloneSpace" stays on the LEFT (24dp left margin, 16dp below
 *   status bar inset; long-press opens Logs) and "Settings" glass pill (36dp height, gear + text)
 *   stays aligned on the RIGHT (24dp right margin) across every device language.
 * - 4-column centered grid (24dp outer horizontal safe margin, 20dp vertical gap)
 * - Next free grid slot holds the glass "+" tile (sole add entry point)
 * - Pre-warms :pN on ACTION_DOWN via StubService
 * - Long-press lifts tile icon (1.06 scale + haptic) and shows anchored 220dp frosted-glass
 *   context menu ("Settings" and red "Delete" -> glass confirmation -> background delete spinner).
 */
public final class MainActivity extends Activity {
    private static final int GRID_COLUMNS = 4;

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private FrameLayout rootBackdrop;
    private LinearLayout mainColumn;
    private GridLayout appGrid;
    private LinearLayout securityPill;
    private ImageView securityIcon;
    private TextView securityBadge;
    private View activeMenuScrim;
    private View activeAnchorIcon;
    private String activeLanguage;
    private LaunchOverlay launchOverlay;
    private boolean pendingErrorReportAfterSplash = false;
    private final Set<String> animateInCloneIds = new HashSet<>();
    private final Map<String, Bitmap> iconCache = new ConcurrentHashMap<>();

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ErrorReporter.clearOldErrorsIfApkUpdated(this);
        SecurityMonitor.initAndStart(this);
        activeLanguage = LocaleHelper.getLanguage(this);
        CompatUtils.enableEdgeToEdge(this);
        buildLayout();
        launchOverlay = LaunchOverlay.attachIfColdStart(this, savedInstanceState, this::maybeOpenErrorReportAfterSplash);
    }

    @Override
    protected void onResume() {
        super.onResume();
        String currentLang = LocaleHelper.getLanguage(this);
        if (activeLanguage != null && !activeLanguage.equals(currentLang)) {
            recreate();
            return;
        }
        boolean retryingCompat = handleEarlyExitIfPresent();
        refreshGrid();
        refreshSecurityBadge();
        if (!retryingCompat) {
            executor.execute(() -> {
                boolean shouldOpen = ErrorReporter.shouldAutoOpenReport(getApplicationContext());
                if (!shouldOpen) return;
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (launchOverlay == null || launchOverlay.isDismissed()) {
                        ErrorReporter.openReportIfAllowed(MainActivity.this);
                    } else {
                        pendingErrorReportAfterSplash = true;
                    }
                });
            });
        }
    }

    private void maybeOpenErrorReportAfterSplash() {
        if (isFinishing() || isDestroyed()) return;
        refreshSecurityBadge();
        if (pendingErrorReportAfterSplash) {
            pendingErrorReportAfterSplash = false;
            ErrorReporter.openReportIfAllowed(this);
            return;
        }
        executor.execute(() -> {
            boolean shouldOpen = ErrorReporter.shouldAutoOpenReport(getApplicationContext());
            if (!shouldOpen) return;
            mainHandler.post(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    ErrorReporter.openReportIfAllowed(MainActivity.this);
                }
            });
        });
    }

    private boolean handleEarlyExitIfPresent() {
        SandboxLog.EarlyExitInfo earlyExit = SandboxLog.consumeEarlyExitWithin5s(this);
        if (earlyExit == null) return false;
        if (ErrorReporter.shouldIgnoreError("EARLY_EXIT", earlyExit.reason, null)) {
            return false;
        }
        VirtualAppRepository repo = VirtualAppRepository.getInstance(this);
        VirtualAppInfo info = repo.getCloneById(earlyExit.cloneId);
        if (info != null && !EngineFlags.forClone(info).isCompat()) {
            ErrorReporter.savePendingStandardError(
                    this, info.cloneId, info.packageName, info.processSlot,
                    "EARLY_EXIT", earlyExit.reason, null);
            info.engineProfile = EngineFlags.PROFILE_COMPAT;
            repo.updateClone(info);
            final VirtualAppInfo compatInfo = info;
            executor.execute(() -> {
                VirtualProcessTracker.killCloneAndWait(getApplicationContext(), compatInfo, 2000L);
                mainHandler.post(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        dispatchLaunch(compatInfo);
                    }
                });
            });
            return true;
        }
        ErrorReporter.flushPendingStandardErrorIfPresent(this, earlyExit.cloneId, false);
        ErrorReporter.recordError(
                this,
                "EARLY_EXIT",
                info != null ? info.packageName : earlyExit.cloneId,
                info != null ? info.processSlot : -1,
                earlyExit.reason,
                null,
                false);
        return false;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshGrid();
    }

    private void buildLayout() {
        rootBackdrop = new FrameLayout(this);
        rootBackdrop.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        rootBackdrop.setBackground(GlassUi.createBackgroundGradient());

        mainColumn = new LinearLayout(this);
        mainColumn.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        mainColumn.setOrientation(LinearLayout.VERTICAL);
        CompatUtils.applySafeInsetsPadding(mainColumn, 0, 0, 0, 0);

        // Header row: "CloneSpace" on LEFT, Security Shield Pill + Settings Pill on RIGHT
        LinearLayout headerBar = new LinearLayout(this);
        headerBar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        headerBar.setPadding(GlassUi.dp(this, 20), 0, GlassUi.dp(this, 20), 0);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        headerLp.topMargin = GlassUi.dp(this, 12);

        TextView titleView = new TextView(this);
        titleView.setText(R.string.app_name);
        titleView.setTextColor(GlassUi.COLOR_WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        titleView.setTypeface(GlassUi.fontBold());
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        titleView.setTextDirection(View.TEXT_DIRECTION_LTR);
        titleView.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        titleView.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            startActivity(new Intent(MainActivity.this, LogActivity.class));
            return true;
        });
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.rightMargin = GlassUi.dp(this, 8);
        headerBar.addView(titleView, titleLp);

        // Security Shield glass pill
        securityPill = new LinearLayout(this);
        securityPill.setOrientation(LinearLayout.HORIZONTAL);
        securityPill.setGravity(Gravity.CENTER);
        securityPill.setBackground(GlassUi.createSettingsPillBg(this));
        securityPill.setPadding(GlassUi.dp(this, 10), 0, GlassUi.dp(this, 11), 0);
        securityPill.setMinimumWidth(GlassUi.dp(this, 48));
        securityPill.setMinimumHeight(GlassUi.dp(this, 42));
        securityPill.setContentDescription(getString(R.string.security_center_title));

        securityIcon = new ImageView(this);
        securityIcon.setImageDrawable(GlassUi.createShieldIcon(this, 16, GlassUi.COLOR_ACCENT_BLUE));
        securityIcon.setContentDescription(null);
        securityPill.addView(securityIcon, new LinearLayout.LayoutParams(GlassUi.dp(this, 16), GlassUi.dp(this, 16)));

        securityBadge = new TextView(this);
        securityBadge.setText(R.string.security_shield_badge_zero);
        securityBadge.setTextColor(GlassUi.COLOR_WHITE);
        securityBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        securityBadge.setTypeface(GlassUi.fontMedium());
        securityBadge.setSingleLine(true);
        securityBadge.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams secTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        secTextLp.leftMargin = GlassUi.dp(this, 5);
        securityPill.addView(securityBadge, secTextLp);

        GlassUi.applyPressAnimation(securityPill);
        securityPill.setOnClickListener(v -> ErrorReporter.openReportForce(MainActivity.this));
        LinearLayout.LayoutParams secPillLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 42));
        secPillLp.rightMargin = GlassUi.dp(this, 8);
        headerBar.addView(securityPill, secPillLp);

        // Top-right "Settings" glass pill
        LinearLayout settingsPill = new LinearLayout(this);
        settingsPill.setOrientation(LinearLayout.HORIZONTAL);
        settingsPill.setGravity(Gravity.CENTER);
        settingsPill.setBackground(GlassUi.createSettingsPillBg(this));
        settingsPill.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 14), 0);
        settingsPill.setMinimumWidth(GlassUi.dp(this, 48));
        settingsPill.setMinimumHeight(GlassUi.dp(this, 42));

        ImageView gearIcon = new ImageView(this);
        gearIcon.setImageDrawable(GlassUi.createGearIcon(this, 16, GlassUi.COLOR_WHITE));
        gearIcon.setContentDescription(null);
        settingsPill.addView(gearIcon, new LinearLayout.LayoutParams(GlassUi.dp(this, 16), GlassUi.dp(this, 16)));

        TextView settingsLabel = new TextView(this);
        settingsLabel.setText(R.string.action_settings);
        settingsLabel.setTextColor(GlassUi.COLOR_WHITE);
        settingsLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        settingsLabel.setTypeface(GlassUi.fontMedium());
        settingsLabel.setSingleLine(true);
        settingsLabel.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams sTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sTextLp.leftMargin = GlassUi.dp(this, 6);
        settingsPill.addView(settingsLabel, sTextLp);

        GlassUi.applyPressAnimation(settingsPill);
        settingsPill.setOnClickListener(v -> startActivity(new Intent(MainActivity.this, GlobalSettingsActivity.class)));

        headerBar.addView(settingsPill, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 42)));

        mainColumn.addView(headerBar, headerLp);

        // Scrollable 4-column centered grid (24dp horizontal safe margin, 20dp vertical gap)
        ScrollView scrollView = new ScrollView(this);
        scrollView.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setClipToPadding(false);

        appGrid = new GridLayout(this);
        appGrid.setLayoutDirection(LocaleHelper.isArabic(this)
                ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        appGrid.setColumnCount(GRID_COLUMNS);
        int outerMargin = GlassUi.dp(this, 24);
        appGrid.setPadding(outerMargin, GlassUi.dp(this, 16), outerMargin, GlassUi.dp(this, 24));
        scrollView.addView(appGrid, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        mainColumn.addView(scrollView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        rootBackdrop.addView(mainColumn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(rootBackdrop);
        refreshSecurityBadge();
    }

    private void refreshSecurityBadge() {
        if (securityBadge == null || securityIcon == null || securityPill == null) return;
        executor.execute(() -> {
            try {
                ErrorReporter.ErrorSummary summary = ErrorReporter.readSummary(getApplicationContext());
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()
                            || securityBadge == null || securityIcon == null || securityPill == null) {
                        return;
                    }
                    if (summary.total == 0) {
                        securityBadge.setText(R.string.security_shield_badge_zero);
                        securityBadge.setTextColor(GlassUi.COLOR_WHITE);
                        securityIcon.setImageDrawable(GlassUi.createShieldIcon(
                                MainActivity.this, 16, GlassUi.COLOR_ACCENT_BLUE));
                        securityPill.setBackground(GlassUi.createSettingsPillBg(MainActivity.this));
                    } else {
                        boolean hasCrit = summary.critical > 0;
                        int tint = hasCrit ? GlassUi.COLOR_DANGER : 0xFFFF9F0A;
                        securityBadge.setText(String.valueOf(summary.total));
                        securityBadge.setTextColor(tint);
                        securityIcon.setImageDrawable(GlassUi.createShieldIcon(MainActivity.this, 16, tint));
                        securityPill.setBackground(GlassUi.createGlassSurface(
                                MainActivity.this, 18, hasCrit ? 0x26FF453A : 0x26FF9F0A));
                    }
                });
            } catch (Throwable ignored) {
            }
        });
    }

    private void refreshGrid() {
        if (appGrid == null) return;
        appGrid.setLayoutDirection(LocaleHelper.isArabic(this)
                ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        appGrid.removeAllViews();

        List<VirtualAppInfo> clones = VirtualAppRepository.getInstance(this).getAllClones();
        int totalTiles = clones.size() + 1;
        for (int i = 0; i < totalTiles; i++) {
            View tile;
            if (i < clones.size()) {
                VirtualAppInfo info = clones.get(i);
                tile = createAppTile(info);
                if (animateInCloneIds.remove(info.cloneId)) {
                    tile.setScaleX(0.78f);
                    tile.setScaleY(0.78f);
                    tile.setAlpha(0f);
                    tile.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .alpha(1f)
                            .setDuration(240)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                }
            } else {
                tile = createAddGridTile();
            }

            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = GridLayout.LayoutParams.WRAP_CONTENT;
            lp.columnSpec = GridLayout.spec(i % GRID_COLUMNS, 1f);
            lp.rowSpec = GridLayout.spec(i / GRID_COLUMNS);
            lp.bottomMargin = GlassUi.dp(this, 20);
            appGrid.addView(tile, lp);
        }
    }

    private View createAppTile(VirtualAppInfo info) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);

        SquircleIconView iconView = new SquircleIconView(this);
        loadIconIntoView(info, iconView);
        iconView.setContentDescription(info.appName);
        int totalIconBox = GlassUi.dp(this, 76);
        cell.addView(iconView, new LinearLayout.LayoutParams(totalIconBox, totalIconBox));

        TextView label = new TextView(this);
        label.setText(info.appName);
        label.setTextColor(GlassUi.COLOR_WHITE);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTypeface(GlassUi.fontRegular());
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = -GlassUi.dp(this, 2);
        labelLp.leftMargin = GlassUi.dp(this, 2);
        labelLp.rightMargin = GlassUi.dp(this, 2);
        cell.addView(label, labelLp);

        cell.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.94f).scaleY(0.94f)
                        .setDuration(180)
                        .setInterpolator(new DecelerateInterpolator())
                        .start();
                prewarmProcessSlot(info);
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL
                    || action == MotionEvent.ACTION_OUTSIDE) {
                if (activeMenuScrim == null) {
                    v.animate().scaleX(1.0f).scaleY(1.0f)
                            .setDuration(200)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                }
            }
            return false;
        });

        cell.setOnClickListener(v -> launchCloneFromTile(info));

        cell.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            showAnchoredGlassContextMenu(info, iconView, cell);
            return true;
        });

        return cell;
    }

    private void loadIconIntoView(VirtualAppInfo info, SquircleIconView targetView) {
        if (info == null || info.iconPath == null || info.iconPath.isEmpty()) {
            targetView.setIconBitmap(null);
            return;
        }
        String key = info.cloneId + ":" + info.importTimestamp + ":" + info.iconPath;
        Bitmap cached = iconCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            targetView.setIconBitmap(cached);
            return;
        }
        targetView.setIconBitmap(null);
        targetView.setTag(key);
        executor.execute(() -> {
            Bitmap decoded = null;
            try {
                decoded = BitmapFactory.decodeFile(info.iconPath);
                if (decoded != null) {
                    iconCache.put(key, decoded);
                }
            } catch (Throwable ignored) {
            }
            final Bitmap result = decoded;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (key.equals(targetView.getTag())) {
                    targetView.setIconBitmap(result);
                }
            });
        });
    }

    private void prewarmProcessSlot(VirtualAppInfo info) {
        if (info == null) return;
        if (!EngineFlags.forClone(info).earlyBoot) return;
        executor.execute(() -> {
            try {
                Context appCtx = getApplicationContext();
                int validSlot = VirtualAppRepository.getInstance(appCtx).ensureValidProcessSlot(appCtx, info);
                if (validSlot >= 0 && !VirtualProcessTracker.isSlotRunning(appCtx, validSlot)) {
                    Intent prewarmIntent = StubRouter.createPrewarmServiceIntent(appCtx, info);
                    mainHandler.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        try {
                            startService(prewarmIntent);
                        } catch (Throwable ignored) {
                        }
                    });
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private void launchCloneFromTile(VirtualAppInfo info) {
        if (VirtualLauncher.needsBackgroundRepair(info)) {
            executor.execute(() -> {
                ApkImporter.reimportInPlace(getApplicationContext(), info);
                mainHandler.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    dispatchLaunch(info);
                });
            });
            return;
        }
        dispatchLaunch(info);
    }

    private void dispatchLaunch(VirtualAppInfo info) {
        VirtualLauncher.LaunchResult result = VirtualLauncher.launch(MainActivity.this, info);
        if (!result.launched) {
            ErrorReporter.openReportIfAllowed(MainActivity.this);
        }
    }

    private View createAddGridTile() {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);

        SquircleIconView plusTile = new SquircleIconView(this);
        plusTile.setAddTileMode(true);
        plusTile.setContentDescription(getString(R.string.action_add));
        int totalIconBox = GlassUi.dp(this, 76);
        cell.addView(plusTile, new LinearLayout.LayoutParams(totalIconBox, totalIconBox));

        TextView label = new TextView(this);
        label.setText(R.string.action_add);
        label.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setTypeface(GlassUi.fontRegular());
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLp.topMargin = -GlassUi.dp(this, 2);
        labelLp.leftMargin = GlassUi.dp(this, 2);
        labelLp.rightMargin = GlassUi.dp(this, 2);
        cell.addView(label, labelLp);

        GlassUi.applyPressAnimation(cell);
        cell.setOnClickListener(v -> openAppPicker());
        return cell;
    }

    private void openAppPicker() {
        GlassUi.applyBackdropBlur(mainColumn, true);
        AppPickerSheet sheet = new AppPickerSheet(this, new AppPickerSheet.OnAppsImportedListener() {
            @Override
            public void onAppsImported(List<VirtualAppInfo> newlyAdded) {
                for (VirtualAppInfo info : newlyAdded) {
                    animateInCloneIds.add(info.cloneId);
                }
                refreshGrid();
            }

            @Override
            public void onDismissed() {
                GlassUi.applyBackdropBlur(mainColumn, false);
            }
        });
        sheet.show();
    }

    private void showAnchoredGlassContextMenu(VirtualAppInfo info, View anchorIcon, View tileCell) {
        dismissAnchoredContextMenu();

        activeAnchorIcon = tileCell;
        tileCell.animate().scaleX(1.06f).scaleY(1.06f)
                .setDuration(160)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        GlassUi.applyBackdropBlur(mainColumn, true);

        FrameLayout scrim = new FrameLayout(this);
        scrim.setBackgroundColor(0x40000000);
        scrim.setClickable(true);
        scrim.setOnClickListener(v -> dismissAnchoredContextMenu());
        activeMenuScrim = scrim;

        int menuWidth = GlassUi.dp(this, 220);
        LinearLayout menuCard = new LinearLayout(this);
        menuCard.setOrientation(LinearLayout.VERTICAL);
        menuCard.setBackground(GlassUi.createGlassMenuSurface(this, 20));
        menuCard.setClickable(true);
        menuCard.setLayoutDirection(LocaleHelper.isArabic(this)
                ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);

        // Header: 32dp icon + 16sp semibold app name
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        int hPad = GlassUi.dp(this, 14);
        int vPad = GlassUi.dp(this, 12);
        header.setPadding(hPad, vPad, hPad, vPad);

        SquircleIconView miniIcon = new SquircleIconView(this);
        loadIconIntoView(info, miniIcon);
        header.addView(miniIcon, new LinearLayout.LayoutParams(GlassUi.dp(this, 32), GlassUi.dp(this, 32)));

        TextView nameView = new TextView(this);
        nameView.setText(info.appName);
        nameView.setTextColor(GlassUi.COLOR_WHITE);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        nameView.setTypeface(GlassUi.fontMedium());
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        nameLp.setMarginStart(GlassUi.dp(this, 10));
        header.addView(nameView, nameLp);
        menuCard.addView(header);

        menuCard.addView(GlassUi.createHairlineDivider(this, 0));

        // Row 1: Settings (48dp height, 20dp stroke gear icon + 16sp)
        menuCard.addView(createAnchoredMenuRow(
                GlassUi.createGearIcon(this, 20, GlassUi.COLOR_WHITE),
                getString(R.string.action_settings),
                GlassUi.COLOR_WHITE,
                () -> {
                    dismissAnchoredContextMenu();
                    Intent intent = new Intent(MainActivity.this, PermissionsActivity.class);
                    intent.putExtra(PermissionsActivity.EXTRA_CLONE_ID, info.cloneId);
                    startActivity(intent);
                }));

        menuCard.addView(GlassUi.createHairlineDivider(this, 0));

        // Row 2: Files & Data
        menuCard.addView(createAnchoredMenuRow(
                GlassUi.createFolderIcon(this, 20, GlassUi.COLOR_WHITE),
                getString(R.string.action_files),
                GlassUi.COLOR_WHITE,
                () -> {
                    dismissAnchoredContextMenu();
                    Intent intent = new Intent(MainActivity.this, CloneFilesActivity.class);
                    intent.putExtra(CloneFilesActivity.EXTRA_CLONE_ID, info.cloneId);
                    startActivity(intent);
                }));

        menuCard.addView(GlassUi.createHairlineDivider(this, 0));

        // Row 3: Delete (48dp height, 20dp stroke trash icon + 16sp #FF453A)
        menuCard.addView(createAnchoredMenuRow(
                GlassUi.createTrashIcon(this, 20, GlassUi.COLOR_DANGER),
                getString(R.string.action_delete),
                GlassUi.COLOR_DANGER,
                () -> {
                    dismissAnchoredContextMenu();
                    showDeleteConfirmationDialog(info);
                }));

        // Anchor menu near the long-pressed icon, clamped inside screen safe bounds
        int[] anchorLoc = new int[2];
        int[] rootLoc = new int[2];
        anchorIcon.getLocationInWindow(anchorLoc);
        rootBackdrop.getLocationInWindow(rootLoc);

        DisplayMetrics dm = getResources().getDisplayMetrics();
        int screenW = rootBackdrop.getWidth() > 0 ? rootBackdrop.getWidth() : dm.widthPixels;
        int screenH = rootBackdrop.getHeight() > 0 ? rootBackdrop.getHeight() : dm.heightPixels;
        int estMenuHeight = GlassUi.dp(this, 214);
        int margin = GlassUi.dp(this, 16);

        int anchorX = anchorLoc[0] - rootLoc[0];
        int anchorY = anchorLoc[1] - rootLoc[1];
        int left = anchorX + (anchorIcon.getWidth() - menuWidth) / 2;
        left = Math.max(margin, Math.min(left, screenW - menuWidth - margin));

        int belowY = anchorY + anchorIcon.getHeight() + GlassUi.dp(this, 8);
        int top = (belowY + estMenuHeight + margin <= screenH)
                ? belowY
                : Math.max(GlassUi.dp(this, 48), anchorY - estMenuHeight - GlassUi.dp(this, 8));

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                menuWidth, FrameLayout.LayoutParams.WRAP_CONTENT);
        cardLp.leftMargin = left;
        cardLp.topMargin = top;
        scrim.addView(menuCard, cardLp);

        rootBackdrop.addView(scrim, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        menuCard.setScaleX(0.9f);
        menuCard.setScaleY(0.9f);
        menuCard.setAlpha(0f);
        menuCard.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(160)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    private View createAnchoredMenuRow(
            android.graphics.drawable.Drawable icon,
            String text,
            int textColor,
            Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(GlassUi.dp(this, 48));
        row.setPadding(GlassUi.dp(this, 14), 0, GlassUi.dp(this, 14), 0);

        ImageView iv = new ImageView(this);
        iv.setImageDrawable(icon);
        iv.setContentDescription(null);
        row.addView(iv, new LinearLayout.LayoutParams(GlassUi.dp(this, 20), GlassUi.dp(this, 20)));

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tv.setTypeface(GlassUi.fontMedium());
        tv.setSingleLine(true);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tvLp.setMarginStart(GlassUi.dp(this, 12));
        row.addView(tv, tvLp);

        GlassUi.applyPressAnimation(row);
        row.setOnClickListener(v -> onClick.run());
        return row;
    }

    private void dismissAnchoredContextMenu() {
        if (activeAnchorIcon != null) {
            activeAnchorIcon.animate().scaleX(1f).scaleY(1f)
                    .setDuration(160)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
            activeAnchorIcon = null;
        }
        if (activeMenuScrim != null) {
            rootBackdrop.removeView(activeMenuScrim);
            activeMenuScrim = null;
        }
        GlassUi.applyBackdropBlur(mainColumn, false);
    }

    private void showDeleteConfirmationDialog(VirtualAppInfo info) {
        GlassUi.applyBackdropBlur(mainColumn, true);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22, 0xD916243E));
        int pad = GlassUi.dp(this, 20);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(getString(R.string.delete_confirm_title, info.appName));
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(GlassUi.fontBold());
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        TextView message = new TextView(this);
        message.setText(R.string.delete_confirm_message);
        message.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        message.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        message.setTypeface(GlassUi.fontRegular());
        message.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = GlassUi.dp(this, 8);
        card.addView(message, msgLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = GlassUi.dp(this, 18);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText(R.string.action_cancel);
        cancelBtn.setTextColor(GlassUi.COLOR_WHITE);
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        cancelBtn.setTypeface(GlassUi.fontMedium());
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setBackground(GlassUi.createGlassSurface(this, 16));
        GlassUi.applyPressAnimation(cancelBtn);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f);
        cancelLp.setMarginEnd(GlassUi.dp(this, 8));
        btnRow.addView(cancelBtn, cancelLp);

        TextView deleteBtn = new TextView(this);
        deleteBtn.setText(R.string.action_delete);
        deleteBtn.setTextColor(GlassUi.COLOR_DANGER);
        deleteBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        deleteBtn.setTypeface(GlassUi.fontBold());
        deleteBtn.setGravity(Gravity.CENTER);
        deleteBtn.setBackground(GlassUi.createGlassSurface(this, 16, 0x26FF453A));
        GlassUi.applyPressAnimation(deleteBtn);
        deleteBtn.setOnClickListener(v -> {
            dialog.dismiss();
            deleteCloneInBackground(info);
        });
        btnRow.addView(deleteBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f));

        card.addView(btnRow, rowLp);
        dialog.setContentView(card);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.width = Math.min(GlassUi.dp(this, 300),
                    getResources().getDisplayMetrics().widthPixels - GlassUi.dp(this, 48));
            lp.dimAmount = 0.35f;
            win.setAttributes(lp);
            GlassUi.applyWindowBlur(win, 24);
        }
        dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(mainColumn, false));
        dialog.show();
    }

    private void deleteCloneInBackground(VirtualAppInfo info) {
        FrameLayout spinnerOverlay = new FrameLayout(this);
        spinnerOverlay.setBackgroundColor(0x990B1220);
        spinnerOverlay.setClickable(true);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackground(GlassUi.createGlassSurface(this, 20, 0xD916243E));
        int pad = GlassUi.dp(this, 24);
        box.setPadding(pad, pad, pad, pad);

        ProgressBar pb = new ProgressBar(this);
        box.addView(pb, new LinearLayout.LayoutParams(GlassUi.dp(this, 40), GlassUi.dp(this, 40)));

        TextView tv = new TextView(this);
        tv.setText(R.string.deleting_progress);
        tv.setTextColor(GlassUi.COLOR_WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(GlassUi.fontMedium());
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tvLp.topMargin = GlassUi.dp(this, 12);
        box.addView(tv, tvLp);

        FrameLayout.LayoutParams boxLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        boxLp.gravity = Gravity.CENTER;
        spinnerOverlay.addView(box, boxLp);
        rootBackdrop.addView(spinnerOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        executor.execute(() -> {
            VirtualProcessTracker.stopCloneProcess(getApplicationContext(), info);
            VirtualAppRepository repo = VirtualAppRepository.getInstance(getApplicationContext());
            repo.removeClone(info.cloneId);
            boolean removed = repo.getCloneById(info.cloneId) == null
                    && !repo.getCloneRootDir(info.cloneId).exists();
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                rootBackdrop.removeView(spinnerOverlay);
                if (!removed) {
                    Toast.makeText(MainActivity.this, "Delete incomplete", Toast.LENGTH_SHORT).show();
                }
                refreshGrid();
            });
        });
    }

    @Override
    public void onBackPressed() {
        if (activeMenuScrim != null) {
            dismissAnchoredContextMenu();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
