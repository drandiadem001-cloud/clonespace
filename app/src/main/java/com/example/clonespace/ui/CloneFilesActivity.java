package com.example.clonespace.ui;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.example.R;
import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;
import com.example.clonespace.log.SandboxLog;
import com.example.clonespace.perm.SafStorageHelper;
import com.example.clonespace.perm.VirtualPermissionManager;
import com.example.clonespace.stub.CloneFileProvider;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-app File & Data Explorer for each cloned app + direct Phone Storage bridge:
 * - Quick tabs for App Root, Data, Files, Databases, Prefs, Android/data, Garena/Guest, OBB, Libs, and Phone Files.
 * - Full guest account file support (e.g. Free Fire guest100067.dat): copy directly to/from any phone folder
 *   (/storage/emulated/0, Download, Documents, com.garena.msdk), save to Downloads via MediaStore,
 *   open/share via CloneFileProvider content:// URIs, or fall back seamlessly when OEM DocumentsUI is unavailable.
 */
public final class CloneFilesActivity extends Activity {
    private static final String TAG = "CloneFilesActivity";
    public static final String EXTRA_CLONE_ID = "clone_id";
    private static final int REQ_IMPORT_FILE = 9201;
    private static final int REQ_EXPORT_FILE = 9202;
    private static final int REQ_STORAGE_PERMS = 9203;
    private static final int REQ_OPEN_TREE_EXPORT = 9204;
    private static final int REQ_OPEN_TREE_IMPORT = 9205;

    private static final class ShortcutTab {
        final String label;
        final File dir;
        TextView chipView;

