package com.igareck.antidpi;

import android.content.Context;

/** No-op placeholder for standalone profile evidence store. */
final class ProfileStatus {
    static void init(Context context) {}
    static String summary() { return "{}"; }
    private ProfileStatus() {}
}
