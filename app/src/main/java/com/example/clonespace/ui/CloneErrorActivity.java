package com.example.clonespace.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.example.R;
import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.engine.VirtualAppInfo;
import com.example.clonespace.engine.VirtualAppRepository;

/**
 * Minimal failure screen showing only the cloned app name, one single-line reason
 * (<CODE> ExceptionSimpleName: first 60 chars of message), and one Back button.
 * Full diagnostics live in LogActivity.
 */
public final class CloneErrorActivity extends Activity {
    public static final String EXTRA_CLONE_ID = "clone_id";
    public static final String EXTRA_REASON = "reason";

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CompatUtils.enableEdgeToEdge(this);

        String cloneId = getIntent().getStringExtra(EXTRA_CLONE_ID);
        String reason = getIntent().getStringExtra(EXTRA_REASON);
        if (reason == null || reason.trim().isEmpty()) {
            reason = "CLONE_CRASH";
        }
        VirtualAppInfo info = cloneId != null ? VirtualAppRepository.getInstance(this).getCloneById(cloneId) : null;
        String title = info != null ? info.appName : getString(R.string.app_name);

        FrameLayout root = new FrameLayout(this);
        root.setBackground(GlassUi.createBackgroundGradient());
        CompatUtils.applySafeInsetsPadding(root,
                GlassUi.dp(this, 24), GlassUi.dp(this, 24),
                GlassUi.dp(this, 24), GlassUi.dp(this, 24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(GlassUi.createGlassSurface(this, 22));
        int pad = GlassUi.dp(this, 22);
        card.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(this);
        titleView.setText(title);
        titleView.setTextColor(GlassUi.COLOR_WHITE);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        titleView.setTypeface(GlassUi.fontBold());
        titleView.setMaxLines(1);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(titleView);

        TextView codeView = new TextView(this);
        codeView.setText(reason);
        codeView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        codeView.setTypeface(GlassUi.fontRegular());
        codeView.setSingleLine(true);
        codeView.setMaxLines(1);
        codeView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = GlassUi.dp(this, 10);
        card.addView(codeView, msgLp);

        TextView backBtn = new TextView(this);
        backBtn.setText(R.string.action_back);
        backBtn.setTextColor(GlassUi.COLOR_WHITE);
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        backBtn.setTypeface(GlassUi.fontMedium());
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setBackground(GlassUi.createGlassSurface(this, 26, GlassUi.COLOR_GLASS_FILL_STRONG));
        GlassUi.applyPressAnimation(backBtn);
        backBtn.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GlassUi.dp(this, 52));
        btnLp.topMargin = GlassUi.dp(this, 20);
        card.addView(backBtn, btnLp);

        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        root.addView(card, cardLp);

        setContentView(root);
    }
}
