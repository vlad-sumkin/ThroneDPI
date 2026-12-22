/* Copyright (C) 2026 Igor Krauch. SPDX-License-Identifier: GPL-3.0-or-later */
package com.igareck.antidpi;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** An explicit, reversible change to Android's screen-unlocked USB configuration. */
final class UsbModeChange {
    static final String PROVIDER_METHOD = "usb_mode";
    static final String NONE = "", APPLIED = "applied", RESTORED = "restored";
    static final String ALREADY_SELECTED = "already_selected";
    static final String SAMSUNG_ADB_ONLY = "samsung_adb_only";
    static final String UNAVAILABLE = "unavailable", UNVERIFIED = "unverified";
    static final String DEBUG_DISABLED = "debug_disabled", NO_BACKUP = "no_backup";
    private static final String ENABLED = "enabled";
    private static final String LAST_ACTIVATION_ENABLED = "last_activation_enabled";
    private static final String ORIGINAL = "original", RESULT = "result", RETURN_PENDING = "return_pending";
    private static final long NO_FUNCTIONS = 0, ADB_FUNCTION = 1, NO_PROFILE = -1;
    private static final String SAMSUNG_CHARGING = "sec_charging";
    private static final int NO_WRITE = 0, WRITE_DEFAULT = 1, WRITE_CURRENT = 2;
    private static final int CHECK_DEFAULT = 0, CHECK_SAMSUNG_CHARGING = 1;
    private static final long SETTLING_MS = 1500;
    private static final String EMPTY_REPLY = "Result: Bundle[{}]";
    private static final Pattern PLAN_FIELD =
        Pattern.compile("[{,]\\s*usb_mode_plan=([0-9]+):([012]):([01])(?=[,}])");
    private static final Pattern USB_FUNCTIONS = Pattern.compile("[a-z0-9_,.-]{1,64}");

    interface ShellCommand {
        String run(String... command) throws Exception;
    }

    private final boolean restore;
    private long target = NO_PROFILE;
    private int verification = CHECK_DEFAULT;
    private boolean writeIssued;
    private boolean finished;

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("system_usb_mode", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context) { return prefs(context).getBoolean(ENABLED, true); }
    static long savedProfile(Context context) { return prefs(context).getLong(ORIGINAL, NO_PROFILE); }
    static boolean hasBackup(Context context) { return savedProfile(context) >= 0; }
    static boolean returnPending(Context context) {
        return hasBackup(context) && prefs(context).getBoolean(RETURN_PENDING, false);
    }
    static String result(Context context) { return prefs(context).getString(RESULT, NONE); }

    static synchronized void enable(Context context, boolean enabled) {
        SharedPreferences options = prefs(context);
        SharedPreferences.Editor edit = options.edit();
        // A live worker created before this preference was tracked still needs a baseline.
        if (PacketBridge.hasActiveWorker() && !options.contains(LAST_ACTIVATION_ENABLED)) {
            edit.putBoolean(LAST_ACTIVATION_ENABLED, options.getBoolean(ENABLED, true));
        }
        edit.putBoolean(ENABLED, enabled).remove(RESULT).apply();
    }

    static synchronized void recordActivation(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(LAST_ACTIVATION_ENABLED, enabled).apply();
    }

    static boolean restartRequired(Context context) {
        SharedPreferences options = prefs(context);
        boolean desired = options.getBoolean(ENABLED, true);
        return PacketBridge.hasActiveWorker() && options.getBoolean(LAST_ACTIVATION_ENABLED, desired) != desired;
    }

    static void requestReturn(Context context) throws IOException {
        if (hasBackup(context) && !prefs(context).edit().putBoolean(RETURN_PENDING, true).commit()) {
            throw new IOException("Cannot record the pending USB return");
        }
    }

    static boolean completeReturn(Context context, long observed) {
        return observed >= 0 && savedProfile(context) == observed
            && prefs(context).edit().remove(ORIGINAL).remove(RETURN_PENDING).putString(RESULT, RESTORED).commit();
    }

    static void report(Context context, String result) {
        prefs(context).edit().putString(RESULT, result).apply();
    }

    static UsbModeChange activation(Context context, boolean configure) {
        if (!configure) return null;
        if (returnPending(context)) prefs(context).edit().remove(RETURN_PENDING).apply();
        return enabled(context) ? new UsbModeChange(false) : null;
    }

    static UsbModeChange restoration(Context context) throws IOException {
        if (!hasBackup(context)) throw new IOException(NO_BACKUP);
        return new UsbModeChange(true);
    }

    private UsbModeChange(boolean restore) {
        this.restore = restore;
    }

    boolean restoreOnly() { return restore; }
    synchronized boolean needsReconnect() { return writeIssued; }
    synchronized boolean finished() { return finished; }

