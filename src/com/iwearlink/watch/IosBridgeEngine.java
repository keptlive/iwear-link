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
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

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
        this.prefs = ctx.getSharedPreferences("iwear_link_prefs", Context.MODE_PRIVATE);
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
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                try { l.onStateChanged(); } catch (Exception ignored) {}
            }
        });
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

        if (!pairMode && !pairedAddress.isEmpty() && state != State.CONNECTED) {
            try {
                BluetoothDevice dev = btAdapter.getRemoteDevice(pairedAddress);
                if (dev != null && dev.getBondState() == BluetoothDevice.BOND_BONDED) {
                    statusDetail = "Reconnecting to " + (pairedName.isEmpty() ? "iPhone" : pairedName) + "…";
                    connectGattClient(dev, true);
                }
            } catch (Exception ignored) {}
        }
        notifyState();
    }

    public synchronized void stopBridge() {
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
                if (connectedDevice != null && device.getAddress().equals(connectedDevice.getAddress())) {
                    mainHandler.post(() -> handleIphoneDisconnected());
                }
            }
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice device, int requestId, int offset,
                                                BluetoothGattCharacteristic ch) {
            if (gattServer == null) return;
            byte[] payload = "iWearLink-1.0".getBytes(StandardCharsets.UTF_8);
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
        connectedDevice = device;
        String name = safeDeviceName(device);
        pairedAddress = device.getAddress();
        if (!name.isEmpty()) pairedName = name;
        prefs.edit()
                .putString("paired_addr", pairedAddress)
                .putString("paired_name", pairedName)
                .apply();

        state = State.CONNECTING;
        statusDetail = "Linked to " + (pairedName.isEmpty() ? "iPhone" : pairedName) + "…";
        notifyState();

        // Reuse the active LE link immediately as a GATT Client to access Apple ANCS & AMS
        connectGattClient(device, false);
    }

    private void handleIphoneDisconnected() {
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
        } else {
            state = State.IDLE;
            statusDetail = "Disconnected";
        }
        notifyState();
    }

    private void connectGattClient(BluetoothDevice device, boolean autoConnect) {
        closeGattClient();
        gattClient = device.connectGatt(appCtx, autoConnect, gattClientCb, BluetoothDevice.TRANSPORT_LE);
    }

    private void closeGattClient() {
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
                    connectedDevice = dev;
                    int bond = dev.getBondState();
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
                        if (bond == BluetoothDevice.BOND_NONE) {
                            dev.createBond();
                        }
                        // Also discover services so writing ANCS CCCD nudges bonding if needed
                        mainHandler.postDelayed(() -> {
                            if (gattClient == gatt && state == State.BONDING) {
                                gatt.discoverServices();
                            }
                        }, 1200L);
                    }
                });
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                mainHandler.post(() -> handleIphoneDisconnected());
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            if (gatt != gattClient) return;
            mainHandler.post(gatt::discoverServices);
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (gatt != gattClient || status != BluetoothGatt.GATT_SUCCESS) return;
            mainHandler.post(() -> wireDiscoveredServices(gatt));
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (gatt != gattClient) return;
            mainHandler.post(() -> {
                if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                        || status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION
                        || status == 137) {
                    // iOS requires encryption/bonding before allowing ANCS/AMS CCCD writes
                    pendingResubscribeAfterBond = true;
                    state = State.BONDING;
                    statusDetail = "Tap Pair & Allow Notifications on iPhone";
                    clearGattQueue();
                    if (gatt.getDevice().getBondState() == BluetoothDevice.BOND_NONE) {
                        gatt.getDevice().createBond();
                    }
                    notifyState();
                    return;
                }
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    UUID chUuid = descriptor.getCharacteristic().getUuid();
                    if (AncsProtocol.NOTIFICATION_SOURCE_UUID.equals(chUuid)) {
                        ancsReady = true;
                        state = State.CONNECTED;
                        statusDetail = "Connected to " + (pairedName.isEmpty() ? "iPhone" : pairedName);
                        stopAdvertising(); // save watch battery once bonded & live
                        notifyState();
                    } else if (AmsProtocol.ENTITY_UPDATE_UUID.equals(chUuid)) {
                        amsReady = true;
                        notifyState();
                    }
                }
                completeGattOp();
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            if (gatt != gattClient) return;
            mainHandler.post(IosBridgeEngine.this::completeGattOp);
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic ch, int status) {
            if (gatt != gattClient) return;
            byte[] val = ch.getValue();
            mainHandler.post(() -> {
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

        // 1. Apple ANCS (CRITICAL: subscribe to Data Source BEFORE Notification Source!)
        BluetoothGattService ancs = gatt.getService(AncsProtocol.SERVICE_UUID);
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
        BluetoothGattService ams = gatt.getService(AmsProtocol.SERVICE_UUID);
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
            if (dev == null) return;
            if (bondState == BluetoothDevice.BOND_BONDED) {
                if (pendingResubscribeAfterBond || (connectedDevice != null && dev.getAddress().equals(connectedDevice.getAddress()))) {
                    pendingResubscribeAfterBond = false;
                    state = State.DISCOVERING;
                    statusDetail = "Paired! Syncing iOS services…";
                    notifyState();
                    if (gattClient != null) {
                        if (!gattClient.requestMtu(247)) gattClient.discoverServices();
                    } else {
                        connectGattClient(dev, false);
                    }
                }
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
