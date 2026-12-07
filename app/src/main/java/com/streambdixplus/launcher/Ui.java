package com.streambdixplus.launcher;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Helpers shared by all screens: popup cards, clipboard, Termux / settings shortcuts, QR bitmap. */
final class Ui {

    private Ui() {}

    // ---- popup card (D-pad friendly replacement for AlertDialog) ----

    static Dialog card(Activity act, String title, String message, String code, Bitmap image,
                       String[] labels, Runnable[] actions, int primaryIdx, int focusIdx,
                       boolean primaryDanger) {
        View view = act.getLayoutInflater().inflate(R.layout.dialog_card, null);
        ((TextView) view.findViewById(R.id.dlgTitle)).setText(title);
        ((TextView) view.findViewById(R.id.dlgMessage)).setText(message);
        TextView codeView = view.findViewById(R.id.dlgCode);
        if (code == null) {
            codeView.setVisibility(View.GONE);
        } else {
            codeView.setText(code);
        }
        ImageView imageView = view.findViewById(R.id.dlgImage);
        if (image == null) {
            imageView.setVisibility(View.GONE);
        } else {
            imageView.setImageBitmap(image);
            imageView.setVisibility(View.VISIBLE);
        }
        LinearLayout box = view.findViewById(R.id.dlgActions);
        final Dialog dialog = new Dialog(act, R.style.DialogTheme);
        float dp = act.getResources().getDisplayMetrics().density;
        Button focusButton = null;
        for (int i = 0; i < labels.length; i++) {
            Button b = new Button(act, null, 0, R.style.DialogButton);
            b.setText(labels[i]);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, (int) (52 * dp));
            lp.topMargin = (int) (10 * dp);
            b.setLayoutParams(lp);
            if (i == primaryIdx) {
                b.setBackgroundResource(primaryDanger ? R.drawable.button_danger : R.drawable.button_primary);
                b.setTextColor(act.getColor(primaryDanger ? R.color.danger : R.color.on_primary));
            }
            final Runnable action = actions[i];
            b.setOnClickListener(v -> {
                dialog.dismiss();
                if (action != null) action.run();
            });
            box.addView(b);
            if (i == focusIdx) focusButton = b;
        }
        dialog.setContentView(view);
        dialog.show();
        Window w = dialog.getWindow();
        if (w != null) {
            int max = (int) (560 * dp);
            int avail = (int) (act.getResources().getDisplayMetrics().widthPixels * 0.92f);
            w.setLayout(Math.min(max, avail), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        if (focusButton != null) focusButton.requestFocus();
        return dialog;
    }

    static void dismiss(Dialog d) {
        if (d == null) return;
        try {
            d.dismiss();
        } catch (RuntimeException ignored) {
            // window already gone
        }
    }

    // ---- clipboard ----

    static void copy(Context ctx, String text, int toastRes) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        try {
            cm.setPrimaryClip(ClipData.newPlainText("StreamBDIX+", text));
            Toast.makeText(ctx, toastRes, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException ignored) {
            // clipboard blocked: the text is still shown in the popup
        }
    }

    // ---- shortcuts ----

    /** Brings the Termux window to the front. Returns false if Termux cannot be opened. */
    static boolean openTermux(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Intent launch = pm.getLaunchIntentForPackage(TermuxBridge.TERMUX_PACKAGE);
        if (launch == null) {
            launch = pm.getLeanbackLaunchIntentForPackage(TermuxBridge.TERMUX_PACKAGE);
        }
        if (launch == null) {
            // last resort: Termux's main activity, by name
            launch = new Intent(Intent.ACTION_MAIN)
                    .setClassName(TermuxBridge.TERMUX_PACKAGE, TermuxBridge.TERMUX_ACTIVITY);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ctx.startActivity(launch);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static void openAppSettings(Activity act) {
        Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", act.getPackageName(), null));
        try {
            act.startActivity(details);
            return;
        } catch (RuntimeException ignored) {
            // fall through
        }
        try {
            act.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS));
        } catch (RuntimeException e) {
            Toast.makeText(act, R.string.err_settings_missing, Toast.LENGTH_LONG).show();
        }
    }

    // ---- battery optimisation ----

    static boolean isExemptFromBatteryOptimisation(Context ctx, String pkg) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return false;
        try {
            return pm.isIgnoringBatteryOptimizations(pkg);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Shows Android's own "let this app ignore battery optimisation" dialog for this app. */
    static void requestBatteryExemption(Activity act) {
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + act.getPackageName()));
        try {
            act.startActivity(i);
        } catch (RuntimeException e) {
            openBatteryList(act);
        }
    }

    /**
     * Android only lets an app request the exemption for itself, so Termux has to be picked by hand
     * from the system list (All apps, then Termux).
     */
    static void openBatteryList(Activity act) {
        try {
            act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (RuntimeException e) {
            openAppSettings(act);
        }
    }

    // ---- permission help (Android TV often shows no usable dialog) ----

    static Dialog permissionHelp(Activity act, Runnable tryAgain) {
        boolean defined = true;
        try {
            act.getPackageManager().getPermissionInfo(TermuxBridge.PERMISSION_RUN_COMMAND, 0);
        } catch (PackageManager.NameNotFoundException e) {
            defined = false;
        }
        String message = (defined ? "" : act.getString(R.string.perm_not_defined_note))
                + act.getString(R.string.perm_msg);
        return card(act, act.getString(R.string.perm_title), message, TermuxBridge.SELF_GRANT_COMMAND, null,
                new String[]{act.getString(R.string.act_try_again), act.getString(R.string.act_app_settings),
                        act.getString(R.string.act_copy_selfgrant), act.getString(R.string.act_close)},
                new Runnable[]{
                        tryAgain,
                        () -> openAppSettings(act),
                        () -> {
                            copy(act, TermuxBridge.SELF_GRANT_COMMAND, R.string.toast_copied);
                            openTermux(act);
                        },
                        null},
                0, 0, false);
    }

    // ---- QR ----

    /** Draws the module matrix with a 4-module white border, scaled to roughly {@code targetPx}. */
    static Bitmap qrBitmap(boolean[][] modules, int targetPx) {
        int n = modules.length;
        int quiet = 4;
        int scale = Math.max(1, targetPx / (n + 2 * quiet));
        int side = (n + 2 * quiet) * scale;
        int[] px = new int[side * side];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                int mx = x / scale - quiet;
                int my = y / scale - quiet;
                boolean dark = mx >= 0 && my >= 0 && mx < n && my < n && modules[my][mx];
                px[y * side + x] = dark ? Color.BLACK : Color.WHITE;
            }
        }
        return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888);
    }
}