    synchronized Bundle plan(Context context, Bundle status) {
        long current = status.getLong("current", NO_PROFILE);
        if (finished) return new Bundle();
        logSamsungReading("before", status);
        if (current < 0) return finish(context, UNAVAILABLE);
        if (writeIssued) return request(current, NO_WRITE);
        if (!restore && !enabled(context)) return finish(context, UNAVAILABLE);

        SharedPreferences previous = prefs(context);
        boolean samsung = status.getBoolean("samsung");
        boolean defaultIsAdb = status.getBoolean("default_is_adb");
        boolean adbOnly = status.getBoolean("adb_only");
        if (restore) {
            target = previous.getLong(ORIGINAL, NO_PROFILE);
            if (target < 0) return finish(context, NO_BACKUP);
        } else if (!status.getBoolean("debug_enabled")) {
            return finish(context, DEBUG_DISABLED);
        } else {
            if (samsung && current == NO_FUNCTIONS && defaultIsAdb && adbOnly) {
                return finish(context, SAMSUNG_ADB_ONLY);
            }
            target = samsung ? status.getLong("charging_profile", NO_PROFILE) : NO_FUNCTIONS;
            if (target < 0) return finish(context, UNAVAILABLE);
            verification = samsung ? CHECK_SAMSUNG_CHARGING : CHECK_DEFAULT;
        }

        int write = current != target ? WRITE_DEFAULT : NO_WRITE;
        if (write == NO_WRITE && verification == CHECK_SAMSUNG_CHARGING
                && status.getBoolean("can_set_current") && status.getBoolean("unexpected_usb_functions")) {
            write = WRITE_CURRENT;
        }
        if (write == NO_WRITE) return request(current, write);
        if (write == WRITE_DEFAULT && !restore && !previous.contains(ORIGINAL)) {
            if (!status.getBoolean("can_restore_current")
                    || !previous.edit().putLong(ORIGINAL, current).commit()) {
                return finish(context, UNAVAILABLE);
            }
        }
        writeIssued = true;
        return request(current, write);
    }

    private Bundle request(long current, int write) {
        AppLog.line("USB_MODE", "unlocked=" + current + "; target=" + target + "; write=" + (write != NO_WRITE)
            + (write == WRITE_CURRENT ? "; scope=current" : ""));
        Bundle reply = new Bundle();
        reply.putLong("target", target);
        reply.putBoolean("write", write != NO_WRITE);
        reply.putBoolean("write_current", write == WRITE_CURRENT);
        reply.putString("usb_mode_plan", target + ":" + write + ":" + verification);
        return reply;
    }

    synchronized Bundle verify(Context context, Bundle status) {
        if (finished) return new Bundle();
        if (target < 0 || !status.getBoolean("readable")) return finish(context, UNAVAILABLE);
        long observed = status.getLong("current", NO_PROFILE);
        logSamsungReading("after", status);
        AppLog.line("USB_MODE", "verified_unlocked=" + observed + "; target=" + target);
        if (verification == CHECK_SAMSUNG_CHARGING && observed == NO_FUNCTIONS
                && status.getBoolean("default_is_adb") && status.getBoolean("adb_only")) {
            return finish(context, SAMSUNG_ADB_ONLY);
        }
        if (observed != target ||
                (verification == CHECK_SAMSUNG_CHARGING && !status.getBoolean("samsung_charging_active"))) {
            return finish(context, UNVERIFIED);
        }
        if (restore) {
            if (!completeReturn(context, observed)) return finish(context, UNVERIFIED);
            return finish(context, RESTORED);
        }
        return finish(context, writeIssued ? APPLIED : ALREADY_SELECTED);
    }

    synchronized Bundle finish(Context context, String result) {
        if (!finished) {
            report(context, result);
            finished = true;
            AppLog.line("USB_MODE", result);
        }
        return new Bundle();
    }

    /** Runs under the real, already-authorized ADB shell before the packet engine starts. */
    static void runShell(Context context, JSONObject launch) throws Exception {
        runShell(context, launch, UsbModeChange::runCommand);
    }

