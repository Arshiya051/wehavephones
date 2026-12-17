package com.parswow.mobile.payload;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.parswow.R;
import com.parswow.mobile.ParsWowActivity;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Downloads the Windows environment, the Wine layer and the drivers after the slim APK is installed (and later
 * updates). Shows progress only; the download address is never displayed.
 */
public class PayloadActivity extends AppCompatActivity {
    public static final String EXTRA_UPDATE = "parswow_payload_update";
    private static final int BG = 0xFF0E1621, CARD = 0xFF17212F, ACCENT = 0xFF62B2F2, TEXT = 0xFFE8EEF4, HINT = 0xFF9FB2C4, ERROR = 0xFFFF6B6B;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancel = new AtomicBoolean(false);
    private boolean update, running;
    private TextView title, status, percent;
    private ProgressBar bar;
    private Button retry, skip;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        update = getIntent().getBooleanExtra(EXTRA_UPDATE, false);
        getWindow().getDecorView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        begin();
    }

    @Override
    protected void onDestroy() {
        cancel.set(true); // a break is fine: the next start resumes where it stopped
        super.onDestroy();
    }

    private void buildUi() {
        float d = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(BG);
        root.setPadding((int)(24 * d), (int)(16 * d), (int)(24 * d), (int)(16 * d));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(12 * d);
        bg.setStroke((int)d, 0xFF2C3B4F);
        card.setBackground(bg);
        card.setPadding((int)(20 * d), (int)(18 * d), (int)(20 * d), (int)(18 * d));
        root.addView(card, new LinearLayout.LayoutParams(Math.min((int)(520 * d), getResources().getDisplayMetrics().widthPixels - (int)(48 * d)), ViewGroup.LayoutParams.WRAP_CONTENT));

        title = text(getString(update ? R.string.payload_title_update : R.string.payload_title_first), 20, TEXT, true);
        card.addView(title);
        TextView intro = text(getString(update ? R.string.payload_intro_update : R.string.payload_intro_first), 13, HINT, false);
        intro.setPadding(0, (int)(6 * d), 0, (int)(14 * d));
        card.addView(intro);

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(true);
        card.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (int)(10 * d)));
        percent = text("", 14, ACCENT, true);
        percent.setPadding(0, (int)(8 * d), 0, 0);
        card.addView(percent);
        status = text(getString(R.string.payload_checking), 13, HINT, false);
        status.setPadding(0, (int)(4 * d), 0, (int)(8 * d));
        card.addView(status);

        retry = button(getString(R.string.payload_retry), true);
        retry.setVisibility(View.GONE);
        retry.setOnClickListener(v -> begin());
        card.addView(retry);
        skip = button(getString(R.string.payload_skip), false);
        skip.setVisibility(View.GONE);
        skip.setOnClickListener(v -> openApp());
        card.addView(skip);
        setContentView(root);
    }

    private void begin() {
        if (running) return;
        running = true;
        cancel.set(false);
        retry.setVisibility(View.GONE);
        skip.setVisibility(View.GONE);
        bar.setIndeterminate(true);
        percent.setText("");
        status.setTextColor(HINT);
        status.setText(R.string.payload_checking);
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                final PayloadManager.Manifest manifest = PayloadManager.fetchManifest();
                final long pending = PayloadManager.pendingBytes(app, manifest);
                if (pending == 0) {
                    PayloadManager.sync(app, manifest, (d, t, f) -> {}, cancel); // just records the new version
                    ui.post(this::openApp);
                    return;
                }
                long free = app.getFilesDir().getUsableSpace();
                long needed = pending + 1_500_000_000L; // the downloaded files are unpacked afterwards
                if (free < needed) {
                    fail(getString(R.string.payload_no_space, mb(needed - free)), false);
                    return;
                }
                if (isMetered(app)) {
                    ui.post(() -> new AlertDialog.Builder(this)
                            .setTitle(R.string.payload_mobile_data_title)
                            .setMessage(getString(R.string.payload_mobile_data_message, mb(pending)))
                            .setCancelable(false)
                            .setPositiveButton(R.string.payload_download, (dialog, which) -> download(app, manifest))
                            .setNegativeButton(R.string.payload_later, (dialog, which) -> { running = false; finish(); })
                            .show());
                }
                else {
                    download(app, manifest);
                }
            }
            catch (Exception e) {
                fail(describe(app, e), true);
            }
        }, "parswow-payload").start();
    }

    private void download(Context app, PayloadManager.Manifest manifest) {
        ui.post(() -> bar.setIndeterminate(false));
        new Thread(() -> {
            try {
                PayloadManager.sync(app, manifest, (done, total, file) -> ui.post(() -> {
                    int value = total > 0 ? (int)(done * 1000 / total) : 0;
                    bar.setProgress(value);
                    percent.setText(String.format(Locale.US, "%.1f%%", value / 10.0));
                    status.setText(getString(R.string.payload_progress, mb(done), mb(total)));
                }), cancel);
                ui.post(this::openApp);
            }
            catch (Exception e) {
                fail(describe(app, e), true);
            }
        }, "parswow-payload-download").start();
    }

    private void fail(String message, boolean canRetry) {
        ui.post(() -> {
            running = false;
            bar.setIndeterminate(false);
            status.setTextColor(ERROR);
            status.setText(message);
            retry.setVisibility(canRetry ? View.VISIBLE : View.GONE);
            skip.setVisibility(update ? View.VISIBLE : View.GONE);
        });
    }

    private void openApp() {
        if (isFinishing()) return;
        Intent intent = new Intent(this, ParsWowActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(intent);
        finish();
    }

    private String describe(Context app, Exception e) {
        if (!isOnline(app)) return getString(R.string.payload_offline);
        if ("signature".equals(e.getMessage())) return getString(R.string.payload_bad_signature);
        return getString(R.string.payload_failed);
    }

    private static boolean isOnline(Context context) {
        ConnectivityManager manager = (ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo info = manager != null ? manager.getActiveNetworkInfo() : null;
        return info != null && info.isConnected();
    }

    private static boolean isMetered(Context context) {
        ConnectivityManager manager = (ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
        return manager != null && manager.isActiveNetworkMetered();
    }

    private static String mb(long bytes) {
        return String.format(Locale.US, "%d", Math.max(1, Math.round(bytes / 1048576.0)));
    }

    private TextView text(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(view.getTypeface(), Typeface.BOLD);
        return view;
    }

    private Button button(String label, boolean primary) {
        float d = getResources().getDisplayMetrics().density;
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(primary ? 0xFF000000 : TEXT);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? ACCENT : 0xFF223044);
        bg.setCornerRadius(8 * d);
        button.setBackground(bg);
        return button;
    }
}
