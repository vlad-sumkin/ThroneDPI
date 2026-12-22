package com.igareck.antidpi;

/** No-op placeholder for standalone diagnostics collector. */
final class Diagnostics {
    static void handshake(int port) {}
    static void settingsApplied(String instance) {}
    static String summary() { return "{}"; }
    private Diagnostics() {}
}
