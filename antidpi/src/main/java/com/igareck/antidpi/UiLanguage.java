package com.igareck.antidpi;

import android.content.Context;
import java.util.Locale;

/** Minimal localization passthrough for embedded ThroneDPI module. */
final class UiLanguage {
    static boolean isRussian(Context context) {
        Locale locale = context == null
            ? Locale.getDefault()
            : context.getResources().getConfiguration().getLocales().get(0);
        String lang = locale == null ? "" : locale.getLanguage();
        return "ru".equalsIgnoreCase(lang) || "be".equalsIgnoreCase(lang) || "kk".equalsIgnoreCase(lang);
    }

    static String text(Context context, String russian) {
        return russian;
    }

    static String choose(Context context, String russian, String english) {
        return isRussian(context) ? russian : english;
    }

    private UiLanguage() {}
}
