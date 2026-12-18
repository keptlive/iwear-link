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

    public interface Listener {
        void onShutterStateChanged();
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

    // Bluetooth HID handles & internal state
    private BluetoothAdapter btAdapter;
    private BluetoothHidDevice hidDevice;
    private BluetoothDevice connectedHost;
    private BluetoothDevice pendingConnectTarget;
    private String lastHostAddress = "";
    private boolean started = false;
    private boolean proxyRequested = false;

    // Active timer / burst / release callbacks
    private Runnable countdownTask;
    private Runnable burstTask;
    private Runnable pendingConsumerRelease;
    private Runnable pendingKeyboardRelease;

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
        for (Listener l : listeners) {
            try {
                l.onShutterStateChanged();
            } catch (Exception ignored) {}
        }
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

        started = true;

        if (hidDevice != null) {
            if (!hidRegistered) {
                registerHidApp();
            } else if (!hostConnected && !hostConnecting) {
                attemptAutoConnect(null);
            }
            return;
        }

        if (proxyRequested) {
            return;
        }

        statusText = "Starting Bluetooth HID…";
        notifyListeners();

        try {
            boolean ok = btAdapter.getProfileProxy(appCtx, profileListener, BluetoothProfile.HID_DEVICE);
            if (ok) {
                proxyRequested = true;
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
        started = false;
        proxyRequested = false;
        pendingConnectTarget = null;
        cancelPendingSequencesSilent();
        cancelPendingReleases();

        BluetoothHidDevice proxy = hidDevice;
        hidDevice = null;

        if (proxy != null) {
            try {
                if (connectedHost != null) {
                    proxy.disconnect(connectedHost);
                }
            } catch (Exception ignored) {}
            try {
                proxy.unregisterApp();
            } catch (Exception ignored) {}
            try {
                if (btAdapter != null) {
                    btAdapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy);
                }
            } catch (Exception ignored) {}
        }

        hidRegistered = false;
        hostConnected = false;
        hostConnecting = false;
        connectedHost = null;
        connectedHostName = "";
        statusText = "HID Standby";
        notifyListeners();
    }

    private void registerHidApp() {
        BluetoothHidDevice proxy = hidDevice;
        if (proxy == null || !hasBluetoothPermission()) return;

        BluetoothHidDeviceAppSdpSettings sdp = new BluetoothHidDeviceAppSdpSettings(
                "iWear Shutter",
                "Wear OS Camera & Slide Remote",
                "iWear Link",
                BluetoothHidDevice.SUBCLASS1_COMBO,
                HidDescriptor.REPORT_DESCRIPTOR
        );

        try {
            boolean ok = proxy.registerApp(sdp, null, null, mainHandler::post, hidCallback);
            if (!ok) {
                statusText = "HID slot busy — retry";
                notifyListeners();
            }
        } catch (Exception e) {
            statusText = "HID register failed";
            notifyListeners();
        }
    }

    private final BluetoothProfile.ServiceListener profileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile != BluetoothProfile.HID_DEVICE) return;
            proxyRequested = false;
            if (!started) {
                try {
                    if (btAdapter != null) {
                        btAdapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy);
                    }
                } catch (Exception ignored) {}
                return;
            }
            hidDevice = (BluetoothHidDevice) proxy;
            registerHidApp();
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile != BluetoothProfile.HID_DEVICE) return;
            proxyRequested = false;
            hidDevice = null;
            hidRegistered = false;
            hostConnected = false;
            hostConnecting = false;
            connectedHost = null;
            connectedHostName = "";
            cancelPendingSequencesSilent();
            statusText = "HID service disconnected";
            notifyListeners();
        }
    };

    private final BluetoothHidDevice.Callback hidCallback = new BluetoothHidDevice.Callback() {
        @Override
        public void onAppStatusChanged(BluetoothDevice pluggedDevice, boolean registered) {
            hidRegistered = registered;
            if (!registered) {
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
                        markConnected(dev);
                        return;
                    }
                } catch (Exception ignored) {}
            }

            statusText = "HID Ready · Connect iPhone";
            notifyListeners();
            attemptAutoConnect(pluggedDevice);
        }

        @Override
        public void onConnectionStateChanged(BluetoothDevice device, int state) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                markConnected(device);
            } else if (state == BluetoothProfile.STATE_CONNECTING) {
                hostConnected = false;
                hostConnecting = true;
                connectedHostName = safeDeviceName(device);
                statusText = "Connecting to " + connectedHostName + "…";
                notifyListeners();
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                boolean wasTarget = (connectedHost == null || device == null
                        || connectedHost.getAddress().equals(device.getAddress()));
                if (wasTarget) {
                    hostConnected = false;
                    hostConnecting = false;
                    connectedHost = null;
                    connectedHostName = "";
                    cancelPendingSequencesSilent();
                    statusText = hidRegistered
                            ? "Disconnected · Tap host to connect"
                            : "HID Standby";
                    notifyListeners();
                }
            }
        }

        @Override
        public void onGetReport(BluetoothDevice device, byte type, byte id, int bufferSize) {
            BluetoothHidDevice proxy = hidDevice;
            if (proxy == null || device == null) return;
            try {
                if (id == HidDescriptor.REPORT_ID_CONSUMER) {
                    proxy.replyReport(device, type, id, HidDescriptor.consumerRelease());
                } else if (id == HidDescriptor.REPORT_ID_KEYBOARD) {
                    proxy.replyReport(device, type, id, HidDescriptor.keyboardRelease());
                } else {
                    proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID);
                }
            } catch (Exception ignored) {}
        }

        @Override
        public void onSetReport(BluetoothDevice device, byte type, byte id, byte[] data) {
            BluetoothHidDevice proxy = hidDevice;
            if (proxy == null || device == null) return;
            try {
                proxy.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS);
            } catch (Exception ignored) {}
        }

        @Override
        public void onVirtualCableUnplug(BluetoothDevice device) {
            hostConnected = false;
            hostConnecting = false;
            connectedHost = null;
            connectedHostName = "";
            cancelPendingSequencesSilent();
            statusText = "Host unplugged · Reconnect";
            notifyListeners();
        }
    };

    private void markConnected(BluetoothDevice device) {
        hostConnected = true;
        hostConnecting = false;
        connectedHost = device;
        pendingConnectTarget = null;
        connectedHostName = safeDeviceName(device);
        if (device != null && device.getAddress() != null) {
            lastHostAddress = device.getAddress();
            prefs.edit().putString(KEY_LAST_HOST, lastHostAddress).apply();
        }
        statusText = "Ready · " + connectedHostName;
        notifyListeners();
    }

    // ------------------------------------------------------------------ Bonded Host Management

    /**
     * Returns bonded Bluetooth devices sorted so the active HID host, previously used HID host,
     * and Apple / phone / computer hosts appear first.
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
        if (d == null) return -100;
        String addr = d.getAddress() != null ? d.getAddress() : "";
        if (!activeAddr.isEmpty() && activeAddr.equals(addr)) return 100;
        if (!savedAddr.isEmpty() && savedAddr.equals(addr)) return 80;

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

        pendingConnectTarget = dev;
        if (hidDevice == null || !hidRegistered) {
            statusText = "Starting HID for " + safeDeviceName(dev) + "…";
            notifyListeners();
            start();
            return true;
        }

        try {
            if (connectedHost != null && !connectedHost.getAddress().equals(dev.getAddress())) {
                hidDevice.disconnect(connectedHost);
            }
            hostConnecting = true;
            connectedHostName = safeDeviceName(dev);
            statusText = "Connecting to " + connectedHostName + "…";
            notifyListeners();
            boolean ok = hidDevice.connect(dev);
            if (!ok) {
                hostConnecting = false;
                statusText = "Tap Bluetooth on " + connectedHostName;
                notifyListeners();
            }
            return ok;
        } catch (Exception e) {
            hostConnecting = false;
            statusText = "Connect failed";
            notifyListeners();
            return false;
        }
    }

    public void disconnectHost() {
        pendingConnectTarget = null;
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
    }

    /** Reconnects to the last/preferred bonded host, starting the HID profile if needed. */
    public boolean reconnectPreferredHost() {
        if (!hasBluetoothPermission()) {
            statusText = "Bluetooth permission required";
            notifyListeners();
            return false;
        }
        if (!hidRegistered || hidDevice == null) {
            start();
            return true;
        }
        BluetoothDevice candidate = findBestAutoConnectHost(null);
        if (candidate != null) {
            return connectToHost(candidate);
        }
        statusText = "Pair iPhone in Watch Bluetooth";
        notifyListeners();
        return false;
    }

    private void attemptAutoConnect(BluetoothDevice pluggedDevice) {
        BluetoothDevice target = findBestAutoConnectHost(pluggedDevice);
        if (target != null) {
            connectToHost(target);
        }
    }

    private BluetoothDevice findBestAutoConnectHost(BluetoothDevice pluggedDevice) {
        if (pendingConnectTarget != null) return pendingConnectTarget;
        if (pluggedDevice != null) return pluggedDevice;

        List<BluetoothDevice> bonded = getBondedHosts();
        if (bonded.isEmpty()) return null;

        // 1. Last HID host
        if (lastHostAddress != null && !lastHostAddress.isEmpty()) {
            for (BluetoothDevice d : bonded) {
                if (lastHostAddress.equals(d.getAddress())) return d;
            }
        }

        // 2. Previously paired iPhone from iWear Link bridge prefs (if present)
        try {
            SharedPreferences bridgePrefs = appCtx.getSharedPreferences("iwear_link_prefs", Context.MODE_PRIVATE);
            String bridgeAddr = bridgePrefs.getString("paired_addr", "");
            if (bridgeAddr != null && !bridgeAddr.isEmpty()) {
                for (BluetoothDevice d : bonded) {
                    if (bridgeAddr.equals(d.getAddress())) return d;
                }
            }
        } catch (Exception ignored) {}

        // 3. First non-audio bonded device (iPhone / iPad / Mac / Phone / Computer)
        for (BluetoothDevice d : bonded) {
            BluetoothClass bc = d.getBluetoothClass();
            if (bc == null || bc.getMajorDeviceClass() != BluetoothClass.Device.Major.AUDIO_VIDEO) {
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
     * Runs an optional countdown timer ({@code 0s, 3s, 5s, 10s}) with 1-second UI updates and
     * haptic ticks on the final 3 seconds, then fires {@code burstCount} ({@code 1, 3, 5})
     * shutter triggers spaced 550ms apart.
     */
    public void triggerWithTimer(int delaySec, int burstCount) {
        cancelPendingSequencesSilent();
        if (!ensureConnectedForAction()) return;

        final int delay = HidDescriptor.clampDelaySec(delaySec);
        final int burst = HidDescriptor.clampBurstCount(burstCount);

        if (delay == 0) {
            startBurstSequence(burst);
            return;
        }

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
                int next = countdownRemainingSec - 1;
                countdownRemainingSec = Math.max(0, next);
                if (countdownRemainingSec > 0) {
                    statusText = "Timer " + countdownRemainingSec + "s… (tap to cancel)";
                    if (HidDescriptor.isCountdownHapticTick(countdownRemainingSec)) {
                        hapticTick();
                    }
                    notifyListeners();
                    mainHandler.postDelayed(this, 1000L);
                } else {
                    countdownTask = null;
                    notifyListeners();
                    startBurstSequence(burst);
                }
            }
        };
        mainHandler.postDelayed(countdownTask, 1000L);
    }

    /** Cancels any active countdown timer or in-flight burst sequence. */
    public void cancelCountdown() {
        boolean hadActive = (countdownRemainingSec > 0 || burstInProgress
                || countdownTask != null || burstTask != null);
        cancelPendingSequencesSilent();
        if (hadActive) {
            hapticTick();
            statusText = hostConnected
                    ? ("Cancelled · " + connectedHostName)
                    : "Timer cancelled";
            notifyListeners();
        }
    }

    private void startBurstSequence(final int burstCount) {
        if (burstCount <= 1) {
            snapNow();
            return;
        }

        burstInProgress = true;
        if (!snapNow()) {
            burstInProgress = false;
            notifyListeners();
            return;
        }

        statusText = "Burst 1/" + burstCount + "…";
        notifyListeners();

        final int[] fired = { 1 };
        burstTask = new Runnable() {
            @Override
            public void run() {
                if (burstTask != this) return;
                if (!hostConnected) {
                    burstInProgress = false;
                    burstTask = null;
                    statusText = "Burst stopped · Disconnected";
                    notifyListeners();
                    return;
                }
                fired[0]++;
                boolean ok = snapNow();
                if (!ok || fired[0] >= burstCount) {
                    burstInProgress = false;
                    burstTask = null;
                    statusText = ok
                            ? ("Burst " + fired[0] + "x done · " + connectedHostName)
                            : "Burst interrupted";
                    notifyListeners();
                } else {
                    statusText = "Burst " + fired[0] + "/" + burstCount + "…";
                    notifyListeners();
                    mainHandler.postDelayed(this, HidDescriptor.BURST_INTERVAL_MS);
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

    private boolean sendConsumerTap(int mask) {
        final BluetoothHidDevice proxy = hidDevice;
        final BluetoothDevice target = connectedHost;
        if (proxy == null || target == null || !hostConnected) return false;

        if (pendingConsumerRelease != null) {
            mainHandler.removeCallbacks(pendingConsumerRelease);
            pendingConsumerRelease = null;
            try {
                proxy.sendReport(target, HidDescriptor.REPORT_ID_CONSUMER, HidDescriptor.consumerRelease());
            } catch (Exception ignored) {}
        }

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
                    BluetoothHidDevice p = hidDevice;
                    if (p != null && hidRegistered) {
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

    private boolean sendKeyboardTap(byte modifier, byte keyCode) {
        final BluetoothHidDevice proxy = hidDevice;
        final BluetoothDevice target = connectedHost;
        if (proxy == null || target == null || !hostConnected) return false;

        if (pendingKeyboardRelease != null) {
            mainHandler.removeCallbacks(pendingKeyboardRelease);
            pendingKeyboardRelease = null;
            try {
                proxy.sendReport(target, HidDescriptor.REPORT_ID_KEYBOARD, HidDescriptor.keyboardRelease());
            } catch (Exception ignored) {}
        }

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
                    BluetoothHidDevice p = hidDevice;
                    if (p != null && hidRegistered) {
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
        if (pendingConsumerRelease != null) {
            mainHandler.removeCallbacks(pendingConsumerRelease);
            pendingConsumerRelease = null;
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
