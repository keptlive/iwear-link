package com.iwearlink.watch;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.os.Build;
import android.os.IBinder;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.Log;

/**
 * Persistent foreground service that keeps the BLE connection to the bonded iPhone alive while
 * the watch screen sleeps, mirrors iOS ANCS alerts into Wear OS notifications, buzzes the wrist,
 * and launches IncomingCallActivity for full-screen call accept/decline.
 */
public final class AncsBridgeService extends Service implements IosBridgeEngine.Listener {

    private static final String TAG = "iWearLink.Service";

    public static final String CH_SERVICE = "iwear_service";
    public static final String CH_ALERTS  = "iwear_alerts";
    public static final String CH_CALLS   = "iwear_calls";

    public static final String ACTION_START      = "com.iwearlink.watch.START";
    public static final String ACTION_PAIR       = "com.iwearlink.watch.PAIR";
    public static final String ACTION_STOP       = "com.iwearlink.watch.STOP";
    public static final String ACTION_DISMISS    = "com.iwearlink.watch.DISMISS";
    public static final String ACTION_ANSWER     = "com.iwearlink.watch.ANSWER";
    public static final String ACTION_DECLINE    = "com.iwearlink.watch.DECLINE";
    public static final String EXTRA_UID         = "uid";

    private static final int SERVICE_NOTIF_ID = 1001;
    private static final int ALERT_ID_BASE    = 2000;

    private IosBridgeEngine engine;
    private NotificationManager nm;
    private Vibrator vibrator;
    private volatile boolean stopping = false;
    private volatile boolean foregroundStarted = false;
    private volatile long activeCallUid = -1L;