    /** Returns the saved screen-unlocked mode through the authenticated, still-idle worker. */
    static long restoreDefault(Context context, long saved) throws Exception {
        Object manager = context.getSystemService(Context.USB_SERVICE);
        if (manager == null || saved < 0) throw new IOException("USB profile unavailable");
        Class<?> type = manager.getClass();
        if (!(Boolean) type.getMethod("areSettableFunctions", long.class).invoke(null, saved)) {
            throw new IOException("The saved USB profile is unavailable");
        }
        Method get = type.getMethod("getScreenUnlockedFunctions");
        long current = (Long) get.invoke(manager);
        if (current == saved) return current;
        type.getMethod("setScreenUnlockedFunctions", long.class).invoke(manager, saved);
        long deadline = SystemClock.elapsedRealtime() + 2500;
        do {
            current = (Long) get.invoke(manager);
            if (current == saved) return current;
            Thread.sleep(75);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IOException("The original USB profile could not be verified");
    }

    static void runShell(Context context, JSONObject launch, ShellCommand shell) throws Exception {
        String user = Integer.toString(launch.getInt("app_uid") / 100000);
        String nonce = launch.getString("bootstrap_nonce");
        String capability = launch.getString("capability");
        String phase = "read";
        try {
            Object manager = context.getSystemService(Context.USB_SERVICE);
            if (manager == null) throw new IOException("USB service unavailable");
            Method get = manager.getClass().getMethod("getScreenUnlockedFunctions");
            Method set = manager.getClass().getMethod("setScreenUnlockedFunctions", long.class);
            Method canSet = manager.getClass().getMethod("areSettableFunctions", long.class);
            Method property = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
            boolean samsung = "samsung".equalsIgnoreCase(Build.MANUFACTURER);
            long chargingProfile = samsung ? samsungChargingProfile(manager.getClass(), canSet) : NO_FUNCTIONS;
            Method getCurrent = samsung ? optionalMethod(manager.getClass(), "getCurrentFunctions") : null;
            Method setCurrent = samsung ? optionalMethod(manager.getClass(), "setCurrentFunctions", long.class) : null;
            UsbReading before = new UsbReading(manager, get, getCurrent, property, samsung, chargingProfile);
            phase = "debug_setting";
            String adb = shell.run("/system/bin/cmd", "settings", "get", "global", "adb_enabled").trim();
            if (!"0".equals(adb) && !"1".equals(adb)) throw new IOException("USB debugging state unavailable");
            phase = "plan";
            String reply = providerCall(shell, user, nonce, capability, "plan",
                before.extras("can_restore_current:b:" + canSet.invoke(null, before.unlocked),
                    "can_set_current:b:" + (setCurrent != null),
                    "debug_enabled:b:" + "1".equals(adb)));
            if (EMPTY_REPLY.equals(reply)) return;
            Matcher plan = PLAN_FIELD.matcher(reply);
            if (!plan.find()) throw new IOException("Invalid USB mode plan");
            long target = Long.parseLong(plan.group(1));
            int write = Integer.parseInt(plan.group(2));
            int verify = Integer.parseInt(plan.group(3));
            if (write != NO_WRITE) {
                phase = write == WRITE_CURRENT ? "write_current" : "write_default";
                Method setter = write == WRITE_CURRENT ? setCurrent : set;
                if (!(Boolean) canSet.invoke(null, target)) throw new IOException("USB profile unavailable");
                if (setter == null) throw new IOException("Current USB configuration unavailable");
                // A write can restart adbd. The app has committed the backup before this call.
                setter.invoke(manager, target);
                if (!launch.optBoolean("restore_usb_only")) Thread.sleep(SETTLING_MS);
            }
            phase = "verify";
            long deadline = SystemClock.elapsedRealtime() + 1800;
            UsbReading after;
            do {
                after = new UsbReading(manager, get, getCurrent, property, samsung, chargingProfile);
                if (after.matches(target, verify)) break;
                Thread.sleep(120);
            } while (SystemClock.elapsedRealtime() < deadline);
            providerCall(shell, user, nonce, capability, "verify", after.extras("readable:b:true"));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (Exception failure) {
            Throwable cause = failure instanceof InvocationTargetException ? failure.getCause() : failure;
            String error = phase + "/" + cause.getClass().getSimpleName();
            try {
                providerCall(shell, user, nonce, capability, "unavailable", "failure:s:" + error);
            } catch (Exception ignored) {
                // The provider may itself be unavailable. The worker can still start.
                if (ignored instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IOException("USB mode: " + error, failure);
            }
        }
    }

    private static Method optionalMethod(Class<?> owner, String name, Class<?>... types) {
        try {
            return owner.getMethod(name, types);
        } catch (NoSuchMethodException | SecurityException unavailable) {
            return null;
        }
    }

    private static long samsungChargingProfile(Class<?> owner, Method canSet) {
        try {
            long profile = (Long) owner.getMethod("usbFunctionsFromString", String.class)
                .invoke(null, SAMSUNG_CHARGING);
            if (profile <= 0 || !(Boolean) canSet.invoke(null, profile)) return NO_PROFILE;
            String name = (String) owner.getMethod("usbFunctionsToString", long.class).invoke(null, profile);
            return SAMSUNG_CHARGING.equals(name) ? profile : NO_PROFILE;
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return NO_PROFILE;
        }
    }

    private static void logSamsungReading(String phase, Bundle status) {
        if (!status.getBoolean("samsung")) return;
        AppLog.line("USB_MODE", "Samsung " + phase + "; unlocked=" + status.getLong("current", NO_PROFILE)
            + "; charging_profile=" + status.getLong("charging_profile", NO_PROFILE)
            + "; active=" + status.getLong("active", NO_PROFILE)
            + "; config=" + status.getString("usb_config", "-")
            + "; state=" + status.getString("usb_state", "-")
            + "; default=" + status.getString("usb_default", "-"));
    }

    private static final class UsbReading {
        final long unlocked, active, charging;
        final boolean samsung;
        final String config, state, defaultConfig;

        UsbReading(Object manager, Method get, Method getCurrent, Method property,
                boolean samsung, long charging) throws ReflectiveOperationException {
            this.samsung = samsung;
            this.charging = charging;
            unlocked = (Long) get.invoke(manager);
            active = readCurrent(manager, getCurrent);
            config = property(property, "sys.usb.config");
            state = property(property, "sys.usb.state");
            String override = samsung ? property(property, "persist.sys.usb.q_config") : "-";
            defaultConfig = "-".equals(override) || "none".equals(override)
                ? property(property, "persist.sys.usb.config") : override;
        }

        private static String property(Method getter, String key) throws ReflectiveOperationException {
            String value = (String) getter.invoke(null, key);
            return value != null && USB_FUNCTIONS.matcher(value).matches() ? value : "-";
        }

        private static long readCurrent(Object manager, Method getter) {
            if (getter == null) return NO_PROFILE;
            try {
                return (Long) getter.invoke(manager);
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return NO_PROFILE;
            }
        }

        private boolean adbOnly() {
            return "adb".equals(config) && "adb".equals(state);
        }

        private static boolean samsungCharging(String functions) {
            return SAMSUNG_CHARGING.equals(functions) || "sec_charging,adb".equals(functions)
                || "adb,sec_charging".equals(functions);
        }

        private static boolean compatibleWithCharging(String functions) {
            return "-".equals(functions) || "none".equals(functions) || "adb".equals(functions)
                || samsungCharging(functions);
        }

        private boolean unexpectedFunctions() {
            return (active >= 0 && (active & ~(charging | ADB_FUNCTION)) != 0)
                || !compatibleWithCharging(config) || !compatibleWithCharging(state);
        }

        private boolean chargingActive() {
            return charging > 0 && !unexpectedFunctions()
                && ((active >= 0 && (active & charging) != 0)
                    || (samsungCharging(config) && samsungCharging(state)));
        }

        boolean matches(long target, int verify) {
            if (verify == CHECK_SAMSUNG_CHARGING && unlocked == NO_FUNCTIONS
                    && "adb".equals(defaultConfig) && adbOnly()) return true;
            return unlocked == target && (verify != CHECK_SAMSUNG_CHARGING || chargingActive());
        }

        String[] extras(String... additions) {
            ArrayList<String> extras = new ArrayList<>(Arrays.asList(additions));
            extras.add("current:l:" + unlocked);
            extras.add("adb_only:b:" + adbOnly());
            extras.add("default_is_adb:b:" + "adb".equals(defaultConfig));
            if (samsung) {
                extras.add("samsung:b:true");
                extras.add("charging_profile:l:" + charging);
                extras.add("active:l:" + active);
                extras.add("samsung_charging_active:b:" + chargingActive());
                extras.add("unexpected_usb_functions:b:" + unexpectedFunctions());
                extras.add("usb_config:s:" + config);
                extras.add("usb_state:s:" + state);
                extras.add("usb_default:s:" + defaultConfig);
            }
            return extras.toArray(new String[0]);
        }
    }

    private static String providerCall(ShellCommand shell, String user, String nonce,
            String capability, String action, String... extras) throws Exception {
        // A detached app_process has no registered app thread for ContentResolver.
        // Use Android's shell command for external providers, with the genuine shell UID.
        ArrayList<String> arguments = new ArrayList<>(Arrays.asList(
            "/system/bin/content", "call", "--user", user,
            "--uri", "content://" + AppIdentity.PACKAGE_NAME + ".usb",
            "--method", PROVIDER_METHOD, "--arg", action,
            "--extra", "nonce:s:" + nonce, "--extra", "capability:s:" + capability));
        for (String extra : extras) {
            arguments.add("--extra");
            arguments.add(extra);
        }
        String output = shell.run(arguments.toArray(new String[0]));
        for (String line : output.split("\\r?\\n")) {
            if (line.startsWith("Result: Bundle[{") && line.endsWith("}]")) return line;
        }
        throw new IOException("No reply from the USB settings provider");
    }

    private static String runCommand(String... args) throws IOException, InterruptedException {
        java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        try (InputStream input = process.getInputStream()) {
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Android command failed");
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[512];
            for (int read; (read = input.read(buffer)) != -1; ) {
                if (output.size() + read > 4096) throw new IOException("Android command response too large");
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8.name());
        } finally {
            process.destroy();
        }
    }

}
