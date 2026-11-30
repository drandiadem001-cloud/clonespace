package com.example.clonespace.ui;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.example.R;
import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.engine.RootBridge;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.engine.VirtualLauncher;
import com.example.clonespace.engine.VirtualProcessTracker;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.PermissionProxyActivity;
import com.example.clonespace.perm.SafStorageHelper;
import com.example.clonespace.perm.VirtualPermissionManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Per-app Settings & Permissions screen:
 * - Cards: 22dp corner radius, #FFFFFF 12% fill, 1dp #FFFFFF 22% border, 16dp side margins, 12dp between cards
 * - Every row: text block START (weight 1), 12dp gap, custom iOS GlassSwitch END, 16dp horizontal padding, 64dp minHeight
 * - Title 17sp white medium, subtitle 13sp white 60%, hairline divider inset 16dp
 * - Storage row: "Shared storage" ("Files visible to the phone" / "Isolated inside CloneSpace")
 * - Permission rows: subtitle ONLY "Allowed" or "Not allowed"
 * - Overlay row ("Display over other apps"), conditional "Root access" row (only if master root ON),
 *   and destructive red "Clear data" (#FF453A) row at the bottom
 * - Back button: 40dp glass circle with chevron, 16dp from top-right (respecting top safe inset)
 * - Scroll bottom padding: navigationBarInset + 24dp
 */
public final class PermissionsActivity extends Activity {
    private static final String TAG = "PermissionsActivity";
    public static final String EXTRA_CLONE_ID = "clone_id";
    private static final int REQ_GROUP_PERM = 8801;
    private static final int REQ_SPECIAL_SETTINGS = 8802;
    private static final int REQ_SAF_TREE = 8803;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String cloneId;
    private VirtualAppInfo info;
    private FrameLayout rootContainer;
    private ScrollView scrollView;
    private LinearLayout listLayout;

    private final Map<VirtualPermissionManager.PermissionGroupSpec, GlassUi.GlassSwitch> groupSwitches = new LinkedHashMap<>();
    private final Map<VirtualPermissionManager.PermissionGroupSpec, TextView> groupSubtitles = new LinkedHashMap<>();
    private GlassUi.GlassSwitch overlaySwitch;
    private TextView overlaySubtitle;
    private GlassUi.GlassSwitch rootAccessSwitch;
    private TextView rootAccessSubtitle;
    private TextView storageSubtitle;
    private TextView allFilesBtn;
    private TextView safFolderBtn;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CompatUtils.enableEdgeToEdge(this);

        cloneId = getIntent().getStringExtra(EXTRA_CLONE_ID);
        info = VirtualAppRepository.getInstance(this).getCloneById(cloneId);
        if (info == null) {
            finish();
            return;
        }

        rootContainer = new FrameLayout(this);
        rootContainer.setBackground(GlassUi.createBackgroundGradient());

        LinearLayout mainColumn = new LinearLayout(this);
        mainColumn.setOrientation(LinearLayout.VERTICAL);

        // Header: App icon + Title/Subtitle on START (weight 1), 48dp back chevron on top-right
        LinearLayout headerWrapper = new LinearLayout(this);
        headerWrapper.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        headerWrapper.setOrientation(LinearLayout.HORIZONTAL);
        headerWrapper.setGravity(Gravity.CENTER_VERTICAL);
        headerWrapper.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 12), GlassUi.dp(this, 16), GlassUi.dp(this, 12));

        LinearLayout appInfoRow = new LinearLayout(this);
        appInfoRow.setOrientation(LinearLayout.HORIZONTAL);
        appInfoRow.setGravity(Gravity.CENTER_VERTICAL);
        // Respect app language direction inside appInfoRow while keeping back button fixed at top-right
        appInfoRow.setLayoutDirection(LocaleHelper.isArabic(this)
                ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);

        SquircleIconView appIcon = new SquircleIconView(this);
        Bitmap bmp = info.iconPath != null ? BitmapFactory.decodeFile(info.iconPath) : null;
        appIcon.setIconBitmap(bmp);
        appIcon.setContentDescription(info.appName);
        appInfoRow.addView(appIcon, new LinearLayout.LayoutParams(GlassUi.dp(this, 48), GlassUi.dp(this, 48)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView titleView = new TextView(this);
        titleView.setText(info.appName);
        titleView.setTextColor(GlassUi.COLOR_WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        titleView.setTypeface(GlassUi.fontBold());
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleView);

        TextView subView = new TextView(this);
        subView.setText(R.string.action_permissions);
        subView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subView.setTypeface(GlassUi.fontRegular());
        subView.setSingleLine(true);
        subView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(subView);

        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleColLp.setMarginStart(GlassUi.dp(this, 10));
        appInfoRow.addView(titleCol, titleColLp);

        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        infoLp.rightMargin = GlassUi.dp(this, 10);
        headerWrapper.addView(appInfoRow, infoLp);

        ImageView backBtn = new ImageView(this);
        backBtn.setImageDrawable(GlassUi.createBackIcon(this, 18, GlassUi.COLOR_WHITE));
        backBtn.setScaleType(ImageView.ScaleType.CENTER);
        backBtn.setBackground(GlassUi.createGlassCircle(this));
        backBtn.setContentDescription(getString(R.string.action_back));
        GlassUi.applyPressAnimation(backBtn);
        backBtn.setOnClickListener(v -> finish());
        headerWrapper.addView(backBtn, new LinearLayout.LayoutParams(
                GlassUi.dp(this, 48), GlassUi.dp(this, 48)));

        mainColumn.addView(headerWrapper);

        scrollView = new ScrollView(this);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView.setClipToPadding(false);

        listLayout = new LinearLayout(this);
        listLayout.setOrientation(LinearLayout.VERTICAL);
        int side = GlassUi.dp(this, 16);
        listLayout.setPadding(side, GlassUi.dp(this, 4), side, GlassUi.dp(this, 24));

        listLayout.addView(buildStorageCard());
        listLayout.addView(buildGroupsCard());
        listLayout.addView(buildOverlayCard());
        if (RootBridge.isMasterRootEnabled(this)) {
            listLayout.addView(buildCloneRootCard());
        }
        listLayout.addView(buildClearDataCard());

        scrollView.addView(listLayout, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        mainColumn.addView(scrollView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Apply top/side safe insets to headerWrapper and bottom navBarInset + 24dp to listLayout
        rootContainer.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            int bottom;
            int left;
            int right;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                top = bars.top;
                bottom = bars.bottom;
                left = bars.left;
                right = bars.right;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
            }
            headerWrapper.setPadding(
                    left + GlassUi.dp(this, 16),
                    top + GlassUi.dp(this, 12),
                    right + GlassUi.dp(this, 16),
                    GlassUi.dp(this, 8));
            listLayout.setPadding(
                    left + GlassUi.dp(this, 16),
                    GlassUi.dp(this, 4),
                    right + GlassUi.dp(this, 16),
                    bottom + GlassUi.dp(this, 24));
            return insets;
        });

        rootContainer.addView(mainColumn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(rootContainer);
        if (rootContainer.isAttachedToWindow()) {
            rootContainer.requestApplyInsets();
        } else {
            rootContainer.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    v.removeOnAttachStateChangeListener(this);
                    v.requestApplyInsets();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                }
            });
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        VirtualAppInfo refreshed = VirtualAppRepository.getInstance(this).getCloneById(cloneId);
        if (refreshed != null) info = refreshed;
        updateStorageStatus();
        refreshAllSwitches();
    }

    private LinearLayout createSpecCard(int topMarginDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createSpecCardSurface(this, 22));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) {
            lp.topMargin = GlassUi.dp(this, topMarginDp);
        }
        card.setLayoutParams(lp);
        return card;
    }

    private LinearLayout createSpecRowContainer() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(GlassUi.dp(this, 64));
        int hPad = GlassUi.dp(this, 16);
        int vPad = GlassUi.dp(this, 10);
        row.setPadding(hPad, vPad, hPad, vPad);
        return row;
    }

    private LinearLayout buildStorageCard() {
        LinearLayout card = createSpecCard(0);

        LinearLayout row = createSpecRowContainer();
        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(R.string.files_tab_phone);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(GlassUi.fontMedium());
        textCol.addView(title);

        storageSubtitle = new TextView(this);
        storageSubtitle.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        storageSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        storageSubtitle.setTypeface(GlassUi.fontRegular());
        textCol.addView(storageSubtitle);

        row.addView(textCol, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        card.addView(row);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            allFilesBtn = new TextView(this);
            allFilesBtn.setText(R.string.storage_all_files);
            allFilesBtn.setTextColor(GlassUi.COLOR_WHITE);
            allFilesBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            allFilesBtn.setTypeface(GlassUi.fontMedium());
            allFilesBtn.setGravity(Gravity.CENTER);
            allFilesBtn.setSingleLine(true);
            allFilesBtn.setEllipsize(TextUtils.TruncateAt.END);
            allFilesBtn.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), 0);
            allFilesBtn.setBackground(GlassUi.createGlassSurface(this, 16));
            GlassUi.applyPressAnimation(allFilesBtn);
            allFilesBtn.setOnClickListener(v -> VirtualPermissionManager.openAllFilesAccessSettings(this));
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 48));
            btnLp.leftMargin = GlassUi.dp(this, 16);
            btnLp.rightMargin = GlassUi.dp(this, 16);
            btnLp.bottomMargin = GlassUi.dp(this, 12);
            card.addView(allFilesBtn, btnLp);
        }

        safFolderBtn = new TextView(this);
        safFolderBtn.setText(R.string.storage_saf_grant_btn);
        safFolderBtn.setTextColor(GlassUi.COLOR_WHITE);
        safFolderBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        safFolderBtn.setTypeface(GlassUi.fontMedium());
        safFolderBtn.setGravity(Gravity.CENTER);
        safFolderBtn.setSingleLine(true);
        safFolderBtn.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        safFolderBtn.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), 0);
        safFolderBtn.setBackground(GlassUi.createGlassSurface(this, 16, 0x2930D158));
        GlassUi.applyPressAnimation(safFolderBtn);
        safFolderBtn.setOnClickListener(v -> {
            try {
                String rel = VirtualLauncher.isFreeFirePackage(info.packageName)
                        ? SafStorageHelper.REL_GARENA_MSDK : "";
                Intent treeIntent = SafStorageHelper.buildOpenDocumentTreeIntent(PermissionsActivity.this, rel);
                startActivityForResult(treeIntent, REQ_SAF_TREE);
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Failed opening SAF folder picker: " + t.getMessage());
                Toast.makeText(PermissionsActivity.this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams safLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 48));
        safLp.leftMargin = GlassUi.dp(this, 16);
        safLp.rightMargin = GlassUi.dp(this, 16);
        safLp.bottomMargin = GlassUi.dp(this, 10);
        card.addView(safFolderBtn, safLp);

        TextView filesBtn = new TextView(this);
        filesBtn.setText(R.string.action_files);
        filesBtn.setTextColor(GlassUi.COLOR_WHITE);
        filesBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        filesBtn.setTypeface(GlassUi.fontMedium());
        filesBtn.setGravity(Gravity.CENTER);
        filesBtn.setSingleLine(true);
        filesBtn.setEllipsize(TextUtils.TruncateAt.END);
        filesBtn.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), 0);
        filesBtn.setBackground(GlassUi.createGlassSurface(this, 16, 0x295AC8FA));
        GlassUi.applyPressAnimation(filesBtn);
        filesBtn.setOnClickListener(v -> {
            Intent intent = new Intent(PermissionsActivity.this, CloneFilesActivity.class);
            intent.putExtra(CloneFilesActivity.EXTRA_CLONE_ID, cloneId);
            startActivity(intent);
        });
        LinearLayout.LayoutParams filesLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 48));
        filesLp.leftMargin = GlassUi.dp(this, 16);
        filesLp.rightMargin = GlassUi.dp(this, 16);
        filesLp.bottomMargin = GlassUi.dp(this, 14);
        card.addView(filesBtn, filesLp);

        updateStorageStatus();
        return card;
    }

    private LinearLayout buildGroupsCard() {
        LinearLayout permCard = createSpecCard(12);
        List<VirtualPermissionManager.PermissionGroupSpec> groups = VirtualPermissionManager.PERMISSION_GROUPS;
        for (int i = 0; i < groups.size(); i++) {
            VirtualPermissionManager.PermissionGroupSpec group = groups.get(i);
            permCard.addView(buildGroupRow(group));
            if (i < groups.size() - 1) {
                permCard.addView(GlassUi.createHairlineDivider(this, 16));
            }
        }
        return permCard;
    }

    private LinearLayout buildGroupRow(VirtualPermissionManager.PermissionGroupSpec group) {
        LinearLayout row = createSpecRowContainer();

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView label = new TextView(this);
        label.setText(localizedGroupTitle(group.title));
        label.setTextColor(GlassUi.COLOR_WHITE);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        label.setTypeface(GlassUi.fontMedium());
        textCol.addView(label);

        TextView sub = new TextView(this);
        sub.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setTypeface(GlassUi.fontRegular());
        textCol.addView(sub);
        groupSubtitles.put(group, sub);

        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textLp.setMarginEnd(GlassUi.dp(this, 12));
        row.addView(textCol, textLp);

        boolean enabled = isGroupSwitchAllowed(group);
        GlassUi.GlassSwitch sw = new GlassUi.GlassSwitch(this, enabled);
        groupSwitches.put(group, sw);
        sw.setOnSwitchChangedListener(isChecked -> onGroupSwitchChanged(group, isChecked));
        row.addView(sw);
        updateGroupRowVisual(group);
        return row;
    }

    private String localizedGroupTitle(String englishTitle) {
        if ("Location".equals(englishTitle)) return getString(R.string.perm_group_location);
        if ("Camera".equals(englishTitle)) return getString(R.string.perm_group_camera);
        if ("Microphone".equals(englishTitle)) return getString(R.string.perm_group_microphone);
        if ("Storage & Media".equals(englishTitle)) return getString(R.string.perm_group_storage);
        if ("Contacts & Accounts".equals(englishTitle)) return getString(R.string.perm_group_contacts);
        if ("Phone & Call Log".equals(englishTitle)) return getString(R.string.perm_group_phone);
        if ("SMS".equals(englishTitle)) return getString(R.string.perm_group_sms);
        if ("Calendar".equals(englishTitle)) return getString(R.string.perm_group_calendar);
        if ("Nearby & Bluetooth".equals(englishTitle)) return getString(R.string.perm_group_nearby);
        if ("Notifications".equals(englishTitle)) return getString(R.string.perm_group_notifications);
        if ("Sensors & Activity".equals(englishTitle)) return getString(R.string.perm_group_sensors);
        return englishTitle;
    }

    private LinearLayout buildOverlayCard() {
        LinearLayout card = createSpecCard(12);
        LinearLayout row = createSpecRowContainer();
        String perm = Manifest.permission.SYSTEM_ALERT_WINDOW;

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView label = new TextView(this);
        label.setText(R.string.perm_display_over_apps);
        label.setTextColor(GlassUi.COLOR_WHITE);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        label.setTypeface(GlassUi.fontMedium());
        textCol.addView(label);

        overlaySubtitle = new TextView(this);
        overlaySubtitle.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        overlaySubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        overlaySubtitle.setTypeface(GlassUi.fontRegular());
        textCol.addView(overlaySubtitle);

        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textLp.setMarginEnd(GlassUi.dp(this, 12));
        row.addView(textCol, textLp);

        boolean allowed = VirtualPermissionManager.checkClonePermission(this, info, perm)
                == PackageManager.PERMISSION_GRANTED;
        overlaySwitch = new GlassUi.GlassSwitch(this, allowed);
        overlaySwitch.setOnSwitchChangedListener(isChecked -> {
            VirtualPermissionManager.setClonePermission(this, cloneId, perm, isChecked);
            info.permissionOverrides.put(perm, isChecked);
            if (isChecked && VirtualPermissionManager.checkClonePermission(this, info, perm) != PackageManager.PERMISSION_GRANTED) {
                try {
                    startActivityForResult(
                            VirtualPermissionManager.buildSpecialPermissionSettingsIntent(this, perm),
                            REQ_SPECIAL_SETTINGS);
                } catch (Throwable t) {
                    SandboxLog.w(TAG, "Failed opening overlay settings: " + t.getMessage());
                }
            }
            updateOverlayRowVisual();
        });
        row.addView(overlaySwitch);
        card.addView(row);
        updateOverlayRowVisual();
        return card;
    }

    private LinearLayout buildCloneRootCard() {
        LinearLayout card = createSpecCard(12);
        LinearLayout row = createSpecRowContainer();

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView label = new TextView(this);
        label.setText(R.string.clone_root_title);
        label.setTextColor(GlassUi.COLOR_WHITE);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        label.setTypeface(GlassUi.fontMedium());
        textCol.addView(label);

        rootAccessSubtitle = new TextView(this);
        rootAccessSubtitle.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        rootAccessSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        rootAccessSubtitle.setTypeface(GlassUi.fontRegular());
        textCol.addView(rootAccessSubtitle);

        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textLp.setMarginEnd(GlassUi.dp(this, 12));
        row.addView(textCol, textLp);

        rootAccessSwitch = new GlassUi.GlassSwitch(this, info.rootEnabled);
        rootAccessSwitch.setOnSwitchChangedListener(isChecked -> {
            info.rootEnabled = isChecked;
            VirtualAppRepository.getInstance(this).updateClone(info);
            VirtualProcessTracker.stopCloneProcess(this, info);
            updateCloneRootVisual();
            SandboxLog.i(TAG, "Clone root access changed clone=" + info.packageName
                    + " slot=:p" + info.processSlot + " -> " + isChecked);
        });
        row.addView(rootAccessSwitch);
        card.addView(row);
        updateCloneRootVisual();
        return card;
    }

    private LinearLayout buildClearDataCard() {
        LinearLayout card = createSpecCard(12);
        LinearLayout row = createSpecRowContainer();
        GlassUi.applyPressAnimation(row);

        TextView label = new TextView(this);
        label.setText(R.string.action_clear_data);
        label.setTextColor(GlassUi.COLOR_DANGER);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        label.setTypeface(GlassUi.fontMedium());
        label.setGravity(Gravity.CENTER);
        row.addView(label, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        row.setOnClickListener(v -> showClearDataConfirmDialog());
        card.addView(row);
        return card;
    }

    private void showClearDataConfirmDialog() {
        GlassUi.applyBackdropBlur(rootContainer, true);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22, 0xD916243E));
        int pad = GlassUi.dp(this, 20);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(getString(R.string.clear_data_confirm_title, info.appName));
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(GlassUi.fontBold());
        title.setGravity(Gravity.CENTER);
        card.addView(title);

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

        TextView confirmBtn = new TextView(this);
        confirmBtn.setText(R.string.action_clear_data);
        confirmBtn.setTextColor(GlassUi.COLOR_DANGER);
        confirmBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        confirmBtn.setTypeface(GlassUi.fontBold());
        confirmBtn.setGravity(Gravity.CENTER);
        confirmBtn.setBackground(GlassUi.createGlassSurface(this, 16, 0x26FF453A));
        GlassUi.applyPressAnimation(confirmBtn);
        confirmBtn.setOnClickListener(v -> {
            dialog.dismiss();
            runClearDataInBackground();
        });
        btnRow.addView(confirmBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f));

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
        dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(rootContainer, false));
        dialog.show();
    }

    private void runClearDataInBackground() {
        FrameLayout spinner = new FrameLayout(this);
        spinner.setBackgroundColor(0x880B1220);
        spinner.setClickable(true);
        ProgressBar pb = new ProgressBar(this);
        FrameLayout.LayoutParams pbLp = new FrameLayout.LayoutParams(
                GlassUi.dp(this, 44), GlassUi.dp(this, 44));
        pbLp.gravity = Gravity.CENTER;
        spinner.addView(pb, pbLp);
        rootContainer.addView(spinner, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        executor.execute(() -> {
            VirtualAppRepository.getInstance(getApplicationContext()).clearCloneData(cloneId);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                rootContainer.removeView(spinner);
                Toast.makeText(PermissionsActivity.this,
                        getString(R.string.clear_data_done, info.appName),
                        Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void onGroupSwitchChanged(VirtualPermissionManager.PermissionGroupSpec group, boolean isChecked) {
        if (!isChecked) {
            VirtualPermissionManager.setGroupPermission(this, cloneId, group, false);
            for (String p : group.permissions) {
                if (p != null) info.permissionOverrides.put(p, false);
            }
            updateGroupRowVisual(group);
            return;
        }

        List<String> runtimeNeeded = new ArrayList<>();
        boolean permanentlyDenied = false;
        for (String p : group.permissions) {
            if (!VirtualPermissionManager.isPermissionApplicableOnDevice(p)) {
                continue;
            }
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                if (info.askedPermissions.contains(p) && !shouldShowRequestPermissionRationale(p)) {
                    permanentlyDenied = true;
                }
                runtimeNeeded.add(p);
            }
        }

        VirtualPermissionManager.setGroupPermission(this, cloneId, group, true);
        for (String p : group.permissions) {
            if (p != null) {
                info.permissionOverrides.put(p, true);
                if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) {
                    info.askedPermissions.remove(p);
                }
            }
        }

        if (runtimeNeeded.isEmpty()) {
            updateGroupRowVisual(group);
            return;
        }

        if (permanentlyDenied) {
            Toast.makeText(this, R.string.perm_settings_redirect, Toast.LENGTH_SHORT).show();
            Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            settings.setData(Uri.parse("package:" + getPackageName()));
            startActivityForResult(settings, REQ_SPECIAL_SETTINGS);
            return;
        }

        Intent proxy = new Intent(this, PermissionProxyActivity.class);
        proxy.putExtra(PermissionProxyActivity.EXTRA_MODE, PermissionProxyActivity.MODE_PERMISSIONS);
        proxy.putExtra(PermissionProxyActivity.EXTRA_PERMISSIONS, runtimeNeeded.toArray(new String[0]));
        proxy.putExtra(PermissionProxyActivity.EXTRA_ASKED_BEFORE, info.askedPermissions.toArray(new String[0]));
        proxy.putExtra(PermissionProxyActivity.EXTRA_ALLOW_SETTINGS_REDIRECT, true);
        proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_ID, info.cloneId);
        proxy.putExtra(PermissionProxyActivity.EXTRA_CLONE_PKG, info.packageName);
        proxy.putExtra(PermissionProxyActivity.EXTRA_SLOT, info.processSlot);
        proxy.putExtra(PermissionProxyActivity.EXTRA_RESULT_RECEIVER, new android.os.ResultReceiver(new Handler(getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                String[] newlyAsked = resultData != null ? resultData.getStringArray(PermissionProxyActivity.EXTRA_NEWLY_ASKED) : null;
                VirtualAppRepository repo = VirtualAppRepository.getInstance(PermissionsActivity.this);
                VirtualAppInfo latest = repo.getCloneById(cloneId);
                if (latest != null) {
                    if (newlyAsked != null) {
                        for (String a : newlyAsked) {
                            if (a != null) latest.askedPermissions.add(a);
                        }
                    }
                    repo.updateClone(latest);
                    info = latest;
                }
                refreshAllSwitches();
            }
        });
        startActivity(proxy);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SAF_TREE && resultCode == RESULT_OK && data != null && info != null) {
            SafStorageHelper.handleTreeResultIntent(
                    this, data, info.cloneId, info.packageName, info.processSlot);
            VirtualAppInfo refreshed = VirtualAppRepository.getInstance(this).getCloneById(cloneId);
            if (refreshed != null) info = refreshed;
            updateStorageStatus();
        }
        refreshAllSwitches();
    }

    private void updateStorageStatus() {
        String preferredRel = (info != null && VirtualLauncher.isFreeFirePackage(info.packageName))
                ? SafStorageHelper.REL_GARENA_MSDK : "";
        Uri grantedTree = SafStorageHelper.findPersistedTreeUri(this, preferredRel);
        if (grantedTree == null) {
            grantedTree = SafStorageHelper.findPersistedTreeUri(this, "");
        }
        if (storageSubtitle != null) {
            String base = VirtualPermissionManager.isAllFilesAccessGranted()
                    ? getString(R.string.storage_access_full_sub)
                    : getString(R.string.storage_access_scoped_sub);
            if (grantedTree != null) {
                storageSubtitle.setText(base + " • " + getString(
                        R.string.storage_saf_granted_sub, SafStorageHelper.describeTreeUri(grantedTree)));
            } else {
                storageSubtitle.setText(base);
            }
        }
        if (safFolderBtn != null) {
            safFolderBtn.setText(grantedTree != null
                    ? getString(R.string.storage_saf_granted_sub, SafStorageHelper.describeTreeUri(grantedTree))
                    : getString(R.string.storage_saf_grant_btn));
        }
        if (allFilesBtn != null) {
            boolean showBtn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && !VirtualPermissionManager.isAllFilesAccessGranted();
            allFilesBtn.setVisibility(showBtn ? View.VISIBLE : View.GONE);
        }
    }

    private boolean isGroupSwitchAllowed(VirtualPermissionManager.PermissionGroupSpec group) {
        return VirtualPermissionManager.isGroupPermissionGranted(this, info, group);
    }

    private void refreshAllSwitches() {
        for (VirtualPermissionManager.PermissionGroupSpec group : VirtualPermissionManager.PERMISSION_GROUPS) {
            updateGroupRowVisual(group);
        }
        updateOverlayRowVisual();
        updateCloneRootVisual();
    }

    private void updateGroupRowVisual(VirtualPermissionManager.PermissionGroupSpec group) {
        GlassUi.GlassSwitch sw = groupSwitches.get(group);
        TextView sub = groupSubtitles.get(group);
        boolean switchAllowed = isGroupSwitchAllowed(group);
        if (sw != null && sw.isChecked() != switchAllowed) {
            sw.setChecked(switchAllowed, true);
        }
        if (sub != null) {
            sub.setText(switchAllowed ? getString(R.string.perm_allowed) : getString(R.string.perm_not_allowed));
        }
    }

    private void updateOverlayRowVisual() {
        String perm = Manifest.permission.SYSTEM_ALERT_WINDOW;
        boolean allowed = VirtualPermissionManager.checkClonePermission(this, info, perm)
                == PackageManager.PERMISSION_GRANTED;
        if (overlaySwitch != null && overlaySwitch.isChecked() != allowed) {
            overlaySwitch.setChecked(allowed, true);
        }
        if (overlaySubtitle != null) {
            overlaySubtitle.setText(allowed ? getString(R.string.perm_allowed) : getString(R.string.perm_not_allowed));
        }
    }

    private void updateCloneRootVisual() {
        if (rootAccessSwitch != null && rootAccessSwitch.isChecked() != info.rootEnabled) {
            rootAccessSwitch.setChecked(info.rootEnabled, true);
        }
        if (rootAccessSubtitle != null) {
            rootAccessSubtitle.setText(info.rootEnabled
                    ? getString(R.string.clone_root_on_sub)
                    : getString(R.string.clone_root_off_sub));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_GROUP_PERM && permissions != null && grantResults != null) {
            for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
                boolean granted = grantResults[i] == PackageManager.PERMISSION_GRANTED;
                VirtualPermissionManager.setClonePermission(this, cloneId, permissions[i], granted);
            }
            VirtualAppInfo refreshed = VirtualAppRepository.getInstance(this).getCloneById(cloneId);
            if (refreshed != null) info = refreshed;
            refreshAllSwitches();
        }
    }

    @Override
    protected void onDestroy() {
        executor.shutdownNow();
        super.onDestroy();
    }
}