    /**
     * Checks whether the required Bluetooth permission for FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
     * is currently granted (always true on API 30; requires BLUETOOTH_CONNECT on API 31+).
     */
    public static boolean hasConnectedDevicePermission(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT < 31) return true;
        return ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static void start(Context ctx, boolean pairMode) {
        if (ctx == null || !hasConnectedDevicePermission(ctx)) return;
        Intent i = new Intent(ctx, AncsBridgeService.class);
        i.setAction(pairMode ? ACTION_PAIR : ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "Unable to start foreground service: " + e.getMessage());
        }
    }

    public static void stop(Context ctx) {
        if (ctx == null) return;
        cancelVibration(ctx);
        IosBridgeEngine eng = IosBridgeEngine.peekInstance();
        if (eng != null) eng.stopBridge();
        try {
            ctx.stopService(new Intent(ctx, AncsBridgeService.class));
        } catch (Exception ignored) {}
    }

    public static void cancelWearNotification(Context ctx, long uid) {
        if (ctx == null || uid < 0) return;
        try {
            NotificationManager mgr = (NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
            if (mgr != null) mgr.cancel(notifIdFor(uid));
        } catch (Exception ignored) {}
    }

    public static void cancelVibration(Context ctx) {
        if (ctx == null) return;
        try {
            Vibrator v = resolveVibrator(ctx);
            if (v != null) v.cancel();
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private static Vibrator resolveVibrator(Context ctx) {
        if (ctx == null) return null;
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            return (vm != null) ? vm.getDefaultVibrator() : null;
        }
        return (Vibrator) ctx.getSystemService(VIBRATOR_SERVICE);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        stopping = false;
        foregroundStarted = false;
        engine = IosBridgeEngine.get(this);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        vibrator = resolveVibrator(this);
        ensureChannels();
        engine.addListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null && (!engine.autoReconnect || !engine.hasPairedIphone())) {
            stopping = true;
            stopSelf();
            return START_NOT_STICKY;
        }

        String action = (intent != null && intent.getAction() != null) ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            stopping = true;
            foregroundStarted = false;
            activeCallUid = -1L;
            cancelVibration(this);
            engine.stopBridge();
            stopForegroundCompat();
            if (nm != null) {
                try { nm.cancel(SERVICE_NOTIF_ID); } catch (Exception ignored) {}
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_DISMISS.equals(action) || ACTION_ANSWER.equals(action) || ACTION_DECLINE.equals(action)) {
            long uid = (intent != null) ? intent.getLongExtra(EXTRA_UID, -1L) : -1L;
            if (uid >= 0) {
                boolean positive = ACTION_ANSWER.equals(action);
                if (positive || ACTION_DECLINE.equals(action)) {
                    if (activeCallUid == uid) activeCallUid = -1L;
                    cancelVibration(this);
                }
                engine.performNotificationAction(uid, positive);
                cancelWearNotification(uid);
            }
            return foregroundStarted ? START_STICKY : START_NOT_STICKY;
        }

        if (!hasConnectedDevicePermission(this)) {
            stopping = true;
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notif = buildOngoingNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(SERVICE_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(SERVICE_NOTIF_ID, notif);
            }
        } catch (SecurityException | IllegalStateException e) {
            Log.w(TAG, "startForeground failed: " + e.getMessage());
            stopping = true;
            foregroundStarted = false;
            stopSelf();
            return START_NOT_STICKY;
        }

        stopping = false;
        foregroundStarted = true;
        engine.startBridge(ACTION_PAIR.equals(action));
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        foregroundStarted = false;
        activeCallUid = -1L;
        cancelVibration(this);
        if (engine != null) engine.removeListener(this);
        stopForegroundCompat();
        if (nm != null) {
            try { nm.cancel(SERVICE_NOTIF_ID); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ Engine callbacks

    @Override
    public void onStateChanged() {
        long callUid = activeCallUid;
        if (callUid >= 0 && (engine.activeIncomingCall == null
                || engine.activeIncomingCall.uid != callUid
                || engine.state != IosBridgeEngine.State.CONNECTED)) {
            activeCallUid = -1L;
            cancelVibration(this);
            cancelWearNotification(callUid);
        }
        if (stopping || !foregroundStarted) return;
        if (nm != null) {
            try { nm.notify(SERVICE_NOTIF_ID, buildOngoingNotification()); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onNotificationAlert(AncsProtocol.NotificationDetail d, BridgeFilter.Decision decision) {
        if (stopping || d == null) return;
        if (decision == BridgeFilter.Decision.MUTED_DROP || decision == BridgeFilter.Decision.SILENT_LOG_ONLY) {
            return;
        }
        if (decision == BridgeFilter.Decision.ALERT_INCOMING_CALL) {
            activeCallUid = d.uid;
            vibrateCall();
            postIncomingCallNotification(d);
            Intent callIntent = new Intent(this, IncomingCallActivity.class);
            callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            callIntent.putExtra(EXTRA_UID, d.uid);
            try { startActivity(callIntent); } catch (Exception ignored) {}
            return;
        }

        vibrateAlert();
        postStandardAlert(d);
    }

    @Override
    public void onNotificationRemoved(long uid) {
        if (uid == activeCallUid) {
            activeCallUid = -1L;
            cancelVibration(this);
        }
        cancelWearNotification(uid);
    }

    // ------------------------------------------------------------------ Wear OS Notifications & Haptics

    private void ensureChannels() {
        if (nm == null || Build.VERSION.SDK_INT < 26) return;
        NotificationChannel svc = new NotificationChannel(
                CH_SERVICE, "iPhone Connection", NotificationManager.IMPORTANCE_MIN);
        svc.setShowBadge(false);
        nm.createNotificationChannel(svc);

        NotificationChannel alerts = new NotificationChannel(
                CH_ALERTS, "iPhone Notifications", NotificationManager.IMPORTANCE_HIGH);
        alerts.enableVibration(false); // we drive crisp custom haptics directly
        nm.createNotificationChannel(alerts);

        NotificationChannel calls = new NotificationChannel(
                CH_CALLS, "Incoming iPhone Calls", NotificationManager.IMPORTANCE_HIGH);
        calls.enableVibration(false);
        calls.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(calls);
    }

    private Notification buildOngoingNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String title = engine.state == IosBridgeEngine.State.CONNECTED
                ? ("iWear Link · " + (engine.pairedName.isEmpty() ? "iPhone" : engine.pairedName)
                + (engine.iphoneBatteryPct >= 0 ? (" " + engine.iphoneBatteryPct + "%") : ""))
                : ("iWear Link · " + engine.state.label);

        return new Notification.Builder(this, CH_SERVICE)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(title)
                .setContentText(engine.statusDetail)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void postStandardAlert(AncsProtocol.NotificationDetail d) {
        if (nm == null) return;
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        open.putExtra(EXTRA_UID, d.uid);
        PendingIntent openPi = PendingIntent.getActivity(
                this, notifIdFor(d.uid), open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder nb = new Notification.Builder(this, CH_ALERTS)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle(d.title.isEmpty() ? d.appName : (d.appName + " · " + d.title))
                .setContentText(d.message.isEmpty() ? d.subtitle : d.message)
                .setStyle(new Notification.BigTextStyle().bigText(
                        d.subtitle.isEmpty() ? d.message : (d.subtitle + "\n" + d.message)))
                .setContentIntent(openPi)
                .setAutoCancel(true);

        if (d.hasNegativeAction()) {
            Intent dismiss = new Intent(this, AncsActionReceiver.class);
            dismiss.setAction(ACTION_DISMISS);
            dismiss.putExtra(EXTRA_UID, d.uid);
            PendingIntent dpi = PendingIntent.getBroadcast(
                    this, notifIdFor(d.uid) + 10000, dismiss,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            String label = d.negativeLabel.isEmpty() ? "Dismiss" : d.negativeLabel;
            Icon actionIcon = Icon.createWithResource(this, R.drawable.ic_notif);
            nb.addAction(new Notification.Action.Builder(actionIcon, label, dpi).build());
        }

        try { nm.notify(notifIdFor(d.uid), nb.build()); } catch (Exception ignored) {}
    }

    private void postIncomingCallNotification(AncsProtocol.NotificationDetail d) {
        if (nm == null) return;
        Intent full = new Intent(this, IncomingCallActivity.class);
        full.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        full.putExtra(EXTRA_UID, d.uid);
        PendingIntent fullPi = PendingIntent.getActivity(
                this, notifIdFor(d.uid), full, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent ans = new Intent(this, AncsActionReceiver.class);
        ans.setAction(ACTION_ANSWER);
        ans.putExtra(EXTRA_UID, d.uid);
        PendingIntent ansPi = PendingIntent.getBroadcast(
                this, notifIdFor(d.uid) + 20000, ans, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent dec = new Intent(this, AncsActionReceiver.class);
        dec.setAction(ACTION_DECLINE);
        dec.putExtra(EXTRA_UID, d.uid);
        PendingIntent decPi = PendingIntent.getBroadcast(
                this, notifIdFor(d.uid) + 30000, dec, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Icon actionIcon = Icon.createWithResource(this, R.drawable.ic_notif);
        Notification.Builder nb = new Notification.Builder(this, CH_CALLS)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("Incoming Call")
                .setContentText(d.title.isEmpty() ? d.appName : d.title)
                .setCategory(Notification.CATEGORY_CALL)
                .setContentIntent(fullPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(actionIcon, "Answer", ansPi).build())
                .addAction(new Notification.Action.Builder(actionIcon, "Decline", decPi).build());

        boolean allowFullScreen = (Build.VERSION.SDK_INT < 34) || nm.canUseFullScreenIntent();
        if (allowFullScreen) {
            nb.setFullScreenIntent(fullPi, true);
        }

        try { nm.notify(notifIdFor(d.uid), nb.build()); } catch (Exception ignored) {}
    }

    private void cancelWearNotification(long uid) {
        if (nm != null && uid >= 0) {
            try { nm.cancel(notifIdFor(uid)); } catch (Exception ignored) {}
        }
    }

    static int notifIdFor(long uid) {
        return ALERT_ID_BASE + (int) (Math.abs(uid % 8000L));
    }

    @SuppressWarnings("deprecation")
    private void vibrateAlert() {
        if (vibrator == null || engine.vibrationMode == IosBridgeEngine.VibrationMode.OFF) return;
        try {
            VibrationEffect effect = (engine.vibrationMode == IosBridgeEngine.VibrationMode.STRONG)
                    ? VibrationEffect.createWaveform(new long[]{0, 140, 80, 180}, -1)
                    : VibrationEffect.createWaveform(new long[]{0, 65, 50, 75}, -1);
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect,
                        VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION));
            } else {
                AudioAttributes aa = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                vibrator.vibrate(effect, aa);
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void vibrateCall() {
        if (vibrator == null || engine.vibrationMode == IosBridgeEngine.VibrationMode.OFF) return;
        try {
            VibrationEffect effect = VibrationEffect.createWaveform(
                    new long[]{0, 320, 180, 320, 180, 320}, -1);
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect,
                        VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE));
            } else {
                AudioAttributes aa = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                vibrator.vibrate(effect, aa);
            }
        } catch (Exception ignored) {}
    }
}
