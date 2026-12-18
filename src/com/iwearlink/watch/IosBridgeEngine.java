package com.iwearlink.watch;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import androidx.wear.tiles.TileService;
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Core BLE bridge connecting a Wear OS watch directly to an iPhone via Apple ANCS, AMS, and Battery
 * services — with zero iOS companion app required.
 *
 * Architecture:
 *  1. Runs a BLE Peripheral (Advertiser with ANCS Service Solicitation UUID + local GATT Server
 *     holding an encrypted characteristic that triggers iOS pairing & "Share System Notifications").
 *  2. Opens a reverse BluetoothGatt Client over the same LE ACL link to the bonded iPhone.
 *  3. Serializes all GATT reads/writes/CCCD subscriptions through a single callback-driven queue
 *     on the main looper with token-guarded watchdog recovery so Android BLE never drops overlapping ops.
 */
@SuppressLint("MissingPermission")
public final class IosBridgeEngine {

    private static final String TAG = "iWearLink.BLE";

    // SharedPreferences file & live Wear OS surface snapshot keys
    public static final String PREFS_NAME            = "iwear_link_prefs";
    public static final String KEY_SNAP_CONNECTED    = "snap_connected";
    public static final String KEY_SNAP_STATE        = "snap_state";
    public static final String KEY_SNAP_IPHONE_NAME  = "snap_iphone_name";
    public static final String KEY_SNAP_BATTERY_PCT  = "snap_battery_pct";
    public static final String KEY_SNAP_UNREAD_COUNT = "snap_unread_count";
    public static final String KEY_SNAP_UPDATED_MS   = "snap_updated_ms";

    // Capped exponential backoff schedule (2s -> 4s -> 8s -> 15s -> 30s)
    private static final long[] RECONNECT_BACKOFF_MS = {
            2_000L, 4_000L, 8_000L, 15_000L, 30_000L
    };
    private static final long RPA_AUTH_RETRY_DELAY_MS = 1_200L;
    private static final long BONDING_WATCHDOG_MS     = 30_000L;
    private static final long MTU_FALLBACK_TIMEOUT_MS = 1_500L;
    private static final int MAX_DISCOVERY_RETRIES = 2;
    private static final int MAX_AUTH_RETRIES = 3;

    /** Immutable snapshot read by Wear OS Tile & Watch Face Complication surfaces. */
    public static final class WearSnapshot {
        public final boolean connected;
        public final String stateName;
        public final String iphoneName;
        public final int batteryPct;
        public final int unreadCount;
        public final long updatedMs;

        public WearSnapshot(boolean connected, String stateName, String iphoneName,
                            int batteryPct, int unreadCount, long updatedMs) {
            this.connected = connected;
            this.stateName = stateName != null ? stateName : State.IDLE.name();
            this.iphoneName = iphoneName != null ? iphoneName : "";
            this.batteryPct = batteryPct;
            this.unreadCount = Math.max(0, unreadCount);
            this.updatedMs = updatedMs;
        }
    }

    public enum State {
        IDLE("Standby"),
        ADVERTISING("Ready to Pair"),
        CONNECTING("Connecting…"),
        BONDING("Pairing…"),
        DISCOVERING("Syncing iOS…"),
        CONNECTED("Connected");

        public final String label;
        State(String label) { this.label = label; }
    }

    public enum VibrationMode {
        CRISP("Crisp"),
        STRONG("Strong"),
        OFF("Off");

        public final String label;
        VibrationMode(String label) { this.label = label; }
    }

    public interface Listener {
        void onStateChanged();
        void onNotificationAlert(AncsProtocol.NotificationDetail detail, BridgeFilter.Decision decision);
        void onNotificationRemoved(long uid);
    }

    private static volatile IosBridgeEngine instance;

