package com.streambdixplus.launcher;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** Settings: toggles, language, battery shortcuts, diagnostics, log export, maintenance. */
public class SettingsActivity extends Activity {

    private LinearLayout list;
    private Dialog dialog;
    private TextView languageSub;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(LocaleHelper.wrap(base));
    }

    @Override
    protected void onCreate(android.os.Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        list = findViewById(R.id.settingsList);

        View first = addToggle(R.string.set_boot, R.string.set_boot_sub, Prefs.KEY_BOOT_START, null);
        addToggle(R.string.set_watchdog, R.string.set_watchdog_sub, Prefs.KEY_WATCHDOG, null);
        addToggle(R.string.set_notif, R.string.set_notif_sub, Prefs.KEY_NOTIFICATION, on -> {
            Intent svc = new Intent(this, ServerService.class);
            try {
                if (on) startForegroundService(svc); else stopService(svc);
            } catch (RuntimeException e) {
                Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            }
        });
        View lang = addAction(getString(R.string.set_language), languageName(), this::chooseLanguage);
        languageSub = lang.findViewById(R.id.rowSub);
        addAction(getString(R.string.set_battery), getString(R.string.set_battery_sub), this::showBattery);
        addAction(getString(R.string.set_diag), getString(R.string.set_diag_sub),
                () -> startActivity(new Intent(this, DiagnosticsActivity.class)));
        addAction(getString(R.string.set_export), getString(R.string.set_export_sub), () -> LogExport.export(this));
        addAction(getString(R.string.set_copy_setup), getString(R.string.set_copy_setup_sub),
                () -> Ui.copy(this, TermuxBridge.SETUP_COMMAND, R.string.toast_copied));
        addAction(getString(R.string.set_reinstall), getString(R.string.set_reinstall_sub), () -> {
            // MainActivity notices the cleared marker in onResume and installs the script again.
            Prefs.sp(this).edit().remove(Prefs.KEY_SCRIPT_FOR).apply();
            Toast.makeText(this, R.string.toast_reinstall, Toast.LENGTH_SHORT).show();
            finish();
        });
        addAction(getString(R.string.set_app_settings), getString(R.string.set_app_settings_sub),
                () -> Ui.openAppSettings(this));
        addAction(getString(R.string.set_about), getString(R.string.set_about_sub, version()), this::showAbout);
        first.requestFocus();
    }

    @Override
    protected void onStop() {
        super.onStop();
        Ui.dismiss(dialog);
        dialog = null;
    }

    // ---- rows ----

    private interface Toggled {
        void on(boolean enabled);
    }

    private View addToggle(int titleRes, int subRes, String key, Toggled listener) {
        View row = getLayoutInflater().inflate(R.layout.row_setting, list, false);
        ((TextView) row.findViewById(R.id.rowTitle)).setText(titleRes);
        ((TextView) row.findViewById(R.id.rowSub)).setText(subRes);
        row.findViewById(R.id.rowChevron).setVisibility(View.GONE);
        Switch sw = row.findViewById(R.id.rowSwitch);
        sw.setChecked(Prefs.get(this, key));
        row.setOnClickListener(v -> {
            boolean now = !sw.isChecked();
            sw.setChecked(now);
            Prefs.set(this, key, now);
            if (listener != null) listener.on(now);
        });
        add(row);
        return row;
    }

    private View addAction(String title, String sub, Runnable action) {
        View row = getLayoutInflater().inflate(R.layout.row_setting, list, false);
        ((TextView) row.findViewById(R.id.rowTitle)).setText(title);
        ((TextView) row.findViewById(R.id.rowSub)).setText(sub);
        row.findViewById(R.id.rowSwitch).setVisibility(View.GONE);
        row.setOnClickListener(v -> action.run());
        add(row);
        return row;
    }

    private void add(View row) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (10 * getResources().getDisplayMetrics().density);
        row.setLayoutParams(lp);
        list.addView(row);
    }

    // ---- dialogs ----

    private String languageName() {
        switch (Prefs.language(this)) {
            case "en": return getString(R.string.lang_en);
            case "bn": return getString(R.string.lang_bn);
            default: return getString(R.string.lang_system);
        }
    }

    private void chooseLanguage() {
        Ui.dismiss(dialog);
        dialog = Ui.card(this, getString(R.string.lang_title), "", null, null,
                new String[]{getString(R.string.lang_system), getString(R.string.lang_en),
                        getString(R.string.lang_bn)},
                new Runnable[]{() -> setLanguage(""), () -> setLanguage("en"), () -> setLanguage("bn")},
                -1, 0, false);
    }

    private void setLanguage(String code) {
        Prefs.sp(this).edit().putString(Prefs.KEY_LANGUAGE, code).apply();
        recreate();     // MainActivity recreates itself in onResume when it sees the change
    }

    private void showBattery() {
        Ui.dismiss(dialog);
        dialog = Ui.card(this, getString(R.string.battery_title), getString(R.string.battery_msg), null, null,
                new String[]{getString(R.string.battery_app_btn), getString(R.string.battery_termux_btn),
                        getString(R.string.act_close)},
                new Runnable[]{
                        () -> Ui.requestBatteryExemption(this),
                        () -> {
                            Toast.makeText(this, R.string.toast_battery_termux, Toast.LENGTH_LONG).show();
                            Ui.openBatteryList(this);
                        },
                        null},
                0, 0, false);
    }

    private void showAbout() {
        Ui.dismiss(dialog);
        dialog = Ui.card(this, getString(R.string.about_title),
                getString(R.string.about_msg, version(), "http://127.0.0.1:7001"), null, null,
                new String[]{getString(R.string.act_close)}, new Runnable[]{null}, -1, 0, false);
    }

    private String version() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }
}
