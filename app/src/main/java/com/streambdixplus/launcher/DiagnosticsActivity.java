package com.streambdixplus.launcher;

import android.app.Activity;
import android.app.Dialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Map;

/**
 * One screen with a green or red check for everything the launcher depends on, and a one-tap Fix
 * for every red row. Order matters: a later check cannot work until the earlier ones pass.
 */
public class DiagnosticsActivity extends Activity {

    private static final int REQ_PERMISSION = 2001;
    private static final long TIMEOUT_MS = 9000L;

    private static final int PENDING = 0;
    private static final int OK = 1;
    private static final int FAIL = 2;
    private static final int WARN = 3;

    private static final int ROW_TERMUX = 0;
    private static final int ROW_PERM = 1;
    private static final int ROW_EXT = 2;
    private static final int ROW_NODE = 3;
    private static final int ROW_TMUX = 4;
    private static final int ROW_SCRIPT = 5;
    private static final int ROW_BATT_APP = 6;
    private static final int ROW_BATT_TERMUX = 7;
    private static final int REQUIRED_ROWS = 6;       // the first six decide "everything is ready"
    private static final int ROW_COUNT = 8;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SecureRandom random = new SecureRandom();
    private final View[] rows = new View[ROW_COUNT];
    private final int[] state = new int[ROW_COUNT];

    private TextView summary;
    private Dialog dialog;
    private boolean receiverRegistered;
    private long pendingId;
    private boolean pendingIsInstall;

