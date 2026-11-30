package com.example.clonespace.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.example.R;
import com.example.clonespace.engine.ApkImporter;
import com.example.clonespace.engine.VirtualAppInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Glass bottom sheet (top corners 28dp, 60% screen height) for searching and multi-selecting
 * installed applications to clone into CloneSpace's isolated sandbox.
 */
public final class AppPickerSheet {
    public interface OnAppsImportedListener {
        void onAppsImported(List<VirtualAppInfo> newlyAdded);
        void onDismissed();
    }

    private static final class InstalledAppItem {
        final String packageName;
        final String label;
        final Drawable icon;

        InstalledAppItem(String packageName, String label, Drawable icon) {
            this.packageName = packageName;
            this.label = label;
            this.icon = icon;
        }
    }

    private final Activity activity;
    private final OnAppsImportedListener listener;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<InstalledAppItem> allApps = new ArrayList<>();
    private final List<InstalledAppItem> filteredApps = new ArrayList<>();
    private final Set<String> selectedPackages = new HashSet<>();

    private Dialog dialog;
    private AppListAdapter adapter;
    private FrameLayout loadingOverlay;
    private TextView addButton;

    public AppPickerSheet(Activity activity, OnAppsImportedListener listener) {
        this.activity = activity;
        this.listener = listener;
    }

    public void show() {
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        int sheetHeight = Math.round(dm.heightPixels * 0.60f);

        FrameLayout container = new FrameLayout(activity);
        container.setBackground(GlassUi.createTopSheetGlassSurface(activity, 28));

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int topPad = GlassUi.dp(activity, 12);
        content.setPadding(0, topPad, 0, GlassUi.dp(activity, 20));

        // Grabber pill
        View grabber = new View(activity);
        grabber.setBackground(GlassUi.createGlassSurface(activity, 3, 0x66FFFFFF));
        LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(GlassUi.dp(activity, 38), GlassUi.dp(activity, 5));
        grabLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabLp.bottomMargin = GlassUi.dp(activity, 12);
        content.addView(grabber, grabLp);

        // Search input
        EditText searchInput = new EditText(activity);
        searchInput.setHint(R.string.picker_search_hint);
        searchInput.setHintTextColor(GlassUi.COLOR_WHITE_MUTED);
        searchInput.setTextColor(GlassUi.COLOR_WHITE);
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        searchInput.setTypeface(GlassUi.fontRegular());
        searchInput.setSingleLine(true);
        searchInput.setBackground(GlassUi.createGlassSurface(activity, 18));
        searchInput.setPadding(GlassUi.dp(activity, 16), GlassUi.dp(activity, 10),
                GlassUi.dp(activity, 16), GlassUi.dp(activity, 10));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(activity, 44));
        searchLp.leftMargin = GlassUi.dp(activity, 24);
        searchLp.rightMargin = GlassUi.dp(activity, 24);
        searchLp.bottomMargin = GlassUi.dp(activity, 10);
        content.addView(searchInput, searchLp);