    public static IosBridgeEngine get(Context ctx) {
        if (instance == null) {
            synchronized (IosBridgeEngine.class) {
                if (instance == null) {
                    instance = new IosBridgeEngine(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    /** Returns the active singleton without forcing initialization, or null if not yet created. */
    public static IosBridgeEngine peekInstance() {
        return instance;
    }

    /**
     * Reads live Wear OS state from the active engine when available. When invoked from a cold
     * Tile/Complication process (singleton not active), ALWAYS reports disconnected/IDLE so
     * watch faces never show stale "Connected" status after reboot or process kill, while still
     * preserving the paired iPhone name from SharedPreferences.
     */
    public static WearSnapshot readWearSnapshot(Context ctx) {
        IosBridgeEngine live = instance;
        if (live != null) {
            return new WearSnapshot(
                    live.state == State.CONNECTED,
                    live.state != null ? live.state.name() : State.IDLE.name(),
                    live.pairedName,
                    live.iphoneBatteryPct,
                    live.notifications.size(),
                    System.currentTimeMillis()
            );
        }
        if (ctx == null) {
            return new WearSnapshot(false, State.IDLE.name(), "", -1, 0, 0L);
        }
        SharedPreferences sp = null;
        try {
            Context app = ctx.getApplicationContext();
            if (app == null) app = ctx;
            sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {}
        return readColdWearSnapshot(sp);
    }

    /**
     * Cold-process Wear OS snapshot builder used when {@link #instance} is null (after reboot or
     * process kill). Always returns disconnected/IDLE/-1 battery/0 unread while preserving the
     * paired iPhone name from SharedPreferences.
     */
    public static WearSnapshot readColdWearSnapshot(SharedPreferences sp) {
        String name = "";
        long updatedMs = 0L;
        if (sp != null) {
            try {
                name = sp.getString(KEY_SNAP_IPHONE_NAME, sp.getString("paired_name", ""));
                updatedMs = sp.getLong(KEY_SNAP_UPDATED_MS, 0L);
            } catch (Throwable ignored) {}
        }
        return new WearSnapshot(false, State.IDLE.name(), name, -1, 0, updatedMs);
    }

    // ------------------------------------------------------------------ Pure-Java Hardening & Formatting Helpers

    /**
     * Returns true if {@code deviceName} fits inside a 31-byte legacy BLE scan response packet
     * (2-byte AD header [length + 0x09 Complete Local Name] + up to 29 UTF-8 bytes).
     */
    public static boolean canFitDeviceNameInScanResponse(String deviceName) {
        return deviceName != null && !deviceName.isEmpty()
                && deviceName.getBytes(StandardCharsets.UTF_8).length <= 29;
    }

    /**
     * Deterministic capped exponential reconnect backoff:
     * attempt 0 -> 2s, 1 -> 4s, 2 -> 8s, 3 -> 15s, 4+ -> 30s.
     */
    public static long computeReconnectBackoffMs(int attempt) {
        int idx = Math.max(0, Math.min(attempt, RECONNECT_BACKOFF_MS.length - 1));
        return RECONNECT_BACKOFF_MS[idx];
    }

    /**
     * Applies small symmetric +/-10% jitter around {@link #computeReconnectBackoffMs(int)}.
     * {@code unitRandom} must be in [0.0, 1.0].
     */
    public static long computeReconnectDelayWithJitterMs(int attempt, double unitRandom) {
        long base = computeReconnectBackoffMs(attempt);
        double clamped = Math.max(0.0, Math.min(1.0, unitRandom));
        long delta = Math.round((clamped - 0.5) * 0.20 * base);
        return Math.max(1_000L, base + delta);
    }

    /**
     * Classic Samsung Galaxy Watch (Broadcom) BLE GATT cache & disconnect statuses that warrant
     * purging Android's hidden GATT attribute cache via {@link #refreshGattCache(BluetoothGatt)}.
     */
    public static boolean isCacheErrorStatus(int gattStatus) {
        return gattStatus == 133   // GATT_ERROR
                || gattStatus == 8  // GATT_CONN_TIMEOUT
                || gattStatus == 19 // GATT_CONN_TERMINATE_PEER_USER
                || gattStatus == 22 // GATT_CONN_TERMINATE_LOCAL_HOST
                || gattStatus == 62; // GATT_CONN_FAIL_ESTABLISH
    }

    /** True for BLE GATT authentication/encryption errors common during iOS RPA/bond races. */
    public static boolean isAuthOrEncryptionError(int gattStatus) {
        return gattStatus == 5     // BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                || gattStatus == 15  // BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
                || gattStatus == 137; // GATT_AUTH_FAIL
    }

    /**
     * Builds the AMS remote command sequence for "Find My iPhone":
     * 5x Volume Up burst, plus Toggle Play/Pause when playback is currently paused.
     */
    public static int[] buildFindIphoneAmsSequence(boolean currentlyPlaying) {
        if (currentlyPlaying) {
            return new int[]{
                    AmsProtocol.CMD_VOLUME_UP,
                    AmsProtocol.CMD_VOLUME_UP,
                    AmsProtocol.CMD_VOLUME_UP,
                    AmsProtocol.CMD_VOLUME_UP,
                    AmsProtocol.CMD_VOLUME_UP
            };
        }
        return new int[]{
                AmsProtocol.CMD_VOLUME_UP,
                AmsProtocol.CMD_VOLUME_UP,
                AmsProtocol.CMD_VOLUME_UP,
                AmsProtocol.CMD_VOLUME_UP,
                AmsProtocol.CMD_VOLUME_UP,
                AmsProtocol.CMD_TOGGLE_PLAY_PAUSE
        };
    }

    /**
     * Invokes Android's hidden {@code BluetoothGatt.refresh()} via reflection to clear stale
     * Broadcom GATT service caches on Galaxy Watch 4/5/6/7.
     */
    public static boolean refreshGattCache(BluetoothGatt gatt) {
        if (gatt == null) return false;
        try {
            Method m = gatt.getClass().getMethod("refresh");
            Object result = m.invoke(gatt);
            return Boolean.TRUE.equals(result);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Formats compact SHORT_TEXT complication value (<= 7 chars) for Wear OS watch faces. */
    public static String formatComplicationShortText(boolean connected, int batteryPct) {
        if (!connected) return "--";
        if (batteryPct < 0) return "Link";
        int clamped = Math.min(100, batteryPct);
        return clamped + "%";
    }

    /** Formats live status subtitle shown on the Wear OS Tile. */
    public static String formatTileStatusLine(boolean connected, String iphoneName, int batteryPct) {
        String trimmed = iphoneName != null ? iphoneName.trim() : "";
        String display = trimmed.isEmpty() ? "iPhone" : trimLabel(trimmed, 16);
        if (connected) {
            if (batteryPct >= 0) {
                int clamped = Math.min(100, batteryPct);
                return "\u25CF " + display + " \u00B7 " + clamped + "%";
            }
            return "\u25CF " + display + " \u00B7 Linked";
        }
        if (!trimmed.isEmpty()) {
            return "Waiting for " + display;
        }
        return "Tap to Pair iPhone";
    }

    /** Formats LONG_TEXT complication summary line for Wear OS watch faces. */
    public static String formatComplicationLongText(boolean connected, String iphoneName,
                                                    int batteryPct, int unreadCount) {
        String trimmed = iphoneName != null ? iphoneName.trim() : "";
        String display = trimmed.isEmpty() ? "iPhone" : trimLabel(trimmed, 16);
        if (!connected) {
            return trimmed.isEmpty() ? "iWear Link \u00B7 Tap to Pair" : (display + " \u00B7 Offline");
        }
        StringBuilder sb = new StringBuilder();
        sb.append(display).append(" \u00B7 ");
        if (batteryPct >= 0) {
            sb.append(Math.min(100, batteryPct)).append('%');
        } else {
            sb.append("Connected");
        }
        if (unreadCount > 0) {
            sb.append(" \u00B7 ").append(unreadCount)
              .append(unreadCount == 1 ? " alert" : " alerts");
        }
        return sb.toString();
    }

    private static String trimLabel(String text, int maxLen) {
        if (text.length() <= maxLen) return text;
        return text.substring(0, Math.max(1, maxLen - 1)) + "\u2026";
    }

    private final Context appCtx;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Object snapshotLock = new Object();

    // Protocol helpers
    public final BridgeFilter filter = new BridgeFilter();
    public final AmsProtocol.MediaState media = new AmsProtocol.MediaState();
    private final AncsProtocol.DataSourceAssembler ancsAssembler = new AncsProtocol.DataSourceAssembler();

    // Live observable state
    public volatile State state = State.IDLE;
    public volatile String statusDetail = "Tap Pair iPhone to begin";
    public volatile String pairedName = "";
    public volatile String pairedAddress = "";
    public volatile boolean ancsReady = false;
    public volatile boolean amsReady = false;
    public volatile int iphoneBatteryPct = -1;
    public volatile int rxNotificationsTotal = 0;
    public volatile boolean autoReconnect = true;
    public volatile VibrationMode vibrationMode = VibrationMode.CRISP;
    public volatile AncsProtocol.NotificationDetail activeIncomingCall = null;

    // BLE hardening telemetry & diagnostics
    public volatile int reconnectAttempt = 0;
    public volatile int gattCacheRefreshCount = 0;
    public volatile int lastDisconnectStatus = 0;
    public volatile String lastDiagnosticHint = "";

    // Recent notifications (newest first, capped at 50) & known iOS apps (bundleId -> displayName)
    public final List<AncsProtocol.NotificationDetail> notifications = new CopyOnWriteArrayList<>();
    private final Map<String, String> appNames = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Set<String> pendingAppAttrQueries = Collections.synchronizedSet(new HashSet<>());

    // Pending ANCS events & serialized Control Point request queue (mainHandler-confined)
    private final Map<Long, AncsProtocol.NotificationEvent> pendingEventsByUid = new HashMap<>();
    private final ArrayDeque<AncsRequest> ancsReqQueue = new ArrayDeque<>();
    private AncsRequest inFlightAncsReq = null;
    private AncsRequest activeCtrlPtWriteReq = null;
    private Runnable ancsTimeoutTask = null;

    // Serialized Android BluetoothGatt operation queue (mainHandler-confined)
    private final ArrayDeque<Runnable> gattOpQueue = new ArrayDeque<>();
    private boolean gattOpInFlight = false;
    private int gattOpToken = 0;
    private Runnable gattOpWatchdog = null;
    private int[] activeAmsAttrRead = null;

    // Android BLE handles
    private BluetoothManager btMgr;
    private BluetoothAdapter btAdapter;
    private BluetoothLeAdvertiser advertiser;
    private volatile BluetoothGattServer gattServer;
    private volatile BluetoothGatt gattClient;
    private volatile BluetoothDevice connectedDevice;
    private volatile boolean bridgeActive = false;
    private volatile boolean pairingMode = false;
    private boolean advertising = false;
    private boolean advertiseHighPower = false;
    private boolean advertiseRetriedWithoutScanResp = false;
    private boolean bondReceiverRegistered = false;
    private boolean pendingResubscribeAfterBond = false;
    private boolean mtuPendingDiscovery = false;
    private Runnable reconnectTask = null;
    private Runnable delayedDiscoveryTask = null;
    private Runnable bondingWatchdogTask = null;
    private Runnable mtuFallbackTask = null;
    private int serviceDiscoveryRetries = 0;
    private int authRetryCount = 0;

    // Last persisted Wear surface snapshot (to debounce Tile/Complication updates)
    private boolean snapshotInitialized = false;
    private boolean lastSnapConnected = false;
    private String lastSnapState = "";
    private String lastSnapName = "";
    private int lastSnapBattery = -2;
    private int lastSnapUnread = -1;

    // Discovered characteristics on iPhone
    private volatile BluetoothGattCharacteristic ancsNotifSrc;
    private volatile BluetoothGattCharacteristic ancsCtrlPt;
    private volatile BluetoothGattCharacteristic ancsDataSrc;
    private volatile BluetoothGattCharacteristic amsRemoteCmd;
    private volatile BluetoothGattCharacteristic amsEntityUpdate;
    private volatile BluetoothGattCharacteristic amsEntityAttr;
    private volatile BluetoothGattCharacteristic batteryLevelChar;

    private static final class AncsRequest {
        final boolean isAppAttr;
        final AncsProtocol.NotificationEvent event;
        final String appId;
        final byte[] payload;
        final int expectedAttrCount;

        AncsRequest(AncsProtocol.NotificationEvent ev) {
            this.isAppAttr = false;
            this.event = ev;
            this.appId = "";
            this.payload = AncsProtocol.buildGetNotificationAttributes(
                    ev.uid, ev.hasPositiveAction(), ev.hasNegativeAction());
            this.expectedAttrCount = AncsProtocol.requestedAttrsFor(
                    ev.hasPositiveAction(), ev.hasNegativeAction()).length;
        }

        AncsRequest(String appId) {
            this.isAppAttr = true;
            this.event = null;
            this.appId = appId;
            this.payload = AncsProtocol.buildGetAppAttributes(appId);
            this.expectedAttrCount = 1;
        }
    }

    private IosBridgeEngine(Context ctx) {
        this.appCtx = ctx;
        this.prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.btMgr = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        this.btAdapter = (btMgr != null) ? btMgr.getAdapter() : null;
        loadPrefs();
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private void loadPrefs() {
        pairedAddress = prefs.getString("paired_addr", "");
        pairedName = prefs.getString("paired_name", "");
        autoReconnect = prefs.getBoolean("auto_reconnect", true);
        try {
            vibrationMode = VibrationMode.valueOf(prefs.getString("vib_mode", "CRISP"));
        } catch (Exception ignored) {
            vibrationMode = VibrationMode.CRISP;
        }
        filter.setMutedApps(prefs.getStringSet("muted_apps", Collections.emptySet()));
        filter.setQuietHours(
                prefs.getBoolean("quiet_on", false),
                prefs.getInt("quiet_start", 22),
                prefs.getInt("quiet_end", 7),
                prefs.getBoolean("quiet_allow_calls", true)
        );
        // Restore cached iOS app display names
        Set<String> savedApps = prefs.getStringSet("known_apps", Collections.emptySet());
        for (String entry : savedApps) {
            int sep = entry.indexOf('|');
            if (sep > 0) {
                appNames.put(entry.substring(0, sep), entry.substring(sep + 1));
            }
        }
    }

    public void saveFilterPrefs() {
        prefs.edit()
                .putStringSet("muted_apps", new HashSet<>(filter.getMutedApps()))
                .putBoolean("quiet_on", filter.isQuietHoursEnabled())
                .putInt("quiet_start", filter.getQuietStartHour())
                .putInt("quiet_end", filter.getQuietEndHour())
                .putBoolean("quiet_allow_calls", filter.isAllowCallsInQuiet())
                .putBoolean("auto_reconnect", autoReconnect)
                .putString("vib_mode", vibrationMode.name())
                .apply();
        notifyState();
    }

    private void saveKnownApps() {
        Set<String> out = new HashSet<>();
        synchronized (appNames) {
            for (Map.Entry<String, String> e : appNames.entrySet()) {
                out.add(e.getKey() + "|" + e.getValue());
            }
        }
        prefs.edit().putStringSet("known_apps", out).apply();
    }

    public Map<String, String> getKnownAppsSnapshot() {
        synchronized (appNames) {
            return new LinkedHashMap<>(appNames);
        }
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyState() {
        persistWearSnapshotIfChanged();
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try { l.onStateChanged(); } catch (Exception ignored) {}
            }
        });
    }

    /**
     * Persists live bridge snapshot into SharedPreferences ("iwear_link_prefs") and refreshes
     * native Wear OS Tile & Watch Face Complication surfaces whenever connection state,
     * iPhone name, battery %, or unread count changes.
     */
    private void persistWearSnapshotIfChanged() {
        boolean shouldUpdateSurfaces = false;
        synchronized (snapshotLock) {
            boolean connected = (state == State.CONNECTED);
            String stateName = (state != null) ? state.name() : State.IDLE.name();
            String name = (pairedName != null) ? pairedName : "";
            int battery = iphoneBatteryPct;
            int unread = notifications.size();

            boolean changed = !snapshotInitialized
                    || connected != lastSnapConnected
                    || !stateName.equals(lastSnapState)
                    || !name.equals(lastSnapName)
                    || battery != lastSnapBattery
                    || unread != lastSnapUnread;

            if (!changed) return;

            snapshotInitialized = true;
            lastSnapConnected = connected;
            lastSnapState = stateName;
            lastSnapName = name;
            lastSnapBattery = battery;
            lastSnapUnread = unread;

            try {
                prefs.edit()
                        .putBoolean(KEY_SNAP_CONNECTED, connected)
                        .putString(KEY_SNAP_STATE, stateName)
                        .putString(KEY_SNAP_IPHONE_NAME, name)
                        .putInt(KEY_SNAP_BATTERY_PCT, battery)
                        .putInt(KEY_SNAP_UNREAD_COUNT, unread)
                        .putLong(KEY_SNAP_UPDATED_MS, System.currentTimeMillis())
                        .apply();
            } catch (Throwable ignored) {}
            shouldUpdateSurfaces = true;
        }
        if (shouldUpdateSurfaces) {
            requestWearSurfacesUpdate();
        }
    }

    /**
     * Safely requests an immediate refresh of the native Wear OS Tile and Watch Face Complication.
     * Wrapped in Throwable guards so devices or test harnesses without Wear surfaces never crash.
     */
    public void requestWearSurfacesUpdate() {
        try {
            TileService.getUpdater(appCtx).requestUpdate(IWearTileService.class);
        } catch (Throwable ignored) {}
        try {
            ComplicationDataSourceUpdateRequester requester =
                    ComplicationDataSourceUpdateRequester.create(
                            appCtx,
                            new ComponentName(appCtx, IphoneBatteryComplicationService.class));
            requester.requestUpdateAll();
        } catch (Throwable ignored) {}
    }

    private void logDiagnostic(String hint) {
        lastDiagnosticHint = hint;
        try {
            Log.w(TAG, hint);
        } catch (Throwable ignored) {}
    }

    private boolean recordGattCacheRefresh(BluetoothGatt gatt, String reason) {
        boolean ok = refreshGattCache(gatt);
        if (ok) {
            gattCacheRefreshCount++;
        }
        logDiagnostic("GATT cache refresh (" + (ok ? "ok" : "unavailable") + "): " + reason);
        return ok;
    }

    // ------------------------------------------------------------------ Lifecycle

    /** Starts BLE GATT server + ANCS solicitation advertising (and auto-reconnects bonded iPhone). */
    public void startBridge(boolean pairMode) {
        runOnMain(() -> startBridgeInternal(pairMode));
    }

    private void startBridgeInternal(boolean pairMode) {
        bridgeActive = true;
        if (pairMode) {
            pairingMode = true;
        } else if (hasPairedIphone()) {
            pairingMode = false;
        }

        registerBondReceiver();

        if (btMgr != null && btAdapter == null) {
            btAdapter = btMgr.getAdapter();
        }
        boolean btOn = false;
        try {
            btOn = (btAdapter != null && btAdapter.isEnabled());
        } catch (SecurityException ignored) {}

        if (!btOn) {
            state = State.IDLE;
            statusDetail = "Turn on Bluetooth on watch";
            notifyState();
            return;
        }

        ensureGattServer();
        startAdvertising(pairMode);
        cancelReconnect();
        reconnectAttempt = 0;

        if (!pairMode && !pairedAddress.isEmpty() && state != State.CONNECTED) {
            BluetoothDevice dev = resolveTargetIphoneDevice();
            if (dev != null && safeBondState(dev) == BluetoothDevice.BOND_BONDED) {
                statusDetail = "Reconnecting to " + (pairedName.isEmpty() ? "iPhone" : pairedName) + "…";
                if (!connectGattClient(dev, true, true)) {
                    scheduleReconnect();
                }
            }
        }
        notifyState();
    }

    public void stopBridge() {
        runOnMain(this::stopBridgeInternal);
    }

    private void stopBridgeInternal() {
        bridgeActive = false;
        pairingMode = false;
        cancelReconnect();
        cancelDelayedDiscovery();
        cancelBondingWatchdog();
        cancelMtuFallback();
        reconnectAttempt = 0;
        serviceDiscoveryRetries = 0;
        authRetryCount = 0;
        pendingResubscribeAfterBond = false;
        stopAdvertising();
        connectedDevice = null;
        closeGattClient(true);
        closeGattServer();
        unregisterBondReceiver();
        state = State.IDLE;
        ancsReady = false;
        amsReady = false;
        iphoneBatteryPct = -1;
        activeIncomingCall = null;
        pendingAppAttrQueries.clear();
        media.reset();
        statusDetail = "Bridge paused";
        notifyState();
    }

    public void forgetPairedIphone() {
        runOnMain(this::forgetPairedIphoneInternal);
    }

    private void forgetPairedIphoneInternal() {
        cancelReconnect();
        cancelDelayedDiscovery();
        cancelBondingWatchdog();
        cancelMtuFallback();
        reconnectAttempt = 0;
        serviceDiscoveryRetries = 0;
        authRetryCount = 0;
        pendingResubscribeAfterBond = false;
        pairedAddress = "";
        pairedName = "";
        prefs.edit().remove("paired_addr").remove("paired_name").apply();
        connectedDevice = null;
        closeGattClient(true);
        ancsReady = false;
        amsReady = false;
        iphoneBatteryPct = -1;
        activeIncomingCall = null;
        pendingAppAttrQueries.clear();
        media.reset();
        notifications.clear();
        startBridgeInternal(true);
    }

    public boolean hasPairedIphone() {
        return pairedAddress != null && !pairedAddress.isEmpty();
    }

    private boolean matchesPairedDevice(BluetoothDevice device) {
        if (device == null) return false;
        String addr = safeDeviceAddress(device);
        if (!pairedAddress.isEmpty() && !addr.isEmpty() && pairedAddress.equalsIgnoreCase(addr)) {
            return true;
        }
        String name = safeDeviceName(device);
        return !pairedName.isEmpty() && !name.isEmpty() && pairedName.equalsIgnoreCase(name);
    }

    private void persistPairedDevice(BluetoothDevice device) {
        if (device == null) return;
        String addr = safeDeviceAddress(device);
        if (addr.isEmpty()) return;
        String name = safeDeviceName(device);
        boolean changed = false;
        if (!addr.equalsIgnoreCase(pairedAddress)) {
            if (!pairedAddress.isEmpty()) {
                logDiagnostic("Updated paired iPhone address (" + pairedAddress + " -> " + addr + ")");
            }
            pairedAddress = addr;
            changed = true;
        }
        if (!name.isEmpty() && !name.equals(pairedName)) {
            pairedName = name;
            changed = true;
        }
        if (changed) {
            prefs.edit()
                    .putString("paired_addr", pairedAddress)
                    .putString("paired_name", pairedName)
                    .apply();
        }
    }

    // ------------------------------------------------------------------ BLE Peripheral (Advertiser + GATT Server)

    private void ensureGattServer() {
        if (gattServer != null || btMgr == null) return;
        try {
            BluetoothGattServer srv = btMgr.openGattServer(appCtx, gattServerCb);
            if (srv == null) return;
            BluetoothGattService svc = new BluetoothGattService(
                    AncsProtocol.WATCH_BRIDGE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            // Encrypted read permission causes iOS to initiate BLE bonding + "Share System Notifications"
            BluetoothGattCharacteristic ch = new BluetoothGattCharacteristic(
                    AncsProtocol.WATCH_BRIDGE_STATUS_UUID,
                    BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED);
            BluetoothGattDescriptor cccd = new BluetoothGattDescriptor(
                    AncsProtocol.CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED);
            ch.addDescriptor(cccd);
            svc.addCharacteristic(ch);
            srv.addService(svc);
            gattServer = srv;
        } catch (SecurityException e) {
            statusDetail = "Bluetooth permission required";
            logDiagnostic("GATT server permission denied: " + e.getMessage());
        } catch (Exception e) {
            statusDetail = "GATT server error: " + e.getMessage();
        }
    }

    private void closeGattServer() {
        BluetoothGattServer srv = gattServer;
        gattServer = null;
        if (srv != null) {
            try { srv.close(); } catch (SecurityException ignored) {} catch (Exception ignored) {}
        }
    }

    private void startAdvertising(boolean highPower) {
        advertiseHighPower = highPower;
        advertiseRetriedWithoutScanResp = false;
        startAdvertisingInternal(highPower, true);
    }

    private void startAdvertisingInternal(boolean highPower, boolean allowScanResp) {
        if (btAdapter == null) return;
        try {
            advertiser = btAdapter.getBluetoothLeAdvertiser();
        } catch (SecurityException e) {
            statusDetail = "Bluetooth advertise permission required";
            notifyState();
            return;
        } catch (Exception e) {
            advertiser = null;
        }
        if (advertiser == null) {
            statusDetail = "BLE advertising unsupported on this watch";
            notifyState();
            return;
        }
        stopAdvertising();

        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(highPower ? AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
                        : AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build();

        // Primary ADV: advertise ANCS Service Solicitation UUID so iOS recognizes us as an ANCS accessory
        AdvertiseData.Builder advBuilder = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false);
        if (Build.VERSION.SDK_INT >= 31) {
            advBuilder.addServiceSolicitationUuid(new ParcelUuid(AncsProtocol.SERVICE_UUID));
        } else {
            advBuilder.addServiceUuid(new ParcelUuid(AncsProtocol.WATCH_BRIDGE_SERVICE_UUID));
        }
        AdvertiseData advData = advBuilder.build();

        // Scan response: device name ONLY (no 128-bit UUID) so names <= 29 UTF-8 bytes stay under 31-byte legacy limit
        AdvertiseData scanResp = null;
        if (allowScanResp) {
            String btName = null;
            try {
                btName = btAdapter.getName();
            } catch (SecurityException ignored) {} catch (Exception ignored) {}
            if (canFitDeviceNameInScanResponse(btName)) {
                scanResp = new AdvertiseData.Builder()
                        .setIncludeDeviceName(true)
                        .build();
            }
        }

        try {
            if (scanResp != null) {
                advertiser.startAdvertising(settings, advData, scanResp, advertiseCb);
            } else {
                advertiser.startAdvertising(settings, advData, advertiseCb);
            }
        } catch (SecurityException e) {
            statusDetail = "Bluetooth advertise permission required";
            notifyState();
        } catch (Exception e) {
            statusDetail = "Advertise failed: " + e.getMessage();
            notifyState();
        }
    }

    private void stopAdvertising() {
        BluetoothLeAdvertiser adv = advertiser;
        if (adv != null) {
            try { adv.stopAdvertising(advertiseCb); } catch (SecurityException ignored) {} catch (Exception ignored) {}
        }
        advertising = false;
    }

    private final AdvertiseCallback advertiseCb = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            mainHandler.post(() -> {
                if (!bridgeActive) {
                    stopAdvertising();
                    return;
                }
                advertising = true;
                if (state != State.CONNECTED && state != State.DISCOVERING && state != State.BONDING) {
                    state = State.ADVERTISING;
                    statusDetail = pairedAddress.isEmpty()
                            ? "Open iPhone Bluetooth & tap watch"
                            : "Waiting for " + (pairedName.isEmpty() ? "iPhone" : pairedName);
                }
                notifyState();
            });
        }

        @Override
        public void onStartFailure(int errorCode) {
            mainHandler.post(() -> {
                advertising = false;
                if (bridgeActive
                        && errorCode == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE
                        && !advertiseRetriedWithoutScanResp) {
                    advertiseRetriedWithoutScanResp = true;
                    logDiagnostic("BLE advertise DATA_TOO_LARGE; retrying without scan response");
                    startAdvertisingInternal(advertiseHighPower, false);
                    return;
                }
                statusDetail = "BLE advertise error " + errorCode;
                notifyState();
            });
        }
    };

    private final BluetoothGattServerCallback gattServerCb = new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            if (device == null) return;
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                mainHandler.post(() -> {
                    if (!bridgeActive) return;
                    if (!pairingMode && hasPairedIphone() && !matchesPairedDevice(device)) {
                        logDiagnostic("Ignored unrelated BLE device connect: " + safeDeviceAddress(device));
                        return;
                    }
                    handleIphoneConnected(device);
                });
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mainHandler.post(() -> {
                    BluetoothDevice cur = connectedDevice;
                    String devAddr = safeDeviceAddress(device);
                    String devName = safeDeviceName(device);
                    boolean matchesCurrent = cur != null
                            && ((!devAddr.isEmpty() && devAddr.equalsIgnoreCase(safeDeviceAddress(cur)))
                            || (!pairedName.isEmpty() && !devName.isEmpty() && pairedName.equalsIgnoreCase(devName)));
                    if (matchesCurrent) {
                        handleIphoneDisconnected(status);
                    }
                });
            }
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                                                BluetoothGattCharacteristic ch) {
            BluetoothGattServer srv = gattServer;
            if (srv == null) return;
            byte[] payload = "iWearLink-2.0".getBytes(StandardCharsets.UTF_8);
            byte[] slice = (offset < 0 || offset >= payload.length) ? new byte[0]
                    : java.util.Arrays.copyOfRange(payload, offset, payload.length);
            try {
                srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice);
            } catch (SecurityException ignored) {} catch (Exception ignored) {}
        }

        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset,
                                            BluetoothGattDescriptor descriptor) {
            BluetoothGattServer srv = gattServer;
            if (srv == null) return;
            byte[] val = (offset <= 0) ? new byte[]{0, 0}
                    : (offset == 1 ? new byte[]{0} : new byte[0]);
            try {
                srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, val);
            } catch (SecurityException ignored) {} catch (Exception ignored) {}
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                             BluetoothGattDescriptor descriptor, boolean preparedWrite,
                                             boolean responseNeeded, int offset, byte[] value) {
            BluetoothGattServer srv = gattServer;
            if (srv != null && responseNeeded) {
                try {
                    srv.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                } catch (SecurityException ignored) {} catch (Exception ignored) {}
            }
        }
    };

