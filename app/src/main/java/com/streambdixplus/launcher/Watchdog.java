package com.streambdixplus.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Crash bookkeeping shared by the main screen and the status-notification service.
 *
 * A "crash" is: the server was seen running, is now gone, and the person did not press Stop.
 * Auto-restart is throttled so a server that dies on every start cannot loop forever.
 */
final class Watchdog {

    private static final String KEY_USER_STOPPED = "user_stopped";
    private static final String KEY_CRASH_DAY = "crash_day";
    private static final String KEY_CRASH_COUNT = "crash_count";
    private static final String KEY_RESTARTS = "restart_times";

    static final int MAX_RESTARTS = 3;
    static final long WINDOW_MS = 15L * 60L * 1000L;

    private Watchdog() {}

    static boolean userStopped(Context c) {
        return Prefs.get(c, KEY_USER_STOPPED);
    }

    static void setUserStopped(Context c, boolean stopped) {
        Prefs.set(c, KEY_USER_STOPPED, stopped);
    }

    static boolean autoRestartEnabled(Context c) {
        return Prefs.get(c, Prefs.KEY_WATCHDOG);
    }

    private static String today() {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    }

    static int crashesToday(Context c) {
        SharedPreferences sp = Prefs.sp(c);
        return today().equals(sp.getString(KEY_CRASH_DAY, "")) ? sp.getInt(KEY_CRASH_COUNT, 0) : 0;
    }

    static void recordCrash(Context c) {
        int n = crashesToday(c) + 1;
        Prefs.sp(c).edit().putString(KEY_CRASH_DAY, today()).putInt(KEY_CRASH_COUNT, n).apply();
    }

    /** True if another automatic restart is allowed now; records it when it is. */
    static boolean takeRestart(Context c) {
        long now = System.currentTimeMillis();
        String stored = Prefs.sp(c).getString(KEY_RESTARTS, "");
        StringBuilder kept = new StringBuilder();
        int count = 0;
        for (String part : stored.split(",")) {
            if (part.isEmpty()) continue;
            try {
                long t = Long.parseLong(part);
                if (now - t < WINDOW_MS && t <= now) {
                    if (kept.length() > 0) kept.append(',');
                    kept.append(t);
                    count++;
                }
            } catch (NumberFormatException ignored) {
                // drop garbage
            }
        }
        if (count >= MAX_RESTARTS) {
            Prefs.sp(c).edit().putString(KEY_RESTARTS, kept.toString()).apply();
            return false;
        }
        if (kept.length() > 0) kept.append(',');
        kept.append(now);
        Prefs.sp(c).edit().putString(KEY_RESTARTS, kept.toString()).apply();
        return true;
    }
}
