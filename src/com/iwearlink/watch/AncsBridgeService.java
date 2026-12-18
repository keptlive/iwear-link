package com.iwearlink.watch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Persistent foreground service that keeps the BLE connection to the bonded iPhone alive while
 * the watch screen sleeps, mirrors iOS ANCS alerts into Wear OS notifications, buzzes the wrist,
 * and launches IncomingCallActivity for full-screen call accept/decline.
 */
public final class AncsBridgeService extends Service implements IosBridgeEngine.Listener {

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

    public static void start(Context ctx, boolean pairMode) {
        Intent i = new Intent(ctx, AncsBridgeService.class);
        i.setAction(pairMode ? ACTION_PAIR : ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, AncsBridgeService.class);
        i.setAction(ACTION_STOP);
        ctx.startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        engine = IosBridgeEngine.get(this);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        ensureChannels();
        engine.addListener(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null && intent.getAction() != null) ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            engine.stopBridge();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_DISMISS.equals(action)) {
            long uid = intent.getLongExtra(EXTRA_UID, -1L);
            if (uid >= 0) {
                engine.performNotificationAction(uid, false);
                cancelWearNotification(uid);
            }
            return START_STICKY;
        }
        if (ACTION_ANSWER.equals(action)) {
            long uid = intent.getLongExtra(EXTRA_UID, -1L);
            if (uid >= 0) {
                engine.performNotificationAction(uid, true);
                cancelWearNotification(uid);
            }
            return START_STICKY;
        }
        if (ACTION_DECLINE.equals(action)) {
            long uid = intent.getLongExtra(EXTRA_UID, -1L);
            if (uid >= 0) {
                engine.performNotificationAction(uid, false);
                cancelWearNotification(uid);
            }
            return START_STICKY;
        }

        Notification notif = buildOngoingNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(SERVICE_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(SERVICE_NOTIF_ID, notif);
        }

        engine.startBridge(ACTION_PAIR.equals(action));
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (engine != null) engine.removeListener(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ Engine callbacks

    @Override
    public void onStateChanged() {
        if (nm != null) {
            try { nm.notify(SERVICE_NOTIF_ID, buildOngoingNotification()); } catch (Exception ignored) {}
        }
    }

    @Override
    public void onNotificationAlert(AncsProtocol.NotificationDetail d, BridgeFilter.Decision decision) {
        if (decision == BridgeFilter.Decision.MUTED_DROP || decision == BridgeFilter.Decision.SILENT_LOG_ONLY) {
            return;
        }
        if (decision == BridgeFilter.Decision.ALERT_INCOMING_CALL) {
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
            Intent dismiss = new Intent(this, AncsBridgeService.class);
            dismiss.setAction(ACTION_DISMISS);
            dismiss.putExtra(EXTRA_UID, d.uid);
            PendingIntent dpi = PendingIntent.getService(
                    this, notifIdFor(d.uid) + 10000, dismiss,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            String label = d.negativeLabel.isEmpty() ? "Dismiss" : d.negativeLabel;
            nb.addAction(new Notification.Action.Builder(null, label, dpi).build());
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

        Intent ans = new Intent(this, AncsBridgeService.class);
        ans.setAction(ACTION_ANSWER);
        ans.putExtra(EXTRA_UID, d.uid);
        PendingIntent ansPi = PendingIntent.getService(
                this, notifIdFor(d.uid) + 20000, ans, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent dec = new Intent(this, AncsBridgeService.class);
        dec.setAction(ACTION_DECLINE);
        dec.putExtra(EXTRA_UID, d.uid);
        PendingIntent decPi = PendingIntent.getService(
                this, notifIdFor(d.uid) + 30000, dec, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification n = new Notification.Builder(this, CH_CALLS)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("Incoming Call")
                .setContentText(d.title.isEmpty() ? d.appName : d.title)
                .setCategory(Notification.CATEGORY_CALL)
                .setFullScreenIntent(fullPi, true)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Answer", ansPi).build())
                .addAction(new Notification.Action.Builder(null, "Decline", decPi).build())
                .build();
        try { nm.notify(notifIdFor(d.uid), n); } catch (Exception ignored) {}
    }

    private void cancelWearNotification(long uid) {
        if (nm != null) {
            try { nm.cancel(notifIdFor(uid)); } catch (Exception ignored) {}
        }
    }

    private static int notifIdFor(long uid) {
        return ALERT_ID_BASE + (int) (Math.abs(uid) % 8000);
    }

    private void vibrateAlert() {
        if (vibrator == null || engine.vibrationMode == IosBridgeEngine.VibrationMode.OFF) return;
        try {
            if (engine.vibrationMode == IosBridgeEngine.VibrationMode.STRONG) {
                vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 140, 80, 180}, -1));
            } else {
                vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 65, 50, 75}, -1));
            }
        } catch (Exception ignored) {}
    }

    private void vibrateCall() {
        if (vibrator == null || engine.vibrationMode == IosBridgeEngine.VibrationMode.OFF) return;
        try {
            vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 320, 180, 320, 180, 320}, -1));
        } catch (Exception ignored) {}
    }
}
