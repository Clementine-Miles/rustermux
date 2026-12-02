package com.termux.shared.diagnostics;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.termux.shared.R;
import com.termux.shared.termux.crash.TermuxCrashUtils;

/** A private, selectable plain-text viewer with an explicit clipboard action. */
public final class DiagnosticActivity extends Activity {
    private static final String DETAILS = "details";

    public static void open(Context context) {
        context.startActivity(new Intent(context, DiagnosticActivity.class));
    }

    public static Intent intent(Context context, String details) {
        return new Intent(context, DiagnosticActivity.class)
            .putExtra(DETAILS, details == null ? null : DiagnosticText.sanitize(details));
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle(R.string.diagnostics_title);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(padding, padding, padding, padding);
        ScrollView scroll = new ScrollView(this);
        TextView report = new TextView(this);
        report.setTextIsSelectable(true);
        scroll.addView(report);
        content.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        Button copy = new Button(this);
        copy.setText(R.string.action_copy);
        copy.setEnabled(false);
        copy.setOnClickListener(view -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard == null) return;
            ClipData clip = ClipData.newPlainText(getString(R.string.diagnostics_title), report.getText());
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
            clipboard.setPrimaryClip(clip);
        });
        content.addView(copy);
        setContentView(content);

        String details = getIntent().getStringExtra(DETAILS);
        if (details != null) {
            showReport(report, copy, details);
        } else {
            new Thread(() -> {
                String lastCrash = TermuxCrashUtils.readLastCrash(getApplicationContext());
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) showReport(report, copy, lastCrash);
                });
            }, "read-crash-diagnostics").start();
        }
    }

    private void showReport(TextView report, Button copy, String details) {
        String version;
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException exception) {
            version = getString(R.string.diagnostics_version_unknown);
        }
        String header = getString(R.string.diagnostics_information, version,
            Build.VERSION.SDK_INT, String.join(", ", Build.SUPPORTED_ABIS));
        report.setText(header + "\n\n" + (details == null
            ? getString(R.string.diagnostics_no_crash) : DiagnosticText.sanitize(details)));
        copy.setEnabled(true);
    }
}
