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
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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
 *     with watchdog recovery so Android BLE never drops overlapping operations.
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
     * Reads live Wear OS state from the active engine when available, falling back to the
     * persisted SharedPreferences snapshot when invoked from a cold Tile/Complication process.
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
        SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean connected = sp.getBoolean(KEY_SNAP_CONNECTED, false);
        String stateName = sp.getString(KEY_SNAP_STATE, State.IDLE.name());
        String name = sp.getString(KEY_SNAP_IPHONE_NAME, sp.getString("paired_name", ""));
        int battery = sp.getInt(KEY_SNAP_BATTERY_PCT, -1);
        int unread = sp.getInt(KEY_SNAP_UNREAD_COUNT, 0);
        long updatedMs = sp.getLong(KEY_SNAP_UPDATED_MS, 0L);
        return new WearSnapshot(connected, stateName, name, battery, unread, updatedMs);
    }

    // ------------------------------------------------------------------ Pure-Java Hardening & Formatting Helpers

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

    // Pending ANCS events & serialized Control Point request queue
    private final Map<Long, AncsProtocol.NotificationEvent> pendingEventsByUid = new HashMap<>();
    private final ArrayDeque<AncsRequest> ancsReqQueue = new ArrayDeque<>();
    private AncsRequest inFlightAncsReq = null;
    private Runnable ancsTimeoutTask = null;

    // Serialized Android BluetoothGatt operation queue
    private final ArrayDeque<Runnable> gattOpQueue = new ArrayDeque<>();
    private boolean gattOpInFlight = false;
    private Runnable gattOpWatchdog = null;

    // Android BLE handles
    private BluetoothManager btMgr;
    private BluetoothAdapter btAdapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattServer gattServer;
    private BluetoothGatt gattClient;
    private BluetoothDevice connectedDevice;
    private boolean advertising = false;
    private boolean bondReceiverRegistered = false;
    private boolean pendingResubscribeAfterBond = false;
    private Runnable reconnectTask = null;
    private Runnable delayedDiscoveryTask = null;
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
    private BluetoothGattCharacteristic ancsNotifSrc;
    private BluetoothGattCharacteristic ancsCtrlPt;
    private BluetoothGattCharacteristic ancsDataSrc;
    private BluetoothGattCharacteristic amsRemoteCmd;
    private BluetoothGattCharacteristic amsEntityUpdate;
    private BluetoothGattCharacteristic amsEntityAttr;
    private BluetoothGattCharacteristic batteryLevelChar;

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
    private synchronized void persistWearSnapshotIfChanged() {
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

        requestWearSurfacesUpdate();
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
    public synchronized void startBridge(boolean pairMode) {
        if (btAdapter == null || !btAdapter.isEnabled()) {
            state = State.IDLE;
            statusDetail = "Turn on Bluetooth on watch";
            notifyState();
            return;
        }
        registerBondReceiver();
        ensureGattServer();
        startAdvertising(pairMode);
        cancelReconnect();
        reconnectAttempt = 0;

        if (!pairMode && !pairedAddress.isEmpty() && state != State.CONNECTED) {
            try {
                BluetoothDevice dev = resolveTargetIphoneDevice();
                if (dev != null && dev.getBondState() == BluetoothDevice.BOND_BONDED) {
                    statusDetail = "Reconnecting to " + (pairedName.isEmpty() ? "iPhone" : pairedName) + "…";
                    connectGattClient(dev, true);
                }
            } catch (Exception ignored) {}
        }
        notifyState();
    }

    public synchronized void stopBridge() {
        cancelReconnect();
        cancelDelayedDiscovery();
        reconnectAttempt = 0;
        serviceDiscoveryRetries = 0;
        authRetryCount = 0;
        stopAdvertising();
        closeGattClient();
        closeGattServer();
        unregisterBondReceiver();
        state = State.IDLE;
        ancsReady = false;
        amsReady = false;
        iphoneBatteryPct = -1;
        activeIncomingCall = null;
        media.reset();
        statusDetail = "Bridge paused";
        notifyState();
    }

    public synchronized void forgetPairedIphone() {
        cancelReconnect();
        cancelDelayedDiscovery();
        reconnectAttempt = 0;
        serviceDiscoveryRetries = 0;
        authRetryCount = 0;
        pairedAddress = "";
        pairedName = "";
        prefs.edit().remove("paired_addr").remove("paired_name").apply();
        closeGattClient();
        ancsReady = false;
        amsReady = false;
        iphoneBatteryPct = -1;
        activeIncomingCall = null;
        media.reset();
        notifications.clear();
        startBridge(true);
    }

    public boolean hasPairedIphone() {
        return pairedAddress != null && !pairedAddress.isEmpty();
    }

    // ------------------------------------------------------------------ BLE Peripheral (Advertiser + GATT Server)

    private void ensureGattServer() {
        if (gattServer != null || btMgr == null) return;
        try {
            gattServer = btMgr.openGattServer(appCtx, gattServerCb);
            if (gattServer == null) return;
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
            gattServer.addService(svc);
        } catch (Exception e) {
            statusDetail = "GATT server error: " + e.getMessage();
        }
    }

    private void closeGattServer() {
        if (gattServer != null) {
            try { gattServer.close(); } catch (Exception ignored) {}
            gattServer = null;
        }
    }

    private void startAdvertising(boolean highPower) {
        if (btAdapter == null) return;
        advertiser = btAdapter.getBluetoothLeAdvertiser();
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

        // Scan response: device name so iPhone Bluetooth Settings displays a clear recognizable watch name
        AdvertiseData scanResp = new AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .addServiceUuid(new ParcelUuid(AncsProtocol.WATCH_BRIDGE_SERVICE_UUID))
                .build();

        try {
            advertiser.startAdvertising(settings, advBuilder.build(), scanResp, advertiseCb);
        } catch (Exception e) {
            statusDetail = "Advertise failed: " + e.getMessage();
            notifyState();
        }
    }

    private void stopAdvertising() {
        if (advertiser != null && advertising) {
            try { advertiser.stopAdvertising(advertiseCb); } catch (Exception ignored) {}
        }
        advertising = false;
    }

    private final AdvertiseCallback advertiseCb = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            advertising = true;
            if (state != State.CONNECTED && state != State.DISCOVERING && state != State.BONDING) {
                state = State.ADVERTISING;
                statusDetail = pairedAddress.isEmpty()
                        ? "Open iPhone Bluetooth & tap watch"
                        : "Waiting for " + (pairedName.isEmpty() ? "iPhone" : pairedName);
            }
            notifyState();
        }

        @Override
        public void onStartFailure(int errorCode) {
            advertising = false;
            statusDetail = "BLE advertise error " + errorCode;
            notifyState();
        }
    };

    private final BluetoothGattServerCallback gattServerCb = new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            if (device == null) return;
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                mainHandler.post(() -> handleIphoneConnected(device));
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                boolean matchesCurrent = connectedDevice != null
                        && (device.getAddress().equals(connectedDevice.getAddress())
                        || (!pairedName.isEmpty() && pairedName.equalsIgnoreCase(safeDeviceName(device))));
                if (matchesCurrent) {
                    mainHandler.post(() -> handleIphoneDisconnected(status));
                }
            }
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                                                BluetoothGattCharacteristic ch) {
            if (gattServer == null) return;
            byte[] payload = "iWearLink-2.0".getBytes(StandardCharsets.UTF_8);
            byte[] slice = (offset >= payload.length) ? new byte[0]
                    : java.util.Arrays.copyOfRange(payload, offset, payload.length);
            gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice);
        }

        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId,
                                             BluetoothGattDescriptor descriptor, boolean preparedWrite,
                                             boolean responseNeeded, int offset, byte[] value) {
            if (gattServer != null && responseNeeded) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
        }
    };

    // ------------------------------------------------------------------ Reverse GATT Client (ANCS + AMS + Battery)

    private void handleIphoneConnected(BluetoothDevice device) {
        cancelReconnect();
        connectedDevice = device;
        String name = safeDeviceName(device);
        String newAddr = device.getAddress();
        boolean rpaRotated = !pairedAddress.isEmpty() && !pairedAddress.equalsIgnoreCase(newAddr);
        if (rpaRotated) {
            logDiagnostic("iPhone RPA rotated (" + pairedAddress + " -> " + newAddr + "); rebinding GATT client");
        }
        pairedAddress = newAddr;
        if (!name.isEmpty()) pairedName = name;
        prefs.edit()
                .putString("paired_addr", pairedAddress)
                .putString("paired_name", pairedName)
                .apply();

        serviceDiscoveryRetries = 0;
        authRetryCount = 0;
        state = State.CONNECTING;
        statusDetail = "Linked to " + (pairedName.isEmpty() ? "iPhone" : pairedName) + "…";
        notifyState();

        // Reuse the active LE link immediately as a GATT Client to access Apple ANCS & AMS
        connectGattClient(device, false);
    }

    private void handleIphoneDisconnected() {
        handleIphoneDisconnected(BluetoothGatt.GATT_SUCCESS);
    }

    private void handleIphoneDisconnected(int gattStatus) {
        lastDisconnectStatus = gattStatus;
        if (isCacheErrorStatus(gattStatus) && gattClient != null) {
            recordGattCacheRefresh(gattClient, "disconnect status=" + gattStatus);
        }
        connectedDevice = null;
        closeGattClient();
        ancsReady = false;
        amsReady = false;
        iphoneBatteryPct = -1;
        activeIncomingCall = null;
        media.reset();
        if (autoReconnect) {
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
                if (direct != null && direct.getBondState() == BluetoothDevice.BOND_BONDED) {
                    return direct;
                }
            }
            // RPA fallback: search bonded devices in case iPhone rotated its private address
            Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d == null) continue;
                    if (!pairedAddress.isEmpty() && pairedAddress.equalsIgnoreCase(d.getAddress())) {
                        return d;
                    }
                    String dName = safeDeviceName(d);
                    if (!pairedName.isEmpty() && pairedName.equalsIgnoreCase(dName)) {
                        if (!d.getAddress().equalsIgnoreCase(pairedAddress)) {
                            logDiagnostic("Resolved bonded iPhone after RPA rotation: " + d.getAddress());
                            pairedAddress = d.getAddress();
                            prefs.edit().putString("paired_addr", pairedAddress).apply();
                        }
                        return d;
                    }
                }
            }
            if (!pairedAddress.isEmpty()) {
                return btAdapter.getRemoteDevice(pairedAddress);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void scheduleReconnect() {
        cancelReconnect();
        if (!autoReconnect || !hasPairedIphone()) return;
        if (btAdapter == null || !btAdapter.isEnabled()) return;
        if (state == State.CONNECTED) return;

        int attempt = reconnectAttempt;
        long delayMs = computeReconnectDelayWithJitterMs(attempt, Math.random());
        reconnectAttempt = Math.min(attempt + 1, RECONNECT_BACKOFF_MS.length);

        logDiagnostic("Reconnect attempt #" + (attempt + 1) + " scheduled in " + delayMs + "ms");
        reconnectTask = () -> {
            reconnectTask = null;
            if (!autoReconnect || state == State.CONNECTED || btAdapter == null || !btAdapter.isEnabled()) {
                return;
            }
            if (gattClient != null) return;
            BluetoothDevice dev = resolveTargetIphoneDevice();
            if (dev != null) {
                statusDetail = "Reconnecting to " + (pairedName.isEmpty() ? "iPhone" : pairedName) + "…";
                notifyState();
                connectGattClient(dev, true);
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
        delayedDiscoveryTask = () -> {
            delayedDiscoveryTask = null;
            if (gattClient == gatt && gatt != null) {
                try {
                    gatt.discoverServices();
                } catch (Exception ignored) {}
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

    private void handleAuthOrEncryptionError(BluetoothGatt gatt, int status, String opName) {
        clearGattQueue();
        BluetoothDevice dev = gatt.getDevice();
        int bond = (dev != null) ? dev.getBondState() : BluetoothDevice.BOND_NONE;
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
            if (dev != null && bond == BluetoothDevice.BOND_NONE) {
                try { dev.createBond(); } catch (Exception ignored) {}
            }
            notifyState();
            // Retry discovery after 1200ms in case iOS encrypted the link under a rotated RPA
            scheduleDelayedServiceDiscovery(gatt, RPA_AUTH_RETRY_DELAY_MS);
        }
    }

    private void connectGattClient(BluetoothDevice device, boolean autoConnect) {
        closeGattClient();
        gattClient = device.connectGatt(appCtx, autoConnect, gattClientCb, BluetoothDevice.TRANSPORT_LE);
    }

    private void closeGattClient() {
        cancelDelayedDiscovery();
        clearGattQueue();
        clearAncsQueue();
        ancsNotifSrc = ancsCtrlPt = ancsDataSrc = null;
        amsRemoteCmd = amsEntityUpdate = amsEntityAttr = null;
        batteryLevelChar = null;
        if (gattClient != null) {
            try { gattClient.disconnect(); } catch (Exception ignored) {}
            try { gattClient.close(); } catch (Exception ignored) {}
            gattClient = null;
        }
    }

    private final BluetoothGattCallback gattClientCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (gatt != gattClient) return;
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                BluetoothDevice dev = gatt.getDevice();
                mainHandler.post(() -> {
                    cancelReconnect();
                    connectedDevice = dev;
                    if (dev != null) {
                        String addr = dev.getAddress();
                        if (!pairedAddress.isEmpty() && !pairedAddress.equalsIgnoreCase(addr)) {
                            logDiagnostic("Bonded iPhone connected on rotated RPA " + addr);
                            pairedAddress = addr;
                            prefs.edit().putString("paired_addr", pairedAddress).apply();
                        }
                    }
                    int bond = (dev != null) ? dev.getBondState() : BluetoothDevice.BOND_NONE;
                    if (bond == BluetoothDevice.BOND_BONDED) {
                        state = State.DISCOVERING;
                        statusDetail = "Discovering iOS services…";
                        notifyState();
                        if (!gatt.requestMtu(247)) gatt.discoverServices();
                    } else {
                        state = State.BONDING;
                        statusDetail = "Accept Pair & Notifications on iPhone";
                        notifyState();
                        pendingResubscribeAfterBond = true;
                        if (dev != null && bond == BluetoothDevice.BOND_NONE) {
                            dev.createBond();
                        }
                        // Also discover services after 1200ms so writing ANCS CCCD nudges bonding if needed
                        scheduleDelayedServiceDiscovery(gatt, RPA_AUTH_RETRY_DELAY_MS);
                    }
                });
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mainHandler.post(() -> handleIphoneDisconnected(status));
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            if (gatt != gattClient) return;
            mainHandler.post(gatt::discoverServices);
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (gatt != gattClient) return;
            mainHandler.post(() -> {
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
            if (gatt != gattClient) return;
            mainHandler.post(() -> {
                if (isAuthOrEncryptionError(status)) {
                    handleAuthOrEncryptionError(gatt, status, "onDescriptorWrite");
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    UUID chUuid = descriptor.getCharacteristic().getUuid();
                    if (AncsProtocol.NOTIFICATION_SOURCE_UUID.equals(chUuid)) {
                        ancsReady = true;
                        reconnectAttempt = 0;
                        serviceDiscoveryRetries = 0;
                        authRetryCount = 0;
                        cancelReconnect();
                        state = State.CONNECTED;
                        statusDetail = "Connected to " + (pairedName.isEmpty() ? "iPhone" : pairedName);
                        stopAdvertising(); // save watch battery once bonded & live
                        notifyState();
                    } else if (AmsProtocol.ENTITY_UPDATE_UUID.equals(chUuid)) {
                        amsReady = true;
                        reconnectAttempt = 0;
                        notifyState();
                    }
                }
                completeGattOp();
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            if (gatt != gattClient) return;
            mainHandler.post(() -> {
                if (isAuthOrEncryptionError(status)) {
                    handleAuthOrEncryptionError(gatt, status, "onCharacteristicWrite");
                    return;
                }
                completeGattOp();
            });
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            if (gatt != gattClient) return;
            byte[] val = ch.getValue();
            mainHandler.post(() -> {
                if (isAuthOrEncryptionError(status)) {
                    handleAuthOrEncryptionError(gatt, status, "onCharacteristicRead");
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS && val != null) {
                    handleCharacteristicReadData(ch.getUuid(), val);
                }
                completeGattOp();
            });
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
            if (gatt != gattClient) return;
            byte[] val = ch.getValue();
            if (val == null || val.length == 0) return;
            byte[] copy = val.clone();
            UUID uuid = ch.getUuid();
            mainHandler.post(() -> handleNotificationPacket(uuid, copy));
        }
    };

    private void wireDiscoveredServices(BluetoothGatt gatt) {
        clearGattQueue();
        clearAncsQueue();

        BluetoothGattService ancs = gatt.getService(AncsProtocol.SERVICE_UUID);
        BluetoothGattService ams  = gatt.getService(AmsProtocol.SERVICE_UUID);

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
        } else {
            serviceDiscoveryRetries = 0;
        }

        // 1. Apple ANCS (CRITICAL: subscribe to Data Source BEFORE Notification Source!)
        if (ancs != null) {
            ancsNotifSrc = ancs.getCharacteristic(AncsProtocol.NOTIFICATION_SOURCE_UUID);
            ancsCtrlPt   = ancs.getCharacteristic(AncsProtocol.CONTROL_POINT_UUID);
            ancsDataSrc  = ancs.getCharacteristic(AncsProtocol.DATA_SOURCE_UUID);
            if (ancsDataSrc != null) enqueueEnableNotify(gatt, ancsDataSrc);
            if (ancsNotifSrc != null) enqueueEnableNotify(gatt, ancsNotifSrc);
        } else {
            statusDetail = "Enable 'Share System Notifications' on iPhone";
            notifyState();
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
        }

        // 3. Standard iOS Battery Level (0x180F / 0x2A19)
        BluetoothGattService bat = gatt.getService(AncsProtocol.BATTERY_SERVICE_UUID);
        if (bat != null) {
            batteryLevelChar = bat.getCharacteristic(AncsProtocol.BATTERY_LEVEL_UUID);
            if (batteryLevelChar != null) {
                enqueueReadChar(gatt, batteryLevelChar);
                enqueueEnableNotify(gatt, batteryLevelChar);
            }
        }
    }

    private void handleCharacteristicReadData(UUID uuid, byte[] val) {
        if (AncsProtocol.BATTERY_LEVEL_UUID.equals(uuid) && val.length >= 1) {
            iphoneBatteryPct = Math.max(0, Math.min(100, val[0] & 0xFF));
            notifyState();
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
            media.applyEntityUpdate(data);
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
        if (inFlightAncsReq != null || ancsReqQueue.isEmpty() || gattClient == null || ancsCtrlPt == null) return;
        inFlightAncsReq = ancsReqQueue.pollFirst();
        if (inFlightAncsReq == null) return;

        if (inFlightAncsReq.isAppAttr) {
            ancsAssembler.expectAppAttrs(inFlightAncsReq.expectedAttrCount);
        } else {
            ancsAssembler.expectNotificationAttrs(inFlightAncsReq.expectedAttrCount);
        }

        enqueueWriteChar(gattClient, ancsCtrlPt, inFlightAncsReq.payload,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);

        if (ancsTimeoutTask != null) mainHandler.removeCallbacks(ancsTimeoutTask);
        ancsTimeoutTask = () -> {
            // Timed out waiting for Data Source response: clear and continue queue
            ancsAssembler.reset();
            inFlightAncsReq = null;
            pumpAncsQueue();
        };
        mainHandler.postDelayed(ancsTimeoutTask, 3500L);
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
        boolean removed = false;
        for (int i = 0; i < notifications.size(); i++) {
            if (notifications.get(i).uid == uid) {
                notifications.remove(i);
                removed = true;
                break;
            }
        }
        if (activeIncomingCall != null && activeIncomingCall.uid == uid) {
            activeIncomingCall = null;
        }
        if (removed) {
            for (Listener l : listeners) {
                try { l.onNotificationRemoved(uid); } catch (Exception ignored) {}
            }
            notifyState();
        }
    }

    // ------------------------------------------------------------------ Watch -> iPhone Actions

    /** Performs ANCS Positive (Answer call / Open) or Negative (Decline call / Dismiss) action. */
    public void performNotificationAction(long uid, boolean positive) {
        if (gattClient == null || ancsCtrlPt == null) return;
        byte[] cmd = AncsProtocol.buildPerformAction(uid, positive);
        enqueueWriteChar(gattClient, ancsCtrlPt, cmd, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        if (!positive) {
            removeNotificationByUid(uid);
        } else if (activeIncomingCall != null && activeIncomingCall.uid == uid) {
            activeIncomingCall = null;
            notifyState();
        }
    }

    /** Sends an Apple Media Service command (Play/Pause/Next/Prev/Vol+/Vol-). */
    public void sendMediaCommand(int amsCmd) {
        if (gattClient == null || amsRemoteCmd == null) return;
        enqueueWriteChar(gattClient, amsRemoteCmd, AmsProtocol.buildRemoteCommand(amsCmd),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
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
        boolean wasPlaying = media.isPlaying();
        int[] sequence = buildFindIphoneAmsSequence(wasPlaying);
        for (int cmd : sequence) {
            enqueueWriteChar(gattClient, amsRemoteCmd, AmsProtocol.buildRemoteCommand(cmd),
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        }
        String msg = wasPlaying
                ? "Pinging iPhone: boosting media volume"
                : "Pinging iPhone: volume up + resume audio";
        logDiagnostic(msg);
        return msg;
    }

    public void clearInboxLocally() {
        notifications.clear();
        activeIncomingCall = null;
        notifyState();
    }

    // ------------------------------------------------------------------ Serialized GATT Op Queue

    private void enqueueEnableNotify(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt) { completeGattOp(); return; }
            gatt.setCharacteristicNotification(ch, true);
            BluetoothGattDescriptor cccd = ch.getDescriptor(AncsProtocol.CCCD_UUID);
            if (cccd == null) { completeGattOp(); return; }
            cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!gatt.writeDescriptor(cccd)) completeGattOp();
        });
        pumpGattQueue();
    }

    private void enqueueWriteChar(BluetoothGatt gatt, BluetoothGattCharacteristic ch, byte[] value, int writeType) {
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt) { completeGattOp(); return; }
            ch.setWriteType(writeType);
            ch.setValue(value);
            if (!gatt.writeCharacteristic(ch)) completeGattOp();
        });
        pumpGattQueue();
    }

    private void enqueueReadChar(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        gattOpQueue.addLast(() -> {
            if (gattClient != gatt) { completeGattOp(); return; }
            if (!gatt.readCharacteristic(ch)) completeGattOp();
        });
        pumpGattQueue();
    }

    private void pumpGattQueue() {
        if (gattOpInFlight || gattOpQueue.isEmpty()) return;
        Runnable next = gattOpQueue.pollFirst();
        if (next == null) return;
        gattOpInFlight = true;
        if (gattOpWatchdog != null) mainHandler.removeCallbacks(gattOpWatchdog);
        gattOpWatchdog = () -> {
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
        if (gattOpWatchdog != null) {
            mainHandler.removeCallbacks(gattOpWatchdog);
            gattOpWatchdog = null;
        }
        gattOpInFlight = false;
        pumpGattQueue();
    }

    private void clearGattQueue() {
        if (gattOpWatchdog != null) {
            mainHandler.removeCallbacks(gattOpWatchdog);
            gattOpWatchdog = null;
        }
        gattOpQueue.clear();
        gattOpInFlight = false;
    }

    private void clearAncsQueue() {
        if (ancsTimeoutTask != null) {
            mainHandler.removeCallbacks(ancsTimeoutTask);
            ancsTimeoutTask = null;
        }
        ancsReqQueue.clear();
        pendingEventsByUid.clear();
        inFlightAncsReq = null;
        ancsAssembler.reset();
    }

    // ------------------------------------------------------------------ Bond Receiver

    private void registerBondReceiver() {
        if (bondReceiverRegistered) return;
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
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

    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) return;
            BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            int bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            int prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);
            if (dev == null) return;
            boolean matchesDevice = pendingResubscribeAfterBond
                    || (connectedDevice != null && dev.getAddress().equalsIgnoreCase(connectedDevice.getAddress()))
                    || (!pairedAddress.isEmpty() && pairedAddress.equalsIgnoreCase(dev.getAddress()))
                    || (!pairedName.isEmpty() && pairedName.equalsIgnoreCase(safeDeviceName(dev)));

            if (bondState == BluetoothDevice.BOND_BONDED && matchesDevice) {
                pendingResubscribeAfterBond = false;
                authRetryCount = 0;
                serviceDiscoveryRetries = 0;
                connectedDevice = dev;
                if (!dev.getAddress().equalsIgnoreCase(pairedAddress)) {
                    logDiagnostic("Bond completed on resolved iPhone address " + dev.getAddress());
                    pairedAddress = dev.getAddress();
                    prefs.edit().putString("paired_addr", pairedAddress).apply();
                }
                state = State.DISCOVERING;
                statusDetail = "Paired! Syncing iOS services…";
                notifyState();
                if (gattClient != null) {
                    if (!gattClient.requestMtu(247)) gattClient.discoverServices();
                } else {
                    connectGattClient(dev, false);
                }
            } else if (bondState == BluetoothDevice.BOND_NONE
                    && prevState == BluetoothDevice.BOND_BONDING
                    && matchesDevice) {
                logDiagnostic("iOS pairing cancelled or expired — tap Pair iPhone to retry");
                pendingResubscribeAfterBond = false;
                statusDetail = "Pairing cancelled — tap Pair on iPhone";
                notifyState();
            }
        }
    };

    private static String safeDeviceName(BluetoothDevice d) {
        try {
            String n = d.getName();
            return n != null ? n.trim() : "";
        } catch (Exception e) {
            return "";
        }
    }
}