        ShortcutTab(String label, File dir) {
            this.label = label;
            this.dir = dir;
        }
    }

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);

    private String cloneId;
    private VirtualAppInfo info;
    private File cloneRootDir;
    private File garenaDir;
    private File phoneRootDir;
    private File lastCloneDir;
    private File activeTabRoot;
    private File currentDir;
    private File pendingExportFile;
    private File pendingSafExportFile;

    private final List<ShortcutTab> tabs = new ArrayList<>();
    private FrameLayout rootContainer;
    private LinearLayout mainColumn;
    private LinearLayout tabsRow;
    private LinearLayout permBanner;
    private TextView pathView;
    private TextView upButton;
    private LinearLayout filesListLayout;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CompatUtils.enableEdgeToEdge(this);

        cloneId = getIntent().getStringExtra(EXTRA_CLONE_ID);
        VirtualAppRepository repo = VirtualAppRepository.getInstance(this);
        info = repo.getCloneById(cloneId);
        if (info == null) {
            finish();
            return;
        }

        cloneRootDir = repo.getCloneRootDir(info.cloneId);
        if (!TextUtils.isEmpty(info.dataDir)) {
            VirtualAppRepository.ensureSandboxSubdirs(new File(info.dataDir), info.packageName);
        }
        if (!TextUtils.isEmpty(info.obbDir)) {
            File obb = new File(info.obbDir);
            if (!obb.exists()) {
                //noinspection ResultOfMethodCallIgnored
                obb.mkdirs();
            }
        }
        phoneRootDir = resolvePhoneRootDir();

        initTabs();
        activeTabRoot = !TextUtils.isEmpty(info.dataDir) ? new File(info.dataDir) : cloneRootDir;
        currentDir = activeTabRoot;
        lastCloneDir = activeTabRoot;

        buildUi();
        selectTabByDir(activeTabRoot);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionBannerVisibility();
        if (currentDir != null) {
            reloadCurrentDir();
        }
    }

    private File resolvePhoneRootDir() {
        try {
            File env = Environment.getExternalStorageDirectory();
            if (env != null) return env;
        } catch (Throwable ignored) {
        }
        return new File("/storage/emulated/0");
    }

    private void initTabs() {
        tabs.clear();
        tabs.add(new ShortcutTab(getString(R.string.files_tab_root), cloneRootDir));
        if (!TextUtils.isEmpty(info.dataDir)) {
            File data = new File(info.dataDir);
            tabs.add(new ShortcutTab(getString(R.string.files_tab_data), data));
            tabs.add(new ShortcutTab(getString(R.string.files_tab_files), new File(data, "files")));
            tabs.add(new ShortcutTab(getString(R.string.files_tab_db), new File(data, "databases")));
            tabs.add(new ShortcutTab(getString(R.string.files_tab_prefs), new File(data, "shared_prefs")));
            tabs.add(new ShortcutTab(getString(R.string.files_tab_ext_data), new File(data, "external_data")));

            garenaDir = resolveGarenaDir(data);
            tabs.add(new ShortcutTab(getString(R.string.files_tab_garena), garenaDir));
        } else {
            garenaDir = new File(cloneRootDir, "sdcard/com.garena.msdk");
            tabs.add(new ShortcutTab(getString(R.string.files_tab_garena), garenaDir));
        }
        if (!TextUtils.isEmpty(info.obbDir)) {
            tabs.add(new ShortcutTab(getString(R.string.files_tab_obb), new File(info.obbDir)));
        }
        if (!TextUtils.isEmpty(info.nativeLibDir)) {
            tabs.add(new ShortcutTab(getString(R.string.files_tab_lib), new File(info.nativeLibDir)));
        }
        tabs.add(new ShortcutTab(getString(R.string.files_tab_phone), phoneRootDir));
    }

    private File resolveGarenaDir(File dataDir) {
        File isolatedGarena = new File(dataDir, "sdcard/com.garena.msdk");
        if (!isolatedGarena.exists()) {
            //noinspection ResultOfMethodCallIgnored
            isolatedGarena.mkdirs();
        }
        if (info.sharedStorage && hasPhoneStoragePermission()) {
            try {
                File ext = resolvePhoneRootDir();
                if (ext != null && ext.canWrite()) {
                    File sharedGarena = new File(ext, "com.garena.msdk");
                    if (sharedGarena.exists() || sharedGarena.mkdirs()) {
                        return sharedGarena;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return isolatedGarena;
    }

    private boolean isPhoneFilesTab() {
        return phoneRootDir != null && phoneRootDir.equals(activeTabRoot);
    }

    private boolean hasPhoneStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPhoneStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            VirtualPermissionManager.openAllFilesAccessSettings(this);
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_STORAGE_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE_PERMS) {
            updatePermissionBannerVisibility();
            reloadCurrentDir();
        }
    }

    private void updatePermissionBannerVisibility() {
        if (permBanner == null) return;
        boolean show = isPhoneFilesTab() && !hasPhoneStoragePermission();
        permBanner.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void buildUi() {
        rootContainer = new FrameLayout(this);
        rootContainer.setBackground(GlassUi.createBackgroundGradient());

        mainColumn = new LinearLayout(this);
        mainColumn.setOrientation(LinearLayout.VERTICAL);

        // Header: Squircle icon + title on START, 40dp glass back button on TOP-RIGHT
        FrameLayout headerWrapper = new FrameLayout(this);
        headerWrapper.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);

        LinearLayout infoRow = new LinearLayout(this);
        infoRow.setOrientation(LinearLayout.HORIZONTAL);
        infoRow.setGravity(Gravity.CENTER_VERTICAL);
        infoRow.setLayoutDirection(LocaleHelper.isArabic(this)
                ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);

        SquircleIconView appIcon = new SquircleIconView(this);
        Bitmap bmp = info.iconPath != null ? BitmapFactory.decodeFile(info.iconPath) : null;
        appIcon.setIconBitmap(bmp);
        appIcon.setContentDescription(info.appName);
        infoRow.addView(appIcon, new LinearLayout.LayoutParams(GlassUi.dp(this, 44), GlassUi.dp(this, 44)));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleView = new TextView(this);
        titleView.setText(getString(R.string.files_title_format, info.appName));
        titleView.setTextColor(GlassUi.COLOR_WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        titleView.setTypeface(GlassUi.fontBold());
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleView);

        TextView pkgView = new TextView(this);
        pkgView.setText(info.packageName);
        pkgView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        pkgView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pkgView.setTypeface(GlassUi.fontRegular());
        pkgView.setSingleLine(true);
        pkgView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(pkgView);

        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleColLp.setMarginStart(GlassUi.dp(this, 10));
        infoRow.addView(titleCol, titleColLp);

        FrameLayout.LayoutParams infoLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        infoLp.gravity = Gravity.LEFT | Gravity.CENTER_VERTICAL;
        infoLp.rightMargin = GlassUi.dp(this, 56);
        headerWrapper.addView(infoRow, infoLp);

        ImageView backBtn = new ImageView(this);
        backBtn.setImageDrawable(GlassUi.createBackIcon(this, 18, GlassUi.COLOR_WHITE));
        backBtn.setScaleType(ImageView.ScaleType.CENTER);
        backBtn.setBackground(GlassUi.createGlassCircle(this));
        backBtn.setContentDescription(getString(R.string.action_back));
        GlassUi.applyPressAnimation(backBtn);
        backBtn.setOnClickListener(v -> finish());
        FrameLayout.LayoutParams backLp = new FrameLayout.LayoutParams(
                GlassUi.dp(this, 40), GlassUi.dp(this, 40));
        backLp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
        headerWrapper.addView(backBtn, backLp);

        mainColumn.addView(headerWrapper);

        // Horizontal quick-location chips
        HorizontalScrollView tabsScroll = new HorizontalScrollView(this);
        tabsScroll.setHorizontalScrollBarEnabled(false);
        tabsScroll.setClipToPadding(false);
        tabsScroll.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 4), GlassUi.dp(this, 16), GlassUi.dp(this, 8));

        tabsRow = new LinearLayout(this);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < tabs.size(); i++) {
            final ShortcutTab tab = tabs.get(i);
            TextView chip = new TextView(this);
            chip.setText(tab.label);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            chip.setTypeface(GlassUi.fontMedium());
            chip.setGravity(Gravity.CENTER);
            chip.setMinHeight(GlassUi.dp(this, 36));
            chip.setPadding(GlassUi.dp(this, 14), 0, GlassUi.dp(this, 14), 0);
            GlassUi.applyPressAnimation(chip);
            chip.setOnClickListener(v -> selectTabByDir(tab.dir));
            tab.chipView = chip;

            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 36));
            if (i > 0) chipLp.setMarginStart(GlassUi.dp(this, 8));
            tabsRow.addView(chip, chipLp);
        }
        tabsScroll.addView(tabsRow);
        mainColumn.addView(tabsScroll);

        // Current path pill + Up button
        LinearLayout pathBar = new LinearLayout(this);
        pathBar.setOrientation(LinearLayout.HORIZONTAL);
        pathBar.setGravity(Gravity.CENTER_VERTICAL);
        pathBar.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 2), GlassUi.dp(this, 16), GlassUi.dp(this, 8));

        pathView = new TextView(this);
        pathView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        pathView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pathView.setTypeface(GlassUi.fontRegular());
        pathView.setSingleLine(true);
        pathView.setEllipsize(TextUtils.TruncateAt.START);
        pathView.setTextDirection(View.TEXT_DIRECTION_LTR);
        pathView.setBackground(GlassUi.createGlassSurface(this, 12, 0x18FFFFFF));
        pathView.setPadding(GlassUi.dp(this, 12), GlassUi.dp(this, 8), GlassUi.dp(this, 12), GlassUi.dp(this, 8));
        LinearLayout.LayoutParams pathLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        pathLp.setMarginEnd(GlassUi.dp(this, 8));
        pathBar.addView(pathView, pathLp);

        upButton = new TextView(this);
        upButton.setText(R.string.files_btn_up);
        upButton.setTextColor(GlassUi.COLOR_WHITE);
        upButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        upButton.setTypeface(GlassUi.fontMedium());
        upButton.setGravity(Gravity.CENTER);
        upButton.setBackground(GlassUi.createGlassSurface(this, 12));
        upButton.setMinHeight(GlassUi.dp(this, 36));
        upButton.setPadding(GlassUi.dp(this, 14), 0, GlassUi.dp(this, 14), 0);
        GlassUi.applyPressAnimation(upButton);
        upButton.setOnClickListener(v -> navigateUp());
        pathBar.addView(upButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 36)));

        mainColumn.addView(pathBar);

        // Storage permission banner (shown on Phone Files tab when All-Files Access is not yet granted)
        permBanner = new LinearLayout(this);
        permBanner.setOrientation(LinearLayout.HORIZONTAL);
        permBanner.setGravity(Gravity.CENTER_VERTICAL);
        permBanner.setBackground(GlassUi.createGlassSurface(this, 14, 0x33FF9F0A));
        permBanner.setPadding(GlassUi.dp(this, 14), GlassUi.dp(this, 10), GlassUi.dp(this, 14), GlassUi.dp(this, 10));

        TextView bannerMsg = new TextView(this);
        bannerMsg.setText(R.string.files_perm_banner_text);
        bannerMsg.setTextColor(GlassUi.COLOR_WHITE);
        bannerMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        bannerMsg.setTypeface(GlassUi.fontRegular());
        LinearLayout.LayoutParams bMsgLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bMsgLp.setMarginEnd(GlassUi.dp(this, 10));
        permBanner.addView(bannerMsg, bMsgLp);

        TextView grantBtn = new TextView(this);
        grantBtn.setText(R.string.files_perm_grant_btn);
        grantBtn.setTextColor(GlassUi.COLOR_WHITE);
        grantBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        grantBtn.setTypeface(GlassUi.fontBold());
        grantBtn.setGravity(Gravity.CENTER);
        grantBtn.setMinHeight(GlassUi.dp(this, 36));
        grantBtn.setPadding(GlassUi.dp(this, 12), 0, GlassUi.dp(this, 12), 0);
        grantBtn.setBackground(GlassUi.createGlassSurface(this, 10, 0x475AC8FA));
        GlassUi.applyPressAnimation(grantBtn);
        grantBtn.setOnClickListener(v -> requestPhoneStoragePermission());
        permBanner.addView(grantBtn);

        LinearLayout.LayoutParams bannerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bannerLp.setMargins(GlassUi.dp(this, 16), 0, GlassUi.dp(this, 16), GlassUi.dp(this, 8));
        permBanner.setVisibility(View.GONE);
        mainColumn.addView(permBanner, bannerLp);

        // Scrollable file listing card
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 4), GlassUi.dp(this, 16), GlassUi.dp(this, 12));

        filesListLayout = new LinearLayout(this);
        filesListLayout.setOrientation(LinearLayout.VERTICAL);
        filesListLayout.setBackground(GlassUi.createSpecCardSurface(this, 22));
        scroll.addView(filesListLayout, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        mainColumn.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom glass action bar: New Folder + Import File
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 8), GlassUi.dp(this, 16), GlassUi.dp(this, 14));

        TextView newFolderBtn = new TextView(this);
        newFolderBtn.setText(R.string.files_btn_new_folder);
        newFolderBtn.setTextColor(GlassUi.COLOR_WHITE);
        newFolderBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        newFolderBtn.setTypeface(GlassUi.fontMedium());
        newFolderBtn.setGravity(Gravity.CENTER);
        newFolderBtn.setBackground(GlassUi.createGlassSurface(this, 16));
        GlassUi.applyPressAnimation(newFolderBtn);
        newFolderBtn.setOnClickListener(v -> showNewFolderDialog());
        LinearLayout.LayoutParams nfLp = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f);
        nfLp.setMarginEnd(GlassUi.dp(this, 10));
        bottomBar.addView(newFolderBtn, nfLp);

        TextView importBtn = new TextView(this);
        importBtn.setText(R.string.files_btn_import);
        importBtn.setTextColor(GlassUi.COLOR_WHITE);
        importBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        importBtn.setTypeface(GlassUi.fontBold());
        importBtn.setBackground(GlassUi.createGlassSurface(this, 16, 0x385AC8FA));
        importBtn.setGravity(Gravity.CENTER);
        GlassUi.applyPressAnimation(importBtn);
        importBtn.setOnClickListener(v -> launchImportPicker());
        bottomBar.addView(importBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f));

        mainColumn.addView(bottomBar);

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
            bottomBar.setPadding(
                    left + GlassUi.dp(this, 16),
                    GlassUi.dp(this, 8),
                    right + GlassUi.dp(this, 16),
                    bottom + GlassUi.dp(this, 14));
            return insets;
        });

        rootContainer.addView(mainColumn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(rootContainer);
        rootContainer.requestApplyInsets();
    }

    private void selectTabByDir(File dir) {
        if (dir == null) return;
        if (!dir.equals(phoneRootDir) && !dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        activeTabRoot = dir;
        currentDir = dir;
        if (!isPhoneFilesTab()) {
            lastCloneDir = dir;
        }
        for (ShortcutTab tab : tabs) {
            boolean active = dir.equals(tab.dir);
            applyChipStyle(tab.chipView, active);
        }
        updatePermissionBannerVisibility();
        reloadCurrentDir();
    }

    private void applyChipStyle(TextView chip, boolean active) {
        if (chip == null) return;
        if (active) {
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.RECTANGLE);
            gd.setColor(0x475AC8FA);
            gd.setStroke(Math.max(1, GlassUi.dp(this, 1)), GlassUi.COLOR_ACCENT_BLUE);
            gd.setCornerRadius(GlassUi.dpf(this, 18));
            chip.setBackground(gd);
            chip.setTextColor(GlassUi.COLOR_WHITE);
        } else {
            chip.setBackground(GlassUi.createGlassSurface(this, 18, 0x18FFFFFF));
            chip.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        }
    }

    private boolean canNavigateUp() {
        if (currentDir == null || activeTabRoot == null) return false;
        return !currentDir.equals(activeTabRoot) && currentDir.getParentFile() != null;
    }

    private void navigateUp() {
        if (!canNavigateUp()) return;
        File parent = currentDir.getParentFile();
        if (parent != null) {
            currentDir = parent;
            if (!isPhoneFilesTab()) {
                lastCloneDir = parent;
            }
            reloadCurrentDir();
        }
    }

    private void reloadCurrentDir() {
        if (currentDir == null) return;
        if (!isPhoneFilesTab()) {
            lastCloneDir = currentDir;
        }
        if (pathView != null) {
            pathView.setText(formatDisplayPath(currentDir));
        }
        if (upButton != null) {
            boolean enabled = canNavigateUp();
            upButton.setEnabled(enabled);
            upButton.setAlpha(enabled ? 1.0f : 0.4f);
        }
        if (filesListLayout == null) return;
        filesListLayout.removeAllViews();

        File[] children = currentDir.listFiles();
        if (children == null || children.length == 0) {
            TextView empty = new TextView(this);
            empty.setText(R.string.files_empty);
            empty.setTextColor(GlassUi.COLOR_WHITE_MUTED);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            empty.setTypeface(GlassUi.fontRegular());
            empty.setGravity(Gravity.CENTER);
            int pad = GlassUi.dp(this, 28);
            empty.setPadding(pad, pad, pad, pad);
            filesListLayout.addView(empty, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            return;
        }

        Arrays.sort(children, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) {
                return a.isDirectory() ? -1 : 1;
            }
            return a.getName().compareToIgnoreCase(b.getName());
        });

        for (int i = 0; i < children.length; i++) {
            filesListLayout.addView(buildFileRow(children[i]));
            if (i < children.length - 1) {
                filesListLayout.addView(GlassUi.createHairlineDivider(this, 16));
            }
        }
    }

    private View buildFileRow(File file) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(GlassUi.dp(this, 60));
        row.setPadding(GlassUi.dp(this, 16), GlassUi.dp(this, 10), GlassUi.dp(this, 16), GlassUi.dp(this, 10));

        ImageView icon = new ImageView(this);
        if (file.isDirectory()) {
            icon.setImageDrawable(GlassUi.createFolderIcon(this, 22, GlassUi.COLOR_ACCENT_BLUE));
        } else {
            GradientDrawable badge = new GradientDrawable();
            badge.setShape(GradientDrawable.RECTANGLE);
            badge.setColor(0x24FFFFFF);
            badge.setStroke(Math.max(1, GlassUi.dp(this, 1)), 0x47FFFFFF);
            badge.setCornerRadius(GlassUi.dpf(this, 6));
            icon.setImageDrawable(badge);
        }
        icon.setContentDescription(null);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                GlassUi.dp(this, 24), GlassUi.dp(this, 24));
        iconLp.setMarginEnd(GlassUi.dp(this, 12));
        row.addView(icon, iconLp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView nameView = new TextView(this);
        nameView.setText(file.getName());
        nameView.setTextColor(GlassUi.COLOR_WHITE);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        nameView.setTypeface(GlassUi.fontMedium());
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        textCol.addView(nameView);

        TextView metaView = new TextView(this);
        metaView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        metaView.setTypeface(GlassUi.fontRegular());
        metaView.setSingleLine(true);
        if (file.isDirectory()) {
            File[] inner = file.listFiles();
            int count = inner != null ? inner.length : 0;
            metaView.setText(count + " " + (count == 1 ? "item" : "items")
                    + "  •  " + dateFmt.format(new Date(file.lastModified())));
        } else {
            metaView.setText(formatBytes(file.length()) + "  •  " + dateFmt.format(new Date(file.lastModified())));
        }
        textCol.addView(metaView);

        row.addView(textCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        GlassUi.applyPressAnimation(row);
        row.setOnClickListener(v -> {
            if (file.isDirectory()) {
                currentDir = file;
                if (!isPhoneFilesTab()) {
                    lastCloneDir = file;
                }
                reloadCurrentDir();
            } else {
                showFileActionsDialog(file);
            }
        });
        row.setOnLongClickListener(v -> {
            showFileActionsDialog(file);
            return true;
        });
        return row;
    }

    private TextView buildDialogActionButton(String text, int bgColor, int textColor, boolean bold, View.OnClickListener click) {
        TextView btn = new TextView(this);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btn.setTypeface(bold ? GlassUi.fontBold() : GlassUi.fontMedium());
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(GlassUi.createGlassSurface(this, 16, bgColor));
        GlassUi.applyPressAnimation(btn);
        btn.setOnClickListener(click);
        return btn;
    }

    private LinearLayout.LayoutParams dialogBtnLp(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 48));
        lp.topMargin = GlassUi.dp(this, topMarginDp);
        return lp;
    }

    private void showFileActionsDialog(File file) {
        GlassUi.applyBackdropBlur(rootContainer, true);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22, 0xD916243E));
        int pad = GlassUi.dp(this, 20);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(file.getName());
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(GlassUi.fontBold());
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        if (!file.isDirectory()) {
            if (!isPhoneFilesTab()) {
                String recommendedRel = SafStorageHelper.recommendedTreeRelativePath(info, file);
                Uri grantedTree = SafStorageHelper.findPersistedTreeUri(this, recommendedRel);
                int nextMargin = 16;

                if (grantedTree != null) {
                    card.addView(buildDialogActionButton(
                            getString(R.string.files_action_quick_place_saf,
                                    SafStorageHelper.describeTreeUri(grantedTree)),
                            0x4230D158,
                            GlassUi.COLOR_WHITE,
                            true,
                            v -> {
                                dialog.dismiss();
                                writeFileToSafTreeAsync(file, grantedTree);
                            }), dialogBtnLp(nextMargin));
                    nextMargin = 10;
                }

                // Native Android DocumentsUI ("Use This Folder / استخدام هذا المجلد")
                card.addView(buildDialogActionButton(
                        getString(R.string.files_action_place_via_picker),
                        0x425AC8FA,
                        GlassUi.COLOR_WHITE,
                        true,
                        v -> {
                            dialog.dismiss();
                            launchSafFolderPlacePicker(file);
                        }), dialogBtnLp(nextMargin));

                // Direct Copy to Phone Storage Folder
                card.addView(buildDialogActionButton(
                        getString(R.string.files_action_copy_to_phone),
                        0x24FFFFFF,
                        GlassUi.COLOR_WHITE,
                        false,
                        v -> {
                            dialog.dismiss();
                            showPhoneFolderPickerDialog(file);
                        }), dialogBtnLp(10));

                // Direct Save to Downloads via MediaStore (works without All-Files access)
                card.addView(buildDialogActionButton(
                        getString(R.string.files_save_downloads_mediastore),
                        0x2B30D158,
                        GlassUi.COLOR_WHITE,
                        false,
                        v -> {
                            dialog.dismiss();
                            saveFileToDownloads(file);
                        }), dialogBtnLp(10));

                // System SAF single-file Export
                card.addView(buildDialogActionButton(
                        getString(R.string.files_action_export_system),
                        0x24FFFFFF,
                        GlassUi.COLOR_WHITE,
                        false,
                        v -> {
                            dialog.dismiss();
                            launchExportPicker(file);
                        }), dialogBtnLp(10));
            } else {
                // In Phone Files tab: Copy directly into Garena/Guest folder or active Clone folder
                if (garenaDir != null) {
                    card.addView(buildDialogActionButton(
                            getString(R.string.files_action_copy_to_guest),
                            0x425AC8FA,
                            GlassUi.COLOR_WHITE,
                            true,
                            v -> {
                                dialog.dismiss();
                                copyFileBetweenDirs(file, garenaDir);
                            }), dialogBtnLp(16));
                }
                if (lastCloneDir != null && !lastCloneDir.equals(garenaDir)) {
                    card.addView(buildDialogActionButton(
                            getString(R.string.files_action_copy_to_clone),
                            0x2B30D158,
                            GlassUi.COLOR_WHITE,
                            false,
                            v -> {
                                dialog.dismiss();
                                copyFileBetweenDirs(file, lastCloneDir);
                            }), dialogBtnLp(garenaDir != null ? 10 : 16));
                }
            }

            // Open / Share File via CloneFileProvider content:// URI
            card.addView(buildDialogActionButton(
                    getString(R.string.files_action_share_open),
                    0x24FFFFFF,
                    GlassUi.COLOR_WHITE,
                    false,
                    v -> {
                        dialog.dismiss();
                        openOrShareFile(file);
                    }), dialogBtnLp(10));
        }

        boolean canDelete = !file.equals(phoneRootDir) && !file.equals(cloneRootDir);
        if (canDelete) {
            card.addView(buildDialogActionButton(
                    getString(R.string.action_delete),
                    0x26FF453A,
                    GlassUi.COLOR_DANGER,
                    true,
                    v -> {
                        dialog.dismiss();
                        VirtualAppRepository.deleteRecursively(file);
                        Toast.makeText(this, getString(R.string.files_deleted_toast, file.getName()), Toast.LENGTH_SHORT).show();
                        reloadCurrentDir();
                    }), dialogBtnLp(file.isDirectory() ? 16 : 10));
        }

        card.addView(buildDialogActionButton(
                getString(R.string.action_cancel),
                0x1AFFFFFF,
                GlassUi.COLOR_WHITE_MUTED,
                false,
                v -> dialog.dismiss()), dialogBtnLp(10));

        dialog.setContentView(card);
        configureGlassDialogWindow(dialog);
        dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(rootContainer, false));
        dialog.show();
    }

    private void showPhoneFolderPickerDialog(File srcFile) {
        GlassUi.applyBackdropBlur(rootContainer, true);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22, 0xE616243E));
        int pad = GlassUi.dp(this, 18);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.files_pick_phone_folder);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(GlassUi.fontBold());
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File defaultDest = new File(downloadsDir, "CloneSpace");
        File garenaPhoneDir = new File(phoneRootDir, "com.garena.msdk");
        File documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);

        final File[] browseDir = new File[]{
                (hasPhoneStoragePermission() ? phoneRootDir : defaultDest)
        };
        if (!browseDir[0].exists() && browseDir[0].equals(defaultDest)) {
            //noinspection ResultOfMethodCallIgnored
            defaultDest.mkdirs();
        }

        // Quick destination shortcut chips
        HorizontalScrollView chipsScroll = new HorizontalScrollView(this);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipsRow = new LinearLayout(this);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setPadding(0, GlassUi.dp(this, 10), 0, GlassUi.dp(this, 6));

        TextView dlgPathView = new TextView(this);
        LinearLayout folderList = new LinearLayout(this);
        Runnable[] refreshHolder = new Runnable[1];

        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_downloads), downloadsDir, v -> {
            browseDir[0] = downloadsDir;
            refreshHolder[0].run();
        });
        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_garena), garenaPhoneDir, v -> {
            if (!garenaPhoneDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                garenaPhoneDir.mkdirs();
            }
            browseDir[0] = garenaPhoneDir.exists() ? garenaPhoneDir : phoneRootDir;
            refreshHolder[0].run();
        });
        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_documents), documentsDir, v -> {
            browseDir[0] = documentsDir;
            refreshHolder[0].run();
        });
        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_storage), phoneRootDir, v -> {
            browseDir[0] = phoneRootDir;
            refreshHolder[0].run();
        });
        chipsScroll.addView(chipsRow);
        card.addView(chipsScroll);

        // Current path pill + Up button
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        dlgPathView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        dlgPathView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        dlgPathView.setSingleLine(true);
        dlgPathView.setEllipsize(TextUtils.TruncateAt.START);
        dlgPathView.setTextDirection(View.TEXT_DIRECTION_LTR);
        dlgPathView.setBackground(GlassUi.createGlassSurface(this, 10, 0x18FFFFFF));
        dlgPathView.setPadding(GlassUi.dp(this, 10), GlassUi.dp(this, 6), GlassUi.dp(this, 10), GlassUi.dp(this, 6));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        pLp.setMarginEnd(GlassUi.dp(this, 8));
        bar.addView(dlgPathView, pLp);

        TextView dlgUp = new TextView(this);
        dlgUp.setText(R.string.files_btn_up);
        dlgUp.setTextColor(GlassUi.COLOR_WHITE);
        dlgUp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        dlgUp.setGravity(Gravity.CENTER);
        dlgUp.setMinHeight(GlassUi.dp(this, 32));
        dlgUp.setPadding(GlassUi.dp(this, 10), 0, GlassUi.dp(this, 10), 0);
        dlgUp.setBackground(GlassUi.createGlassSurface(this, 10));
        dlgUp.setOnClickListener(v -> {
            File parent = browseDir[0].getParentFile();
            if (parent != null && !browseDir[0].equals(phoneRootDir)) {
                browseDir[0] = parent;
                refreshHolder[0].run();
            }
        });
        bar.addView(dlgUp);
        card.addView(bar);

        card.addView(buildDialogActionButton(
                getString(R.string.files_action_place_via_picker),
                0x3830D158,
                GlassUi.COLOR_WHITE,
                true,
                v -> {
                    dialog.dismiss();
                    launchSafFolderPlacePicker(srcFile);
                }), dialogBtnLp(8));

        // If All-Files access isn't granted, offer direct grant button inside the picker too
        if (!hasPhoneStoragePermission()) {
            card.addView(buildDialogActionButton(
                    getString(R.string.files_perm_grant_btn) + " (" + getString(R.string.storage_all_files) + ")",
                    0x33FF9F0A,
                    GlassUi.COLOR_WHITE,
                    false,
                    v -> {
                        dialog.dismiss();
                        requestPhoneStoragePermission();
                    }), dialogBtnLp(8));
        }

        ScrollView scroll = new ScrollView(this);
        folderList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(folderList);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 210));
        sLp.topMargin = GlassUi.dp(this, 8);
        card.addView(scroll, sLp);

        refreshHolder[0] = () -> {
            dlgPathView.setText(browseDir[0].getAbsolutePath());
            folderList.removeAllViews();
            File[] subs = browseDir[0].listFiles(File::isDirectory);
            if (subs == null || subs.length == 0) {
                TextView empty = new TextView(this);
                empty.setText(R.string.files_empty);
                empty.setTextColor(GlassUi.COLOR_WHITE_MUTED);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, GlassUi.dp(this, 24), 0, GlassUi.dp(this, 24));
                folderList.addView(empty);
                return;
            }
            Arrays.sort(subs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File sub : subs) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(GlassUi.dp(this, 46));
                row.setPadding(GlassUi.dp(this, 8), GlassUi.dp(this, 6), GlassUi.dp(this, 8), GlassUi.dp(this, 6));
                ImageView ico = new ImageView(this);
                ico.setImageDrawable(GlassUi.createFolderIcon(this, 18, GlassUi.COLOR_ACCENT_BLUE));
                LinearLayout.LayoutParams icoLp = new LinearLayout.LayoutParams(
                        GlassUi.dp(this, 20), GlassUi.dp(this, 20));
                icoLp.setMarginEnd(GlassUi.dp(this, 10));
                row.addView(ico, icoLp);
                TextView name = new TextView(this);
                name.setText(sub.getName());
                name.setTextColor(GlassUi.COLOR_WHITE);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                row.addView(name);
                GlassUi.applyPressAnimation(row);
                row.setOnClickListener(v -> {
                    browseDir[0] = sub;
                    refreshHolder[0].run();
                });
                folderList.addView(row);
            }
        };
        refreshHolder[0].run();

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = GlassUi.dp(this, 12);

        TextView cancelBtn = buildDialogActionButton(
                getString(R.string.action_cancel), 0x1AFFFFFF, GlassUi.COLOR_WHITE_MUTED, false, v -> dialog.dismiss());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f);
        cLp.setMarginEnd(GlassUi.dp(this, 8));
        actionRow.addView(cancelBtn, cLp);

        TextView placeBtn = buildDialogActionButton(
                getString(R.string.files_place_here), 0x475AC8FA, GlassUi.COLOR_WHITE, true, v -> {
                    dialog.dismiss();
                    copyFileToPhoneFolderWithFallback(srcFile, browseDir[0]);
                });
        actionRow.addView(placeBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f));
        card.addView(actionRow, arLp);

        dialog.setContentView(card);
        configureWideGlassDialogWindow(dialog);
        dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(rootContainer, false));
        dialog.show();
    }

    private void showPhoneFileImportDialog() {
        GlassUi.applyBackdropBlur(rootContainer, true);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22, 0xE616243E));
        int pad = GlassUi.dp(this, 18);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.files_pick_phone_file);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(GlassUi.fontBold());
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File garenaPhoneDir = new File(phoneRootDir, "com.garena.msdk");
        File documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        final File[] browseDir = new File[]{
                (garenaPhoneDir.exists() && garenaPhoneDir.listFiles() != null && garenaPhoneDir.listFiles().length > 0)
                        ? garenaPhoneDir : downloadsDir
        };

        HorizontalScrollView chipsScroll = new HorizontalScrollView(this);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipsRow = new LinearLayout(this);
        chipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsRow.setPadding(0, GlassUi.dp(this, 10), 0, GlassUi.dp(this, 6));

        TextView dlgPathView = new TextView(this);
        LinearLayout itemList = new LinearLayout(this);
        Runnable[] refreshHolder = new Runnable[1];

        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_downloads), downloadsDir, v -> {
            browseDir[0] = downloadsDir;
            refreshHolder[0].run();
        });
        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_garena), garenaPhoneDir, v -> {
            browseDir[0] = garenaPhoneDir.exists() ? garenaPhoneDir : phoneRootDir;
            refreshHolder[0].run();
        });
        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_documents), documentsDir, v -> {
            browseDir[0] = documentsDir;
            refreshHolder[0].run();
        });
        addDialogShortcutChip(chipsRow, getString(R.string.files_shortcut_storage), phoneRootDir, v -> {
            browseDir[0] = phoneRootDir;
            refreshHolder[0].run();
        });
        chipsScroll.addView(chipsRow);
        card.addView(chipsScroll);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        dlgPathView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        dlgPathView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        dlgPathView.setSingleLine(true);
        dlgPathView.setEllipsize(TextUtils.TruncateAt.START);
        dlgPathView.setTextDirection(View.TEXT_DIRECTION_LTR);
        dlgPathView.setBackground(GlassUi.createGlassSurface(this, 10, 0x18FFFFFF));
        dlgPathView.setPadding(GlassUi.dp(this, 10), GlassUi.dp(this, 6), GlassUi.dp(this, 10), GlassUi.dp(this, 6));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        pLp.setMarginEnd(GlassUi.dp(this, 8));
        bar.addView(dlgPathView, pLp);

        TextView dlgUp = new TextView(this);
        dlgUp.setText(R.string.files_btn_up);
        dlgUp.setTextColor(GlassUi.COLOR_WHITE);
        dlgUp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        dlgUp.setGravity(Gravity.CENTER);
        dlgUp.setMinHeight(GlassUi.dp(this, 32));
        dlgUp.setPadding(GlassUi.dp(this, 10), 0, GlassUi.dp(this, 10), 0);
        dlgUp.setBackground(GlassUi.createGlassSurface(this, 10));
        dlgUp.setOnClickListener(v -> {
            File parent = browseDir[0].getParentFile();
            if (parent != null && !browseDir[0].equals(phoneRootDir)) {
                browseDir[0] = parent;
                refreshHolder[0].run();
            }
        });
        bar.addView(dlgUp);
        card.addView(bar);

        if (!hasPhoneStoragePermission()) {
            card.addView(buildDialogActionButton(
                    getString(R.string.files_perm_grant_btn) + " (" + getString(R.string.storage_all_files) + ")",
                    0x33FF9F0A,
                    GlassUi.COLOR_WHITE,
                    false,
                    v -> {
                        dialog.dismiss();
                        requestPhoneStoragePermission();
                    }), dialogBtnLp(8));
        }

        ScrollView scroll = new ScrollView(this);
        itemList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(itemList);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 240));
        sLp.topMargin = GlassUi.dp(this, 8);
        card.addView(scroll, sLp);

        refreshHolder[0] = () -> {
            dlgPathView.setText(browseDir[0].getAbsolutePath());
            itemList.removeAllViews();
            File[] children = browseDir[0].listFiles();
            if (children == null || children.length == 0) {
                TextView empty = new TextView(this);
                empty.setText(R.string.files_empty);
                empty.setTextColor(GlassUi.COLOR_WHITE_MUTED);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, GlassUi.dp(this, 24), 0, GlassUi.dp(this, 24));
                itemList.addView(empty);
                return;
            }
            Arrays.sort(children, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            for (File child : children) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(GlassUi.dp(this, 48));
                row.setPadding(GlassUi.dp(this, 8), GlassUi.dp(this, 6), GlassUi.dp(this, 8), GlassUi.dp(this, 6));
                ImageView ico = new ImageView(this);
                if (child.isDirectory()) {
                    ico.setImageDrawable(GlassUi.createFolderIcon(this, 18, GlassUi.COLOR_ACCENT_BLUE));
                } else {
                    GradientDrawable badge = new GradientDrawable();
                    badge.setShape(GradientDrawable.RECTANGLE);
                    badge.setColor(0x24FFFFFF);
                    badge.setCornerRadius(GlassUi.dpf(this, 4));
                    ico.setImageDrawable(badge);
                }
                LinearLayout.LayoutParams icoLp = new LinearLayout.LayoutParams(
                        GlassUi.dp(this, 20), GlassUi.dp(this, 20));
                icoLp.setMarginEnd(GlassUi.dp(this, 10));
                row.addView(ico, icoLp);
                TextView name = new TextView(this);
                name.setText(child.getName());
                name.setTextColor(GlassUi.COLOR_WHITE);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                row.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                GlassUi.applyPressAnimation(row);
                row.setOnClickListener(v -> {
                    if (child.isDirectory()) {
                        browseDir[0] = child;
                        refreshHolder[0].run();
                    } else {
                        dialog.dismiss();
                        File targetDestDir = isPhoneFilesTab()
                                ? (garenaDir != null ? garenaDir : lastCloneDir)
                                : currentDir;
                        copyFileBetweenDirs(child, targetDestDir);
                    }
                });
                itemList.addView(row);
            }
        };
        refreshHolder[0].run();

        card.addView(buildDialogActionButton(
                getString(R.string.action_cancel), 0x1AFFFFFF, GlassUi.COLOR_WHITE_MUTED, false, v -> dialog.dismiss()),
                dialogBtnLp(10));

        dialog.setContentView(card);
        configureWideGlassDialogWindow(dialog);
        dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(rootContainer, false));
        dialog.show();
    }

    private void addDialogShortcutChip(LinearLayout parent, String label, File dir, View.OnClickListener click) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setTextColor(GlassUi.COLOR_WHITE);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        chip.setTypeface(GlassUi.fontMedium());
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(GlassUi.dp(this, 32));
        chip.setPadding(GlassUi.dp(this, 10), 0, GlassUi.dp(this, 10), 0);
        chip.setBackground(GlassUi.createGlassSurface(this, 14, 0x24FFFFFF));
        GlassUi.applyPressAnimation(chip);
        chip.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 32));
        if (parent.getChildCount() > 0) lp.setMarginStart(GlassUi.dp(this, 6));
        parent.addView(chip, lp);
    }

    private void showNewFolderDialog() {
        GlassUi.applyBackdropBlur(rootContainer, true);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22, 0xD916243E));
        int pad = GlassUi.dp(this, 20);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.files_btn_new_folder);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setTypeface(GlassUi.fontBold());
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        EditText input = new EditText(this);
        input.setHint(R.string.files_folder_hint);
        input.setHintTextColor(GlassUi.COLOR_WHITE_MUTED);
        input.setTextColor(GlassUi.COLOR_WHITE);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        input.setSingleLine(true);
        input.setBackground(GlassUi.createGlassSurface(this, 14, 0x1AFFFFFF));
        input.setPadding(GlassUi.dp(this, 14), GlassUi.dp(this, 12), GlassUi.dp(this, 14), GlassUi.dp(this, 12));
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        inLp.topMargin = GlassUi.dp(this, 14);
        card.addView(input, inLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = GlassUi.dp(this, 16);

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

        TextView createBtn = new TextView(this);
        createBtn.setText(R.string.files_action_create);
        createBtn.setTextColor(GlassUi.COLOR_WHITE);
        createBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        createBtn.setTypeface(GlassUi.fontBold());
        createBtn.setGravity(Gravity.CENTER);
        createBtn.setBackground(GlassUi.createGlassSurface(this, 16, 0x385AC8FA));
        GlassUi.applyPressAnimation(createBtn);
        createBtn.setOnClickListener(v -> {
            String name = input.getText() != null ? input.getText().toString().trim() : "";
            if (name.isEmpty() || name.contains("/") || "..".equals(name) || ".".equals(name)) {
                Toast.makeText(this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                return;
            }
            File target = new File(currentDir, name);
            if (!target.exists() && !target.mkdirs()) {
                Toast.makeText(this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            target.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            target.setWritable(true, false);
            dialog.dismiss();
            reloadCurrentDir();
        });
        btnRow.addView(createBtn, new LinearLayout.LayoutParams(0, GlassUi.dp(this, 48), 1f));

        card.addView(btnRow, rowLp);
        dialog.setContentView(card);
        configureGlassDialogWindow(dialog);
        dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(rootContainer, false));
        dialog.show();
    }

    private void configureGlassDialogWindow(Dialog dialog) {
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.width = Math.min(GlassUi.dp(this, 310),
                    getResources().getDisplayMetrics().widthPixels - GlassUi.dp(this, 48));
            lp.dimAmount = 0.35f;
            win.setAttributes(lp);
            GlassUi.applyWindowBlur(win, 24);
        }
    }

    private void configureWideGlassDialogWindow(Dialog dialog) {
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.width = Math.min(GlassUi.dp(this, 340),
                    getResources().getDisplayMetrics().widthPixels - GlassUi.dp(this, 32));
            lp.dimAmount = 0.35f;
            win.setAttributes(lp);
            GlassUi.applyWindowBlur(win, 24);
        }
    }

    private void launchImportPicker() {
        GlassUi.applyBackdropBlur(rootContainer, true);
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22, 0xD916243E));
        int pad = GlassUi.dp(this, 20);
        card.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText(R.string.files_import_choose_mode);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(GlassUi.fontBold());
        title.setGravity(Gravity.CENTER);
        card.addView(title);

        Uri grantedTree = SafStorageHelper.findPersistedTreeUri(
                this, SafStorageHelper.recommendedTreeRelativePath(info, currentDir));
        int nextMargin = 16;

        if (grantedTree != null) {
            card.addView(buildDialogActionButton(
                    getString(R.string.files_saf_pick_file_title, SafStorageHelper.describeTreeUri(grantedTree)),
                    0x4230D158,
                    GlassUi.COLOR_WHITE,
                    true,
                    v -> {
                        dialog.dismiss();
                        showSafTreeImportDialog(grantedTree);
                    }), dialogBtnLp(nextMargin));
            nextMargin = 10;
        }

        card.addView(buildDialogActionButton(
                getString(R.string.files_import_saf_folder),
                0x425AC8FA,
                GlassUi.COLOR_WHITE,
                true,
                v -> {
                    dialog.dismiss();
                    launchSafFolderImportPicker();
                }), dialogBtnLp(nextMargin));

        card.addView(buildDialogActionButton(
                getString(R.string.files_import_direct_phone),
                0x24FFFFFF,
                GlassUi.COLOR_WHITE,
                false,
                v -> {
                    dialog.dismiss();
                    showPhoneFileImportDialog();
                }), dialogBtnLp(10));

        card.addView(buildDialogActionButton(
                getString(R.string.files_import_system_picker),
                0x24FFFFFF,
                GlassUi.COLOR_WHITE,
                false,
                v -> {
                    dialog.dismiss();
                    launchSystemDocumentImportPicker();
                }), dialogBtnLp(10));

        card.addView(buildDialogActionButton(
                getString(R.string.action_cancel),
                0x1AFFFFFF,
                GlassUi.COLOR_WHITE_MUTED,
                false,
                v -> dialog.dismiss()), dialogBtnLp(10));

        dialog.setContentView(card);
        configureGlassDialogWindow(dialog);
        dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(rootContainer, false));
        dialog.show();
    }

    private void launchSafFolderPlacePicker(File file) {
        if (file == null || !file.exists()) return;
        pendingSafExportFile = file;
        try {
            String rel = SafStorageHelper.recommendedTreeRelativePath(info, file);
            Intent intent = SafStorageHelper.buildOpenDocumentTreeIntent(this, rel);
            startActivityForResult(intent, REQ_OPEN_TREE_EXPORT);
        } catch (Throwable t) {
            pendingSafExportFile = null;
            SandboxLog.w(TAG, "SAF tree export picker failed: " + t.getMessage());
            showPhoneFolderPickerDialog(file);
        }
    }

    private void launchSafFolderImportPicker() {
        try {
            String rel = SafStorageHelper.recommendedTreeRelativePath(info, currentDir);
            Intent intent = SafStorageHelper.buildOpenDocumentTreeIntent(this, rel);
            startActivityForResult(intent, REQ_OPEN_TREE_IMPORT);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "SAF tree import picker failed: " + t.getMessage());
            launchSystemDocumentImportPicker();
        }
    }

    private void writeFileToSafTreeAsync(File srcFile, Uri treeUri) {
        if (srcFile == null || !srcFile.exists() || treeUri == null) return;
        executor.execute(() -> {
            String placedLabel = SafStorageHelper.writeFileToTree(CloneFilesActivity.this, treeUri, srcFile);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (placedLabel != null) {
                    Toast.makeText(CloneFilesActivity.this,
                            getString(R.string.files_saf_placed_toast, placedLabel),
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(CloneFilesActivity.this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void showSafTreeImportDialog(Uri treeUri) {
        if (treeUri == null) return;
        executor.execute(() -> {
            List<SafStorageHelper.SafDocItem> items = SafStorageHelper.listTreeChildren(CloneFilesActivity.this, treeUri);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                GlassUi.applyBackdropBlur(rootContainer, true);
                Dialog dialog = new Dialog(CloneFilesActivity.this);
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

                LinearLayout card = new LinearLayout(CloneFilesActivity.this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackground(GlassUi.createGlassSurface(CloneFilesActivity.this, 22, 0xE616243E));
                int pad = GlassUi.dp(CloneFilesActivity.this, 18);
                card.setPadding(pad, pad, pad, pad);

                TextView title = new TextView(CloneFilesActivity.this);
                title.setText(getString(R.string.files_saf_pick_file_title,
                        SafStorageHelper.describeTreeUri(treeUri)));
                title.setTextColor(GlassUi.COLOR_WHITE);
                title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                title.setTypeface(GlassUi.fontBold());
                title.setGravity(Gravity.CENTER);
                card.addView(title);

                ScrollView scroll = new ScrollView(CloneFilesActivity.this);
                LinearLayout list = new LinearLayout(CloneFilesActivity.this);
                list.setOrientation(LinearLayout.VERTICAL);
                scroll.addView(list);
                LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(CloneFilesActivity.this, 240));
                sLp.topMargin = GlassUi.dp(CloneFilesActivity.this, 12);
                card.addView(scroll, sLp);

                int fileCount = 0;
                for (SafStorageHelper.SafDocItem item : items) {
                    if (item.isDirectory) continue;
                    fileCount++;
                    LinearLayout row = new LinearLayout(CloneFilesActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(GlassUi.dp(CloneFilesActivity.this, 48));
                    row.setPadding(GlassUi.dp(CloneFilesActivity.this, 10), GlassUi.dp(CloneFilesActivity.this, 8),
                            GlassUi.dp(CloneFilesActivity.this, 10), GlassUi.dp(CloneFilesActivity.this, 8));

                    LinearLayout textCol = new LinearLayout(CloneFilesActivity.this);
                    textCol.setOrientation(LinearLayout.VERTICAL);
                    TextView nameTv = new TextView(CloneFilesActivity.this);
                    nameTv.setText(item.displayName);
                    nameTv.setTextColor(GlassUi.COLOR_WHITE);
                    nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
                    nameTv.setTypeface(GlassUi.fontMedium());
                    nameTv.setSingleLine(true);
                    nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    textCol.addView(nameTv);

                    TextView metaTv = new TextView(CloneFilesActivity.this);
                    metaTv.setText(formatBytes(item.size));
                    metaTv.setTextColor(GlassUi.COLOR_WHITE_MUTED);
                    metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                    textCol.addView(metaTv);

                    row.addView(textCol, new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    GlassUi.applyPressAnimation(row);
                    row.setOnClickListener(v -> {
                        dialog.dismiss();
                        File destDir = isPhoneFilesTab()
                                ? (garenaDir != null ? garenaDir : lastCloneDir)
                                : currentDir;
                        executor.execute(() -> {
                            boolean ok = SafStorageHelper.copyDocumentToLocalDir(
                                    CloneFilesActivity.this, item.uri, item.displayName, destDir);
                            mainHandler.post(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                if (ok) {
                                    Toast.makeText(CloneFilesActivity.this,
                                            getString(R.string.files_imported_toast, item.displayName),
                                            Toast.LENGTH_SHORT).show();
                                    reloadCurrentDir();
                                } else {
                                    Toast.makeText(CloneFilesActivity.this,
                                            R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                                }
                            });
                        });
                    });
                    list.addView(row);
                    list.addView(GlassUi.createHairlineDivider(CloneFilesActivity.this, 8));
                }

                if (fileCount == 0) {
                    TextView empty = new TextView(CloneFilesActivity.this);
                    empty.setText(R.string.files_empty);
                    empty.setTextColor(GlassUi.COLOR_WHITE_MUTED);
                    empty.setGravity(Gravity.CENTER);
                    empty.setPadding(0, GlassUi.dp(CloneFilesActivity.this, 24), 0, GlassUi.dp(CloneFilesActivity.this, 24));
                    list.addView(empty);
                }

                card.addView(buildDialogActionButton(
                        getString(R.string.files_import_saf_folder),
                        0x295AC8FA,
                        GlassUi.COLOR_WHITE,
                        false,
                        v -> {
                            dialog.dismiss();
                            launchSafFolderImportPicker();
                        }), dialogBtnLp(10));

                card.addView(buildDialogActionButton(
                        getString(R.string.action_cancel),
                        0x1AFFFFFF,
                        GlassUi.COLOR_WHITE_MUTED,
                        false,
                        v -> dialog.dismiss()), dialogBtnLp(8));

                dialog.setContentView(card);
                configureWideGlassDialogWindow(dialog);
                dialog.setOnDismissListener(d -> GlassUi.applyBackdropBlur(rootContainer, false));
                dialog.show();
            });
        });
    }

    private void launchSystemDocumentImportPicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_IMPORT_FILE);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_IMPORT_FILE);
        } catch (Throwable t) {
            SandboxLog.w(TAG, "System import picker unavailable, opening direct phone browser: " + t.getMessage());
            showPhoneFileImportDialog();
        }
    }

    private void launchExportPicker(File file) {
        pendingExportFile = file;
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_TITLE, file.getName());
            startActivityForResult(intent, REQ_EXPORT_FILE);
        } catch (ActivityNotFoundException | SecurityException t) {
            pendingExportFile = null;
            SandboxLog.w(TAG, "System export picker unavailable, falling back to phone folder picker: " + t.getMessage());
            showPhoneFolderPickerDialog(file);
        } catch (Throwable t) {
            pendingExportFile = null;
            SandboxLog.w(TAG, "Export picker failed: " + t.getMessage());
            showPhoneFolderPickerDialog(file);
        }
    }

    private void openOrShareFile(File file) {
        try {
            Uri contentUri = CloneFileProvider.getUriForFile(this, file);
            if (contentUri == null) {
                Toast.makeText(this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                return;
            }
            String mime = CloneFileProvider.getUriForFile(this, file) != null
                    ? getContentResolver().getType(contentUri)
                    : "*/*";
            if (mime == null || mime.isEmpty()) mime = "*/*";
            Intent sendIntent = new Intent(Intent.ACTION_SEND);
            sendIntent.setType(mime);
            sendIntent.putExtra(Intent.EXTRA_STREAM, contentUri);
            sendIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            startActivity(Intent.createChooser(sendIntent, file.getName()));
        } catch (Throwable t) {
            SandboxLog.w(TAG, "openOrShareFile failed: " + t.getMessage());
            Toast.makeText(this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
        }
    }

    private void copyFileToPhoneFolderWithFallback(File srcFile, File destDir) {
        if (srcFile == null || !srcFile.exists() || destDir == null) return;
        executor.execute(() -> {
            if (!destDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                destDir.mkdirs();
            }
            File dest = new File(destDir, srcFile.getName());
            boolean ok = copyRawFile(srcFile, dest);
            if (ok) {
                MediaScannerConnection.scanFile(
                        CloneFilesActivity.this,
                        new String[]{dest.getAbsolutePath()},
                        null,
                        null);
            }
            final String destPath = dest.getAbsolutePath();
            final boolean finalOk = ok;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (finalOk) {
                    Toast.makeText(CloneFilesActivity.this,
                            getString(R.string.files_copied_to_toast, destPath), Toast.LENGTH_LONG).show();
                    if (destDir.equals(currentDir)) {
                        reloadCurrentDir();
                    }
                } else if (!hasPhoneStoragePermission()) {
                    requestPhoneStoragePermission();
                } else {
                    saveFileToDownloads(srcFile);
                }
            });
        });
    }

    private void copyFileBetweenDirs(File srcFile, File destDir) {
        if (srcFile == null || !srcFile.exists() || destDir == null) return;
        executor.execute(() -> {
            if (!destDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                destDir.mkdirs();
            }
            File dest = new File(destDir, srcFile.getName());
            boolean ok = copyRawFile(srcFile, dest);
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ok) {
                    Toast.makeText(CloneFilesActivity.this,
                            getString(R.string.files_imported_toast, dest.getName()), Toast.LENGTH_SHORT).show();
                    if (destDir.equals(currentDir)) {
                        reloadCurrentDir();
                    }
                } else {
                    Toast.makeText(CloneFilesActivity.this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void saveFileToDownloads(File srcFile) {
        if (srcFile == null || !srcFile.exists()) return;
        executor.execute(() -> {
            boolean ok = false;
            String displayPath = "Download/CloneSpace/" + srcFile.getName();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    ContentResolver resolver = getContentResolver();
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Downloads.DISPLAY_NAME, srcFile.getName());
                    values.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
                    values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CloneSpace");
                    values.put(MediaStore.Downloads.IS_PENDING, 1);
                    Uri inserted = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (inserted != null) {
                        try (FileInputStream fis = new FileInputStream(srcFile);
                             OutputStream os = resolver.openOutputStream(inserted)) {
                            if (os != null) {
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = fis.read(buf)) != -1) {
                                    os.write(buf, 0, n);
                                }
                                os.flush();
                                ok = true;
                            }
                        }
                        values.clear();
                        values.put(MediaStore.Downloads.IS_PENDING, 0);
                        resolver.update(inserted, values, null, null);
                    }
                } catch (Throwable t) {
                    SandboxLog.w(TAG, "MediaStore download save failed: " + t.getMessage());
                }
            }
            if (!ok) {
                File dlDir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), "CloneSpace");
                if (!dlDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dlDir.mkdirs();
                }
                File dest = new File(dlDir, srcFile.getName());
                ok = copyRawFile(srcFile, dest);
                if (ok) {
                    displayPath = dest.getAbsolutePath();
                    MediaScannerConnection.scanFile(
                            CloneFilesActivity.this,
                            new String[]{dest.getAbsolutePath()},
                            null,
                            null);
                }
            }
            final boolean finalOk = ok;
            final String finalDisplay = displayPath;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (finalOk) {
                    Toast.makeText(CloneFilesActivity.this,
                            getString(R.string.files_copied_to_toast, finalDisplay), Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(CloneFilesActivity.this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private boolean copyRawFile(File src, File dest) {
        if (src == null || dest == null || !src.exists()) return false;
        if (src.getAbsolutePath().equals(dest.getAbsolutePath())) return true;
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dest, false)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
            fos.getFD().sync();
            //noinspection ResultOfMethodCallIgnored
            dest.setReadable(true, false);
            //noinspection ResultOfMethodCallIgnored
            dest.setWritable(true, false);
            return true;
        } catch (Throwable t) {
            SandboxLog.w(TAG, "copyRawFile failed (" + dest.getAbsolutePath() + "): " + t.getMessage());
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            if (requestCode == REQ_EXPORT_FILE) pendingExportFile = null;
            if (requestCode == REQ_OPEN_TREE_EXPORT) pendingSafExportFile = null;
            return;
        }
        Uri uri = data.getData();
        if (requestCode == REQ_IMPORT_FILE) {
            importUriToCurrentDir(uri);
        } else if (requestCode == REQ_EXPORT_FILE && pendingExportFile != null) {
            File src = pendingExportFile;
            pendingExportFile = null;
            exportFileToUri(src, uri);
        } else if (requestCode == REQ_OPEN_TREE_EXPORT) {
            SafStorageHelper.handleTreeResultIntent(
                    this, data,
                    info != null ? info.cloneId : null,
                    info != null ? info.packageName : null,
                    info != null ? info.processSlot : -1);
            File src = pendingSafExportFile;
            pendingSafExportFile = null;
            if (src != null && src.exists()) {
                writeFileToSafTreeAsync(src, uri);
            }
        } else if (requestCode == REQ_OPEN_TREE_IMPORT) {
            SafStorageHelper.handleTreeResultIntent(
                    this, data,
                    info != null ? info.cloneId : null,
                    info != null ? info.packageName : null,
                    info != null ? info.processSlot : -1);
            showSafTreeImportDialog(uri);
        }
    }

    private void importUriToCurrentDir(Uri uri) {
        final File targetDir = currentDir;
        if (targetDir == null) return;
        executor.execute(() -> {
            String fileName = queryDisplayName(uri);
            if (TextUtils.isEmpty(fileName)) {
                fileName = "imported_" + System.currentTimeMillis();
            }
            fileName = new File(fileName).getName();
            File dest = new File(targetDir, fileName);
            boolean ok = false;
            try (InputStream is = getContentResolver().openInputStream(uri);
                 FileOutputStream fos = new FileOutputStream(dest, false)) {
                if (is != null) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        fos.write(buf, 0, n);
                    }
                    fos.getFD().sync();
                    ok = true;
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Import copy error: " + t.getMessage());
            }
            if (ok) {
                //noinspection ResultOfMethodCallIgnored
                dest.setReadable(true, false);
                //noinspection ResultOfMethodCallIgnored
                dest.setWritable(true, false);
            }
            final boolean finalOk = ok;
            final String finalName = fileName;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (finalOk) {
                    Toast.makeText(CloneFilesActivity.this,
                            getString(R.string.files_imported_toast, finalName), Toast.LENGTH_SHORT).show();
                    reloadCurrentDir();
                } else {
                    Toast.makeText(CloneFilesActivity.this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void exportFileToUri(File src, Uri dstUri) {
        executor.execute(() -> {
            boolean ok = false;
            try (FileInputStream fis = new FileInputStream(src);
                 OutputStream os = getContentResolver().openOutputStream(dstUri)) {
                if (os != null) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = fis.read(buf)) != -1) {
                        os.write(buf, 0, n);
                    }
                    os.flush();
                    ok = true;
                }
            } catch (Throwable t) {
                SandboxLog.w(TAG, "Export copy error: " + t.getMessage());
            }
            final boolean finalOk = ok;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (finalOk) {
                    Toast.makeText(CloneFilesActivity.this,
                            getString(R.string.files_exported_toast, src.getName()), Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(CloneFilesActivity.this, R.string.files_error_toast, Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return c.getString(idx);
                }
            }
        } catch (Throwable ignored) {
        }
        String last = uri.getLastPathSegment();
        if (last != null) {
            int slash = last.lastIndexOf('/');
            return slash >= 0 ? last.substring(slash + 1) : last;
        }
        return null;
    }

    private String formatDisplayPath(File dir) {
        String abs = dir.getAbsolutePath();
        if (cloneRootDir != null) {
            String rootPath = cloneRootDir.getAbsolutePath();
            if (abs.equals(rootPath)) return "/" + info.packageName;
            if (abs.startsWith(rootPath + "/")) {
                return "/" + info.packageName + abs.substring(rootPath.length());
            }
        }
        return abs;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        return String.format(Locale.US, "%.2f MB", mb);
    }

    @Override
    public void onBackPressed() {
        if (canNavigateUp()) {
            navigateUp();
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
