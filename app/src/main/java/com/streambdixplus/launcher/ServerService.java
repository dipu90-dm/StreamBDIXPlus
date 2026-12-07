package com.streambdixplus.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.security.SecureRandom;
import java.util.Map;

/**
 * Foreground service behind the "Status notification" setting.
 * Shows whether the server runs, offers Start / Stop in the notification shade, checks every 30 seconds
 * and, if "Auto-restart" is on, restarts a server that died. It does not keep Termux itself alive:
 * that is what the battery-optimisation exemption is for.
 */
public class ServerService extends Service {

    static volatile boolean running;

    static final String ACTION_STOP_SERVER = "com.streambdixplus.launcher.action.STOP_SERVER";
    static final String ACTION_START_SERVER = "com.streambdixplus.launcher.action.START_SERVER";

    private static final String CHANNEL = "status";
    private static final int NOTIFICATION_ID = 41;
    private static final long POLL_MS = 30000L;
    private static final long TIMEOUT_MS = 15000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SecureRandom random = new SecureRandom();
    private Context lc;                 // localised context for strings
    private boolean receiverRegistered;
    private long pendingId;
    private boolean wasRunning;
    private String title = "";
    private String text = "";
    private boolean showStop;

    private final Runnable pollRunnable = this::poll;
    private final Runnable timeoutRunnable = () -> {
        pendingId = 0;
        handler.postDelayed(pollRunnable, POLL_MS);
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            long id = intent.getLongExtra(TermuxBridge.EXTRA_REQUEST_ID, 0L);
            if (id == 0L || id != pendingId) return;
            pendingId = 0;
            handler.removeCallbacks(timeoutRunnable);
            onStatus(intent.getBundleExtra(TermuxBridge.EXTRA_RESULT_BUNDLE));
            handler.removeCallbacks(pollRunnable);
            handler.postDelayed(pollRunnable, POLL_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        lc = LocaleHelper.wrap(this);
        running = true;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    lc.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW));
        }
        IntentFilter filter = new IntentFilter(TermuxBridge.ACTION_RESULT_SERVICE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(receiver, filter);
        }
        receiverRegistered = true;
        title = lc.getString(R.string.app_name);
        text = lc.getString(R.string.notif_checking);
        startForeground(NOTIFICATION_ID, build());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP_SERVER.equals(action)) {
            Watchdog.setUserStopped(this, true);
            wasRunning = false;
            send(new String[]{"stop"});
        } else if (ACTION_START_SERVER.equals(action)) {
            Watchdog.setUserStopped(this, false);
            send(new String[]{"start-bg"});
        }
        handler.removeCallbacks(pollRunnable);
        handler.postDelayed(pollRunnable, (action == null) ? 0L : 2500L);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- polling ----

    private PendingIntent resultIntent(long id) {
        Intent i = new Intent(TermuxBridge.ACTION_RESULT_SERVICE)
                .setPackage(getPackageName())
                .putExtra(TermuxBridge.EXTRA_REQUEST_ID, id);
        // targetSdk 28: PendingIntents are mutable by default, which Termux needs to add its result extras.
        return PendingIntent.getBroadcast(this, (int) (id & 0x7fffffffL), i, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Fire-and-forget script command (no answer wanted). */
    private void send(String[] args) {
        if (!TermuxBridge.isTermuxInstalled(this) || !TermuxBridge.hasRunCommandPermission(this)) return;
        try {
            TermuxBridge.runScript(this, null, args);
        } catch (RuntimeException ignored) {
            // shown by the next poll
        }
    }

    private void poll() {
        if (pendingId != 0L) return;
        if (!TermuxBridge.isTermuxInstalled(this) || !TermuxBridge.hasRunCommandPermission(this)) {
            show(lc.getString(R.string.notif_stopped_title), lc.getString(R.string.notif_permission), false);
            handler.postDelayed(pollRunnable, POLL_MS);
            return;
        }
        long id = random.nextLong();
        if (id == 0L) id = 1L;
        String error;
        try {
            error = TermuxBridge.runScript(this, resultIntent(id), "status");
        } catch (RuntimeException e) {
            error = e.getMessage();
        }
        if (error != null) {
            handler.postDelayed(pollRunnable, POLL_MS);
            return;
        }
        pendingId = id;
        handler.postDelayed(timeoutRunnable, TIMEOUT_MS);
    }

    private void onStatus(Bundle b) {
        if (b == null || b.getInt("exitCode", -1) != 0) return;
        String stdout = b.getString("stdout");
        Map<String, String> kv = TermuxBridge.parseKeyValues(stdout == null ? "" : stdout);
        if ("RUNNING".equals(kv.get("STATE"))) {
            wasRunning = true;
            String uptime = kv.get("UPTIME") == null ? "—" : kv.get("UPTIME");
            String pid = kv.get("NODE_PID") == null ? "—" : kv.get("NODE_PID");
            show(lc.getString(R.string.notif_running_title),
                    lc.getString(R.string.notif_running_text, uptime, pid), true);
            return;
        }
        if (!"STOPPED".equals(kv.get("STATE"))) return;

        boolean died = wasRunning && !Watchdog.userStopped(this);
        wasRunning = false;
        if (died) {
            Watchdog.recordCrash(this);
            if (Watchdog.autoRestartEnabled(this) && Watchdog.takeRestart(this)) {
                show(lc.getString(R.string.notif_stopped_title), lc.getString(R.string.notif_restarting), false);
                send(new String[]{"start-bg"});
                handler.removeCallbacks(pollRunnable);
                handler.postDelayed(pollRunnable, 4000L);
                return;
            }
        }
        show(lc.getString(R.string.notif_stopped_title), lc.getString(R.string.notif_stopped_text), false);
    }

    // ---- notification ----

    private void show(String newTitle, String newText, boolean running) {
        title = newTitle;
        text = newText;
        showStop = running;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIFICATION_ID, build());
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, ServerService.class).setAction(action);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification build() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_chevrons)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true);
        if (showStop) {
            b.addAction(new Notification.Action.Builder(null, lc.getString(R.string.notif_stop),
                    actionIntent(ACTION_STOP_SERVER, 1)).build());
        } else {
            b.addAction(new Notification.Action.Builder(null, lc.getString(R.string.notif_start),
                    actionIntent(ACTION_START_SERVER, 2)).build());
        }
        return b.build();
    }
}
