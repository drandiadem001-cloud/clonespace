package com.example.clonespace.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.example.R;
import com.example.clonespace.compat.CompatUtils;
import com.example.clonespace.compat.LocaleHelper;
import com.example.clonespace.log.SandboxLog;

/**
 * Minimal internal log viewer opened via long-press on the "CloneSpace" title on Home.
 * Displays device environment summary, full hook diagnostics/stack traces, and provides Copy + Clear actions.
 */
public final class LogActivity extends Activity {
    private TextView logTextView;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SandboxLog.init(this);
        CompatUtils.enableEdgeToEdge(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(GlassUi.createBackgroundGradient());
        CompatUtils.applySafeInsetsPadding(root,
                GlassUi.dp(this, 20), GlassUi.dp(this, 16),
                GlassUi.dp(this, 20), GlassUi.dp(this, 20));

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setLayoutDirection(LocaleHelper.isArabic(this)
                ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView backBtn = new ImageView(this);
        backBtn.setImageDrawable(GlassUi.createBackIcon(this, 20, GlassUi.COLOR_WHITE));
        backBtn.setScaleType(ImageView.ScaleType.CENTER);
        backBtn.setBackground(GlassUi.createGlassCircle(this));
        backBtn.setContentDescription(getString(R.string.action_back));
        GlassUi.applyPressAnimation(backBtn);
        backBtn.setOnClickListener(v -> finish());
        header.addView(backBtn, new LinearLayout.LayoutParams(GlassUi.dp(this, 48), GlassUi.dp(this, 48)));

        TextView title = new TextView(this);
        title.setText(R.string.title_logs);
        title.setTextColor(GlassUi.COLOR_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(GlassUi.fontBold());
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMarginStart(GlassUi.dp(this, 10));
        titleLp.setMarginEnd(GlassUi.dp(this, 8));
        header.addView(title, titleLp);

        TextView copyBtn = new TextView(this);
        copyBtn.setText(R.string.action_copy);
        copyBtn.setTextColor(GlassUi.COLOR_WHITE);
        copyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        copyBtn.setTypeface(GlassUi.fontMedium());
        copyBtn.setGravity(Gravity.CENTER);
        copyBtn.setSingleLine(true);
        copyBtn.setEllipsize(TextUtils.TruncateAt.END);
        copyBtn.setMinimumWidth(GlassUi.dp(this, 48));
        copyBtn.setPadding(GlassUi.dp(this, 14), 0, GlassUi.dp(this, 14), 0);
        copyBtn.setBackground(GlassUi.createGlassSurface(this, 24));
        GlassUi.applyPressAnimation(copyBtn);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("CloneSpace Logs", SandboxLog.readAllAsText()));
                Toast.makeText(LogActivity.this, R.string.logs_copied, Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 48));
        copyLp.setMarginEnd(GlassUi.dp(this, 8));
        header.addView(copyBtn, copyLp);

        TextView clearBtn = new TextView(this);
        clearBtn.setText(R.string.action_clear);
        clearBtn.setTextColor(GlassUi.COLOR_WHITE);
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        clearBtn.setTypeface(GlassUi.fontMedium());
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setSingleLine(true);
        clearBtn.setEllipsize(TextUtils.TruncateAt.END);
        clearBtn.setMinimumWidth(GlassUi.dp(this, 48));
        clearBtn.setPadding(GlassUi.dp(this, 14), 0, GlassUi.dp(this, 14), 0);
        clearBtn.setBackground(GlassUi.createGlassSurface(this, 24));
        GlassUi.applyPressAnimation(clearBtn);
        clearBtn.setOnClickListener(v -> {
            SandboxLog.clear();
            refreshLogs();
        });
        header.addView(clearBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, GlassUi.dp(this, 48)));

        root.addView(header);

        // Glass log container
        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(GlassUi.createGlassSurface(this, 22));
        int pad = GlassUi.dp(this, 16);
        scroll.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = GlassUi.dp(this, 16);

        logTextView = new TextView(this);
        logTextView.setTextColor(GlassUi.COLOR_WHITE_MUTED);
        logTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logTextView.setTypeface(GlassUi.fontRegular());
        logTextView.setTextIsSelectable(true);
        scroll.addView(logTextView);

        root.addView(scroll, scrollLp);
        setContentView(root);
        refreshLogs();
    }

    private void refreshLogs() {
        logTextView.setText(SandboxLog.readAllAsText());
    }
}
