package com.streambdixplus.launcher;

import android.content.Context;
import android.content.res.Configuration;

import java.util.Locale;

/** Applies the language chosen in Settings ("" = follow the system). */
final class LocaleHelper {

    private LocaleHelper() {}

    static Context wrap(Context base) {
        String lang = Prefs.language(base);
        if (lang.isEmpty()) return base;
        Locale locale = new Locale(lang);
        Locale.setDefault(locale);
        Configuration cfg = new Configuration(base.getResources().getConfiguration());
        cfg.setLocale(locale);
        return base.createConfigurationContext(cfg);
    }
}
