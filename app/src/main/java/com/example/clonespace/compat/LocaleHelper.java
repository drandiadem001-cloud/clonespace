package com.example.clonespace.compat;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;

import java.util.Locale;

/**
 * Manages the CloneSpace host UI language ("en" or "ar") without altering system locale
 * or the isolated configuration of sandboxed clones.
 */
public final class LocaleHelper {
    private static final String PREFS_NAME = "clonespace_prefs";
    private static final String KEY_LANGUAGE = "ui_language";
    public static final String LANG_EN = "en";
    public static final String LANG_AR = "ar";

    private LocaleHelper() {}

    public static String getLanguage(Context context) {
        if (context == null) return LANG_EN;
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String saved = prefs.getString(KEY_LANGUAGE, null);
        if (LANG_AR.equals(saved) || LANG_EN.equals(saved)) {
            return saved;
        }
        String sysLang = Locale.getDefault().getLanguage();
        return LANG_AR.equalsIgnoreCase(sysLang) ? LANG_AR : LANG_EN;
    }

    public static void setLanguage(Context context, String lang) {
        if (context == null) return;
        String norm = LANG_AR.equals(lang) ? LANG_AR : LANG_EN;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LANGUAGE, norm)
                .commit();
    }

    public static boolean isArabic(Context context) {
        return LANG_AR.equals(getLanguage(context));
    }

    public static Context wrap(Context base) {
        if (base == null) return null;
        String lang = getLanguage(base);
        Locale locale = new Locale(lang);
        Locale.setDefault(locale);

        Configuration config = new Configuration(base.getResources().getConfiguration());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocale(locale);
            config.setLayoutDirection(locale);
            return base.createConfigurationContext(config);
        } else {
            config.locale = locale;
            config.setLayoutDirection(locale);
            base.getResources().updateConfiguration(config, base.getResources().getDisplayMetrics());
            return base;
        }
    }
}
