package com.igareck.antidpi;

import android.content.Context;

/** ThroneDPI embeds only the non-root (ADB/TAP/SOCKS5) engine; root mode is unused here. */
final class ModeSelection {
    static final String STOP_ROOT = "Root-режим отключён в этой сборке.";
    static final String STOP_ROOT_EN = "Root mode is not used in this build.";

    static boolean rootSelected(Context context) {
        return false;
    }

    static boolean beginOrdinary(Context context) {
        return true;
    }

    static void endOrdinary() {}

    private ModeSelection() {}
}
