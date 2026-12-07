package com.streambdixplus.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Starts the server after the device boots, when "Start on boot" is on.
 * The work is done by the helper script inside Termux ("boot": waits for the network, then start-bg),
 * so it does not depend on this app staying alive. Android 9: the app must have been opened once.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)
                && !"com.htc.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        if (Prefs.get(context, Prefs.KEY_BOOT_START)
                && TermuxBridge.isTermuxInstalled(context)
                && TermuxBridge.hasRunCommandPermission(context)) {
            Watchdog.setUserStopped(context, false);
            try {
                TermuxBridge.runScript(context, null, "boot");
            } catch (RuntimeException ignored) {
                // nothing else to do from a receiver
            }
        }
        if (Prefs.get(context, Prefs.KEY_NOTIFICATION)) {
            try {
                context.startForegroundService(new Intent(context, ServerService.class));
            } catch (RuntimeException ignored) {
                // not allowed right now; the person can start it from Settings
            }
        }
    }
}
