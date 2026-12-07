package com.streambdixplus.launcher;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.os.Build;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Saves the live-terminal log to a file (with a short device header) and opens the share sheet. */
final class LogExport {

    private LogExport() {}

    static void export(Activity act) {
        String log = LogStore.visibleText();
        if (log.isEmpty()) log = act.getString(R.string.export_empty);

        String version = "";
        try {
            version = act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
            // header only
        }
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        String text = "StreamBDIX+ Launcher " + version + "\n"
                + "Exported: " + stamp + "\n"
                + "Android: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + "\n"
                + "Termux installed: " + TermuxBridge.isTermuxInstalled(act) + "\n"
                + "RUN_COMMAND granted: " + TermuxBridge.hasRunCommandPermission(act) + "\n"
                + "Crashes today: " + Watchdog.crashesToday(act) + "\n"
                + "----------------------------------------\n"
                + log + "\n";

        File shared = LogProvider.file(act);
        try (FileOutputStream out = new FileOutputStream(shared)) {
            out.write(text.getBytes(Charset.forName("UTF-8")));
        } catch (IOException e) {
            Toast.makeText(act, act.getString(R.string.export_failed, e.getMessage()), Toast.LENGTH_LONG).show();
            return;
        }

        // A copy a file manager can reach: Android/data/<package>/files/
        String savedPath = shared.getAbsolutePath();
        File external = act.getExternalFilesDir(null);
        if (external != null) {
            File copy = new File(external, "streambdixplus-log-"
                    + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt");
            try (FileOutputStream out = new FileOutputStream(copy)) {
                out.write(text.getBytes(Charset.forName("UTF-8")));
                savedPath = copy.getAbsolutePath();
            } catch (IOException ignored) {
                // the shared copy still works
            }
        }

        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_STREAM, LogProvider.uri());
        send.putExtra(Intent.EXTRA_SUBJECT, "StreamBDIX+ log");
        send.setClipData(ClipData.newRawUri("log", LogProvider.uri()));
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            act.startActivity(Intent.createChooser(send, act.getString(R.string.export_title)));
            Toast.makeText(act, act.getString(R.string.export_saved, savedPath), Toast.LENGTH_LONG).show();
        } catch (RuntimeException e) {
            Toast.makeText(act, act.getString(R.string.export_no_app, savedPath), Toast.LENGTH_LONG).show();
        }
    }
}
