// Copyright (C) 2026 Igor Krauch. SPDX-License-Identifier: GPL-3.0-or-later
package com.igareck.antidpi;

import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

final class UsbDebugging {
    private static final long REFRESH_MS = 2800;
    private static final int UNKNOWN = -1;
    private static long lastReadStarted = -REFRESH_MS;
    private static boolean reading;

    private UsbDebugging() {}

    static AtomicInteger observe(Context context) {
        AtomicInteger value = new AtomicInteger(UNKNOWN);
        current(value);
        return value;
    }

    static synchronized int current(AtomicInteger value) {
        if (android.os.Process.myUid() != 2000) return UNKNOWN;
        long now = SystemClock.elapsedRealtime();
        if (!reading && now - lastReadStarted >= REFRESH_MS) {
            lastReadStarted = now;
            reading = true;
            Thread reader = new Thread(() -> {
                try {
                    value.set(readAndroidSetting());
                } finally {
                    readingFinished();
                }
            }, "packet-usb-setting");
            reader.setDaemon(true);
            reader.start();
        }
        return value.get();
    }

    private static synchronized void readingFinished() {
        reading = false;
    }

    private static int readAndroidSetting() {
        try {
            return readSetting(new ProcessBuilder("/system/bin/cmd", "settings", "get", "global",
                    Settings.Global.ADB_ENABLED).redirectErrorStream(true).start());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return UNKNOWN;
        } catch (IOException | SecurityException unavailable) {
            return UNKNOWN;
        }
    }

    static int readSetting(Process process) throws InterruptedException, IOException {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            if (!process.waitFor(1, TimeUnit.SECONDS) || process.exitValue() != 0) return UNKNOWN;
            String value = reader.readLine();
            if ("1".equals(value)) return 1;
            if ("0".equals(value)) return 0;
            return UNKNOWN;
        } finally {
            process.destroy();
        }
    }
}