    // ------------------------------------------------------------------ Reverse GATT Client (ANCS + AMS + Battery)

    private void handleIphoneConnected(BluetoothDevice device) {
        if (device == null) return;
        String newAddr = safeDeviceAddress(device);
        BluetoothDevice cur = connectedDevice;

        // Avoid self-disconnect loop when our own reverse GATT client is already active on this link
        if (gattClient != null && cur != null
                && !newAddr.isEmpty() && newAddr.equalsIgnoreCase(safeDeviceAddress(cur))
                && (state == State.CONNECTING
                    || state == State.BONDING
                    || state == State.DISCOVERING
                    || state == State.CONNECTED)) {
            return;
        }

        boolean hadActiveLink = (cur != null);
        cancelReconnect();
        connectedDevice = device;

        String name = safeDeviceName(device);
        if (!pairedAddress.isEmpty() && !newAddr.isEmpty() && !pairedAddress.equalsIgnoreCase(newAddr)) {
            logDiagnostic("iPhone BLE address changed (" + pairedAddress + " -> " + newAddr + "); opening reverse GATT client");
        }

        serviceDiscoveryRetries = 0;
        authRetryCount = 0;
        state = State.CONNECTING;
        String display = !name.isEmpty() ? name : (pairedName.isEmpty() ? "iPhone" : pairedName);
        statusDetail = "Linked to " + display + "…";
        notifyState();

        // Reuse the active LE link immediately as a GATT Client to access Apple ANCS & AMS.
        // If prior gattClient was an unconnected autoConnect handle, close without sending disconnect().
        connectGattClient(device, false, hadActiveLink);
    }