        // Installed apps list
        ListView listView = new ListView(activity);
        listView.setDivider(new ColorDrawable(0x14FFFFFF));
        listView.setDividerHeight(Math.max(1, GlassUi.dp(activity, 0.5f)));
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        adapter = new AppListAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            InstalledAppItem item = filteredApps.get(position);
            if (selectedPackages.contains(item.packageName)) {
                selectedPackages.remove(item.packageName);
            } else {
                selectedPackages.add(item.packageName);
            }
            adapter.notifyDataSetChanged();
            updateAddButtonState();
        });
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        content.addView(listView, listLp);

        // Single glass "Add" button (height 52dp, radius 26dp, full width - 24dp margins)
        addButton = new TextView(activity);
        addButton.setText(R.string.action_add);
        addButton.setTextColor(GlassUi.COLOR_WHITE);
        addButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        addButton.setTypeface(GlassUi.fontMedium());
        addButton.setGravity(Gravity.CENTER);
        addButton.setBackground(GlassUi.createGlassSurface(activity, 26, GlassUi.COLOR_GLASS_FILL_STRONG));
        GlassUi.applyPressAnimation(addButton);
        addButton.setOnClickListener(v -> startImport());
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(activity, 52));
        addLp.leftMargin = GlassUi.dp(activity, 24);
        addLp.rightMargin = GlassUi.dp(activity, 24);
        addLp.topMargin = GlassUi.dp(activity, 12);
        content.addView(addButton, addLp);

        container.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Progress ring overlay during import
        loadingOverlay = new FrameLayout(activity);
        loadingOverlay.setBackgroundColor(0x880B1220);
        loadingOverlay.setVisibility(View.GONE);
        loadingOverlay.setClickable(true);
        ProgressBar ring = new ProgressBar(activity);
        ring.setIndeterminate(true);
        FrameLayout.LayoutParams ringLp = new FrameLayout.LayoutParams(
                GlassUi.dp(activity, 48), GlassUi.dp(activity, 48));
        ringLp.gravity = Gravity.CENTER;
        loadingOverlay.addView(ring, ringLp);
        container.addView(loadingOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                filterApps(s != null ? s.toString() : "");
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });

        dialog.setContentView(container);
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = sheetHeight;
            lp.gravity = Gravity.BOTTOM;
            lp.dimAmount = 0.35f;
            win.setAttributes(lp);
            GlassUi.applyWindowBlur(win, 28);
        }

        dialog.setOnDismissListener(d -> {
            executor.shutdownNow();
            if (listener != null) listener.onDismissed();
        });

        container.setTranslationY(sheetHeight);
        dialog.show();
        container.animate()
                .translationY(0f)
                .setDuration(240)
                .setInterpolator(new DecelerateInterpolator())
                .start();

        updateAddButtonState();
        loadInstalledApps();
    }

    private void updateAddButtonState() {
        boolean hasSelection = !selectedPackages.isEmpty();
        addButton.setAlpha(hasSelection ? 1.0f : 0.45f);
        addButton.setEnabled(hasSelection);
    }

    private void loadInstalledApps() {
        executor.execute(() -> {
            PackageManager pm = activity.getPackageManager();
            String selfPkg = activity.getPackageName();

            int queryFlags = PackageManager.MATCH_ALL
                    | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                    | PackageManager.MATCH_DISABLED_COMPONENTS;

            Set<String> seen = new HashSet<>();
            List<InstalledAppItem> items = new ArrayList<>();

            String[] categories = {Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_INFO};
            for (String category : categories) {
                Intent probe = new Intent(Intent.ACTION_MAIN);
                probe.addCategory(category);
                try {
                    List<ResolveInfo> resolved = pm.queryIntentActivities(probe, queryFlags);
                    for (ResolveInfo ri : resolved) {
                        if (ri.activityInfo == null) continue;
                        addPickablePackage(pm, selfPkg, ri.activityInfo.packageName, seen, items);
                    }
                } catch (Throwable ignored) {
                }
            }

            try {
                int pkgFlags = PackageManager.GET_ACTIVITIES
                        | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                        | PackageManager.MATCH_DISABLED_COMPONENTS;
                List<android.content.pm.PackageInfo> installed = pm.getInstalledPackages(pkgFlags);
                for (android.content.pm.PackageInfo pi : installed) {
                    if (pi == null || pi.packageName == null) continue;
                    String pkg = pi.packageName;
                    if (seen.contains(pkg) || selfPkg.equals(pkg)
                            || ApkImporter.isProtectedPlatformPackage(pkg)) {
                        continue;
                    }
                    ApplicationInfo ai = pi.applicationInfo;
                    if (ai == null || (ai.flags & ApplicationInfo.FLAG_HAS_CODE) == 0) continue;
                    if (ai.sourceDir == null || ai.sourceDir.isEmpty()) continue;
                    boolean hasUi = (pi.activities != null && pi.activities.length > 0)
                            || pm.getLaunchIntentForPackage(pkg) != null;
                    if (!hasUi) continue;
                    addPickablePackage(pm, selfPkg, pkg, seen, items);
                }
            } catch (Throwable ignored) {
            }

            Collections.sort(items, (a, b) -> a.label.compareToIgnoreCase(b.label));

            mainHandler.post(() -> {
                allApps.clear();
                allApps.addAll(items);
                filterApps("");
            });
        });
    }

    private static void addPickablePackage(
            PackageManager pm,
            String selfPkg,
            String pkg,
            Set<String> seen,
            List<InstalledAppItem> items) {
        if (pkg == null || pkg.isEmpty() || selfPkg.equals(pkg) || seen.contains(pkg)) return;
        if (ApkImporter.isProtectedPlatformPackage(pkg)) return;
        seen.add(pkg);
        try {
            ApplicationInfo ai = pm.getApplicationInfo(
                    pkg,
                    PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS
                            | PackageManager.MATCH_DISABLED_COMPONENTS);
            if (ai.sourceDir == null || ai.sourceDir.isEmpty()) return;
            String label = pkg;
            try {
                CharSequence seq = pm.getApplicationLabel(ai);
                if (seq != null && seq.length() > 0) label = seq.toString();
            } catch (Throwable ignored) {
            }
            Drawable icon = null;
            try {
                icon = pm.getApplicationIcon(ai);
            } catch (Throwable ignored) {
            }
            if (icon == null) {
                icon = pm.getDefaultActivityIcon();
            }
            items.add(new InstalledAppItem(pkg, label, icon));
        } catch (Throwable ignored) {
        }
    }

    private void filterApps(String query) {
        String q = query.trim().toLowerCase(Locale.US);
        filteredApps.clear();
        for (InstalledAppItem item : allApps) {
            if (q.isEmpty() || item.label.toLowerCase(Locale.US).contains(q)
                    || item.packageName.toLowerCase(Locale.US).contains(q)) {
                filteredApps.add(item);
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void startImport() {
        if (selectedPackages.isEmpty()) return;
        final List<String> targets = new ArrayList<>(selectedPackages);
        loadingOverlay.setVisibility(View.VISIBLE);
        addButton.setEnabled(false);

        executor.execute(() -> {
            List<VirtualAppInfo> imported = new ArrayList<>();
            List<String> errorLines = new ArrayList<>();
            for (String pkg : targets) {
                ApkImporter.ImportResult res = ApkImporter.importPackage(activity, pkg);
                if (res.success && res.appInfo != null) {
                    imported.add(res.appInfo);
                } else if (res.errorReason != null) {
                    errorLines.add(formatLocalizedImportError(pkg, res.errorReason));
                }
            }
            final String errSummary = errorLines.isEmpty() ? null : android.text.TextUtils.join("\n\n", errorLines);
            mainHandler.post(() -> {
                loadingOverlay.setVisibility(View.GONE);
                if (dialog != null && dialog.isShowing()) {
                    dialog.dismiss();
                }
                if (listener != null && !imported.isEmpty()) {
                    listener.onAppsImported(imported);
                }
                if (errSummary != null && !activity.isFinishing() && !activity.isDestroyed()) {
                    GlassUi.showMessageDialog(
                            activity,
                            activity.getString(R.string.launch_error_title),
                            errSummary,
                            activity.getString(android.R.string.ok));
                }
            });
        });
    }

    private String formatLocalizedImportError(String pkg, String raw) {
        String label = pkg;
        for (InstalledAppItem item : allApps) {
            if (pkg.equals(item.packageName) && item.label != null && !item.label.isEmpty()) {
                label = item.label;
                break;
            }
        }
        if (raw == null) raw = "";
        if (raw.contains("ABI mismatch")) {
            return activity.getString(R.string.import_err_abi_32bit, label);
        }
        if (raw.contains("Protected Android platform")) {
            return activity.getString(R.string.import_err_protected, label);
        }
        if (raw.contains("unreadable") || raw.contains("unavailable") || raw.contains("No DEX bytecode")) {
            return activity.getString(R.string.import_err_unreadable, label);
        }
        return activity.getString(R.string.import_err_generic, label, raw);
    }

    private final class AppListAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return filteredApps.size();
        }

        @Override
        public Object getItem(int position) {
            return filteredApps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            ImageView iconView;
            TextView nameView;
            ImageView checkView;

            if (convertView instanceof LinearLayout) {
                row = (LinearLayout) convertView;
                iconView = (ImageView) row.getChildAt(0);
                nameView = (TextView) row.getChildAt(1);
                checkView = (ImageView) row.getChildAt(2);
            } else {
                row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(GlassUi.dp(activity, 60));
                row.setPadding(GlassUi.dp(activity, 24), GlassUi.dp(activity, 8),
                        GlassUi.dp(activity, 24), GlassUi.dp(activity, 8));

                iconView = new ImageView(activity);
                iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
                iconView.setClipToOutline(true);
                iconView.setOutlineProvider(new android.view.ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, android.graphics.Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), GlassUi.dpf(activity, 11));
                    }
                });
                row.addView(iconView, new LinearLayout.LayoutParams(
                        GlassUi.dp(activity, 44), GlassUi.dp(activity, 44)));

                nameView = new TextView(activity);
                nameView.setTextColor(GlassUi.COLOR_WHITE);
                nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                nameView.setTypeface(GlassUi.fontRegular());
                nameView.setSingleLine(true);
                LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                nameLp.leftMargin = GlassUi.dp(activity, 14);
                nameLp.rightMargin = GlassUi.dp(activity, 12);
                row.addView(nameView, nameLp);

                checkView = new ImageView(activity);
                row.addView(checkView, new LinearLayout.LayoutParams(
                        GlassUi.dp(activity, 24), GlassUi.dp(activity, 24)));
            }

            InstalledAppItem item = filteredApps.get(position);
            iconView.setImageDrawable(item.icon);
            nameView.setText(item.label);
            boolean selected = selectedPackages.contains(item.packageName);
            checkView.setImageDrawable(GlassUi.createCheckIcon(activity, selected));
            return row;
        }
    }
}
