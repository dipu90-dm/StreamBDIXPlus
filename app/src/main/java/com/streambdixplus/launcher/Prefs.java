package com.streambdixplus.launcher;

import android.content.Context;
import android.content.SharedPreferences;

/** All settings and small bits of state the launcher keeps, in one place. */
final class Prefs {

    static final String FILE = "launcher";

    static final String KEY_SCRIPT_FOR = "script_for_version";
    static final String KEY_BOOT_START = "boot_start";
    static final String KEY_WATCHDOG = "watchdog";
    static final String KEY_NOTIFICATION = "notification";
    static final String KEY_LANGUAGE = "lang";
    static final String KEY_LATEST = "latest_version";
    static final String KEY_LATEST_CHECKED = "latest_checked";

    private Prefs() {}

    static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    static boolean get(Context c, String key) {
        return sp(c).getBoolean(key, false);
    }

    static void set(Context c, String key, boolean value) {
        sp(c).edit().putBoolean(key, value).apply();
    }

    static String language(Context c) {
        return sp(c).getString(KEY_LANGUAGE, "");
    }
}
