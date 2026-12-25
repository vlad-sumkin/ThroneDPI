package com.igareck.antidpi;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import org.json.JSONObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Public facade over the embedded Igareck AntiDPI (nfqws2 + Lua + lwIP/TAP) engine. */
public final class AntiDpiEngine {

    public static final int DEFAULT_PORT = 1080;

    public static final class StrategyInfo {
        public final int number;
        public final String id;
        public final String name;
        public final String chain;
        public final String processing;
        public final String familyName;
        public final boolean golden;

        StrategyInfo(Catalogue.Recipe r) {
            this.number = r.number;
            this.id = r.id();
            this.name = r.name;
            this.chain = r.chain;
            this.processing = r.processing;
            this.familyName = r.familyName;
            this.golden = r.number <= 45;
        }
    }

    public static final class Status {
        public final boolean running;
        public final boolean paired;
        public final boolean moduleActive;
        public final boolean workerActive;
        public final boolean adbBusy;
        public final int port;
        public final String activeProfile;
        public final String proxyState;
        public final String proxyFailure;
        public final String adbStatus;
        public final String adbDetail;
        public final int pairPort;

        Status(boolean running, boolean paired, boolean moduleActive, boolean workerActive, boolean adbBusy,
               int port, String activeProfile, String proxyState, String proxyFailure,
               String adbStatus, String adbDetail, int pairPort) {
            this.running = running;
            this.paired = paired;
            this.moduleActive = moduleActive;
            this.workerActive = workerActive;
            this.adbBusy = adbBusy;
            this.port = port;
            this.activeProfile = activeProfile;
            this.proxyState = proxyState;
            this.proxyFailure = proxyFailure;
            this.adbStatus = adbStatus;
            this.adbDetail = adbDetail;
            this.pairPort = pairPort;
        }
    }

    public static void init(Context context) {
        Context app = context.getApplicationContext();
        AppIdentity.init(app);
        AppLog.init(app);
        EmbeddedAdb.init(app);
        ServiceRestoration.initialize(app);
    }

    public static void onSettingsVisible(Context context) {
        ServiceRestoration.visible(context.getApplicationContext());
    }

    public static Status status() {
        return new Status(
            ProxyService.running,
            EmbeddedAdb.paired(),
            PacketBridge.permitted(),
            PacketBridge.hasActiveWorker(),
            EmbeddedAdb.busy(),
            ProxyService.activePort,
            ProxyService.activeId,
            ProxyService.state,
            ProxyService.failure,
            EmbeddedAdb.status(),
            EmbeddedAdb.detail(),
            EmbeddedAdb.pairPort()
        );
    }

    public static boolean isRunning() {
        return ProxyService.running;
    }

    public static int activePort() {
        return ProxyService.activePort;
    }

    public static boolean isModulePermitted() {
        return PacketBridge.permitted();
    }

    public static boolean hasActiveWorker() {
        return PacketBridge.hasActiveWorker();
    }

    public static boolean isPaired() {
        return EmbeddedAdb.paired();
    }

    public static String usbActivationCommand(boolean windows) {
        return (windows ? UsbCommands.WINDOWS : UsbCommands.UNIX).start(false);
    }

    public static List<StrategyInfo> goldenStrategies(Context context) {
        try {
            Catalogue catalogue = Catalogue.load(context);
            ArrayList<StrategyInfo> list = new ArrayList<>();
            for (Catalogue.Recipe r : catalogue.all()) {
                if (r.number <= 45) list.add(new StrategyInfo(r));
            }
            return Collections.unmodifiableList(list);
        } catch (Exception e) {
            AppLog.error("Failed to load Golden catalogue", e);
            return Collections.emptyList();
        }
    }

    public static List<StrategyInfo> allStrategies(Context context) {
        try {
            Catalogue catalogue = Catalogue.load(context);
            ArrayList<StrategyInfo> list = new ArrayList<>();
            for (Catalogue.Recipe r : catalogue.all()) {
                list.add(new StrategyInfo(r));
            }
            return Collections.unmodifiableList(list);
        } catch (Exception e) {
            AppLog.error("Failed to load catalogue", e);
            return Collections.emptyList();
        }
    }

    public static StrategyInfo findStrategy(Context context, String id) {
        try {
            Catalogue.Recipe r = Catalogue.load(context).get(id);
            return r == null ? null : new StrategyInfo(r);
        } catch (Exception e) {
            return null;
        }
    }

    public static void startProxy(Context context, String profileId, int port, boolean udp) {
        startProxy(context, profileId, port, udp, udp ? "Q1" : "OFF");
    }

    public static void startProxy(Context context, String profileId, int port, boolean udp, String quicProfile) {
        AppIdentity.init(context);
        String quic = udp ? (quicProfile != null && quicProfile.matches("Q[1-5]") ? quicProfile : "Q1") : "OFF";
        Intent intent = new Intent(context, ProxyService.class)
            .setAction(ProxyService.START)
            .putExtra("profile", profileId)
            .putExtra("port", port)
            .putExtra("verbose", false)
            .putExtra("udp", udp)
            .putExtra("quic", quic)
            .putExtra("discord", "D0");
        startFg(context, intent);
    }

    public static void stopProxy(Context context) {
        Intent intent = new Intent(context, ProxyService.class).setAction(ProxyService.STOP);
        context.startService(intent);
    }

    public static void startWirelessPairing(Context context) {
        AppIdentity.init(context);
        startFg(context, new Intent(context, AdbActivationService.class).setAction(AdbActivationService.SEARCH));
    }

    public static void submitPairingCode(Context context, int pairPort, String code) {
        AppIdentity.init(context);
        startFg(context, new Intent(context, AdbActivationService.class)
            .setAction(AdbActivationService.PAIR)
            .putExtra("pair_port", pairPort)
            .putExtra(AdbActivationService.CODE, code));
    }

    public static void activateModule(Context context) {
        AppIdentity.init(context);
        startFg(context, new Intent(context, AdbActivationService.class).setAction(AdbActivationService.ACTIVATE));
    }

    public static void cancelActivation(Context context) {
        startFg(context, new Intent(context, AdbActivationService.class).setAction(AdbActivationService.CANCEL));
    }

    public static void waitForUsbActivation(Context context) {
        AppIdentity.init(context);
        startFg(context, new Intent(context, AdbActivationService.class).setAction(AdbActivationService.USB));
    }

    /** Start a multi-strategy probe batch (1..5 strategies in parallel) and return the probe port map. */
    public static JSONObject startProbeBatch(int[] numbers) throws Exception {
        return PacketBridge.startYoutube(numbers, () -> true);
    }

    public static void stopProbeBatch() throws Exception {
        PacketBridge.stop();
    }

    private static void startFg(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    private AntiDpiEngine() {}
}