    private void handleIphoneDisconnected(int gattStatus) {
        // Guard against duplicate execution from both gattServerCb and gattClientCb on the same ACL drop
        if (connectedDevice == null && gattClient == null
                && (state == State.IDLE || state == State.ADVERTISING)) {
            return;
        }
        lastDisconnectStatus = gattStatus;
        BluetoothGatt existing = gattClient;
        if (isCacheErrorStatus(gattStatus) && existing != null) {
            recordGattCacheRefresh(existing, "disconnect status=" + gattStatus);
        }
        connectedDevice = null;
        closeGattClient(true);
        ancsReady = false;
        amsReady = false;
        iphoneBatteryPct = -1;
        activeIncomingCall = null;
        pendingAppAttrQueries.clear();
        media.reset();
        if (bridgeActive && autoReconnect) {
            state = State.ADVERTISING;
            statusDetail = "Disconnected — waiting for " + (pairedName.isEmpty() ? "iPhone" : pairedName);
            startAdvertising(false);
            scheduleReconnect();
        } else {
            cancelReconnect();
            state = State.IDLE;
            statusDetail = "Disconnected";
        }
        notifyState();
    }

    private BluetoothDevice resolveTargetIphoneDevice() {
        if (btAdapter == null) return null;
        try {
            if (!pairedAddress.isEmpty()) {
                BluetoothDevice direct = btAdapter.getRemoteDevice(pairedAddress);
                if (direct != null && safeBondState(direct) == BluetoothDevice.BOND_BONDED) {
                    return direct;
                }
            }
            // RPA fallback: search bonded devices in case iPhone rotated its private address
            Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d == null) continue;
                    String dAddr = safeDeviceAddress(d);
                    if (!pairedAddress.isEmpty() && pairedAddress.equalsIgnoreCase(dAddr)) {
                        return d;
                    }
                    String dName = safeDeviceName(d);
                    if (!pairedName.isEmpty() && !dName.isEmpty() && pairedName.equalsIgnoreCase(dName)) {
                        if (!dAddr.isEmpty() && !dAddr.equalsIgnoreCase(pairedAddress)) {
                            logDiagnostic("Resolved bonded iPhone after RPA rotation: " + dAddr);
                            pairedAddress = dAddr;
                            prefs.edit().putString("paired_addr", pairedAddress).apply();
                        }
                        return d;
                    }
                }
            }
            if (!pairedAddress.isEmpty()) {
                return btAdapter.getRemoteDevice(pairedAddress);
            }
        } catch (SecurityException ignored) {} catch (Exception ignored) {}
        return null;
    }

    private void scheduleReconnect() {
        cancelReconnect();
        if (!bridgeActive || !autoReconnect || !hasPairedIphone()) return;
        if (state == State.CONNECTED) return;
        boolean btOn = false;
        try { btOn = (btAdapter != null && btAdapter.isEnabled()); } catch (SecurityException ignored) {}
        if (!btOn) return;

        int attempt = reconnectAttempt;
        long delayMs = computeReconnectDelayWithJitterMs(attempt, Math.random());
        reconnectAttempt = Math.min(attempt + 1, RECONNECT_BACKOFF_MS.length);

        logDiagnostic("Reconnect attempt #" + (attempt + 1) + " scheduled in " + delayMs + "ms");
        reconnectTask = () -> {
            reconnectTask = null;
            if (!bridgeActive || !autoReconnect || state == State.CONNECTED) return;
            boolean enabled = false;
            try { enabled = (btAdapter != null && btAdapter.isEnabled()); } catch (SecurityException ignored) {}
            if (!enabled) return;
            if (gattClient != null) return;
            BluetoothDevice dev = resolveTargetIphoneDevice();
            if (dev != null) {
                statusDetail = "Reconnecting to " + (pairedName.isEmpty() ? "iPhone" : pairedName) + "…";
                notifyState();
                if (!connectGattClient(dev, true, true)) {
                    scheduleReconnect();
                }
            } else {
                scheduleReconnect();
            }
        };
        mainHandler.postDelayed(reconnectTask, delayMs);
    }

    private void cancelReconnect() {
        if (reconnectTask != null) {
            mainHandler.removeCallbacks(reconnectTask);
            reconnectTask = null;
        }
    }

    private void scheduleDelayedServiceDiscovery(BluetoothGatt gatt, long delayMs) {
        cancelDelayedDiscovery();
        final BluetoothGatt target = gatt;
        delayedDiscoveryTask = () -> {
            delayedDiscoveryTask = null;
            if (gattClient == target && target != null) {
                safeDiscoverServices(target);
            }
        };
        mainHandler.postDelayed(delayedDiscoveryTask, delayMs);
    }

    private void cancelDelayedDiscovery() {
        if (delayedDiscoveryTask != null) {
            mainHandler.removeCallbacks(delayedDiscoveryTask);
            delayedDiscoveryTask = null;
        }
    }

    private void scheduleBondingWatchdog(BluetoothGatt gatt) {
        cancelBondingWatchdog();
        final BluetoothGatt target = gatt;
        bondingWatchdogTask = () -> {
            bondingWatchdogTask = null;
            if (gattClient != target || state != State.BONDING) return;
            BluetoothDevice dev = safeGattDevice(target);
            if (safeBondState(dev) == BluetoothDevice.BOND_BONDED) {
                pendingResubscribeAfterBond = false;
                persistPairedDevice(dev);
                state = State.DISCOVERING;
                statusDetail = "Paired! Syncing iOS services…";
                notifyState();
                startMtuThenDiscover(target);
                return;
            }
            logDiagnostic("iOS pairing prompt timed out after 30s; restarting discovery/link");
            pendingResubscribeAfterBond = false;
            handleIphoneDisconnected(BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION);
        };
        mainHandler.postDelayed(bondingWatchdogTask, BONDING_WATCHDOG_MS);
    }

    private void cancelBondingWatchdog() {
        if (bondingWatchdogTask != null) {
            mainHandler.removeCallbacks(bondingWatchdogTask);
            bondingWatchdogTask = null;
        }
    }

    private void startMtuThenDiscover(BluetoothGatt gatt) {
        if (gatt == null || gatt != gattClient) return;
        cancelDelayedDiscovery();
        cancelMtuFallback();
        mtuPendingDiscovery = true;
        boolean requested = false;
        try {
            requested = gatt.requestMtu(247);
        } catch (SecurityException ignored) {} catch (Exception ignored) {}
        if (!requested) {
            mtuPendingDiscovery = false;
            safeDiscoverServices(gatt);
            return;
        }
        final BluetoothGatt target = gatt;
        mtuFallbackTask = () -> {
            mtuFallbackTask = null;
            if (gattClient != target || !mtuPendingDiscovery) return;
            mtuPendingDiscovery = false;
            logDiagnostic("MTU negotiation timed out (1500ms); starting service discovery");
            safeDiscoverServices(target);
        };
        mainHandler.postDelayed(mtuFallbackTask, MTU_FALLBACK_TIMEOUT_MS);
    }

    private void cancelMtuFallback() {
        if (mtuFallbackTask != null) {
            mainHandler.removeCallbacks(mtuFallbackTask);
            mtuFallbackTask = null;
        }
    }

    private void safeDiscoverServices(BluetoothGatt gatt) {
        if (gatt == null || gatt != gattClient) return;
        try {
            if (!gatt.discoverServices()) {
                logDiagnostic("discoverServices() returned false");
            }
        } catch (SecurityException e) {
            logDiagnostic("discoverServices permission denied: " + e.getMessage());
        } catch (Exception ignored) {}
    }

    private void handleAuthOrEncryptionError(BluetoothGatt gatt, int status, String opName) {
        clearGattQueue();
        BluetoothDevice dev = safeGattDevice(gatt);
        int bond = safeBondState(dev);

        // First-time iOS pairing survival: never count retries or tear down the link while user is tapping Pair!
        if (bond == BluetoothDevice.BOND_BONDING) {
            cancelDelayedDiscovery();
            logDiagnostic("GATT auth/enc status=" + status + " on " + opName
                    + " while BOND_BONDING; waiting for iOS Pair confirmation");
            pendingResubscribeAfterBond = true;
            state = State.BONDING;
            statusDetail = "Tap Pair & Allow Notifications on iPhone";
            notifyState();
            scheduleBondingWatchdog(gatt);
            return;
        }

        logDiagnostic("GATT auth/enc status=" + status + " on " + opName
                + " (bond=" + bond + ", retry=" + (authRetryCount + 1)
                + "); retrying discovery in " + RPA_AUTH_RETRY_DELAY_MS + "ms");

        if (authRetryCount >= MAX_AUTH_RETRIES) {
            recordGattCacheRefresh(gatt, "auth retries exhausted status=" + status);
            handleIphoneDisconnected(status);
            return;
        }
        authRetryCount++;

        if (bond == BluetoothDevice.BOND_BONDED) {
            // Classic iPhone RPA / link-encryption settle race on a bonded device
            if (authRetryCount >= 2) {
                recordGattCacheRefresh(gatt, "bonded RPA auth/enc status=" + status);
            }
            state = State.DISCOVERING;
            statusDetail = "Securing encrypted iOS link…";
            notifyState();
            scheduleDelayedServiceDiscovery(gatt, RPA_AUTH_RETRY_DELAY_MS);
        } else {
            pendingResubscribeAfterBond = true;
            state = State.BONDING;
            statusDetail = "Tap Pair & Allow Notifications on iPhone";
            boolean bondingStarted = false;
            if (dev != null) {
                try { bondingStarted = dev.createBond(); } catch (SecurityException ignored) {} catch (Exception ignored) {}
            }
            notifyState();
            scheduleBondingWatchdog(gatt);
            if (!bondingStarted) {
                // Retry discovery after 1200ms in case iOS encrypted the link under a rotated RPA
                scheduleDelayedServiceDiscovery(gatt, RPA_AUTH_RETRY_DELAY_MS);
            }
        }
    }

    private boolean connectGattClient(BluetoothDevice device, boolean autoConnect, boolean disconnectOld) {
        closeGattClient(disconnectOld);
        if (device == null) return false;
        BluetoothGatt client = null;
        try {
            client = device.connectGatt(appCtx, autoConnect, gattClientCb, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            logDiagnostic("connectGatt permission denied: " + e.getMessage());
        } catch (Exception e) {
            logDiagnostic("connectGatt failed: " + e.getMessage());
        }
        gattClient = client;
        if (!autoConnect && client != null) {
            connectedDevice = device;
        }
        return client != null;
    }

    private void closeGattClient(boolean sendDisconnect) {
        cancelDelayedDiscovery();
        cancelBondingWatchdog();
        cancelMtuFallback();
        mtuPendingDiscovery = false;
        clearGattQueue();
        clearAncsQueue();
        ancsNotifSrc = ancsCtrlPt = ancsDataSrc = null;
        amsRemoteCmd = amsEntityUpdate = amsEntityAttr = null;
        batteryLevelChar = null;
        BluetoothGatt old = gattClient;
        gattClient = null;
        if (old != null) {
            if (sendDisconnect) {
                try { old.disconnect(); } catch (SecurityException ignored) {} catch (Exception ignored) {}
            }
            try { old.close(); } catch (SecurityException ignored) {} catch (Exception ignored) {}
        }
    }

    private final BluetoothGattCallback gattClientCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                BluetoothDevice dev = safeGattDevice(gatt);
                mainHandler.post(() -> {
                    if (gatt != gattClient) return;
                    cancelReconnect();
                    connectedDevice = dev;
                    int bond = safeBondState(dev);
                    if (bond == BluetoothDevice.BOND_BONDED) {
                        cancelBondingWatchdog();
                        state = State.DISCOVERING;
                        statusDetail = "Discovering iOS services…";
                        notifyState();
                        startMtuThenDiscover(gatt);
                    } else if (bond == BluetoothDevice.BOND_BONDING) {
                        state = State.BONDING;
                        statusDetail = "Accept Pair & Notifications on iPhone";
                        pendingResubscribeAfterBond = true;
                        notifyState();
                        scheduleBondingWatchdog(gatt);
                    } else {
                        state = State.BONDING;
                        statusDetail = "Accept Pair & Notifications on iPhone";
                        pendingResubscribeAfterBond = true;
                        notifyState();
                        if (dev != null) {
                            try { dev.createBond(); } catch (SecurityException ignored) {} catch (Exception ignored) {}
                        }
                        scheduleBondingWatchdog(gatt);
                        // Also discover services after 1200ms so ANCS CCCD nudges bonding if needed
                        scheduleDelayedServiceDiscovery(gatt, RPA_AUTH_RETRY_DELAY_MS);
                    }
                });
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mainHandler.post(() -> {
                    if (gatt != gattClient) return;
                    handleIphoneDisconnected(status);
                });
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                if (!mtuPendingDiscovery) {
                    // Ignore unsolicited mid-session MTU updates so active GATT/ANCS queues stay intact
                    return;
                }
                mtuPendingDiscovery = false;
                cancelMtuFallback();
                safeDiscoverServices(gatt);
            });
        }

        @Override
        public void onServiceChanged(BluetoothGatt gatt) {
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                logDiagnostic("iOS GATT services changed; rediscovering ANCS/AMS");
                cancelMtuFallback();
                mtuPendingDiscovery = false;
                serviceDiscoveryRetries = 0;
                scheduleDelayedServiceDiscovery(gatt, 400L);
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    wireDiscoveredServices(gatt);
                    return;
                }
                if (isAuthOrEncryptionError(status)) {
                    handleAuthOrEncryptionError(gatt, status, "onServicesDiscovered");
                    return;
                }
                // Service discovery failure: purge Samsung/Broadcom BLE cache and retry
                recordGattCacheRefresh(gatt, "onServicesDiscovered failed status=" + status);
                if (serviceDiscoveryRetries < MAX_DISCOVERY_RETRIES) {
                    serviceDiscoveryRetries++;
                    statusDetail = "Refreshing iOS BLE services…";
                    notifyState();
                    scheduleDelayedServiceDiscovery(gatt, RPA_AUTH_RETRY_DELAY_MS);
                } else {
                    handleIphoneDisconnected(status);
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            UUID chUuid = (descriptor != null && descriptor.getCharacteristic() != null)
                    ? descriptor.getCharacteristic().getUuid() : null;
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                if (isAuthOrEncryptionError(status)) {
                    handleAuthOrEncryptionError(gatt, status, "onDescriptorWrite");
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS && chUuid != null) {
                    if (AncsProtocol.NOTIFICATION_SOURCE_UUID.equals(chUuid)) {
                        ancsReady = true;
                        reconnectAttempt = 0;
                        serviceDiscoveryRetries = 0;
                        authRetryCount = 0;
                        pairingMode = false;
                        cancelReconnect();
                        cancelBondingWatchdog();
                        state = State.CONNECTED;
                        statusDetail = "Connected to " + (pairedName.isEmpty() ? "iPhone" : pairedName);
                        stopAdvertising(); // save watch battery once bonded & live
                        notifyState();
                    } else if (AmsProtocol.ENTITY_UPDATE_UUID.equals(chUuid)) {
                        amsReady = true;
                        reconnectAttempt = 0;
                        if (ancsNotifSrc == null && !ancsReady) {
                            state = State.CONNECTED;
                            statusDetail = "Enable Share System Notifications on iPhone";
                            stopAdvertising();
                        }
                        notifyState();
                    }
                }
                completeGattOp();
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            UUID chUuid = (ch != null) ? ch.getUuid() : null;
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                if (isAuthOrEncryptionError(status)) {
                    activeCtrlPtWriteReq = null;
                    handleAuthOrEncryptionError(gatt, status, "onCharacteristicWrite");
                    return;
                }
                AncsRequest finishedCtrlReq = null;
                if (AncsProtocol.CONTROL_POINT_UUID.equals(chUuid)) {
                    finishedCtrlReq = activeCtrlPtWriteReq;
                    activeCtrlPtWriteReq = null;
                }
                if (status != BluetoothGatt.GATT_SUCCESS
                        && finishedCtrlReq != null
                        && finishedCtrlReq == inFlightAncsReq) {
                    logDiagnostic("ANCS Control Point write error status=" + status + "; aborting request");
                    abortInFlightAncsRequest(finishedCtrlReq);
                }
                completeGattOp();
            });
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic ch,
                                         byte[] value, int status) {
            byte[] copy = (value != null) ? value.clone() : null;
            UUID uuid = (ch != null) ? ch.getUuid() : null;
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                if (isAuthOrEncryptionError(status)) {
                    activeAmsAttrRead = null;
                    handleAuthOrEncryptionError(gatt, status, "onCharacteristicRead");
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS && copy != null && uuid != null) {
                    handleCharacteristicReadData(uuid, copy);
                } else if (AmsProtocol.ENTITY_ATTRIBUTE_UUID.equals(uuid)) {
                    activeAmsAttrRead = null;
                }
                completeGattOp();
            });
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            if (Build.VERSION.SDK_INT >= 33) return;
            byte[] val = (ch != null) ? ch.getValue() : null;
            byte[] copy = (val != null) ? val.clone() : null;
            UUID uuid = (ch != null) ? ch.getUuid() : null;
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                if (isAuthOrEncryptionError(status)) {
                    activeAmsAttrRead = null;
                    handleAuthOrEncryptionError(gatt, status, "onCharacteristicRead");
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS && copy != null && uuid != null) {
                    handleCharacteristicReadData(uuid, copy);
                } else if (AmsProtocol.ENTITY_ATTRIBUTE_UUID.equals(uuid)) {
                    activeAmsAttrRead = null;
                }
                completeGattOp();
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] value) {
            if (value == null || value.length == 0 || ch == null) return;
            byte[] copy = value.clone();
            UUID uuid = ch.getUuid();
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                handleNotificationPacket(uuid, copy);
            });
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
            if (Build.VERSION.SDK_INT >= 33) return;
            if (ch == null) return;
            byte[] val = ch.getValue();
            if (val == null || val.length == 0) return;
            byte[] copy = val.clone();
            UUID uuid = ch.getUuid();
            mainHandler.post(() -> {
                if (gatt != gattClient) return;
                handleNotificationPacket(uuid, copy);
            });
        }
    };

    private void wireDiscoveredServices(BluetoothGatt gatt) {
        clearGattQueue();
        clearAncsQueue();

        BluetoothGattService ancs = null;
        BluetoothGattService ams = null;
        BluetoothGattService bat = null;
        try {
            ancs = gatt.getService(AncsProtocol.SERVICE_UUID);
            ams  = gatt.getService(AmsProtocol.SERVICE_UUID);
            bat  = gatt.getService(AncsProtocol.BATTERY_SERVICE_UUID);
        } catch (SecurityException e) {
            logDiagnostic("getService permission denied: " + e.getMessage());
            return;
        }

        // Galaxy Watch Broadcom BLE cache bug: 0 ANCS & 0 AMS services returned despite active link.
        if (ancs == null && ams == null) {
            recordGattCacheRefresh(gatt, "0 ANCS/AMS services discovered");
            if (serviceDiscoveryRetries < MAX_DISCOVERY_RETRIES) {
                serviceDiscoveryRetries++;
                statusDetail = "Refreshing iOS BLE cache…";
                notifyState();
                scheduleDelayedServiceDiscovery(gatt, RPA_AUTH_RETRY_DELAY_MS);
                return;
            }
            statusDetail = "Enable 'Share System Notifications' on iPhone";
            notifyState();
            return;
        }

        // Confirmed iOS peer exposing ANCS and/or AMS — persist paired identity now
        serviceDiscoveryRetries = 0;
        cancelBondingWatchdog();
        persistPairedDevice(safeGattDevice(gatt));
        pairingMode = false;

        // 1. Apple ANCS Data Source FIRST (must be armed before Notification Source begins firing!)
        if (ancs != null) {
            ancsNotifSrc = ancs.getCharacteristic(AncsProtocol.NOTIFICATION_SOURCE_UUID);
            ancsCtrlPt   = ancs.getCharacteristic(AncsProtocol.CONTROL_POINT_UUID);
            ancsDataSrc  = ancs.getCharacteristic(AncsProtocol.DATA_SOURCE_UUID);
            if (ancsDataSrc != null) enqueueEnableNotify(gatt, ancsDataSrc);
        } else {
            ancsNotifSrc = ancsCtrlPt = ancsDataSrc = null;
            ancsReady = false;
        }

        // 2. Apple AMS (Music & Podcasts control)
        if (ams != null) {
            amsRemoteCmd    = ams.getCharacteristic(AmsProtocol.REMOTE_COMMAND_UUID);
            amsEntityUpdate = ams.getCharacteristic(AmsProtocol.ENTITY_UPDATE_UUID);
            amsEntityAttr   = ams.getCharacteristic(AmsProtocol.ENTITY_ATTRIBUTE_UUID);
            if (amsRemoteCmd != null) enqueueEnableNotify(gatt, amsRemoteCmd);
            if (amsEntityUpdate != null) {
                enqueueEnableNotify(gatt, amsEntityUpdate);
                enqueueWriteChar(gatt, amsEntityUpdate, AmsProtocol.buildRegisterPlayerUpdates(),
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                enqueueWriteChar(gatt, amsEntityUpdate, AmsProtocol.buildRegisterTrackUpdates(),
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            }
        } else {
            amsRemoteCmd = amsEntityUpdate = amsEntityAttr = null;
            amsReady = false;
        }

        // 3. Standard iOS Battery Level (0x180F / 0x2A19)
        if (bat != null) {
            batteryLevelChar = bat.getCharacteristic(AncsProtocol.BATTERY_LEVEL_UUID);
            if (batteryLevelChar != null) {
                enqueueReadChar(gatt, batteryLevelChar);
                enqueueEnableNotify(gatt, batteryLevelChar);
            }
        } else {
            batteryLevelChar = null;
        }

        // 4. Subscribe to ANCS Notification Source LAST so Data Source, AMS, and Battery are ready
        //    before iOS blasts pre-existing notification events.
        if (ancsNotifSrc != null) {
            enqueueEnableNotify(gatt, ancsNotifSrc);
        } else if (ams != null) {
            // AMS works even while iOS "Share System Notifications" is toggled off; mark CONNECTED
            // and stop high-power advertising instead of hanging forever in DISCOVERING.
            reconnectAttempt = 0;
            authRetryCount = 0;
            cancelReconnect();
            stopAdvertising();
            state = State.CONNECTED;
            statusDetail = "Enable Share System Notifications on iPhone";
            logDiagnostic("Enable Share System Notifications on iPhone");
            notifyState();
        }
    }

    private void handleCharacteristicReadData(UUID uuid, byte[] val) {
        if (AncsProtocol.BATTERY_LEVEL_UUID.equals(uuid) && val.length >= 1) {
            iphoneBatteryPct = Math.max(0, Math.min(100, val[0] & 0xFF));
            notifyState();
        } else if (AmsProtocol.ENTITY_ATTRIBUTE_UUID.equals(uuid)) {
            int[] target = activeAmsAttrRead;
            activeAmsAttrRead = null;
            if (target != null && target.length == 2) {
                String fullVal = new String(val, StandardCharsets.UTF_8);
                media.applyAttributeValue(target[0], target[1], fullVal);
                notifyState();
            }
        }
    }

    private void handleNotificationPacket(UUID uuid, byte[] data) {
        if (AncsProtocol.NOTIFICATION_SOURCE_UUID.equals(uuid)) {
            AncsProtocol.NotificationEvent ev = AncsProtocol.parseNotificationSource(data);
            if (ev == null) return;
            if (ev.eventId == AncsProtocol.EVENT_REMOVED) {
                removeNotificationByUid(ev.uid);
            } else {
                pendingEventsByUid.put(ev.uid, ev);
                ancsReqQueue.addLast(new AncsRequest(ev));
                pumpAncsQueue();
            }
        } else if (AncsProtocol.DATA_SOURCE_UUID.equals(uuid)) {
            AncsProtocol.DataSourceAssembler.CompletedResponse resp = ancsAssembler.feed(data);
            if (resp != null) {
                handleCompletedAncsResponse(resp);
            }
        } else if (AmsProtocol.ENTITY_UPDATE_UUID.equals(uuid)) {
            boolean truncated = media.applyEntityUpdate(data);
            if (truncated && data.length >= 2 && gattClient != null && amsEntityAttr != null) {
                int entityId = data[0] & 0xFF;
                int attrId = data[1] & 0xFF;
                enqueueAmsEntityAttrRead(gattClient, entityId, attrId);
            }
            notifyState();
        } else if (AmsProtocol.REMOTE_COMMAND_UUID.equals(uuid)) {
            media.applySupportedCommands(data);
            notifyState();
        } else if (AncsProtocol.BATTERY_LEVEL_UUID.equals(uuid) && data.length >= 1) {
            iphoneBatteryPct = Math.max(0, Math.min(100, data[0] & 0xFF));
            notifyState();
        }
    }

    private void pumpAncsQueue() {
        BluetoothGatt gatt = gattClient;
        BluetoothGattCharacteristic ctrl = ancsCtrlPt;
        if (inFlightAncsReq != null || ancsReqQueue.isEmpty() || gatt == null || ctrl == null) return;
        final AncsRequest req = ancsReqQueue.pollFirst();
        if (req == null) return;
        inFlightAncsReq = req;

        // Enqueue Control Point write; arm assembler & start timeout ONLY when the write actually executes!
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt || ancsCtrlPt != ctrl || inFlightAncsReq != req) {
                completeGattOp();
                return;
            }
            if (req.isAppAttr) {
                ancsAssembler.expectAppAttrs(req.expectedAttrCount);
            } else {
                ancsAssembler.expectNotificationAttrs(req.expectedAttrCount);
            }
            startAncsTimeout(req);
            activeCtrlPtWriteReq = req;
            boolean ok = writeCharacteristicCompat(
                    gatt, ctrl, req.payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            if (!ok) {
                activeCtrlPtWriteReq = null;
                abortInFlightAncsRequest(req);
                completeGattOp();
            }
        });
        pumpGattQueue();
    }

    private void startAncsTimeout(final AncsRequest req) {
        if (ancsTimeoutTask != null) mainHandler.removeCallbacks(ancsTimeoutTask);
        ancsTimeoutTask = () -> {
            ancsTimeoutTask = null;
            if (inFlightAncsReq != req) return;
            abortInFlightAncsRequest(req);
        };
        mainHandler.postDelayed(ancsTimeoutTask, 3500L);
    }

    private void abortInFlightAncsRequest(AncsRequest req) {
        if (req == null || inFlightAncsReq != req) return;
        if (ancsTimeoutTask != null) {
            mainHandler.removeCallbacks(ancsTimeoutTask);
            ancsTimeoutTask = null;
        }
        if (activeCtrlPtWriteReq == req) {
            activeCtrlPtWriteReq = null;
        }
        if (!req.isAppAttr && req.event != null) {
            pendingEventsByUid.remove(req.event.uid);
        }
        ancsAssembler.reset();
        inFlightAncsReq = null;
        pumpAncsQueue();
    }

    private void handleCompletedAncsResponse(AncsProtocol.DataSourceAssembler.CompletedResponse resp) {
        if (ancsTimeoutTask != null) {
            mainHandler.removeCallbacks(ancsTimeoutTask);
            ancsTimeoutTask = null;
        }
        AncsRequest finished = inFlightAncsReq;
        inFlightAncsReq = null;

        if (resp.commandId == AncsProtocol.CMD_GET_NOTIFICATION_ATTRS) {
            AncsProtocol.NotificationEvent ev = pendingEventsByUid.remove(resp.uid);
            if (ev == null && finished != null) ev = finished.event;
            if (ev != null) {
                String appId = resp.attributes.getOrDefault(AncsProtocol.ATTR_APP_ID, "");
                String cachedName = appNames.get(appId);
                String displayName = (cachedName != null && !cachedName.isEmpty())
                        ? cachedName : AncsProtocol.friendlyAppNameFallback(appId);

                if (!appId.isEmpty() && !appNames.containsKey(appId)) {
                    appNames.put(appId, displayName);
                    saveKnownApps();
                    if (pendingAppAttrQueries.add(appId)) {
                        ancsReqQueue.addLast(new AncsRequest(appId));
                    }
                }

                AncsProtocol.NotificationDetail detail = new AncsProtocol.NotificationDetail(
                        resp.uid,
                        ev.categoryId,
                        ev.eventFlags,
                        appId,
                        displayName,
                        resp.attributes.getOrDefault(AncsProtocol.ATTR_TITLE, ""),
                        resp.attributes.getOrDefault(AncsProtocol.ATTR_SUBTITLE, ""),
                        resp.attributes.getOrDefault(AncsProtocol.ATTR_MESSAGE, ""),
                        resp.attributes.getOrDefault(AncsProtocol.ATTR_DATE, ""),
                        resp.attributes.getOrDefault(AncsProtocol.ATTR_POS_LABEL, ""),
                        resp.attributes.getOrDefault(AncsProtocol.ATTR_NEG_LABEL, ""),
                        System.currentTimeMillis()
                );

                int hour24 = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
                BridgeFilter.Decision dec = filter.evaluate(ev, appId, hour24);
                if (dec != BridgeFilter.Decision.MUTED_DROP) {
                    rxNotificationsTotal++;
                    upsertNotification(detail);
                    if (dec == BridgeFilter.Decision.ALERT_INCOMING_CALL) {
                        activeIncomingCall = detail;
                    }
                    for (Listener l : listeners) {
                        try { l.onNotificationAlert(detail, dec); } catch (Exception ignored) {}
                    }
                    notifyState();
                }
            }
        } else if (resp.commandId == AncsProtocol.CMD_GET_APP_ATTRS) {
            String resolved = resp.attributes.get(AncsProtocol.APP_ATTR_DISPLAY_NAME);
            if (resp.appId != null && !resp.appId.isEmpty() && resolved != null && !resolved.isEmpty()) {
                appNames.put(resp.appId, resolved);
                saveKnownApps();
                // Backfill display name on already-loaded inbox entries
                for (int i = 0; i < notifications.size(); i++) {
                    AncsProtocol.NotificationDetail d = notifications.get(i);
                    if (resp.appId.equals(d.appId)) {
                        notifications.set(i, d.withAppName(resolved));
                    }
                }
                notifyState();
            }
        }

        pumpAncsQueue();
    }

    private void upsertNotification(AncsProtocol.NotificationDetail detail) {
        for (int i = 0; i < notifications.size(); i++) {
            if (notifications.get(i).uid == detail.uid) {
                notifications.remove(i);
                break;
            }
        }
        notifications.add(0, detail);
        while (notifications.size() > 50) {
            notifications.remove(notifications.size() - 1);
        }
    }

    private void removeNotificationByUid(long uid) {
        pendingEventsByUid.remove(uid);
        if (!ancsReqQueue.isEmpty()) {
            Iterator<AncsRequest> it = ancsReqQueue.iterator();
            while (it.hasNext()) {
                AncsRequest r = it.next();
                if (!r.isAppAttr && r.event != null && r.event.uid == uid) {
                    it.remove();
                }
            }
        }
        boolean removed = false;
        for (int i = 0; i < notifications.size(); i++) {
            if (notifications.get(i).uid == uid) {
                notifications.remove(i);
                removed = true;
                break;
            }
        }
        boolean wasActiveCall = (activeIncomingCall != null && activeIncomingCall.uid == uid);
        if (wasActiveCall) {
            activeIncomingCall = null;
        }
        if (removed || wasActiveCall) {
            for (Listener l : listeners) {
                try { l.onNotificationRemoved(uid); } catch (Exception ignored) {}
            }
            notifyState();
        }
    }

    // ------------------------------------------------------------------ Watch -> iPhone Actions

    /** Performs ANCS Positive (Answer call / Open) or Negative (Decline call / Dismiss) action. */
    public void performNotificationAction(long uid, boolean positive) {
        runOnMain(() -> {
            BluetoothGatt gatt = gattClient;
            BluetoothGattCharacteristic ctrl = ancsCtrlPt;
            if (gatt == null || ctrl == null) return;
            byte[] cmd = AncsProtocol.buildPerformAction(uid, positive);
            enqueueWriteChar(gatt, ctrl, cmd, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            if (!positive) {
                removeNotificationByUid(uid);
            } else if (activeIncomingCall != null && activeIncomingCall.uid == uid) {
                activeIncomingCall = null;
                notifyState();
            }
        });
    }

    /** Sends an Apple Media Service command (Play/Pause/Next/Prev/Vol+/Vol-). */
    public void sendMediaCommand(int amsCmd) {
        runOnMain(() -> {
            BluetoothGatt gatt = gattClient;
            BluetoothGattCharacteristic cmdChar = amsRemoteCmd;
            if (gatt == null || cmdChar == null) return;
            enqueueWriteChar(gatt, cmdChar, AmsProtocol.buildRemoteCommand(amsCmd),
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        });
    }

    /**
     * Locates a nearby paired iPhone over Apple Media Service (AMS) by sending a Volume Up burst
     * and toggling Play/Pause if playback is currently paused.
     *
     * @return Human-readable status message describing the action taken or a graceful hint if AMS is not ready.
     */
    public String pingIphoneFindAlert() {
        if (gattClient == null || (state != State.CONNECTED && !amsReady)) {
            String hint = "Connect iPhone first to locate it";
            logDiagnostic("Find iPhone skipped: bridge not connected");
            return hint;
        }
        if (amsRemoteCmd == null) {
            String hint = "iPhone media control (AMS) not ready — open Music or reconnect";
            logDiagnostic("Find iPhone skipped: AMS Remote Command characteristic unavailable");
            return hint;
        }
        if (media.supportedCommands.isEmpty() && !media.hasTrack()) {
            String hint = "Open Music or a podcast on iPhone first so watch can trigger audio";
            logDiagnostic("Find iPhone skipped: no active iOS media session");
            return hint;
        }
        final boolean wasPlaying = media.isPlaying();
        final int[] sequence = buildFindIphoneAmsSequence(wasPlaying);
        runOnMain(() -> {
            BluetoothGatt gatt = gattClient;
            BluetoothGattCharacteristic cmdChar = amsRemoteCmd;
            if (gatt == null || cmdChar == null) return;
            for (int cmd : sequence) {
                enqueueWriteChar(gatt, cmdChar, AmsProtocol.buildRemoteCommand(cmd),
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            }
        });
        String msg = wasPlaying
                ? "Pinging iPhone: boosting media volume"
                : "Pinging iPhone: volume up + resume audio";
        logDiagnostic(msg);
        return msg;
    }

    public void clearInboxLocally() {
        runOnMain(() -> {
            notifications.clear();
            activeIncomingCall = null;
            notifyState();
        });
    }

    // ------------------------------------------------------------------ Serialized GATT Op Queue

    @SuppressWarnings("deprecation")
    private boolean writeCharacteristicCompat(BluetoothGatt gatt, BluetoothGattCharacteristic ch,
                                              byte[] value, int writeType) {
        if (gatt == null || ch == null || value == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return gatt.writeCharacteristic(ch, value, writeType) == BluetoothStatusCodes.SUCCESS;
            }
            ch.setWriteType(writeType);
            ch.setValue(value);
            return gatt.writeCharacteristic(ch);
        } catch (SecurityException e) {
            logDiagnostic("writeCharacteristic permission denied: " + e.getMessage());
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private boolean writeDescriptorCompat(BluetoothGatt gatt, BluetoothGattDescriptor desc, byte[] value) {
        if (gatt == null || desc == null || value == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return gatt.writeDescriptor(desc, value) == BluetoothStatusCodes.SUCCESS;
            }
            desc.setValue(value);
            return gatt.writeDescriptor(desc);
        } catch (SecurityException e) {
            logDiagnostic("writeDescriptor permission denied: " + e.getMessage());
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private void enqueueEnableNotify(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt) { completeGattOp(); return; }
            try {
                gatt.setCharacteristicNotification(ch, true);
            } catch (SecurityException e) {
                completeGattOp();
                return;
            } catch (Exception e) {
                completeGattOp();
                return;
            }
            BluetoothGattDescriptor cccd = ch.getDescriptor(AncsProtocol.CCCD_UUID);
            if (cccd == null) { completeGattOp(); return; }
            if (!writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                completeGattOp();
            }
        });
        pumpGattQueue();
    }

    private void enqueueWriteChar(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] value, int writeType) {
        final byte[] copy = (value != null) ? value.clone() : new byte[0];
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt) { completeGattOp(); return; }
            if (!writeCharacteristicCompat(gatt, ch, copy, writeType)) {
                completeGattOp();
            }
        });
        pumpGattQueue();
    }

    private void enqueueReadChar(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt) { completeGattOp(); return; }
            boolean ok = false;
            try {
                ok = gatt.readCharacteristic(ch);
            } catch (SecurityException ignored) {} catch (Exception ignored) {}
            if (!ok) completeGattOp();
        });
        pumpGattQueue();
    }

    private void enqueueAmsEntityAttrRead(BluetoothGatt gatt, int entityId, int attrId) {
        BluetoothGattCharacteristic attrChar = amsEntityAttr;
        if (gatt == null || attrChar == null) return;
        enqueueWriteChar(gatt, attrChar,
                AmsProtocol.buildReadAttribute(entityId, attrId),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt || amsEntityAttr != attrChar) {
                completeGattOp();
                return;
            }
            activeAmsAttrRead = new int[]{entityId, attrId};
            boolean ok = false;
            try {
                ok = gatt.readCharacteristic(attrChar);
            } catch (SecurityException ignored) {} catch (Exception ignored) {}
            if (!ok) {
                activeAmsAttrRead = null;
                completeGattOp();
            }
        });
        pumpGattQueue();
    }

    private void pumpGattQueue() {
        if (gattOpInFlight || gattOpQueue.isEmpty()) return;
        Runnable next = gattOpQueue.pollFirst();
        if (next == null) return;
        gattOpInFlight = true;
        final int token = ++gattOpToken;
        if (gattOpWatchdog != null) mainHandler.removeCallbacks(gattOpWatchdog);
        gattOpWatchdog = () -> {
            if (gattOpToken != token || !gattOpInFlight) return;
            gattOpWatchdog = null;
            activeAmsAttrRead = null;
            activeCtrlPtWriteReq = null;
            gattOpInFlight = false;
            pumpGattQueue();
        };
        mainHandler.postDelayed(gattOpWatchdog, 3000L);
        try {
            next.run();
        } catch (Exception e) {
            completeGattOp();
        }
    }

    private void completeGattOp() {
        gattOpToken++;
        if (gattOpWatchdog != null) {
            mainHandler.removeCallbacks(gattOpWatchdog);
            gattOpWatchdog = null;
        }
        gattOpInFlight = false;
        pumpGattQueue();
    }

    private void clearGattQueue() {
        gattOpToken++;
        if (gattOpWatchdog != null) {
            mainHandler.removeCallbacks(gattOpWatchdog);
            gattOpWatchdog = null;
        }
        gattOpQueue.clear();
        gattOpInFlight = false;
        activeAmsAttrRead = null;
        activeCtrlPtWriteReq = null;
    }

    private void clearAncsQueue() {
        if (ancsTimeoutTask != null) {
            mainHandler.removeCallbacks(ancsTimeoutTask);
            ancsTimeoutTask = null;
        }
        ancsReqQueue.clear();
        pendingEventsByUid.clear();
        pendingAppAttrQueries.clear();
        inFlightAncsReq = null;
        activeCtrlPtWriteReq = null;
        ancsAssembler.reset();
    }

    // ------------------------------------------------------------------ Bond & Bluetooth Adapter State Receiver

    private void registerBondReceiver() {
        if (bondReceiverRegistered) return;
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.registerReceiver(bondReceiver, f, Context.RECEIVER_EXPORTED);
        } else {
            appCtx.registerReceiver(bondReceiver, f);
        }
        bondReceiverRegistered = true;
    }

    private void unregisterBondReceiver() {
        if (!bondReceiverRegistered) return;
        try { appCtx.unregisterReceiver(bondReceiver); } catch (Exception ignored) {}
        bondReceiverRegistered = false;
    }

    private void handleBluetoothAdapterStateChanged(int btState) {
        if (btState == BluetoothAdapter.STATE_TURNING_OFF || btState == BluetoothAdapter.STATE_OFF) {
            logDiagnostic("Bluetooth turned off; releasing BLE handles");
            cancelReconnect();
            cancelDelayedDiscovery();
            cancelBondingWatchdog();
            cancelMtuFallback();
            advertising = false;
            advertiser = null;
            connectedDevice = null;
            closeGattClient(false);
            closeGattServer();
            ancsReady = false;
            amsReady = false;
            iphoneBatteryPct = -1;
            activeIncomingCall = null;
            pendingAppAttrQueries.clear();
            media.reset();
            state = State.IDLE;
            statusDetail = "Turn on Bluetooth on watch";
            notifyState();
        } else if (btState == BluetoothAdapter.STATE_ON && bridgeActive) {
            logDiagnostic("Bluetooth turned back on; recovering iOS bridge");
            if (btMgr != null) btAdapter = btMgr.getAdapter();
            startBridgeInternal(pairingMode);
        }
    }

    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                runOnMain(() -> handleBluetoothAdapterStateChanged(btState));
                return;
            }
            if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) return;

            BluetoothDevice dev;
            if (Build.VERSION.SDK_INT >= 33) {
                dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            } else {
                @SuppressWarnings("deprecation")
                BluetoothDevice legacy = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                dev = legacy;
            }
            int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            int prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);
            if (dev == null) return;

            runOnMain(() -> {
                String devAddr = safeDeviceAddress(dev);
                String devName = safeDeviceName(dev);
                BluetoothDevice cur = connectedDevice;
                String curName = (cur != null) ? safeDeviceName(cur) : "";
                boolean matchesDevice = (cur != null && !devAddr.isEmpty()
                                && devAddr.equalsIgnoreCase(safeDeviceAddress(cur)))
                        || (cur != null && !devName.isEmpty() && !curName.isEmpty()
                                && devName.equalsIgnoreCase(curName))
                        || (!pairedAddress.isEmpty() && !devAddr.isEmpty()
                                && pairedAddress.equalsIgnoreCase(devAddr))
                        || (!pairedName.isEmpty() && !devName.isEmpty()
                                && pairedName.equalsIgnoreCase(devName));

                if (!matchesDevice) return;

                if (bondState == BluetoothDevice.BOND_BONDED) {
                    cancelDelayedDiscovery();
                    cancelBondingWatchdog();
                    pendingResubscribeAfterBond = false;
                    authRetryCount = 0;
                    serviceDiscoveryRetries = 0;
                    connectedDevice = dev;
                    persistPairedDevice(dev);
                    state = State.DISCOVERING;
                    statusDetail = "Paired! Syncing iOS services…";
                    notifyState();
                    BluetoothGatt gatt = gattClient;
                    if (gatt != null) {
                        startMtuThenDiscover(gatt);
                    } else {
                        connectGattClient(dev, false, true);
                    }
                } else if (bondState == BluetoothDevice.BOND_NONE
                        && prevState == BluetoothDevice.BOND_BONDING) {
                    cancelBondingWatchdog();
                    logDiagnostic("iOS pairing cancelled or expired — tap Pair iPhone to retry");
                    pendingResubscribeAfterBond = false;
                    statusDetail = "Pairing cancelled — tap Pair on iPhone";
                    notifyState();
                }
            });
        }
    };

    private static BluetoothDevice safeGattDevice(BluetoothGatt gatt) {
        if (gatt == null) return null;
        try {
            return gatt.getDevice();
        } catch (Exception e) {
            return null;
        }
    }

    private static int safeBondState(BluetoothDevice d) {
        if (d == null) return BluetoothDevice.BOND_NONE;
        try {
            return d.getBondState();
        } catch (SecurityException e) {
            return BluetoothDevice.BOND_NONE;
        } catch (Exception e) {
            return BluetoothDevice.BOND_NONE;
        }
    }

    private static String safeDeviceAddress(BluetoothDevice d) {
        if (d == null) return "";
        try {
            String a = d.getAddress();
            return a != null ? a.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private static String safeDeviceName(BluetoothDevice d) {
        if (d == null) return "";
        try {
            String n = d.getName();
            return n != null ? n.trim() : "";
        } catch (SecurityException e) {
            return "";
        } catch (Exception e) {
            return "";
        }
    }
}
