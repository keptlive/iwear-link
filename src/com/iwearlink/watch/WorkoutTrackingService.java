package com.iwearlink.watch;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import java.util.Locale;

/**
 * Dedicated {@code health|location} Foreground Service for active Wear OS workouts.
 *
 * Keeps Heart Rate, Step Counter, and GPS tracking alive reliably when the watch screen sleeps or
 * the wrist drops, acquiring a bounded 4-hour {@link PowerManager#PARTIAL_WAKE_LOCK} and posting
 * a silent ongoing workout notification showing live workout type, elapsed time, HR, and distance.
 *
 * On Android 14+ (API 34+), dynamically selects only the foreground service types whose runtime
 * permissions are currently granted ({@code FOREGROUND_SERVICE_TYPE_HEALTH} and/or
 * {@code FOREGROUND_SERVICE_TYPE_LOCATION}), and stops cleanly without crashing if neither is
 * granted.
 */
public final class WorkoutTrackingService extends Service {

    public static final String CH_WORKOUT = "iwear_workout";
    public static final String ACTION_START = "com.iwearlink.watch.WORKOUT_START";

    private static final int NOTIF_ID = 1042;
    private static final long WAKELOCK_CAP_MS = 4L * 60L * 60L * 1000L; // 4 hours safety cap
    private static final long NOTIF_UPDATE_MIN_INTERVAL_MS = 1500L;

    private static final String EXTRA_TAB = "com.iwearlink.watch.EXTRA_TAB";
    private static final String MAIN_ACTIVITY_CLASS = "com.iwearlink.watch.MainActivity";

    private FitnessTrackerEngine engine;
    private NotificationManager nm;
    private PowerManager.WakeLock wakeLock;
    private boolean inForeground = false;
    private long lastNotifPostElapsedMs = 0L;
    private FitnessTrackerEngine.SessionState lastPostedState = null;

    private final FitnessTrackerEngine.Listener engineListener = this::onWorkoutUpdated;

