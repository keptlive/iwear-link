package com.iwearlink.watch;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHidDevice;
import android.bluetooth.BluetoothHidDeviceAppSdpSettings;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bluetooth HID Device engine that turns a Wear OS watch into a zero-app-required
 * iPhone/iPad/Mac/Android Camera Shutter &amp; Presentation Remote.
 *
 * <p>Uses Android's official {@link BluetoothHidDevice} profile (API 28+) with the composite
 * {@link HidDescriptor#REPORT_DESCRIPTOR}:
 * <ul>
 *   <li>Consumer Control {@code Volume Up} triggers native iOS Camera shutter &amp; video start/stop.</li>
 *   <li>Keyboard {@code Right Arrow}, {@code Left Arrow}, and {@code B} control Keynote,
 *       PowerPoint, and Google Slides presentations.</li>
 * </ul>
 */
@SuppressLint("MissingPermission")
public final class CameraShutterEngine {

    private static final String PREFS_NAME     = "iwear_shutter_prefs";
    private static final String KEY_LAST_HOST  = "last_hid_host";
    private static final String KEY_DELAY_SEC  = "selected_delay_sec";
    private static final String KEY_BURST      = "selected_burst";

    private static final long REGISTER_RETRY_DELAY_MS = 400L;
    private static final long PROXY_WATCHDOG_MS       = 5_000L;
    private static final long CONNECT_TIMEOUT_MS      = 12_000L;
    private static final long RAPID_TAP_GAP_MS        = 30L;
    private static final long MAX_WAKE_LOCK_MS        = 25_000L;

    public static final String STATUS_BLE_ONLY_REFUSED =
            "BLE-only bond — tap Make Discoverable & pair in iPhone BT";

    public interface Listener {
        void onShutterStateChanged();
    }

    /**
     * Pure-Java helper determining whether a {@link BluetoothDevice#getType()} value can carry
     * Bluetooth Classic HID ({@link BluetoothHidDevice}). Rejects BLE-only bonds ({@code 2})
     * which cannot speak Classic L2CAP HID and would otherwise hang in {@code STATE_CONNECTING}.
     *
     * @param deviceType Android {@code BluetoothDevice.DEVICE_TYPE_*} value
     * @return {@code true} for CLASSIC (1), DUAL (3), or UNKNOWN (0); {@code false} for LE (2) or invalid
     */
    public static boolean isHidCapableDeviceType(int deviceType) {
        return deviceType == 1 /* CLASSIC */
                || deviceType == 3 /* DUAL */
                || deviceType == 0 /* UNKNOWN */;
    }

    private static volatile CameraShutterEngine instance;

    public static CameraShutterEngine get(Context ctx) {
        if (instance == null) {
            synchronized (CameraShutterEngine.class) {
                if (instance == null) {
                    instance = new CameraShutterEngine(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private final Context appCtx;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Vibrator vibrator;

    // Live observable state
    public volatile boolean hidRegistered = false;
    public volatile boolean hostConnected = false;
    public volatile boolean hostConnecting = false;
    public volatile boolean burstInProgress = false;
    public volatile String connectedHostName = "";
    public volatile String statusText = "HID Standby";
    public volatile int countdownRemainingSec = 0;
    public volatile int shotsTaken = 0;
    public volatile int selectedDelaySec = 0;
    public volatile int selectedBurst = 1;

    // Bluetooth HID handles & internal state (mutated strictly on mainHandler)
    private volatile BluetoothAdapter btAdapter;
    private volatile BluetoothHidDevice hidDevice;
    private volatile BluetoothDevice connectedHost;
    private volatile BluetoothDevice pendingConnectTarget;
    private volatile String lastHostAddress = "";
    private volatile boolean started = false;
    private volatile boolean proxyRequested = false;
    private volatile boolean awaitingDisconnectForSwitch = false;
    private volatile int sessionGen = 0;

    // Active timer / burst / release / watchdog callbacks (mainHandler-confined)
    private Runnable countdownTask;
    private Runnable burstTask;
    private Runnable pendingConsumerPress;
    private Runnable pendingConsumerRelease;
    private Runnable pendingKeyboardPress;
    private Runnable pendingKeyboardRelease;
    private Runnable registerRetryTask;
    private Runnable proxyWatchdogTask;
    private Runnable connectTimeoutTask;
    private PowerManager.WakeLock sequenceWakeLock;

    private CameraShutterEngine(Context appCtx) {
        this.appCtx = appCtx;
        this.prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.lastHostAddress = prefs.getString(KEY_LAST_HOST, "");
        this.selectedDelaySec = HidDescriptor.clampDelaySec(prefs.getInt(KEY_DELAY_SEC, 0));
        this.selectedBurst = HidDescriptor.clampBurstCount(prefs.getInt(KEY_BURST, 1));
        this.vibrator = resolveVibrator(appCtx);

        BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
        this.btAdapter = bm != null ? bm.getAdapter() : null;
    }

    @SuppressWarnings("deprecation")
    private static Vibrator resolveVibrator(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = ctx.getSystemService(VibratorManager.class);
                return vm != null ? vm.getDefaultVibrator() : null;
            }
            return (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void runOnMain(Runnable task) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            mainHandler.post(task);
        }
    }

    // ------------------------------------------------------------------ Listeners & Preferences

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        runOnMain(() -> {
            for (Listener l : listeners) {
                try {
                    l.onShutterStateChanged();
                } catch (Exception ignored) {}
            }
        });
    }

    public void setSelectedDelaySec(int delaySec) {
        int clamped = HidDescriptor.clampDelaySec(delaySec);
        selectedDelaySec = clamped;
        prefs.edit().putInt(KEY_DELAY_SEC, clamped).apply();
        notifyListeners();
    }

    public void setSelectedBurst(int burstCount) {
        int clamped = HidDescriptor.clampBurstCount(burstCount);
        selectedBurst = clamped;
        prefs.edit().putInt(KEY_BURST, clamped).apply();
        notifyListeners();
    }

    public boolean isCountdownActive() {
        return countdownRemainingSec > 0;
    }

    /** Returns true while a self-timer countdown or multi-shot burst sequence is actively running. */
    public boolean isCountdownOrBurstActive() {
        return countdownRemainingSec > 0 || burstInProgress
                || countdownTask != null || burstTask != null;
    }

    public boolean hasBluetoothPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    public String getConnectedHostAddress() {
        BluetoothDevice d = connectedHost;
        return d != null ? d.getAddress() : "";
    }

    // ------------------------------------------------------------------ HID Profile Lifecycle

    public void start() {
        runOnMain(this::startOnMain);
    }

    private void startOnMain() {
        if (!hasBluetoothPermission()) {
            statusText = "Bluetooth permission required";
            notifyListeners();
            return;
        }
        if (btAdapter == null) {
            BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
            btAdapter = bm != null ? bm.getAdapter() : null;
        }
        if (btAdapter == null || !btAdapter.isEnabled()) {
            statusText = "Turn on Watch Bluetooth";
            notifyListeners();
            return;
        }

        if (started) {
            if (hidDevice != null) {
                if (hidRegistered) {
                    if (!hostConnected && !hostConnecting) {
                        attemptAutoConnect(null);
                    }
                    return;
                }
                if (registerRetryTask != null) {
                    return;
                }
                final int retryGen = ++sessionGen;
                registerHidApp(retryGen, false);
                return;
            }
            if (proxyRequested) {
                return;
            }
        }

        final int myGen = ++sessionGen;
        started = true;
        cancelProxyWatchdog();
        cancelRegisterRetry();

        if (hidDevice != null) {
            registerHidApp(myGen, false);
            return;
        }

        statusText = "Starting Bluetooth HID…";
        notifyListeners();

        try {
            boolean ok = btAdapter.getProfileProxy(
                    appCtx, HidBridgeFactory.createProfileListener(this, myGen), BluetoothProfile.HID_DEVICE);
            if (ok) {
                proxyRequested = true;
                scheduleProxyWatchdog(myGen);
            } else {
                statusText = "HID profile unavailable";
                notifyListeners();
            }
        } catch (Exception e) {
            statusText = "HID start failed";
            notifyListeners();
        }
    }

    public void stop() {
        runOnMain(this::stopOnMain);
    }

    private void stopOnMain() {
        sessionGen++;
        started = false;
        proxyRequested = false;
        awaitingDisconnectForSwitch = false;
        pendingConnectTarget = null;
        cancelProxyWatchdog();
        cancelRegisterRetry();
        cancelConnectTimeout();
        cancelPendingSequencesSilent();
        cancelPendingReleases();

        BluetoothHidDevice proxy = hidDevice;
        BluetoothDevice host = connectedHost;
        hidDevice = null;
        connectedHost = null;

        if (proxy != null) {
            try {
                if (host != null) {
                    proxy.disconnect(host);
                }
            } catch (Exception ignored) {}
            try {
                proxy.unregisterApp();
            } catch (Exception ignored) {}
            try {
                if (btAdapter != null) {
                    HidBridgeFactory.closeHidProxy(btAdapter, proxy);
                }
            } catch (Exception ignored) {}
        }

        hidRegistered = false;
        hostConnected = false;
        hostConnecting = false;
        connectedHostName = "";
        statusText = "HID Standby";
        notifyListeners();
    }

    private void registerHidApp(final int myGen, final boolean isRetry) {
        cancelRegisterRetry();
        if (myGen != sessionGen || !started) return;
        BluetoothHidDevice proxy = hidDevice;
        if (proxy == null || !hasBluetoothPermission()) return;

        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                "iWear Shutter",
                "Wear OS Camera & Slide Remote",
                "iWear Link",
                BluetoothHidDevice.SUBCLASS2_REMOTE_CONTROL,
                HidDescriptor.REPORT_DESCRIPTOR
        );

        try {
            boolean ok = proxy.registerApp(sdp, null, null, mainHandler::post,
                    HidBridgeFactory.createHidCallback(this, myGen));
            if (!ok) {
                if (!isRetry) {
                    statusText = "Starting Bluetooth HID…";
                    notifyListeners();
                    registerRetryTask = () -> {
                        registerRetryTask = null;
                        if (myGen != sessionGen || !started || hidRegistered) return;
                        registerHidApp(myGen, true);
                    };
                    mainHandler.postDelayed(registerRetryTask, REGISTER_RETRY_DELAY_MS);
                } else {
                    statusText = "HID slot busy — retry";
                    notifyListeners();
                }
            }
        } catch (Exception e) {
            statusText = "HID register failed";
            notifyListeners();
        }
    }

    private void onProfileServiceConnected(final int myGen, final BluetoothProfile proxy) {
        runOnMain(() -> {
            if (myGen != sessionGen || !started) {
                closeProxyQuietly(proxy);
                return;
            }
            proxyRequested = false;
            cancelProxyWatchdog();
            if (hidDevice != null && hidDevice != proxy) {
                HidBridgeFactory.closeHidProxy(btAdapter, hidDevice);
            }
            hidDevice = (BluetoothHidDevice) proxy;
            registerHidApp(myGen, false);
        });
    }

    private void onProfileServiceDisconnected(final int myGen) {
        runOnMain(() -> {
            if (myGen != sessionGen) return;
            proxyRequested = false;
            awaitingDisconnectForSwitch = false;
            pendingConnectTarget = null;
            cancelProxyWatchdog();
            cancelRegisterRetry();
            cancelConnectTimeout();
            cancelPendingSequencesSilent();
            cancelPendingReleases();
            hidDevice = null;
            hidRegistered = false;
            hostConnected = false;
            hostConnecting = false;
            connectedHost = null;
            connectedHostName = "";
            statusText = "HID service disconnected";
            notifyListeners();
        });
    }

    private void onHidAppStatusChanged(int myGen, BluetoothDevice pluggedDevice, boolean registered) {
        if (myGen != sessionGen || !started || hidDevice == null) return;
        cancelRegisterRetry();
        hidRegistered = registered;
        if (!registered) {
            pendingConnectTarget = null;
            awaitingDisconnectForSwitch = false;
            cancelConnectTimeout();
            cancelPendingSequencesSilent();
            cancelPendingReleases();
            hostConnected = false;
            hostConnecting = false;
            connectedHost = null;
            connectedHostName = "";
            statusText = "HID Unregistered";
            notifyListeners();
            return;
        }

        // Check if a host is already connected over HID
        BluetoothHidDevice proxy = hidDevice;
        if (proxy != null && hasBluetoothPermission()) {
            try {
                List<BluetoothDevice> already = proxy.getConnectedDevices();
                if (already != null && !already.isEmpty()) {
                    BluetoothDevice dev = already.get(0);
                    if (pendingConnectTarget == null || sameAddress(dev, pendingConnectTarget)) {
                        markConnected(dev);
                        return;
                    }
                    connectedHost = dev;
                    hostConnected = true;
                    connectToHost(pendingConnectTarget);
                    return;
                }
            } catch (Exception ignored) {}
        }

        statusText = "HID Ready · Connect iPhone";
        notifyListeners();
        attemptAutoConnect(pluggedDevice);
    }

    private void onHidConnectionStateChanged(int myGen, BluetoothDevice device, int state) {
        if (myGen != sessionGen || !started || hidDevice == null) return;

        if (state == BluetoothProfile.STATE_CONNECTED) {
            awaitingDisconnectForSwitch = false;
            cancelConnectTimeout();
            markConnected(device);
        } else if (state == BluetoothProfile.STATE_CONNECTING) {
            hostConnected = false;
            hostConnecting = true;
            connectedHostName = safeDeviceName(device);
            statusText = "Connecting to " + connectedHostName + "…";
            if (connectTimeoutTask == null) {
                scheduleConnectTimeout(device, myGen);
            }
            notifyListeners();
        } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
            if (awaitingDisconnectForSwitch && pendingConnectTarget != null) {
                BluetoothDevice nextTarget = pendingConnectTarget;
                awaitingDisconnectForSwitch = false;
                hostConnected = false;
                connectedHost = null;
                cancelPendingSequencesSilent();
                cancelPendingReleases();
                if (!sameAddress(device, nextTarget)) {
                    initiateDirectConnect(nextTarget, myGen);
                    return;
                }
            }

            boolean wasTarget;
            if (device == null) {
                wasTarget = true;
            } else if (connectedHost != null) {
                wasTarget = sameAddress(connectedHost, device);
            } else if (pendingConnectTarget != null) {
                wasTarget = sameAddress(pendingConnectTarget, device);
            } else {
                wasTarget = true;
            }
            if (wasTarget) {
                pendingConnectTarget = null;
                awaitingDisconnectForSwitch = false;
                hostConnected = false;
                hostConnecting = false;
                connectedHost = null;
                connectedHostName = "";
                cancelConnectTimeout();
                cancelPendingSequencesSilent();
                cancelPendingReleases();
                statusText = hidRegistered
                        ? "Disconnected · Tap host to connect"
                        : "HID Standby";
                notifyListeners();
            }
        }
    }

    private void onHidGetReport(int myGen, BluetoothDevice device, byte type, byte id, int bufferSize) {
        if (myGen != sessionGen || !started || hidDevice == null) return;
        BluetoothHidDevice proxy = hidDevice;
        if (device == null) return;
        try {
            if (type != BluetoothHidDevice.REPORT_TYPE_INPUT) {
                proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_PARAM);
                return;
            }
            if (id == HidDescriptor.REPORT_ID_CONSUMER) {
                proxy.replyReport(device, type, id, HidDescriptor.consumerRelease());
            } else if (id == HidDescriptor.REPORT_ID_KEYBOARD) {
                proxy.replyReport(device, type, id, HidDescriptor.keyboardRelease());
            } else {
                proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID);
            }
        } catch (Exception ignored) {}
    }

    private void onHidSetReport(int myGen, BluetoothDevice device, byte type, byte id, byte[] data) {
        if (myGen != sessionGen || !started || hidDevice == null) return;
        BluetoothHidDevice proxy = hidDevice;
        if (device == null) return;
        try {
            proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS);
        } catch (Exception ignored) {}
    }

    private void onHidSetProtocol(int myGen, BluetoothDevice device, byte protocol) {
        if (myGen != sessionGen || !started || hidDevice == null) return;
        BluetoothHidDevice proxy = hidDevice;
        if (device == null) return;
        try {
            if (protocol == BluetoothHidDevice.PROTOCOL_BOOT_MODE) {
                proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ);
            } else {
                proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS);
            }
        } catch (Exception ignored) {}
    }

    private void onHidVirtualCableUnplug(int myGen, BluetoothDevice device) {
        if (myGen != sessionGen || !started || hidDevice == null) return;
        pendingConnectTarget = null;
        awaitingDisconnectForSwitch = false;
        cancelConnectTimeout();
        hostConnected = false;
        hostConnecting = false;
        connectedHost = null;
        connectedHostName = "";
        cancelPendingSequencesSilent();
        cancelPendingReleases();
        statusText = "Host unplugged · Reconnect";
        notifyListeners();
    }

    /**
     * Separate nested factory for Android Bluetooth callback subclasses so pure-Java helpers
     * like {@link #isHidCapableDeviceType(int)} can be loaded on host JVMs without Android stubs.
     */
    private static final class HidBridgeFactory {
        static void closeProxy(BluetoothAdapter adapter, BluetoothProfile proxy) {
            if (adapter == null || proxy == null) return;
            try {
                adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy);
            } catch (Exception ignored) {}
        }

        static void closeHidProxy(BluetoothAdapter adapter, BluetoothHidDevice proxy) {
            closeProxy(adapter, proxy);
        }

        static BluetoothProfile.ServiceListener createProfileListener(
                final CameraShutterEngine owner, final int myGen) {
            return new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.HID_DEVICE) {
                        owner.onProfileServiceConnected(myGen, proxy);
                    }
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    if (profile == BluetoothProfile.HID_DEVICE) {
                        owner.onProfileServiceDisconnected(myGen);
                    }
                }
            };
        }

        static BluetoothHidDevice.Callback createHidCallback(
                final CameraShutterEngine owner, final int myGen) {
            return new BluetoothHidDevice.Callback() {
                @Override
                public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean registered) {
                    owner.onHidAppStatusChanged(myGen, pluggedDevice, registered);
                }

                @Override
                public void onConnectionStateChanged(BluetoothDevice device, int state) {
                    owner.onHidConnectionStateChanged(myGen, device, state);
                }

                @Override
                public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
                    owner.onHidGetReport(myGen, device, type, id, bufferSize);
                }

                @Override
                public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
                    owner.onHidSetReport(myGen, device, type, id, data);
                }

                @Override
                public void onSetProtocol(BluetoothDevice device, byte protocol) {
                    owner.onHidSetProtocol(myGen, device, protocol);
                }

                @Override
                public void onVirtualCableUnplug(BluetoothDevice device) {
                    owner.onHidVirtualCableUnplug(myGen, device);
                }
            };
        }
    }

    private void markConnected(BluetoothDevice device) {
        hostConnected = true;
        hostConnecting = false;
        awaitingDisconnectForSwitch = false;
        connectedHost = device;
        pendingConnectTarget = null;
        cancelConnectTimeout();
        connectedHostName = safeDeviceName(device);
        if (device != null && device.getAddress() != null
                && isHidCapableDeviceType(safeDeviceType(device))) {
            lastHostAddress = device.getAddress();
            prefs.edit().putString(KEY_LAST_HOST, lastHostAddress).apply();
        }
        statusText = "Ready · " + connectedHostName;
        notifyListeners();
    }

    private void scheduleProxyWatchdog(final int myGen) {
        cancelProxyWatchdog();
        proxyWatchdogTask = () -> {
            proxyWatchdogTask = null;
            if (myGen != sessionGen || !started) return;
            if (proxyRequested && hidDevice == null) {
                proxyRequested = false;
                statusText = "HID service timed out — retry";
                notifyListeners();
            }
        };
        mainHandler.postDelayed(proxyWatchdogTask, PROXY_WATCHDOG_MS);
    }

    private void cancelProxyWatchdog() {
        if (proxyWatchdogTask != null) {
            mainHandler.removeCallbacks(proxyWatchdogTask);
            proxyWatchdogTask = null;
        }
    }

    private void cancelRegisterRetry() {
        if (registerRetryTask != null) {
            mainHandler.removeCallbacks(registerRetryTask);
            registerRetryTask = null;
        }
    }

    private void scheduleConnectTimeout(final BluetoothDevice target, final int myGen) {
        cancelConnectTimeout();
        connectTimeoutTask = () -> {
            connectTimeoutTask = null;
            if (myGen != sessionGen || !started) return;
            if (hostConnecting && !hostConnected) {
                BluetoothHidDevice proxy = hidDevice;
                if (proxy != null && target != null && hasBluetoothPermission()) {
                    try {
                        proxy.disconnect(target);
                    } catch (Exception ignored) {}
                }
                pendingConnectTarget = null;
                awaitingDisconnectForSwitch = false;
                hostConnecting = false;
                connectedHostName = "";
                statusText = "Connect timed out · Tap watch in iPhone BT";
                notifyListeners();
            }
        };
        mainHandler.postDelayed(connectTimeoutTask, CONNECT_TIMEOUT_MS);
    }

    private void cancelConnectTimeout() {
        if (connectTimeoutTask != null) {
            mainHandler.removeCallbacks(connectTimeoutTask);
            connectTimeoutTask = null;
        }
    }

    private void closeProxyQuietly(BluetoothProfile proxy) {
        HidBridgeFactory.closeProxy(btAdapter, proxy);
    }

    // ------------------------------------------------------------------ Bonded Host Management

    /**
     * Returns bonded Bluetooth devices sorted so the active HID host, previously used HID host,
     * and Classic/Dual Apple / phone / computer hosts appear ahead of BLE-only bonds.
     */
    public List<BluetoothDevice> getBondedHosts() {
        List<BluetoothDevice> result = new ArrayList<>();
        if (btAdapter == null || !hasBluetoothPermission()) return result;
        try {
            Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
            if (bonded != null) {
                result.addAll(bonded);
            }
        } catch (Exception ignored) {
            return result;
        }

        final String activeAddr = getConnectedHostAddress();
        final String savedAddr = lastHostAddress != null ? lastHostAddress : "";

        Collections.sort(result, new Comparator<BluetoothDevice>() {
            @Override
            public int compare(BluetoothDevice a, BluetoothDevice b) {
                int sa = hostPriorityScore(a, activeAddr, savedAddr);
                int sb = hostPriorityScore(b, activeAddr, savedAddr);
                if (sa != sb) return Integer.compare(sb, sa);
                return safeDeviceName(a).compareToIgnoreCase(safeDeviceName(b));
            }
        });
        return result;
    }

    private int hostPriorityScore(BluetoothDevice d, String activeAddr, String savedAddr) {
        if (d == null) return -200;
        String addr = d.getAddress() != null ? d.getAddress() : "";
        if (!activeAddr.isEmpty() && activeAddr.equals(addr)) return 120;

        boolean hidCapable = isHidCapableDeviceType(safeDeviceType(d));
        if (!hidCapable) {
            return -100;
        }
        if (!savedAddr.isEmpty() && savedAddr.equals(addr)) return 90;

        String lower = safeDeviceName(d).toLowerCase(Locale.US);
        int score = 0;
        if (lower.contains("iphone")) score += 60;
        else if (lower.contains("ipad") || lower.contains("mac")) score += 50;

        BluetoothClass bc = d.getBluetoothClass();
        if (bc != null) {
            int major = bc.getMajorDeviceClass();
            if (major == BluetoothClass.Device.Major.PHONE) score += 30;
            else if (major == BluetoothClass.Device.Major.COMPUTER) score += 25;
            else if (major == BluetoothClass.Device.Major.AUDIO_VIDEO) score -= 40;
        }
        return score;
    }

    public boolean connectToHost(BluetoothDevice dev) {
        if (dev == null) return false;
        if (!hasBluetoothPermission()) {
            statusText = "Bluetooth permission required";
            notifyListeners();
            return false;
        }

        if (!isHidCapableDeviceType(safeDeviceType(dev))) {
            pendingConnectTarget = null;
            awaitingDisconnectForSwitch = false;
            hostConnecting = false;
            cancelConnectTimeout();
            statusText = STATUS_BLE_ONLY_REFUSED;
            notifyListeners();
            return false;
        }

        // Already connected to the exact same host
        if (hostConnected && connectedHost != null && sameAddress(connectedHost, dev)) {
            pendingConnectTarget = null;
            awaitingDisconnectForSwitch = false;
            hostConnecting = false;
            cancelConnectTimeout();
            return true;
        }

        if (hidDevice == null || !hidRegistered) {
            pendingConnectTarget = dev;
            awaitingDisconnectForSwitch = false;
            statusText = "Starting HID for " + safeDeviceName(dev) + "…";
            notifyListeners();
            start();
            return true;
        }

        final int myGen = sessionGen;

        // Switching away from a different currently connected host: disconnect first,
        // then connect to pendingConnectTarget inside STATE_DISCONNECTED.
        if (connectedHost != null && !sameAddress(connectedHost, dev)) {
            cancelPendingSequencesSilent();
            cancelPendingReleases();
            pendingConnectTarget = dev;
            awaitingDisconnectForSwitch = true;
            hostConnecting = true;
            connectedHostName = safeDeviceName(dev);
            statusText = "Switching to " + connectedHostName + "…";
            scheduleConnectTimeout(dev, myGen);
            notifyListeners();
            try {
                boolean discOk = hidDevice.disconnect(connectedHost);
                if (!discOk) {
                    awaitingDisconnectForSwitch = false;
                    hostConnected = false;
                    connectedHost = null;
                    return initiateDirectConnect(dev, myGen);
                }
                return true;
            } catch (Exception e) {
                pendingConnectTarget = null;
                awaitingDisconnectForSwitch = false;
                hostConnecting = false;
                cancelConnectTimeout();
                statusText = "Host switch failed";
                notifyListeners();
                return false;
            }
        }

        return initiateDirectConnect(dev, myGen);
    }

    private boolean initiateDirectConnect(BluetoothDevice dev, int myGen) {
        BluetoothHidDevice proxy = hidDevice;
        if (proxy == null || !hidRegistered || dev == null) {
            pendingConnectTarget = null;
            awaitingDisconnectForSwitch = false;
            hostConnecting = false;
            cancelConnectTimeout();
            return false;
        }
        try {
            pendingConnectTarget = dev;
            awaitingDisconnectForSwitch = false;
            hostConnecting = true;
            connectedHostName = safeDeviceName(dev);
            statusText = "Connecting to " + connectedHostName + "…";
            scheduleConnectTimeout(dev, myGen);
            notifyListeners();
            boolean ok = proxy.connect(dev);
            if (!ok) {
                pendingConnectTarget = null;
                hostConnecting = false;
                connectedHostName = "";
                cancelConnectTimeout();
                statusText = "Tap Bluetooth on " + safeDeviceName(dev);
                notifyListeners();
            }
            return ok;
        } catch (Exception e) {
            pendingConnectTarget = null;
            hostConnecting = false;
            connectedHostName = "";
            cancelConnectTimeout();
            statusText = "Connect failed";
            notifyListeners();
            return false;
        }
    }

    public void disconnectHost() {
        runOnMain(() -> {
            pendingConnectTarget = null;
            awaitingDisconnectForSwitch = false;
            cancelConnectTimeout();
            cancelPendingSequencesSilent();
            cancelPendingReleases();

            BluetoothHidDevice proxy = hidDevice;
            if (proxy != null && hasBluetoothPermission()) {
                try {
                    if (connectedHost != null) {
                        proxy.disconnect(connectedHost);
                    }
                    List<BluetoothDevice> list = proxy.getConnectedDevices();
                    if (list != null) {
                        for (BluetoothDevice d : list) {
                            proxy.disconnect(d);
                        }
                    }
                } catch (Exception ignored) {}
            }

            hostConnected = false;
            hostConnecting = false;
            connectedHost = null;
            connectedHostName = "";
            statusText = hidRegistered ? "Disconnected · HID Ready" : "HID Standby";
            notifyListeners();
        });
    }

    /** Reconnects to the saved Classic/Dual HID host, starting the HID profile if needed. */
    public boolean reconnectPreferredHost() {
        if (!hasBluetoothPermission()) {
            statusText = "Bluetooth permission required";
            notifyListeners();
            return false;
        }
        if (!hidRegistered || hidDevice == null) {
            start();
            return lastHostAddress != null && !lastHostAddress.isEmpty();
        }
        BluetoothDevice candidate = findBestAutoConnectHost(null);
        if (candidate != null) {
            return connectToHost(candidate);
        }
        statusText = "Tap Pair iPhone (Discoverable) or pick host";
        notifyListeners();
        return false;
    }

    private void attemptAutoConnect(BluetoothDevice pluggedDevice) {
        BluetoothDevice target = findBestAutoConnectHost(pluggedDevice);
        if (target != null) {
            connectToHost(target);
        }
    }

    /**
     * Resolves an auto-connect host strictly from an explicit pending target, a Classic/Dual
     * plugged device, or the previously HID-connected Classic/Dual {@link #lastHostAddress}.
     * Never falls back to BLE-only ANCS bonds or arbitrary bonded devices.
     */
    private BluetoothDevice findBestAutoConnectHost(BluetoothDevice pluggedDevice) {
        if (pendingConnectTarget != null
                && isHidCapableDeviceType(safeDeviceType(pendingConnectTarget))) {
            return pendingConnectTarget;
        }
        if (pluggedDevice != null
                && isHidCapableDeviceType(safeDeviceType(pluggedDevice))) {
            return pluggedDevice;
        }

        if (lastHostAddress == null || lastHostAddress.isEmpty()) {
            return null;
        }

        List<BluetoothDevice> bonded = getBondedHosts();
        for (BluetoothDevice d : bonded) {
            if (lastHostAddress.equals(d.getAddress())
                    && isHidCapableDeviceType(safeDeviceType(d))) {
                return d;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ Camera Shutter Actions

    /**
     * Immediately sends a Consumer Control {@code Volume Up} press (80ms) followed by release,
     * plays a crisp shutter haptic, and increments {@link #shotsTaken}.
     *
     * @return {@code true} if the HID press report was accepted by the host link.
     */
    public boolean snapNow() {
        if (!ensureConnectedForAction()) return false;
        boolean ok = sendConsumerTap(HidDescriptor.CONSUMER_VOLUME_UP);
        if (ok) {
            shotsTaken++;
            hapticShutter();
            if (!burstInProgress) {
                statusText = "Snap #" + shotsTaken + " · " + connectedHostName;
            }
            notifyListeners();
        } else {
            hapticError();
            statusText = "Shutter send failed";
            notifyListeners();
        }
        return ok;
    }

    /**
     * Runs an optional countdown timer ({@code 0s, 3s, 5s, 10s}) driven by a monotonic
     * {@link SystemClock#elapsedRealtime()} deadline and bounded partial wake lock, with 1-second
     * UI updates and haptic ticks on the final 3 seconds, then fires {@code burstCount}
     * ({@code 1, 3, 5}) shutter triggers spaced 550ms apart.
     */
    public void triggerWithTimer(int delaySec, int burstCount) {
        runOnMain(() -> {
            cancelPendingSequencesSilent();
            if (!ensureConnectedForAction()) return;

            final int delay = HidDescriptor.clampDelaySec(delaySec);
            final int burst = HidDescriptor.clampBurstCount(burstCount);

            if (delay == 0) {
                startBurstSequence(burst);
                return;
            }

            acquireSequenceWakeLock();
            final long deadlineMs = SystemClock.elapsedRealtime() + (delay * 1000L);
            countdownRemainingSec = delay;
            statusText = "Timer " + delay + "s… (tap to cancel)";
            if (HidDescriptor.isCountdownHapticTick(delay)) {
                hapticTick();
            }
            notifyListeners();

            countdownTask = new Runnable() {
                @Override
                public void run() {
                    if (countdownTask != this) return;
                    if (!hostConnected) {
                        cancelPendingSequencesSilent();
                        statusText = "Host disconnected";
                        notifyListeners();
                        return;
                    }
                    long remainingMs = deadlineMs - SystemClock.elapsedRealtime();
                    if (remainingMs <= 0L) {
                        countdownRemainingSec = 0;
                        countdownTask = null;
                        notifyListeners();
                        startBurstSequence(burst);
                        return;
                    }
                    int sec = (int) ((remainingMs + 999L) / 1000L);
                    if (sec != countdownRemainingSec) {
                        countdownRemainingSec = sec;
                        statusText = "Timer " + sec + "s… (tap to cancel)";
                        if (HidDescriptor.isCountdownHapticTick(sec)) {
                            hapticTick();
                        }
                        notifyListeners();
                    }
                    long nextDelayMs = remainingMs - ((sec - 1L) * 1000L);
                    if (nextDelayMs < 50L) nextDelayMs = Math.min(remainingMs, 50L);
                    if (nextDelayMs > 1000L) nextDelayMs = 1000L;
                    mainHandler.postDelayed(this, nextDelayMs);
                }
            };
            mainHandler.postDelayed(countdownTask, 1000L);
        });
    }

    /** Cancels any active countdown timer or in-flight burst sequence. */
    public void cancelCountdown() {
        runOnMain(() -> {
            boolean hadActive = isCountdownOrBurstActive();
            cancelPendingSequencesSilent();
            if (hadActive) {
                hapticTick();
                statusText = hostConnected
                        ? ("Cancelled · " + connectedHostName)
                        : "Timer cancelled";
                notifyListeners();
            }
        });
    }

    private void startBurstSequence(final int burstCount) {
        if (burstCount <= 1) {
            try {
                snapNow();
            } finally {
                releaseSequenceWakeLock();
            }
            return;
        }

        if (sequenceWakeLock == null) {
            acquireSequenceWakeLock();
        }

        burstInProgress = true;
        if (!snapNow()) {
            burstInProgress = false;
            releaseSequenceWakeLock();
            notifyListeners();
            return;
        }

        statusText = "Burst 1/" + burstCount + "…";
        notifyListeners();

        final int[] fired = { 1 };
        final long burstStartMs = SystemClock.elapsedRealtime();
        burstTask = new Runnable() {
            @Override
            public void run() {
                if (burstTask != this) return;
                if (!hostConnected) {
                    burstInProgress = false;
                    burstTask = null;
                    releaseSequenceWakeLock();
                    statusText = "Burst stopped · Disconnected";
                    notifyListeners();
                    return;
                }
                fired[0]++;
                boolean ok = snapNow();
                if (!ok || fired[0] >= burstCount) {
                    burstInProgress = false;
                    burstTask = null;
                    releaseSequenceWakeLock();
                    statusText = ok
                            ? ("Burst " + fired[0] + "x done · " + connectedHostName)
                            : "Burst interrupted";
                    notifyListeners();
                } else {
                    statusText = "Burst " + fired[0] + "/" + burstCount + "…";
                    notifyListeners();
                    long nextTargetMs = burstStartMs + (fired[0] * HidDescriptor.BURST_INTERVAL_MS);
                    long delayMs = Math.max(50L, nextTargetMs - SystemClock.elapsedRealtime());
                    mainHandler.postDelayed(this, delayMs);
                }
            }
        };
        mainHandler.postDelayed(burstTask, HidDescriptor.BURST_INTERVAL_MS);
    }

    private void cancelPendingSequencesSilent() {
        if (countdownTask != null) {
            mainHandler.removeCallbacks(countdownTask);
            countdownTask = null;
        }
        if (burstTask != null) {
            mainHandler.removeCallbacks(burstTask);
            burstTask = null;
        }
        countdownRemainingSec = 0;
        burstInProgress = false;
        releaseSequenceWakeLock();
    }

    private void acquireSequenceWakeLock() {
        releaseSequenceWakeLock();
        try {
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "iwearlink:shutter_timer");
                wl.setReferenceCounted(false);
                wl.acquire(MAX_WAKE_LOCK_MS);
                sequenceWakeLock = wl;
            }
        } catch (SecurityException ignored) {
            sequenceWakeLock = null;
        } catch (Exception ignored) {
            sequenceWakeLock = null;
        }
    }

    private void releaseSequenceWakeLock() {
        PowerManager.WakeLock wl = sequenceWakeLock;
        sequenceWakeLock = null;
        if (wl != null) {
            try {
                if (wl.isHeld()) {
                    wl.release();
                }
            } catch (Exception ignored) {}
        }
    }

    // ------------------------------------------------------------------ Presentation Clicker Actions

    /** Sends Keyboard Right Arrow ({@link HidDescriptor#KEY_RIGHT}) for Next Slide. */
    public boolean sendSlideNext() {
        return sendSlideKey(HidDescriptor.KEY_RIGHT, "Next slide ▶");
    }

    /** Sends Keyboard Left Arrow ({@link HidDescriptor#KEY_LEFT}) for Previous Slide. */
    public boolean sendSlidePrev() {
        return sendSlideKey(HidDescriptor.KEY_LEFT, "◀ Prev slide");
    }

    /** Sends Keyboard 'B' ({@link HidDescriptor#KEY_B}) to toggle black screen in Keynote/PowerPoint. */
    public boolean sendSlideBlackout() {
        return sendSlideKey(HidDescriptor.KEY_B, "Black screen toggled");
    }

    private boolean sendSlideKey(byte keyCode, String successStatus) {
        if (!ensureConnectedForAction()) return false;
        boolean ok = sendKeyboardTap(HidDescriptor.MOD_NONE, keyCode);
        if (ok) {
            hapticTick();
            statusText = successStatus;
            notifyListeners();
        } else {
            hapticError();
            statusText = "Slide key failed";
            notifyListeners();
        }
        return ok;
    }

    // ------------------------------------------------------------------ Low-Level HID Reports

    private boolean ensureConnectedForAction() {
        if (!hasBluetoothPermission()) {
            statusText = "Bluetooth permission required";
            notifyListeners();
            return false;
        }
        if (hidDevice == null || !hidRegistered) {
            start();
            hapticError();
            statusText = "Starting HID — connect iPhone";
            notifyListeners();
            return false;
        }
        if (!hostConnected || connectedHost == null) {
            hapticError();
            statusText = "Connect to iPhone Bluetooth first";
            notifyListeners();
            return false;
        }
        return true;
    }

    private boolean sendConsumerTap(final int mask) {
        final BluetoothHidDevice proxy = hidDevice;
        final BluetoothDevice target = connectedHost;
        if (proxy == null || target == null || !hostConnected) return false;
        final int myGen = sessionGen;

        if (pendingConsumerPress != null) {
            mainHandler.removeCallbacks(pendingConsumerPress);
            pendingConsumerPress = null;
        }

        // Prevent iOS from coalescing back-to-back release+press in the same L2CAP interval
        if (pendingConsumerRelease != null) {
            mainHandler.removeCallbacks(pendingConsumerRelease);
            pendingConsumerRelease = null;
            try {
                proxy.sendReport(target, HidDescriptor.REPORT_ID_CONSUMER, HidDescriptor.consumerRelease());
            } catch (Exception ignored) {}

            final Runnable delayedPress = new Runnable() {
                @Override
                public void run() {
                    if (pendingConsumerPress == this) {
                        pendingConsumerPress = null;
                    }
                    if (myGen != sessionGen || !started) return;
                    BluetoothHidDevice p = hidDevice;
                    if (p != null && hidRegistered && hostConnected && connectedHost != null
                            && sameAddress(connectedHost, target)) {
                        dispatchConsumerPressNow(p, target, mask, myGen);
                    }
                }
            };
            pendingConsumerPress = delayedPress;
            mainHandler.postDelayed(delayedPress, RAPID_TAP_GAP_MS);
            return true;
        }

        return dispatchConsumerPressNow(proxy, target, mask, myGen);
    }

    private boolean dispatchConsumerPressNow(final BluetoothHidDevice proxy,
                                             final BluetoothDevice target,
                                             final int mask,
                                             final int myGen) {
        boolean ok;
        try {
            ok = proxy.sendReport(target, HidDescriptor.REPORT_ID_CONSUMER, HidDescriptor.consumerPress(mask));
        } catch (Exception e) {
            return false;
        }

        if (ok) {
            final Runnable release = new Runnable() {
                @Override
                public void run() {
                    if (pendingConsumerRelease == this) {
                        pendingConsumerRelease = null;
                    }
                    if (myGen != sessionGen || !started) return;
                    BluetoothHidDevice p = hidDevice;
                    if (p != null && hidRegistered && hostConnected && connectedHost != null
                            && target.getAddress() != null
                            && connectedHost.getAddress() != null
                            && connectedHost.getAddress().equals(target.getAddress())) {
                        try {
                            p.sendReport(target, HidDescriptor.REPORT_ID_CONSUMER, HidDescriptor.consumerRelease());
                        } catch (Exception ignored) {}
                    }
                }
            };
            pendingConsumerRelease = release;
            mainHandler.postDelayed(release, HidDescriptor.KEY_HOLD_MS);
        }
        return ok;
    }

    private boolean sendKeyboardTap(final byte modifier, final byte keyCode) {
        final BluetoothHidDevice proxy = hidDevice;
        final BluetoothDevice target = connectedHost;
        if (proxy == null || target == null || !hostConnected) return false;
        final int myGen = sessionGen;

        if (pendingKeyboardPress != null) {
            mainHandler.removeCallbacks(pendingKeyboardPress);
            pendingKeyboardPress = null;
        }

        // Prevent iOS from coalescing back-to-back release+press in the same L2CAP interval
        if (pendingKeyboardRelease != null) {
            mainHandler.removeCallbacks(pendingKeyboardRelease);
            pendingKeyboardRelease = null;
            try {
                proxy.sendReport(target, HidDescriptor.REPORT_ID_KEYBOARD, HidDescriptor.keyboardRelease());
            } catch (Exception ignored) {}

            final Runnable delayedPress = new Runnable() {
                @Override
                public void run() {
                    if (pendingKeyboardPress == this) {
                        pendingKeyboardPress = null;
                    }
                    if (myGen != sessionGen || !started) return;
                    BluetoothHidDevice p = hidDevice;
                    if (p != null && hidRegistered && hostConnected && connectedHost != null
                            && sameAddress(connectedHost, target)) {
                        dispatchKeyboardPressNow(p, target, modifier, keyCode, myGen);
                    }
                }
            };
            pendingKeyboardPress = delayedPress;
            mainHandler.postDelayed(delayedPress, RAPID_TAP_GAP_MS);
            return true;
        }

        return dispatchKeyboardPressNow(proxy, target, modifier, keyCode, myGen);
    }

    private boolean dispatchKeyboardPressNow(final BluetoothHidDevice proxy,
                                             final BluetoothDevice target,
                                             final byte modifier,
                                             final byte keyCode,
                                             final int myGen) {
        boolean ok;
        try {
            ok = proxy.sendReport(target, HidDescriptor.REPORT_ID_KEYBOARD,
                    HidDescriptor.keyboardPress(modifier, keyCode));
        } catch (Exception e) {
            return false;
        }

        if (ok) {
            final Runnable release = new Runnable() {
                @Override
                public void run() {
                    if (pendingKeyboardRelease == this) {
                        pendingKeyboardRelease = null;
                    }
                    if (myGen != sessionGen || !started) return;
                    BluetoothHidDevice p = hidDevice;
                    if (p != null && hidRegistered && hostConnected && connectedHost != null
                            && target.getAddress() != null
                            && connectedHost.getAddress() != null
                            && connectedHost.getAddress().equals(target.getAddress())) {
                        try {
                            p.sendReport(target, HidDescriptor.REPORT_ID_KEYBOARD, HidDescriptor.keyboardRelease());
                        } catch (Exception ignored) {}
                    }
                }
            };
            pendingKeyboardRelease = release;
            mainHandler.postDelayed(release, HidDescriptor.KEY_HOLD_MS);
        }
        return ok;
    }

    private void cancelPendingReleases() {
        if (pendingConsumerPress != null) {
            mainHandler.removeCallbacks(pendingConsumerPress);
            pendingConsumerPress = null;
        }
        if (pendingConsumerRelease != null) {
            mainHandler.removeCallbacks(pendingConsumerRelease);
            pendingConsumerRelease = null;
        }
        if (pendingKeyboardPress != null) {
            mainHandler.removeCallbacks(pendingKeyboardPress);
            pendingKeyboardPress = null;
        }
        if (pendingKeyboardRelease != null) {
            mainHandler.removeCallbacks(pendingKeyboardRelease);
            pendingKeyboardRelease = null;
        }
    }

    // ------------------------------------------------------------------ Watch Haptics & Helpers

    private void hapticShutter() {
        if (vibrator == null) return;
        try {
            vibrator.vibrate(VibrationEffect.createOneShot(45, 220));
        } catch (Exception ignored) {}
    }

    private void hapticTick() {
        if (vibrator == null) return;
        try {
            vibrator.vibrate(VibrationEffect.createOneShot(22, 145));
        } catch (Exception ignored) {}
    }

    private void hapticError() {
        if (vibrator == null) return;
        try {
            vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 24, 45, 24}, -1));
        } catch (Exception ignored) {}
    }

    private static boolean sameAddress(BluetoothDevice a, BluetoothDevice b) {
        if (a == null || b == null) return false;
        String addrA = a.getAddress();
        String addrB = b.getAddress();
        return addrA != null && addrA.equals(addrB);
    }

    public static int safeDeviceType(BluetoothDevice dev) {
        if (dev == null) return BluetoothDevice.DEVICE_TYPE_UNKNOWN;
        try {
            return dev.getType();
        } catch (SecurityException ignored) {
            return BluetoothDevice.DEVICE_TYPE_UNKNOWN;
        }
    }

    public static String safeDeviceName(BluetoothDevice dev) {
        if (dev == null) return "iPhone";
        try {
            String n = dev.getName();
            if (n != null && !n.trim().isEmpty()) return n.trim();
        } catch (SecurityException ignored) {}
        String addr = dev.getAddress();
        return addr != null ? addr : "Bluetooth Host";
    }
}
