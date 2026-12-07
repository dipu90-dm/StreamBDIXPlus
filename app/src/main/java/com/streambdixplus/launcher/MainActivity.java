package com.streambdixplus.launcher;

import android.app.Activity;
import android.app.Dialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.UnderlineSpan;
import android.view.View;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private enum Purpose { REFRESH, START, START_BG, STOP, INSTALL, HEALTH, LATEST }

    private static final int REQ_PERMISSION = 1001;
    private static final long RESULT_TIMEOUT_MS = 15000L;
    private static final long HEALTH_TIMEOUT_MS = 12000L;
    private static final long LATEST_TIMEOUT_MS = 40000L;      // "npm view" can be slow
    private static final long LATEST_EVERY_MS = 30L * 60L * 1000L;
    private static final long AUTO_REFRESH_MS = 5000L;
    private static final String PREVIEW_MARKER = "@@PREVIEW@@";
    private static final String DEFAULT_PORT = "7001";
    private static final String DASH = "\u2014";
    private static final int MAX_LINE_CHARS = 300;
    private static final Pattern ANSI_PATTERN = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern BORDER_ONLY = Pattern.compile("^[-=_*+|~#.:\\s]+$");
    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s]+");
    private static final Pattern PORT_PATTERN =
            Pattern.compile("https?://(?:127\\.0\\.0\\.1|localhost|0\\.0\\.0\\.0):(\\d{2,5})");

    // ---- state (declared before the anonymous classes that use it) ----
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SecureRandom random = new SecureRandom();
    private boolean receiverRegistered;
    private long pendingRequestId;
    private Purpose pendingPurpose;
    private Purpose queuedAfterPermission;
    private Dialog activeDialog;

    // Views. The phone layout and the TV layout share most ids; the rest can be null.
    private TextView statusView;
    private TextView messageView;
    private TextView previewView;
    private TextView pillView;
    private TextView uptimeView;
    private TextView pidView;
    private TextView versionView;
    private TextView urlView;
    private TextView manifestView;
    private TextView updateView;
    private TextView healthView;
    private TextView crashView;
    private View statusRing;
    private View connDot;
    private View terminalBody;
    private View collapseButton;
    private View stremioButton;
    private ImageView statusIcon;
    private ScrollView logScroll;

    private String appVersion = "";
    private String appliedLanguage = "";
    private String serverPort = DEFAULT_PORT;
    private String lastPreview = "";
    private String installedVersion = "";
    private boolean autoInstallTried;
    private boolean wasRunning;             // server was seen running on the last check
    private boolean requestHealth;          // Status button: run the health test after the refresh
    private long startedEpoch;              // seconds, 0 = unknown / not running

    private final Runnable uptimeTicker = new Runnable() {
        @Override public void run() {
            if (startedEpoch <= 0L) return;
            long secs = System.currentTimeMillis() / 1000L - startedEpoch;
            uptimeView.setText(formatUptime(secs));
            handler.postDelayed(this, 1000L);
        }
    };

    private final Runnable timeoutRunnable = new Runnable() {
        @Override public void run() {
            Purpose p = pendingPurpose;
            pendingPurpose = null;
            pendingRequestId = 0;
            if (p == Purpose.LATEST) {
                scheduleRefresh();
            } else if (p == Purpose.HEALTH) {
                setHealth(getString(R.string.health_fail, "timeout"), R.color.status_error);
                scheduleRefresh();
            } else {
                showError(getString(R.string.err_timeout));
            }
        }
    };

    private final Runnable autoRefreshRunnable = new Runnable() {
        @Override public void run() {
            if (pendingPurpose == null && receiverRegistered) {
                perform(Purpose.REFRESH, true);
            }
        }
    };

    /** After Stop: closes Termux itself (no result is expected; the process is gone afterwards). */
    private final Runnable closeTermuxRunnable = new Runnable() {
        @Override public void run() {
            if (TermuxBridge.isTermuxInstalled(MainActivity.this)
                    && TermuxBridge.hasRunCommandPermission(MainActivity.this)) {
                TermuxBridge.runBackground(MainActivity.this, "quit", null);
            }
        }
    };

    private final Runnable openTermuxRunnable = new Runnable() {
        @Override public void run() {
            openTermuxUi();
        }
    };

    private final BroadcastReceiver resultReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            long id = intent.getLongExtra(TermuxBridge.EXTRA_REQUEST_ID, 0L);
            if (pendingPurpose == null || id == 0L || id != pendingRequestId) {
                return; // stale or foreign result
            }
            handler.removeCallbacks(timeoutRunnable);
            Purpose purpose = pendingPurpose;
            pendingPurpose = null;
            pendingRequestId = 0;
            handleResult(purpose, intent.getBundleExtra(TermuxBridge.EXTRA_RESULT_BUNDLE));
        }
    };

    // ---- lifecycle ----

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(LocaleHelper.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        appliedLanguage = Prefs.language(this);

        statusView = findViewById(R.id.tvStatus);
        messageView = findViewById(R.id.tvMessage);
        previewView = findViewById(R.id.tvPreview);
        pillView = findViewById(R.id.tvPill);
        uptimeView = findViewById(R.id.tvUptime);
        pidView = findViewById(R.id.tvPid);
        versionView = findViewById(R.id.tvVersion);
        urlView = findViewById(R.id.tvUrl);                 // TV layout only
        manifestView = findViewById(R.id.tvManifest);
        updateView = findViewById(R.id.tvUpdate);
        healthView = findViewById(R.id.tvHealth);
        crashView = findViewById(R.id.tvCrash);
        statusRing = findViewById(R.id.statusRing);         // phone layout only
        statusIcon = findViewById(R.id.statusIcon);         // phone layout only
        connDot = findViewById(R.id.connDot);
        terminalBody = findViewById(R.id.terminalBody);
        collapseButton = findViewById(R.id.btnCollapse);
        stremioButton = findViewById(R.id.btnStremio);
        logScroll = findViewById(R.id.logScroll);

        appVersion = readAppVersion();
        String titleText = getString(R.string.header_title);
        SpannableString title = new SpannableString(titleText);
        title.setSpan(new ForegroundColorSpan(getColor(R.color.accent)),
                titleText.length() - 1, titleText.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ((TextView) findViewById(R.id.tvTitle)).setText(title);
        ((TextView) findViewById(R.id.tvAppVersion)).setText("v" + appVersion);

        findViewById(R.id.btnStart).setOnClickListener(v -> {
            Watchdog.setUserStopped(this, false);
            perform(Purpose.START);
        });
        findViewById(R.id.btnStop).setOnClickListener(v -> confirmStop());
        findViewById(R.id.btnStatus).setOnClickListener(v -> {
            requestHealth = true;
            perform(Purpose.REFRESH);
        });
        findViewById(R.id.btnSetup).setOnClickListener(
                v -> startActivity(new Intent(this, DiagnosticsActivity.class)));
        findViewById(R.id.btnTermux).setOnClickListener(v -> openTermuxUi());
        findViewById(R.id.btnSettings).setOnClickListener(
                v -> startActivity(new Intent(this, SettingsActivity.class)));
        if (urlView != null) urlView.setOnClickListener(v -> openWebUi());
        findViewById(R.id.btnManifest).setOnClickListener(
                v -> Ui.copy(this, manifestUrl(), R.string.toast_manifest_copied));
        findViewById(R.id.btnQr).setOnClickListener(v -> showQr());
        stremioButton.setOnClickListener(v -> openStremio());
        View copy = findViewById(R.id.btnCopy);
        copy.setOnClickListener(v -> {
            String text = LogStore.visibleText();
            if (text.isEmpty()) return;
            Ui.copy(this, text, R.string.toast_log_copied);
        });
        copy.setOnLongClickListener(v -> {
            LogExport.export(this);
            return true;
        });
        findViewById(R.id.btnClear).setOnClickListener(v -> clearLogs());
        collapseButton.setOnClickListener(v -> toggleTerminal());

        clearStats();
        showState(getString(R.string.status_idle), getString(R.string.detail_idle), R.color.status_neutral);
        showPreview(getString(R.string.preview_empty));
        updateCrashNote();
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter resultFilter = new IntentFilter(TermuxBridge.ACTION_RESULT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(resultReceiver, resultFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(resultReceiver, resultFilter);
        }
        receiverRegistered = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!appliedLanguage.equals(Prefs.language(this))) {
            recreate();                       // language changed in Settings
            return;
        }
        updateCrashNote();
        if (pendingPurpose != null || activeDialog != null) return;
        if (!TermuxBridge.isTermuxInstalled(this)) {
            showError(getString(R.string.err_termux_missing));
        } else if (!TermuxBridge.hasRunCommandPermission(this)) {
            showState(getString(R.string.status_idle), getString(R.string.msg_permission_needed),
                    R.color.status_warn);
        } else if (!autoInstallTried && !Prefs.sp(this).getString(Prefs.KEY_SCRIPT_FOR, "").equals(appVersion)) {
            // New launcher version (or "Reinstall helper script"): put the matching script into Termux first.
            autoInstallTried = true;
            perform(Purpose.INSTALL);
        } else {
            perform(Purpose.REFRESH);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (receiverRegistered) {
            unregisterReceiver(resultReceiver);
            receiverRegistered = false;
        }
        handler.removeCallbacks(timeoutRunnable);
        handler.removeCallbacks(openTermuxRunnable);
        handler.removeCallbacks(autoRefreshRunnable);
        handler.removeCallbacks(uptimeTicker);
        pendingPurpose = null;
        pendingRequestId = 0;
        requestHealth = false;
        autoInstallTried = false;
        dismissDialog();
    }

    @Override
    protected void onDestroy() {
        dismissDialog();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSION) return;
        Purpose queued = queuedAfterPermission;
        queuedAfterPermission = null;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            // Android TV often shows no usable dialog (or none at all). Offer ways around it.
            queuedAfterPermission = queued;
            showError(getString(R.string.err_permission_denied));
            showPermissionHelp();
            return;
        }
        if (queued == Purpose.STOP) {
            confirmStop();
        } else if (queued != null) {
            perform(queued);
        }
    }

    // ---- actions ----

    private boolean ensureReady(Purpose purpose) {
        if (!TermuxBridge.isTermuxInstalled(this)) {
            showError(getString(R.string.err_termux_missing));
            return false;
        }
        if (!TermuxBridge.hasRunCommandPermission(this)) {
            queuedAfterPermission = purpose;
            showState(getString(R.string.status_idle), getString(R.string.msg_permission_needed),
                    R.color.status_warn);
            requestRunCommandPermission();
            return false;
        }
        return true;
    }

    private void requestRunCommandPermission() {
        try {
            requestPermissions(new String[]{TermuxBridge.PERMISSION_RUN_COMMAND}, REQ_PERMISSION);
        } catch (RuntimeException e) {
            showPermissionHelp();
        }
    }

    private void perform(Purpose purpose) {
        perform(purpose, false);
    }

    private void cancelPending() {
        handler.removeCallbacks(timeoutRunnable);
        pendingPurpose = null;
        pendingRequestId = 0;
    }

    /** silent = background auto-refresh: no "working" flicker, no "busy" toast. */
    private void perform(Purpose purpose, boolean silent) {
        if (pendingPurpose != null) {
            boolean background = pendingPurpose == Purpose.LATEST || pendingPurpose == Purpose.HEALTH;
            if (!silent && background) {
                cancelPending();               // a person's tap beats a slow background check
            } else {
                if (!silent) Toast.makeText(this, R.string.msg_busy, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (!ensureReady(purpose)) return;

        long id = newRequestId();
        PendingIntent resultIntent = newResultIntent(id);
        String error;
        switch (purpose) {
            case INSTALL:
                String script;
                try {
                    script = readAsset(TermuxBridge.ASSET_SCRIPT);
                } catch (IOException e) {
                    showError(getString(R.string.err_asset, e.getMessage()));
                    return;
                }
                error = TermuxBridge.installScript(this, script, resultIntent);
                break;
            case STOP:
                error = TermuxBridge.runBackground(this, "stop", resultIntent);
                break;
            case START_BG:
                error = TermuxBridge.runBackground(this, "start-bg", resultIntent);
                break;
            case HEALTH:
                error = TermuxBridge.runScript(this, resultIntent, "health", serverPort);
                break;
            case LATEST:
                error = TermuxBridge.runScript(this, resultIntent, "latest");
                break;
            default: // REFRESH and START both begin with a status check
                error = TermuxBridge.runBackground(this, "status", resultIntent);
                break;
        }
        if (error != null) {
            if (purpose == Purpose.LATEST) return;
            showError(error);
            return;
        }
        pendingRequestId = id;
        pendingPurpose = purpose;
        long timeout = purpose == Purpose.LATEST ? LATEST_TIMEOUT_MS
                : purpose == Purpose.HEALTH ? HEALTH_TIMEOUT_MS : RESULT_TIMEOUT_MS;
        handler.postDelayed(timeoutRunnable, timeout);
        if (!silent) showState(getString(R.string.status_working), "", R.color.status_neutral);
    }

    private void scheduleRefresh() {
        handler.removeCallbacks(autoRefreshRunnable);
        handler.postDelayed(autoRefreshRunnable, AUTO_REFRESH_MS);
    }

    private void confirmStop() {
        if (pendingPurpose != null) {
            Toast.makeText(this, R.string.msg_busy, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureReady(Purpose.STOP)) return;
        showCard(Ui.card(this, getString(R.string.confirm_stop_title), getString(R.string.confirm_stop_msg),
                null, null,
                new String[]{getString(R.string.act_stop), getString(R.string.act_cancel)},
                new Runnable[]{() -> {
                    Watchdog.setUserStopped(this, true);     // a deliberate stop is not a crash
                    perform(Purpose.STOP);
                }, null},
                0, 1, true));
    }

    private void showPermissionHelp() {
        showCard(Ui.permissionHelp(this, this::requestRunCommandPermission));
    }

    // ---- Stremio link and QR ----

    private String stremioUrl() {
        return "stremio://127.0.0.1:" + serverPort + "/manifest.json";
    }

    private void openStremio() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(stremioUrl())));
        } catch (RuntimeException e) {
            // Stremio is not installed (or does not handle stremio://): hand over the plain link instead.
            Ui.copy(this, manifestUrl(), R.string.toast_no_stremio);
        }
    }

    private void showQr() {
        String link = stremioUrl();
        boolean[][] modules = QrCode.encode(link);
        if (modules == null) {
            Toast.makeText(this, R.string.qr_too_long, Toast.LENGTH_SHORT).show();
            return;
        }
        Bitmap bitmap = Ui.qrBitmap(modules, 660);
        showCard(Ui.card(this, getString(R.string.qr_title), getString(R.string.qr_msg, link), null, bitmap,
                new String[]{getString(R.string.act_close)}, new Runnable[]{null}, -1, 0, false));
    }

    // ---- popup bookkeeping ----

    private void showCard(Dialog d) {
        Dialog old = activeDialog;
        activeDialog = d;
        d.setOnDismissListener(x -> {
            if (activeDialog == x) activeDialog = null;
        });
        if (old != null && old != d) Ui.dismiss(old);
    }

    private void dismissDialog() {
        if (activeDialog != null) {
            Dialog d = activeDialog;
            activeDialog = null;
            Ui.dismiss(d);
        }
    }

    private long newRequestId() {
        long id = random.nextLong();
        return id == 0L ? 1L : id;
    }

    private PendingIntent newResultIntent(long id) {
        Intent intent = new Intent(TermuxBridge.ACTION_RESULT)
                .setPackage(getPackageName())
                .putExtra(TermuxBridge.EXTRA_REQUEST_ID, id);
        // targetSdk 28: PendingIntents are mutable by default, which Termux needs in order to add its
        // result extras. If you ever raise targetSdk to 31+, add PendingIntent.FLAG_MUTABLE here.
        return PendingIntent.getBroadcast(this, (int) (id & 0x7fffffffL), intent,
                PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private void openTermuxUi() {
        if (!Ui.openTermux(this)) showError(getString(R.string.err_termux_missing));
    }

    // ---- results ----

    private void handleResult(Purpose purpose, Bundle b) {
        handler.removeCallbacks(autoRefreshRunnable);
        boolean quiet = purpose == Purpose.LATEST || purpose == Purpose.HEALTH;
        if (b == null) {
            if (quiet) quietFailure(purpose, getString(R.string.err_no_result));
            else showError(getString(R.string.err_no_result));
            return;
        }
        int err = b.getInt("err", 0);
        String errmsg = b.getString("errmsg");
        if (err > 0 || (errmsg != null && !errmsg.trim().isEmpty())) {
            String why = (errmsg == null || errmsg.trim().isEmpty()) ? ("code " + err) : errmsg.trim();
            if (quiet) quietFailure(purpose, why);
            else showError(getString(R.string.err_termux_failed, why));
            return;
        }
        int exitCode = b.getInt("exitCode", -1);
        String stdout = nz(b.getString("stdout")).trim();
        String stderr = nz(b.getString("stderr")).trim();

        if (exitCode == 127 || stderr.contains("No such file or directory")) {
            if (quiet) quietFailure(purpose, getString(R.string.err_script_missing));
            else showError(getString(R.string.err_script_missing));
            return;
        }

        if (purpose == Purpose.INSTALL) {
            if (exitCode == 0) {
                Prefs.sp(this).edit().putString(Prefs.KEY_SCRIPT_FOR, appVersion).apply();
                showState(getString(R.string.status_idle), getString(R.string.msg_install_ok),
                        R.color.status_ok);
                perform(Purpose.REFRESH);
            } else {
                showError(getString(R.string.err_install_failed, stderr.isEmpty() ? ("exit " + exitCode) : stderr));
            }
            return;
        }

        if (purpose == Purpose.START_BG) {
            if (exitCode != 0) {
                showError(getString(R.string.err_script_failed, exitCode, stderr.isEmpty() ? stdout : stderr));
                return;
            }
            // Started detached in tmux. Termux stays where it is; confirm with a status check shortly.
            showState(getString(R.string.status_starting), getString(R.string.msg_starting_bg), R.color.status_accent);
            handler.postDelayed(autoRefreshRunnable, 2000L);
            return;
        }

        String kvText = stdout;
        String preview = null;   // null = old script without preview support
        int marker = stdout.indexOf(PREVIEW_MARKER);
        if (marker >= 0) {
            kvText = stdout.substring(0, marker);
            preview = stdout.substring(marker + PREVIEW_MARKER.length()).trim();
        }
        Map<String, String> kv = TermuxBridge.parseKeyValues(kvText);

        if (purpose == Purpose.LATEST) {
            handleLatest(kv);
            return;
        }
        if (purpose == Purpose.HEALTH) {
            handleHealth(exitCode, kv);
            return;
        }

        if (purpose == Purpose.STOP) {
            boolean stopped = "STOPPED".equals(kv.get("STATE"));
            if (stopped) {
                wasRunning = false;
                showPreview(getString(R.string.preview_empty));
                clearStats();
                // Server is down: close Termux too. Short delay so the screen updates first.
                handler.postDelayed(closeTermuxRunnable, 700L);
            }
            showState(getString(stopped ? R.string.status_stopped : R.string.status_running),
                    stopped ? getString(R.string.msg_stopped_ok) : stdout,
                    stopped ? R.color.status_warn : R.color.status_ok);
            return;
        }

        if (exitCode != 0) {
            showError(getString(R.string.err_script_failed, exitCode, stderr.isEmpty() ? stdout : stderr));
            return;
        }

        lastPreview = preview == null ? "" : preview;
        if (preview == null) {
            showPreview(getString(R.string.preview_update_script));
        } else if (preview.isEmpty()) {
            showPreview(getString(R.string.preview_empty));
        } else {
            showPreview(preview);
        }

        String state = kv.get("STATE");
        if ("RUNNING".equals(state)) {
            onRunning(purpose, kv);
        } else if ("STOPPED".equals(state)) {
            onStopped(purpose, kv);
        } else {
            showError(getString(R.string.err_unexpected, stdout));
        }
    }

    /** LATEST and HEALTH are background niceties: a failure never replaces the status card. */
    private void quietFailure(Purpose purpose, String why) {
        if (purpose == Purpose.HEALTH) {
            setHealth(getString(R.string.health_fail, why), R.color.status_error);
        }
        scheduleRefresh();
    }

    private void handleLatest(Map<String, String> kv) {
        String latest = nz(kv.get("LATEST"));
        if (!latest.isEmpty()) {
            Prefs.sp(this).edit().putString(Prefs.KEY_LATEST, latest).apply();
            updateVersionLine();
        }
        scheduleRefresh();
    }

    private void handleHealth(int exitCode, Map<String, String> kv) {
        String health = nz(kv.get("HEALTH"));
        if (exitCode == 64 || health.isEmpty()) {
            setHealth(getString(R.string.health_old_script), R.color.status_warn);
        } else if ("OK".equals(health)) {
            int ms = parseInt(kv.get("MS"));
            String addon = nz(kv.get("ADDON"));
            setHealth(addon.isEmpty() ? getString(R.string.health_ok, ms)
                    : getString(R.string.health_ok_named, ms, addon), R.color.status_ok);
        } else if ("HTTP".equals(health)) {
            setHealth(getString(R.string.health_http, nz(kv.get("HTTP")), parseInt(kv.get("MS"))),
                    R.color.status_warn);
        } else {
            setHealth(getString(R.string.health_fail, nz(kv.get("ERR"))), R.color.status_error);
        }
        scheduleRefresh();
    }

    private void onRunning(Purpose purpose, Map<String, String> kv) {
        wasRunning = true;
        String pids = nz(kv.get("PIDS"));
        String pid = nz(kv.get("NODE_PID"));
        if (pid.isEmpty()) {
            int sp = pids.indexOf(' ');
            pid = sp > 0 ? pids.substring(0, sp) : pids;
        }
        String version = nz(kv.get("VERSION"));
        installedVersion = version;
        setStartedEpoch(nz(kv.get("STARTED")));      // also starts the 1-second uptime ticker
        setStats(nz(kv.get("UPTIME")), pid, version);
        updateServerUrl(lastPreview);
        updateVersionLine();
        stremioButton.setVisibility(View.VISIBLE);
        if (purpose != Purpose.START) {
            showState(getString(R.string.status_running), "", R.color.status_ok);
            if (requestHealth && purpose == Purpose.REFRESH) {
                requestHealth = false;
                setHealth(getString(R.string.health_checking), R.color.text_dim);
                perform(Purpose.HEALTH, true);        // its result schedules the next refresh
                return;
            }
            scheduleRefresh();
            maybeCheckLatest();
            return;
        }
        // START while already running: never start a second instance and never create a new Termux
        // session. Just tell the person; Termux is not brought to the front. The status keeps refreshing.
        int msg = "yes".equals(kv.get("ATTACHABLE")) ? R.string.msg_attached : R.string.msg_already_other;
        showState(getString(R.string.status_running), getString(msg, pids), R.color.status_ok);
        Toast.makeText(this, R.string.toast_already_running, Toast.LENGTH_LONG).show();
        scheduleRefresh();
    }

    private void onStopped(Purpose purpose, Map<String, String> kv) {
        clearStats();
        boolean died = wasRunning && !Watchdog.userStopped(this);
        wasRunning = false;
        if (requestHealth) {
            requestHealth = false;
            setHealth(getString(R.string.health_not_running), R.color.status_warn);
        }
        if ("missing".equals(kv.get("NODE"))) {
            showError(getString(R.string.err_node_missing));
            return;
        }
        if ("missing".equals(kv.get("NPX"))) {
            showError(getString(R.string.err_npx_missing));
            return;
        }
        if (died && purpose != Purpose.START && handleCrash()) {
            return;
        }
        if (purpose != Purpose.START) {
            String last = nz(kv.get("LAST_EXIT"));
            String detail = last.isEmpty() ? getString(R.string.detail_idle)
                    : getString(R.string.detail_last_exit, last);
            showState(getString(R.string.status_stopped), detail, R.color.status_warn);
            scheduleRefresh();
            return;
        }
        if ("installed".equals(kv.get("TMUX"))) {
            // Normal path: start detached in tmux, Termux stays in the background.
            showState(getString(R.string.status_starting), getString(R.string.msg_starting_bg), R.color.status_accent);
            perform(Purpose.START_BG, true);
            return;
        }
        // No tmux (or an old helper script that does not report it): old behaviour, visible Termux session.
        String error = TermuxBridge.runForeground(this, "start");
        if (error != null) {
            showError(error);
            return;
        }
        showState(getString(R.string.status_starting), getString(R.string.msg_starting), R.color.status_accent);
        // TV / Android 10+ fix: Termux is usually not allowed to open its own window from the background
        // (it needs "Display over other apps", which many TV boxes cannot grant). This app is in the
        // foreground, so it brings Termux up itself; the new session is the one shown.
        handler.removeCallbacks(openTermuxRunnable);
        handler.postDelayed(openTermuxRunnable, 900L);
    }

    /**
     * The server was running and is gone without a Stop. Returns true if a restart is under way.
     * While the status-notification service runs, it owns the counting and restarting.
     */
    private boolean handleCrash() {
        if (ServerService.running) {
            updateCrashNote();
            return false;
        }
        Watchdog.recordCrash(this);
        updateCrashNote();
        if (!Watchdog.autoRestartEnabled(this)) return false;
        if (Watchdog.takeRestart(this)) {
            Toast.makeText(this, R.string.toast_auto_restart, Toast.LENGTH_LONG).show();
            showState(getString(R.string.status_starting), "", R.color.status_accent);
            perform(Purpose.START, true);
            return true;
        }
        Toast.makeText(this, R.string.toast_restart_limit, Toast.LENGTH_LONG).show();
        return false;
    }

    private void maybeCheckLatest() {
        long last = Prefs.sp(this).getLong(Prefs.KEY_LATEST_CHECKED, 0L);
        long now = System.currentTimeMillis();
        if (now - last < LATEST_EVERY_MS && now >= last) return;
        Prefs.sp(this).edit().putLong(Prefs.KEY_LATEST_CHECKED, now).apply();
        perform(Purpose.LATEST, true);
    }

    // ---- status card ----

    private void showState(String headline, String detail, int colorRes) {
        int color = getColor(colorRes);
        String text = nz(detail);
        pillView.setText(headline);
        pillView.setTextColor(color);
        pillView.setBackgroundTintList(ColorStateList.valueOf((color & 0x00FFFFFF) | 0x33000000));
        statusView.setText(titleFor(headline, colorRes));
        messageView.setText(text);
        messageView.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);

        ColorStateList tint = ColorStateList.valueOf(color);
        if (statusRing != null) statusRing.setBackgroundTintList(tint);
        if (statusIcon != null) {
            statusIcon.setImageResource(iconFor(colorRes));
            statusIcon.setImageTintList(tint);
        }
    }

    private String titleFor(String headline, int colorRes) {
        if (headline.equals(getString(R.string.status_running))) return getString(R.string.title_online);
        if (headline.equals(getString(R.string.status_stopped))) return getString(R.string.title_offline);
        if (headline.equals(getString(R.string.status_starting))) return getString(R.string.title_starting);
        if (headline.equals(getString(R.string.status_working))) return getString(R.string.title_working);
        if (headline.equals(getString(R.string.status_error))) return getString(R.string.title_problem);
        return getString(colorRes == R.color.status_warn ? R.string.title_action : R.string.title_ready);
    }

    private static int iconFor(int colorRes) {
        if (colorRes == R.color.status_ok) return R.drawable.ic_check;
        if (colorRes == R.color.status_error) return R.drawable.ic_alert;
        if (colorRes == R.color.status_warn) return R.drawable.ic_stop_outline;
        return R.drawable.ic_dots;
    }

    private void setHealth(String text, int colorRes) {
        if (healthView == null) return;
        healthView.setText(text);
        healthView.setTextColor(getColor(colorRes));
        healthView.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void updateCrashNote() {
        if (crashView == null) return;
        int n = Watchdog.crashesToday(this);
        crashView.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
        if (n > 0) crashView.setText(getResources().getQuantityString(R.plurals.crash_note, n, n));
    }

    /** "Installed 1.4.1 · Latest 1.4.2" (+ a hint when they differ). */
    private void updateVersionLine() {
        if (updateView == null) return;
        String latest = Prefs.sp(this).getString(Prefs.KEY_LATEST, "");
        String text = "";
        int color = R.color.text_dim;
        if (!latest.isEmpty() && !installedVersion.isEmpty()) {
            boolean newer = compareVersions(latest, installedVersion) > 0;
            text = getString(newer ? R.string.update_new : R.string.update_both, installedVersion, latest);
            if (newer) color = R.color.status_warn;
        } else if (!latest.isEmpty()) {
            text = getString(R.string.update_latest_only, latest);
        }
        updateView.setText(text);
        updateView.setTextColor(getColor(color));
        updateView.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static int compareVersions(String a, String b) {
        String[] x = a.split("[.+-]");
        String[] y = b.split("[.+-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? parseInt(x[i]) : 0;
            int q = i < y.length ? parseInt(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(nz(s).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---- stats row, URL row ----

    private void setStats(String uptime, String pid, String version) {
        if (startedEpoch <= 0L) uptimeView.setText(uptime.isEmpty() ? DASH : uptime);
        pidView.setText(pid.isEmpty() ? DASH : pid);
        versionView.setText(version.isEmpty() ? DASH : version);
    }

    private void clearStats() {
        handler.removeCallbacks(uptimeTicker);
        startedEpoch = 0L;
        installedVersion = "";
        setStats("", "", "");
        stremioButton.setVisibility(View.GONE);
        setHealth("", R.color.text_dim);
        if (updateView != null) updateView.setVisibility(View.GONE);
    }

    private void setStartedEpoch(String epochSeconds) {
        long secs = 0L;
        try {
            secs = Long.parseLong(epochSeconds.trim());
        } catch (NumberFormatException ignored) {
            // unknown: the status text from the script is used instead
        }
        handler.removeCallbacks(uptimeTicker);
        if (secs <= 0L) {
            startedEpoch = 0L;
            return;
        }
        startedEpoch = secs;
        uptimeTicker.run();            // shows the uptime now and then ticks every second
    }

    private static String formatUptime(long secs) {
        if (secs < 0L) secs = 0L;
        long h = secs / 3600L;
        long m = (secs % 3600L) / 60L;
        long sec = secs % 60L;
        if (h > 0L) return String.format(Locale.US, "%dh %02dm", h, m);
        return String.format(Locale.US, "%dm %02ds", m, sec);
    }

    private void updateServerUrl(String previewText) {
        Matcher m = PORT_PATTERN.matcher(nz(previewText));
        if (m.find()) serverPort = m.group(1);
        if (urlView != null) urlView.setText(webUiUrl());
        manifestView.setText("127.0.0.1:" + serverPort + "/manifest.json");
    }

    private String webUiUrl() {
        return "http://127.0.0.1:" + serverPort;
    }

    private String manifestUrl() {
        return webUiUrl() + "/manifest.json";
    }

    private void openWebUi() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(webUiUrl())));
        } catch (RuntimeException e) {
            Toast.makeText(this, R.string.toast_no_browser, Toast.LENGTH_LONG).show();
        }
    }

    // ---- live terminal ----

    private void showPreview(String text) {
        String t = nz(text);
        boolean placeholder = t.equals(getString(R.string.preview_empty))
                || t.equals(getString(R.string.preview_update_script));
        if (!placeholder && !t.isEmpty()) {
            LogStore.addWindow(cleanLines(t));
            renderLog();
            setConnected(true);
            return;
        }
        // Nothing live. Keep showing what was already logged (a crash message stays readable).
        setConnected(false);
        if (!LogStore.hasVisible()) {
            LogStore.resetWindow();
            SpannableString dim = new SpannableString(t);
            dim.setSpan(new ForegroundColorSpan(getColor(R.color.text_dim)), 0, t.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            previewView.setText(dim);
        }
    }

    /**
     * Turns the raw tmux text into plain lines. StreamBDIX+ draws boxes and spinners; Android's monospace
     * font has no glyph for many of them, so they showed up as empty squares. They are removed here.
     */
    private List<String> cleanLines(String raw) {
        List<String> out = new ArrayList<>();
        for (String line : ANSI_PATTERN.matcher(raw).replaceAll("").split("\r?\n")) {
            StringBuilder sb = new StringBuilder(line.length());
            for (int i = 0; i < line.length(); ) {
                int cp = line.codePointAt(i);
                i += Character.charCount(cp);
                if (cp == '\t') {
                    sb.append(' ');
                } else if (cp < 0x20 || cp == 0x7F || cp == 0xFFFD
                        || (cp >= 0x2500 && cp <= 0x25FF)      // box drawing, blocks, geometric shapes
                        || (cp >= 0x2800 && cp <= 0x28FF)      // braille spinners
                        || (cp >= 0xE000 && cp <= 0xF8FF)      // private-use icon fonts
                        || (cp >= 0x200B && cp <= 0x200F)) {   // zero-width marks
                    sb.append(' ');
                } else {
                    sb.appendCodePoint(cp);
                }
            }
            String clean = sb.toString().replaceAll("\\s{2,}", " ").trim();
            if (clean.isEmpty() || BORDER_ONLY.matcher(clean).matches()) continue;
            if (clean.length() > MAX_LINE_CHARS) clean = clean.substring(0, MAX_LINE_CHARS);
            out.add(clean);
        }
        return out;
    }

    private void renderLog() {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        for (int i = LogStore.clearedUpTo(); i < LogStore.size(); i++) {
            String text = LogStore.entry(i)[1];
            int start = sb.length();
            sb.append(text).append('\n');
            styleText(sb, text, start);
        }
        previewView.setText(sb);
        scrollLogToEnd();
    }

    /** Green for prompts and success lines, red for errors, blue underlined for links. */
    private void styleText(SpannableStringBuilder sb, String text, int offset) {
        String l = text.toLowerCase(Locale.ROOT);
        int color = 0;
        if (l.contains("error") || l.contains("failed") || l.contains("exception")
                || l.contains("eaddrinuse") || l.contains("not found")) {
            color = getColor(R.color.terminal_err);
        } else if (text.startsWith("$") || l.contains("success") || l.contains("started")) {
            color = getColor(R.color.terminal_ok);
        }
        if (color != 0) {
            sb.setSpan(new ForegroundColorSpan(color), offset, offset + text.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        Matcher m = URL_PATTERN.matcher(text);
        while (m.find()) {
            sb.setSpan(new ForegroundColorSpan(getColor(R.color.terminal_link)),
                    offset + m.start(), offset + m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new UnderlineSpan(), offset + m.start(), offset + m.end(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private void setConnected(boolean connected) {
        connDot.setBackgroundTintList(ColorStateList.valueOf(
                getColor(connected ? R.color.status_ok : R.color.text_dim)));
    }

    private void clearLogs() {
        LogStore.clear();
        previewView.setText("");
    }

    private void toggleTerminal() {
        boolean collapsed = terminalBody.getVisibility() == View.GONE;
        terminalBody.setVisibility(collapsed ? View.VISIBLE : View.GONE);
        collapseButton.setRotation(collapsed ? 0f : 180f);
    }

    private void scrollLogToEnd() {
        logScroll.post(() -> logScroll.scrollTo(0, previewView.getHeight()));
    }

    // ---- helpers ----

    private String readAppVersion() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private void showError(String message) {
        showState(getString(R.string.status_error), message, R.color.status_error);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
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