    /**
     * Starts the workout foreground service safely. On API 34+, skips starting if neither health
     * nor fine location runtime permissions are granted so FGS launch never throws.
     */
    public static void start(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        if (Build.VERSION.SDK_INT >= 34 && resolveApi34FgsType(app) == 0) {
            return;
        }
        Intent intent = new Intent(app, WorkoutTrackingService.class);
        intent.setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(intent);
            } else {
                app.startService(intent);
            }
        } catch (SecurityException | IllegalStateException ignored) {
        }
    }

    /** Stops the workout foreground service using {@link Context#stopService(Intent)}. */
    public static void stop(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        try {
            app.stopService(new Intent(app, WorkoutTrackingService.class));
        } catch (SecurityException | IllegalStateException ignored) {
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Computes the legal API 34+ foreground service type bitmask based on granted runtime
     * permissions: {@code HEALTH | LOCATION} when fine location and a health permission are
     * granted, {@code HEALTH} when only BODY_SENSORS/ACTIVITY_RECOGNITION is granted,
     * {@code LOCATION} when only ACCESS_FINE_LOCATION is granted, or {@code 0} when none.
     */
    private static int resolveApi34FgsType(Context ctx) {
        boolean hasFineLoc = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasHealth = ctx.checkSelfPermission(Manifest.permission.BODY_SENSORS)
                == PackageManager.PERMISSION_GRANTED
                || ctx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                == PackageManager.PERMISSION_GRANTED;

        int type = 0;
        if (hasHealth) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH;
        }
        if (hasFineLoc) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        }
        return type;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        engine = FitnessTrackerEngine.get(this);
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        ensureChannel();
        engine.addListener(engineListener);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (engine == null) {
            engine = FitnessTrackerEngine.get(this);
        }

        Notification notif = buildNotification();
        if (!enterForegroundSafely(notif)) {
            releaseWakeLock();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (engine.getSessionState() == FitnessTrackerEngine.SessionState.IDLE) {
            releaseWakeLock();
            exitForegroundSafely();
            stopSelf();
            return START_NOT_STICKY;
        }

        acquireWakeLock();
        lastNotifPostElapsedMs = SystemClock.elapsedRealtime();
        lastPostedState = engine.getSessionState();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (engine != null) {
            engine.removeListener(engineListener);
        }
        releaseWakeLock();
        exitForegroundSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ Foreground & WakeLock

    private boolean enterForegroundSafely(Notification notif) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                int fgsType = resolveApi34FgsType(this);
                if (fgsType == 0) {
                    return false;
                }
                startForeground(NOTIF_ID, notif, fgsType);
            } else if (Build.VERSION.SDK_INT >= 29) {
                boolean hasFineLoc = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
                if (hasFineLoc) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                } else {
                    startForeground(NOTIF_ID, notif);
                }
            } else {
                startForeground(NOTIF_ID, notif);
            }
            inForeground = true;
            return true;
        } catch (SecurityException | IllegalStateException ignored) {
            inForeground = false;
            return false;
        }
    }

    private void exitForegroundSafely() {
        if (!inForeground) return;
        inForeground = false;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (RuntimeException ignored) {
        }
    }

    @SuppressLint("WakelockTimeout")
    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iWearLink:WorkoutTrack");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(WAKELOCK_CAP_MS);
            }
        } catch (SecurityException ignored) {
        } catch (RuntimeException ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (RuntimeException ignored) {
        }
        wakeLock = null;
    }

    // ------------------------------------------------------------------ Live Notification

    private void onWorkoutUpdated() {
        if (engine == null) return;
        FitnessTrackerEngine.SessionState st = engine.getSessionState();
        if (st == FitnessTrackerEngine.SessionState.IDLE) {
            releaseWakeLock();
            exitForegroundSafely();
            stopSelf();
            return;
        }
        if (!inForeground || nm == null) return;

        long now = SystemClock.elapsedRealtime();
        boolean stateChanged = (st != lastPostedState);
        if (!stateChanged && (now - lastNotifPostElapsedMs) < NOTIF_UPDATE_MIN_INTERVAL_MS) {
            return;
        }
        lastNotifPostElapsedMs = now;
        lastPostedState = st;
        try {
            nm.notify(NOTIF_ID, buildNotification());
        } catch (SecurityException ignored) {
        } catch (RuntimeException ignored) {
        }
    }

    private void ensureChannel() {
        if (nm == null || Build.VERSION.SDK_INT < 26) return;
        NotificationChannel ch = new NotificationChannel(
                CH_WORKOUT, "Active Workout Tracking", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        try {
            nm.createNotificationChannel(ch);
        } catch (RuntimeException ignored) {
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent();
        open.setClassName(getPackageName(), MAIN_ACTIVITY_CLASS);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra(EXTRA_TAB, "fitness");
        PendingIntent pi = PendingIntent.getActivity(
                this, NOTIF_ID, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String type = engine != null ? engine.getActiveType() : "Workout";
        FitnessTrackerEngine.SessionState st = engine != null
                ? engine.getSessionState()
                : FitnessTrackerEngine.SessionState.RECORDING;
        long elapsedMs = engine != null ? engine.getElapsedMs() : 0L;
        int hr = engine != null ? engine.getLiveHrBpm() : 0;
        double distM = engine != null ? engine.getLiveDistanceM() : 0.0;

        String title = type + " · " + st.label;
        String hrPart = hr > 0 ? ("♥ " + hr + " bpm") : "♥ --";
        String body = String.format(Locale.US, "%s · %.2f km · %s",
                FitnessTrackerEngine.formatDuration(elapsedMs),
                distM / 1000.0,
                hrPart);

        Notification.Builder nb = new Notification.Builder(this, CH_WORKOUT)
                .setSmallIcon(resolveNotificationIcon())
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true);

        if (Build.VERSION.SDK_INT >= 31) {
            nb.setCategory(Notification.CATEGORY_WORKOUT);
        } else {
            nb.setCategory(Notification.CATEGORY_SERVICE);
        }
        return nb.build();
    }

    private int resolveNotificationIcon() {
        try {
            int id = getResources().getIdentifier("ic_notif", "drawable", getPackageName());
            if (id != 0) return id;
        } catch (RuntimeException ignored) {
        }
        return android.R.drawable.ic_menu_mylocation;
    }
}