    private final Runnable timeoutRunnable = () -> {
        pendingId = 0;
        if (pendingIsInstall) {
            pendingIsInstall = false;
            runChecks();
        } else {
            finishRemoteChecks(null);
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            long id = intent.getLongExtra(TermuxBridge.EXTRA_REQUEST_ID, 0L);
            if (id == 0L || id != pendingId) return;
            pendingId = 0;
            handler.removeCallbacks(timeoutRunnable);
            Bundle b = intent.getBundleExtra(TermuxBridge.EXTRA_RESULT_BUNDLE);
            if (pendingIsInstall) {
                pendingIsInstall = false;
                int exit = b == null ? -1 : b.getInt("exitCode", -1);
                if (exit == 0) {
                    Prefs.sp(DiagnosticsActivity.this).edit()
                            .putString(Prefs.KEY_SCRIPT_FOR, appVersion()).apply();
                }
                runChecks();
            } else {
                finishRemoteChecks(b);
            }
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(LocaleHelper.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_diagnostics);
        summary = findViewById(R.id.tvDiagSummary);
        LinearLayout list = findViewById(R.id.diagList);
        float dp = getResources().getDisplayMetrics().density;
        int[] titles = {R.string.chk_termux, R.string.chk_perm, R.string.chk_ext, R.string.chk_node,
                R.string.chk_tmux, R.string.chk_script, R.string.chk_batt_app, R.string.chk_batt_termux};
        for (int i = 0; i < ROW_COUNT; i++) {
            View row = getLayoutInflater().inflate(R.layout.row_diag, list, false);
            ((TextView) row.findViewById(R.id.diagTitle)).setText(titles[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = (int) (10 * dp);
            row.setLayoutParams(lp);
            list.addView(row);
            rows[i] = row;
        }
        findViewById(R.id.btnRecheck).setOnClickListener(v -> runChecks());
        findViewById(R.id.btnFullSetup).setOnClickListener(v -> fullSetup());
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(TermuxBridge.ACTION_RESULT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
        receiverRegistered = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (dialog == null) runChecks();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        handler.removeCallbacksAndMessages(null);
        pendingId = 0;
        pendingIsInstall = false;
        Ui.dismiss(dialog);
        dialog = null;
    }

    // ---- checks ----

    private void runChecks() {
        handler.removeCallbacks(timeoutRunnable);
        pendingId = 0;
        boolean termux = TermuxBridge.isTermuxInstalled(this);
        boolean perm = termux && TermuxBridge.hasRunCommandPermission(this);

        set(ROW_TERMUX, termux ? OK : FAIL, getString(termux ? R.string.chk_termux_ok : R.string.chk_termux_bad),
                R.string.act_get_termux, this::getTermux);
        set(ROW_PERM, !termux ? PENDING : (perm ? OK : FAIL),
                getString(!termux ? R.string.diag_wait : (perm ? R.string.chk_perm_ok : R.string.chk_perm_bad)),
                R.string.diag_fix, this::requestPermission);
        for (int r = ROW_EXT; r <= ROW_SCRIPT; r++) {
            set(r, PENDING, getString(termux && perm ? R.string.diag_checking : R.string.diag_wait), 0, null);
        }
        updateBattery();

        if (termux && perm) {
            long id = newId();
            String error = TermuxBridge.runDiagnostics(this, resultIntent(id));
            if (error != null) {
                finishRemoteChecks(null);
            } else {
                pendingId = id;
                pendingIsInstall = false;
                handler.postDelayed(timeoutRunnable, TIMEOUT_MS);
            }
        }
        updateSummary();
    }

    private void updateBattery() {
        boolean app = Ui.isExemptFromBatteryOptimisation(this, getPackageName());
        set(ROW_BATT_APP, app ? OK : WARN, getString(app ? R.string.chk_batt_ok : R.string.chk_batt_bad),
                R.string.diag_fix, () -> Ui.requestBatteryExemption(this));
        boolean termux = TermuxBridge.isTermuxInstalled(this);
        boolean tx = termux && Ui.isExemptFromBatteryOptimisation(this, TermuxBridge.TERMUX_PACKAGE);
        set(ROW_BATT_TERMUX, !termux ? PENDING : (tx ? OK : WARN),
                getString(!termux ? R.string.diag_wait : (tx ? R.string.chk_batt_ok : R.string.chk_batt_bad)),
                R.string.diag_fix, () -> {
                    Toast.makeText(this, R.string.toast_battery_termux, Toast.LENGTH_LONG).show();
                    Ui.openBatteryList(this);
                });
    }

    /** b == null: Termux did not answer or refused the command (allow-external-apps is off). */
    private void finishRemoteChecks(Bundle b) {
        boolean answered = false;
        Map<String, String> kv = null;
        if (b != null) {
            int err = b.getInt("err", 0);
            String errmsg = b.getString("errmsg");
            boolean failed = err > 0 || (errmsg != null && !errmsg.trim().isEmpty());
            if (!failed && b.getInt("exitCode", -1) == 0) {
                String out = b.getString("stdout");
                kv = TermuxBridge.parseKeyValues(out == null ? "" : out);
                answered = !kv.isEmpty();
            }
        }
        if (!answered) {
            set(ROW_EXT, FAIL, getString(R.string.chk_ext_bad), R.string.diag_fix, this::showExternalApps);
            for (int r = ROW_NODE; r <= ROW_SCRIPT; r++) {
                set(r, PENDING, getString(R.string.diag_wait), 0, null);
            }
        } else {
            set(ROW_EXT, OK, getString(R.string.chk_ext_ok), 0, null);
            boolean node = "ok".equals(kv.get("NODE")) && "ok".equals(kv.get("NPX"));
            boolean tmux = "ok".equals(kv.get("TMUX"));
            boolean script = "ok".equals(kv.get("SCRIPT"));
            set(ROW_NODE, node ? OK : FAIL, getString(node ? R.string.chk_node_ok : R.string.chk_node_bad),
                    R.string.diag_fix, this::installDeps);
            set(ROW_TMUX, tmux ? OK : FAIL, getString(tmux ? R.string.chk_tmux_ok : R.string.chk_tmux_bad),
                    R.string.diag_fix, this::installDeps);
            set(ROW_SCRIPT, script ? OK : FAIL, getString(script ? R.string.chk_script_ok : R.string.chk_script_bad),
                    R.string.diag_fix, this::installScript);
        }
        updateSummary();
    }

    private void updateSummary() {
        int passed = 0;
        boolean pending = false;
        for (int i = 0; i < REQUIRED_ROWS; i++) {
            if (state[i] == OK) passed++;
            if (state[i] == PENDING && pendingId != 0L) pending = true;
        }
        if (pending) {
            summary.setText(R.string.diag_checking);
        } else if (passed == REQUIRED_ROWS) {
            summary.setText(R.string.diag_all_ok);
        } else {
            summary.setText(getString(R.string.diag_summary, passed, REQUIRED_ROWS));
        }
    }

    /** Paints one row. A Fix button shows only for FAIL and WARN rows that have a fix. */
    private void set(int index, int status, String sub, int fixLabel, Runnable fix) {
        state[index] = status;
        View row = rows[index];
        ImageView icon = row.findViewById(R.id.diagIcon);
        int color;
        int drawable;
        switch (status) {
            case OK:
                color = getColor(R.color.status_ok);
                drawable = R.drawable.ic_check;
                break;
            case FAIL:
                color = getColor(R.color.status_error);
                drawable = R.drawable.ic_cross;
                break;
            case WARN:
                color = getColor(R.color.status_warn);
                drawable = R.drawable.ic_battery;
                break;
            default:
                color = getColor(R.color.status_neutral);
                drawable = R.drawable.ic_dash;
                break;
        }
        icon.setImageResource(drawable);
        icon.setImageTintList(ColorStateList.valueOf(color));
        icon.setBackgroundTintList(ColorStateList.valueOf((color & 0x00FFFFFF) | 0x33000000));
        ((TextView) row.findViewById(R.id.diagSub)).setText(sub);
        Button button = row.findViewById(R.id.diagFix);
        boolean show = (status == FAIL || status == WARN) && fix != null;
        button.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            if (fixLabel != 0) button.setText(fixLabel);
            button.setOnClickListener(v -> fix.run());
        }
    }

    // ---- fixes ----

    private void getTermux() {
        replaceDialog(Ui.card(this, getString(R.string.termux_get_title), getString(R.string.termux_get_msg),
                null, null,
                new String[]{getString(R.string.act_get_termux), getString(R.string.act_close)},
                new Runnable[]{() -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://f-droid.org/packages/com.termux/")));
                    } catch (RuntimeException e) {
                        Toast.makeText(this, R.string.toast_no_browser, Toast.LENGTH_LONG).show();
                    }
                }, null}, 0, 0, false));
    }

    private void requestPermission() {
        try {
            requestPermissions(new String[]{TermuxBridge.PERMISSION_RUN_COMMAND}, REQ_PERMISSION);
        } catch (RuntimeException e) {
            replaceDialog(Ui.permissionHelp(this, this::requestPermission));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSION) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) {
            runChecks();
        } else {
            // Android TV often shows no usable dialog (or none at all). Offer ways around it.
            replaceDialog(Ui.permissionHelp(this, this::requestPermission));
        }
    }

    private void showExternalApps() {
        Ui.copy(this, TermuxBridge.ALLOW_EXTERNAL_COMMAND, R.string.toast_copied);
        replaceDialog(Ui.card(this, getString(R.string.ext_title), getString(R.string.ext_msg),
                TermuxBridge.ALLOW_EXTERNAL_COMMAND, null,
                new String[]{getString(R.string.act_open_termux), getString(R.string.act_copy_again),
                        getString(R.string.act_close)},
                new Runnable[]{() -> {
                    if (!Ui.openTermux(this)) Toast.makeText(this, R.string.err_termux_missing, Toast.LENGTH_LONG).show();
                }, () -> Ui.copy(this, TermuxBridge.ALLOW_EXTERNAL_COMMAND, R.string.toast_copied), null},
                0, 0, false));
    }

    private void installDeps() {
        String error = TermuxBridge.runInstallDepsForeground(this);
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, R.string.toast_deps_started, Toast.LENGTH_LONG).show();
        // From Android 10 on, Termux may not be allowed to pop up by itself. We are in the foreground.
        handler.postDelayed(() -> Ui.openTermux(this), 900L);
    }

    private void installScript() {
        String script;
        try {
            script = readAsset(TermuxBridge.ASSET_SCRIPT);
        } catch (IOException e) {
            Toast.makeText(this, getString(R.string.err_asset, e.getMessage()), Toast.LENGTH_LONG).show();
            return;
        }
        long id = newId();
        String error = TermuxBridge.installScript(this, script, resultIntent(id));
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show();
            return;
        }
        pendingId = id;
        pendingIsInstall = true;
        handler.postDelayed(timeoutRunnable, TIMEOUT_MS);
    }

    /** The long one-time setup. Needs the first three rows green; otherwise shows the manual way. */
    private void fullSetup() {
        boolean ready = state[ROW_TERMUX] == OK && state[ROW_PERM] == OK && state[ROW_EXT] == OK;
        if (!ready) {
            int why = state[ROW_TERMUX] != OK ? R.string.err_termux_missing
                    : state[ROW_PERM] != OK ? R.string.setup_why_permission : R.string.setup_why_blocked;
            showManualSetup(why);
            return;
        }
        String script = "";
        try {
            script = readAsset(TermuxBridge.ASSET_SCRIPT);
        } catch (IOException ignored) {
            // setup still works; the script can be installed from its own row later
        }
        String error = TermuxBridge.runSetupForeground(this, script);
        if (error != null) {
            showManualSetup(R.string.setup_why_blocked);
            return;
        }
        Toast.makeText(this, R.string.setup_started, Toast.LENGTH_LONG).show();
        handler.postDelayed(() -> Ui.openTermux(this), 900L);
    }

    /** Works everywhere: copy the command, open Termux, let the person paste it. */
    private void showManualSetup(int reasonRes) {
        Ui.copy(this, TermuxBridge.SETUP_COMMAND, R.string.toast_copied);
        replaceDialog(Ui.card(this, getString(R.string.setup_manual_title),
                getString(R.string.setup_manual_msg, getString(reasonRes)), TermuxBridge.SETUP_COMMAND, null,
                new String[]{getString(R.string.act_open_termux), getString(R.string.act_copy_again),
                        getString(R.string.act_close)},
                new Runnable[]{() -> {
                    if (!Ui.openTermux(this)) Toast.makeText(this, R.string.err_termux_missing, Toast.LENGTH_LONG).show();
                }, () -> Ui.copy(this, TermuxBridge.SETUP_COMMAND, R.string.toast_copied), null},
                0, 0, false));
    }

    // ---- helpers ----

    private void replaceDialog(Dialog d) {
        Ui.dismiss(dialog);
        dialog = d;
        d.setOnDismissListener(x -> {
            if (dialog == x) dialog = null;
        });
    }

    private long newId() {
        long id = random.nextLong();
        return id == 0L ? 1L : id;
    }

    private PendingIntent resultIntent(long id) {
        Intent intent = new Intent(TermuxBridge.ACTION_RESULT)
                .setPackage(getPackageName())
                .putExtra(TermuxBridge.EXTRA_REQUEST_ID, id);
        // targetSdk 28: PendingIntents are mutable by default, which Termux needs to add its result extras.
        return PendingIntent.getBroadcast(this, (int) (id & 0x7fffffffL), intent,
                PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private String appVersion() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private String readAsset(String name) throws IOException {
        try (InputStream in = getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            // Normalise to LF so a CRLF checkout on Windows can never break bash.
            return out.toString("UTF-8").replace("\r\n", "\n").replace('\r', '\n');
        }
    }
}
