package com.iwearlink.watch;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 100% standalone Wear OS workout tracker for Galaxy Watch / Pixel Watch users paired to iPhone.
 *
 * Tracks live Heart Rate (Sensor.TYPE_HEART_RATE), Steps (Sensor.TYPE_STEP_COUNTER), and optional
 * outdoor GPS route (LocationManager.GPS_PROVIDER), persisting workouts locally in
 * {@code getFilesDir()/workouts/} as both JSON and Apple-Health-ready GPX 1.1 files.
 *
 * Pure-Java data models and export utilities ({@link #haversineMeters}, {@link #formatPacePerKm},
 * {@link #toGpx}, {@link #toCsv}, {@link #workoutToJson}, {@link #workoutFromJson}) have zero
 * Android runtime dependencies so they run directly on the host JVM.
 */
public final class FitnessTrackerEngine {

    public static final String[] WORKOUT_TYPES = {"Walk", "Run", "Cycle", "Hike"};

    private static final double EARTH_RADIUS_M = 6371000.0;
    private static final long TICK_INTERVAL_MS = 1000L;
    private static final long INDOOR_SAMPLE_INTERVAL_MS = 5000L;
    private static final long MAX_INITIAL_GPS_AGE_MS = 15_000L;
    private static final int MAX_CONSECUTIVE_GPS_REJECTS = 4;
    private static final double MIN_GPS_STEP_METERS = 1.5;

    public enum SessionState {
        IDLE("Ready"),
        RECORDING("Recording"),
        PAUSED("Paused");

        public final String label;
        SessionState(String label) { this.label = label; }
    }

    public interface Listener {
        void onFitnessUpdated();
    }

    /** Single timestamped sample along a workout (lat/lon may be NaN for indoor HR-only samples). */
    public static final class TrackPoint {
        public final long timeMs;
        public final double lat;
        public final double lon;
        public final double altM;
        public final int hrBpm;
        /** True when this point begins a new GPX {@code <trkseg>} (e.g. after a pause break). */
        public final boolean newSegment;

        public TrackPoint(long timeMs, double lat, double lon, double altM, int hrBpm) {
            this(timeMs, lat, lon, altM, hrBpm, false);
        }

        public TrackPoint(long timeMs, double lat, double lon, double altM, int hrBpm, boolean newSegment) {
            this.timeMs = timeMs;
            this.lat = lat;
            this.lon = lon;
            this.altM = altM;
            this.hrBpm = hrBpm;
            this.newSegment = newSegment;
        }

        public boolean hasValidCoords() {
            return Double.isFinite(lat) && Double.isFinite(lon);
        }
    }

    /** Completed (or sample) workout record ready for GPX 1.1 / CSV export. */
    public static final class WorkoutRecord {
        public final String id;
        public final String type;
        public final long startMs;
        public final long endMs;
        public final long activeDurationMs;
        public final int steps;
        public final int avgHr;
        public final int maxHr;
        public final double distanceM;
        public final List<TrackPoint> points;

        public WorkoutRecord(String id, String type, long startMs, long endMs,
                             int steps, int avgHr, int maxHr, double distanceM,
                             List<TrackPoint> points) {
            this(id, type, startMs, endMs, Math.max(0L, Math.max(startMs, endMs) - startMs),
                    steps, avgHr, maxHr, distanceM, points);
        }

        public WorkoutRecord(String id, String type, long startMs, long endMs,
                             long activeDurationMs, int steps, int avgHr, int maxHr,
                             double distanceM, List<TrackPoint> points) {
            this.id = id != null ? id : "workout";
            this.type = (type != null && !type.isEmpty()) ? type : "Walk";
            this.startMs = startMs;
            this.endMs = Math.max(startMs, endMs);
            this.activeDurationMs = activeDurationMs > 0L
                    ? activeDurationMs
                    : Math.max(0L, this.endMs - this.startMs);
            this.steps = Math.max(0, steps);
            this.avgHr = Math.max(0, avgHr);
            this.maxHr = Math.max(0, maxHr);
            this.distanceM = Math.max(0.0, distanceM);
            this.points = points == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(points));
        }

        public long durationMs() {
            return activeDurationMs > 0L ? activeDurationMs : Math.max(0L, endMs - startMs);
        }
    }

    // ------------------------------------------------------------------ Pure-Java Math & Export

    /** Computes great-circle distance in meters between two WGS84 coordinates using Haversine. */
    public static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        if (!Double.isFinite(lat1) || !Double.isFinite(lon1)
                || !Double.isFinite(lat2) || !Double.isFinite(lon2)) {
            return 0.0;
        }
        if (lat1 == lat2 && lon1 == lon2) return 0.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double rLat1 = Math.toRadians(lat1);
        double rLat2 = Math.toRadians(lat2);

        double sinLat = Math.sin(dLat * 0.5);
        double sinLon = Math.sin(dLon * 0.5);
        double a = sinLat * sinLat + Math.cos(rLat1) * Math.cos(rLat2) * sinLon * sinLon;
        double c = 2.0 * Math.atan2(Math.sqrt(Math.max(0.0, a)), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_M * c;
    }

    /** Estimates indoor/pre-GPS stride distance in meters for a workout type and step count. */
    public static double computeStrideDistanceM(String workoutType, int steps) {
        int s = Math.max(0, steps);
        double strideM;
        String t = workoutType != null ? workoutType : "Walk";
        switch (t) {
            case "Run":   strideM = 0.95; break;
            case "Hike":  strideM = 0.70; break;
            case "Cycle": strideM = 0.0;  break;
            default:      strideM = 0.72; break;
        }
        return s * strideM;
    }

    /**
     * Pure-Java monotonic distance helper: returns indoor stride estimate prior to GPS lock,
     * and {@code preGpsDistanceM + gpsDistanceM} once the first GPS fix locks so distance never
     * jumps backwards on outdoor acquisition.
     */
    public static double computeLiveDistanceM(int gpsPointCount, double preGpsDistanceM,
                                              double gpsDistanceM, String workoutType, int steps) {
        if (gpsPointCount >= 1) {
            return Math.max(0.0, preGpsDistanceM) + Math.max(0.0, gpsDistanceM);
        }
        return computeStrideDistanceM(workoutType, steps);
    }

    /** Formats running/walking pace as {@code M:SS /km}, or {@code --:-- /km} if too short. */
    public static String formatPacePerKm(double distanceM, long durationMs) {
        if (distanceM < 10.0 || durationMs <= 0L) return "--:-- /km";
        double secPerKm = durationMs / distanceM; // (ms/1000) / (m/1000)
        if (!Double.isFinite(secPerKm) || secPerKm <= 0.0 || secPerKm > 35999.0) {
            return "--:-- /km";
        }
        long totalSec = Math.round(secPerKm);
        long mins = totalSec / 60L;
        long secs = totalSec % 60L;
        return String.format(Locale.US, "%d:%02d /km", mins, secs);
    }

    /** Formats a millisecond duration as {@code MM:SS} or {@code H:MM:SS}. */
    public static String formatDuration(long durationMs) {
        long sec = Math.max(0L, durationMs / 1000L);
        long h = sec / 3600L;
        long m = (sec % 3600L) / 60L;
        long s = sec % 60L;
        if (h > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        }
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    /** Formats epoch milliseconds as ISO-8601 UTC ({@code yyyy-MM-dd'T'HH:mm:ss'Z'}). */
    public static String formatIsoUtc(long epochMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(epochMs));
    }

    /**
     * Generates a valid GPX 1.1 XML document with Garmin TrackPointExtension heart rate elements,
     * ready for Apple Health / HealthFit / Strava / iOS Shortcuts import.
     */
    public static String toGpx(WorkoutRecord w) {
        if (w == null) throw new IllegalArgumentException("WorkoutRecord must not be null");
        String startIso = formatIsoUtc(w.startMs);
        String name = w.type + " - " + startIso;
        String desc = String.format(Locale.US,
                "Steps: %d, Distance: %.1fm, Avg HR: %d bpm, Max HR: %d bpm, Pace: %s",
                w.steps, w.distanceM, w.avgHr, w.maxHr,
                formatPacePerKm(w.distanceM, w.durationMs()));

        StringBuilder sb = new StringBuilder(1024 + w.points.size() * 160);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<gpx version=\"1.1\" creator=\"iWear Link Pro\" ");
        sb.append("xmlns=\"http://www.topografix.com/GPX/1/1\" ");
        sb.append("xmlns:gpxtpx=\"http://www.garmin.com/xmlschemas/TrackPointExtension/v1\">\n");
        sb.append("  <metadata>\n");
        sb.append("    <name>").append(escapeXml(name)).append("</name>\n");
        sb.append("    <desc>").append(escapeXml(desc)).append("</desc>\n");
        sb.append("    <time>").append(startIso).append("</time>\n");
        sb.append("  </metadata>\n");
        sb.append("  <trk>\n");
        sb.append("    <name>").append(escapeXml(name)).append("</name>\n");
        sb.append("    <type>").append(escapeXml(w.type)).append("</type>\n");
        sb.append("    <trkseg>\n");

        boolean splitBeforeNext = false;
        int pointsInCurrentSeg = 0;
        for (TrackPoint pt : w.points) {
            if (pt.newSegment && pointsInCurrentSeg > 0) {
                splitBeforeNext = true;
            }
            if (!pt.hasValidCoords()) continue;
            if (splitBeforeNext) {
                sb.append("    </trkseg>\n");
                sb.append("    <trkseg>\n");
                pointsInCurrentSeg = 0;
                splitBeforeNext = false;
            }
            sb.append(String.format(Locale.US,
                    "      <trkpt lat=\"%.6f\" lon=\"%.6f\">\n", pt.lat, pt.lon));
            sb.append(String.format(Locale.US, "        <ele>%.1f</ele>\n",
                    Double.isFinite(pt.altM) ? pt.altM : 0.0));
            sb.append("        <time>").append(formatIsoUtc(pt.timeMs)).append("</time>\n");
            if (pt.hrBpm > 0) {
                sb.append("        <extensions>\n");
                sb.append("          <gpxtpx:TrackPointExtension>\n");
                sb.append("            <gpxtpx:hr>").append(pt.hrBpm).append("</gpxtpx:hr>\n");
                sb.append("          </gpxtpx:TrackPointExtension>\n");
                sb.append("        </extensions>\n");
            }
            sb.append("      </trkpt>\n");
            pointsInCurrentSeg++;
        }

        sb.append("    </trkseg>\n");
        sb.append("  </trk>\n");
        sb.append("</gpx>\n");
        return sb.toString();
    }

    /** Generates a clean CSV export with summary comment header and standard column header. */
    public static String toCsv(WorkoutRecord w) {
        if (w == null) throw new IllegalArgumentException("WorkoutRecord must not be null");
        StringBuilder sb = new StringBuilder(512 + w.points.size() * 64);
        sb.append("# iWear Link Pro Workout Export\n");
        sb.append(String.format(Locale.US,
                "# id=%s,type=%s,start_utc=%s,end_utc=%s,duration_sec=%d,distance_m=%.1f,steps=%d,avg_hr=%d,max_hr=%d,pace=%s\n",
                sanitizeCsvMeta(w.id), sanitizeCsvMeta(w.type),
                formatIsoUtc(w.startMs), formatIsoUtc(w.endMs),
                w.durationMs() / 1000L, w.distanceM, w.steps, w.avgHr, w.maxHr,
                formatPacePerKm(w.distanceM, w.durationMs())));
        sb.append("timestamp_iso,lat,lon,alt_m,hr_bpm\n");

        for (TrackPoint pt : w.points) {
            sb.append(formatIsoUtc(pt.timeMs)).append(',');
            if (pt.hasValidCoords()) {
                sb.append(String.format(Locale.US, "%.6f,%.6f", pt.lat, pt.lon));
            } else {
                sb.append(',');
            }
            sb.append(',');
            sb.append(String.format(Locale.US, "%.1f", Double.isFinite(pt.altM) ? pt.altM : 0.0));
            sb.append(',');
            sb.append(pt.hrBpm > 0 ? Integer.toString(pt.hrBpm) : "");
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Zero-dependency JSON serializer for local workout persistence. */
    public static String workoutToJson(WorkoutRecord w) {
        StringBuilder sb = new StringBuilder(512 + w.points.size() * 72);
        sb.append("{\n");
        sb.append("  \"id\": \"").append(escapeJson(w.id)).append("\",\n");
        sb.append("  \"type\": \"").append(escapeJson(w.type)).append("\",\n");
        sb.append("  \"startMs\": ").append(w.startMs).append(",\n");
        sb.append("  \"endMs\": ").append(w.endMs).append(",\n");
        sb.append("  \"activeDurationMs\": ").append(w.durationMs()).append(",\n");
        sb.append("  \"steps\": ").append(w.steps).append(",\n");
        sb.append("  \"avgHr\": ").append(w.avgHr).append(",\n");
        sb.append("  \"maxHr\": ").append(w.maxHr).append(",\n");
        sb.append(String.format(Locale.US, "  \"distanceM\": %.2f,\n", w.distanceM));
        sb.append("  \"points\": [\n");
        for (int i = 0; i < w.points.size(); i++) {
            TrackPoint p = w.points.get(i);
            sb.append("    {\"t\":").append(p.timeMs);
            sb.append(",\"lat\":").append(Double.isFinite(p.lat)
                    ? String.format(Locale.US, "%.6f", p.lat) : "null");
            sb.append(",\"lon\":").append(Double.isFinite(p.lon)
                    ? String.format(Locale.US, "%.6f", p.lon) : "null");
            sb.append(",\"alt\":").append(Double.isFinite(p.altM)
                    ? String.format(Locale.US, "%.1f", p.altM) : "0.0");
            sb.append(",\"hr\":").append(p.hrBpm);
            if (p.newSegment) {
                sb.append(",\"seg\":1");
            }
            sb.append('}');
            if (i + 1 < w.points.size()) sb.append(',');
            sb.append('\n');
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    /** Zero-dependency JSON parser for local workout persistence. Returns null if malformed. */
    public static WorkoutRecord workoutFromJson(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            String id = readJsonString(json, "id");
            String type = readJsonString(json, "type");
            if (id == null || id.isEmpty()) return null;
            long startMs = readJsonLong(json, "startMs", 0L);
            long endMs = readJsonLong(json, "endMs", startMs);
            long activeDurationMs = readJsonLong(json, "activeDurationMs", Math.max(0L, endMs - startMs));
            int steps = (int) readJsonLong(json, "steps", 0L);
            int avgHr = (int) readJsonLong(json, "avgHr", 0L);
            int maxHr = (int) readJsonLong(json, "maxHr", 0L);
            double distanceM = readJsonDouble(json, "distanceM", 0.0);

            List<TrackPoint> pts = new ArrayList<>();
            int pKey = json.indexOf("\"points\"");
            if (pKey >= 0) {
                int arrStart = json.indexOf('[', pKey);
                int arrEnd = json.lastIndexOf(']');
                if (arrStart >= 0 && arrEnd > arrStart) {
                    int pos = arrStart + 1;
                    while (pos < arrEnd) {
                        int objStart = json.indexOf('{', pos);
                        if (objStart < 0 || objStart >= arrEnd) break;
                        int objEnd = json.indexOf('}', objStart);
                        if (objEnd < 0 || objEnd > arrEnd) break;
                        String obj = json.substring(objStart, objEnd + 1);
                        long t = readJsonLong(obj, "t", startMs);
                        double lat = readJsonDouble(obj, "lat", Double.NaN);
                        double lon = readJsonDouble(obj, "lon", Double.NaN);
                        double alt = readJsonDouble(obj, "alt", 0.0);
                        int hr = (int) readJsonLong(obj, "hr", 0L);
                        boolean newSeg = readJsonLong(obj, "seg", 0L) != 0L
                                || "true".equals(readJsonRawValue(obj, "newSegment"));
                        pts.add(new TrackPoint(t, lat, lon, alt, hr, newSeg));
                        pos = objEnd + 1;
                    }
                }
            }
            return new WorkoutRecord(id, type, startMs, endMs, activeDurationMs,
                    steps, avgHr, maxHr, distanceM, pts);
        } catch (Exception e) {
            return null;
        }
    }

    private static String escapeXml(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&':  sb.append("&amp;"); break;
                case '<':  sb.append("&lt;"); break;
                case '>':  sb.append("&gt;"); break;
                case '"':  sb.append("&quot;"); break;
                case '\'': sb.append("&apos;"); break;
                default:   sb.append(c); break;
            }
        }
        return sb.toString();
    }

    private static String sanitizeCsvMeta(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ').replace(',', '_');
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"':  sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    private static String readJsonString(String json, String key) {
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) return null;
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = q1 + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(++i);
                switch (n) {
                    case '"':  sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case 'n':  sb.append('\n'); break;
                    case 'r':  sb.append('\r'); break;
                    case 't':  sb.append('\t'); break;
                    default:   sb.append(n); break;
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static String readJsonRawValue(String json, String key) {
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) return null;
        int start = colon + 1;
        while (start < json.length() && Character.isWhitespace(json.charAt(start))) start++;
        int end = start;
        while (end < json.length()) {
            char c = json.charAt(end);
            if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) break;
            end++;
        }
        return end > start ? json.substring(start, end) : null;
    }

    private static long readJsonLong(String json, String key, long def) {
        String raw = readJsonRawValue(json, key);
        if (raw == null || "null".equals(raw)) return def;
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double readJsonDouble(String json, String key, double def) {
        String raw = readJsonRawValue(json, key);
        if (raw == null || "null".equals(raw)) return def;
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ------------------------------------------------------------------ Singleton & State

    private static FitnessTrackerEngine instance;

    public static synchronized FitnessTrackerEngine get(Context ctx) {
        if (instance == null) {
            instance = new FitnessTrackerEngine(ctx.getApplicationContext());
        }
        return instance;
    }

    private final Context appCtx;
    private final File workoutsDir;
    private final SensorManager sensorManager;
    private final LocationManager locationManager;
    private final Handler mainHandler;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private final List<WorkoutRecord> savedWorkouts = new ArrayList<>();

    // Active workout session fields (guarded by synchronized(this))
    private SessionState sessionState = SessionState.IDLE;
    private String activeType = "Walk";
    private long sessionStartWallMs = 0L;
    private long activeSegmentStartMs = 0L;
    private long accumulatedActiveMs = 0L;

    private int liveHrBpm = 0;
    private long hrSum = 0L;
    private int hrSamples = 0;
    private int maxHrBpm = 0;

    private int accumulatedStepsBeforeSeg = 0;
    private int segmentStepBaseline = -1;
    private int lastKnownCumulativeSteps = -1;
    private int liveSteps = 0;

    private double preGpsDistanceM = 0.0;
    private double gpsDistanceM = 0.0;
    private boolean hasLastGps = false;
    private double lastGpsLat = 0.0;
    private double lastGpsLon = 0.0;
    private long lastGpsTimeMs = 0L;
    private long lastAnyGpsFixWallMs = 0L;
    private int consecutiveRejectedGps = 0;
    private boolean pendingNewSegment = false;
    private int gpsPointCount = 0;
    private long lastIndoorPointMs = 0L;
    private boolean gpsActive = false;
    private boolean hrSensorRegistered = false;
    private boolean stepSensorRegistered = false;

    private final List<TrackPoint> activePoints = new ArrayList<>();

    // Inner listener bridges keep Android interfaces off FitnessTrackerEngine's class header
    private SensorBridge sensorBridge;
    private LocationBridge locationBridge;

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            boolean keepTicking;
            synchronized (FitnessTrackerEngine.this) {
                keepTicking = (sessionState == SessionState.RECORDING);
            }
            if (keepTicking) {
                notifyListeners();
                mainHandler.postDelayed(this, TICK_INTERVAL_MS);
            }
        }
    };

    private FitnessTrackerEngine(Context appCtx) {
        this.appCtx = appCtx;
        this.workoutsDir = new File(appCtx.getFilesDir(), "workouts");
        if (!workoutsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            workoutsDir.mkdirs();
        }
        this.sensorManager = (SensorManager) appCtx.getSystemService(Context.SENSOR_SERVICE);
        this.locationManager = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
        this.mainHandler = new Handler(Looper.getMainLooper());
        loadSavedWorkouts();
    }

    public void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        for (Listener l : listeners) {
            try {
                l.onFitnessUpdated();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------ Live Session Controls

    public synchronized void startWorkout(String type) {
        if (sessionState != SessionState.IDLE) return;
        activeType = normalizeType(type);
        sessionStartWallMs = System.currentTimeMillis();
        activeSegmentStartMs = SystemClock.elapsedRealtime();
        accumulatedActiveMs = 0L;

        liveHrBpm = 0;
        hrSum = 0L;
        hrSamples = 0;
        maxHrBpm = 0;

        accumulatedStepsBeforeSeg = 0;
        segmentStepBaseline = -1;
        lastKnownCumulativeSteps = -1;
        liveSteps = 0;

        preGpsDistanceM = 0.0;
        gpsDistanceM = 0.0;
        hasLastGps = false;
        lastGpsTimeMs = 0L;
        lastAnyGpsFixWallMs = 0L;
        consecutiveRejectedGps = 0;
        pendingNewSegment = false;
        gpsPointCount = 0;
        lastIndoorPointMs = 0L;
        activePoints.clear();

        sessionState = SessionState.RECORDING;
        startSensorsAndLocation();
        WorkoutTrackingService.start(appCtx);
        mainHandler.removeCallbacks(tickRunnable);
        mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS);
        notifyListeners();
    }

    public synchronized void pauseWorkout() {
        if (sessionState != SessionState.RECORDING) return;
        long nowElapsed = SystemClock.elapsedRealtime();
        accumulatedActiveMs += Math.max(0L, nowElapsed - activeSegmentStartMs);
        accumulatedStepsBeforeSeg = liveSteps;
        segmentStepBaseline = -1;
        hasLastGps = false; // Avoid connecting straight line across paused teleport
        consecutiveRejectedGps = 0;
        if (gpsPointCount > 0) {
            pendingNewSegment = true;
        }
        liveHrBpm = 0;
        sessionState = SessionState.PAUSED;
        // Stop HR PPG LEDs & GPS radio during pause while keeping hardware step counter updated
        stopHrAndGpsSensors();
        mainHandler.removeCallbacks(tickRunnable);
        notifyListeners();
    }

    public synchronized void resumeWorkout() {
        if (sessionState != SessionState.PAUSED) return;
        activeSegmentStartMs = SystemClock.elapsedRealtime();
        segmentStepBaseline = (lastKnownCumulativeSteps >= 0) ? lastKnownCumulativeSteps : -1;
        hasLastGps = false;
        consecutiveRejectedGps = 0;
        if (gpsPointCount > 0) {
            pendingNewSegment = true;
        }
        sessionState = SessionState.RECORDING;
        startHrAndGpsSensors();
        mainHandler.removeCallbacks(tickRunnable);
        mainHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS);
        notifyListeners();
    }

    public synchronized WorkoutRecord finishAndSaveWorkout() {
        if (sessionState == SessionState.IDLE) return null;
        long activeElapsed = Math.max(1000L, getElapsedMs());
        long endMs = Math.max(sessionStartWallMs + 1000L, System.currentTimeMillis());
        int avgHr = hrSamples > 0 ? (int) Math.round((double) hrSum / hrSamples) : liveHrBpm;
        int maxHr = Math.max(maxHrBpm, avgHr);
        double finalDist = getLiveDistanceM();

        String id = generateWorkoutId(activeType, sessionStartWallMs);
        WorkoutRecord rec = new WorkoutRecord(
                id, activeType, sessionStartWallMs, endMs, activeElapsed,
                liveSteps, avgHr, maxHr, finalDist, activePoints);

        resetSessionInternal();
        persistWorkout(rec);
        savedWorkouts.add(0, rec);
        notifyListeners();
        return rec;
    }

    public synchronized void discardWorkout() {
        if (sessionState == SessionState.IDLE) return;
        resetSessionInternal();
        notifyListeners();
    }

    /**
     * Generates and persists a realistic 3.2 km outdoor demo Run workout so users and reviewers
     * can immediately preview GPX/CSV export over the Local Wi-Fi QR Safari portal.
     */
    public synchronized WorkoutRecord addSampleDemoWorkout() {
        long now = System.currentTimeMillis();
        long durationMs = 22L * 60L * 1000L; // 22:00
        long startMs = now - durationMs;

        // 25 smooth scenic waterfront waypoints (~3.2 km loop along San Francisco Marina/Crissy Field)
        double[][] route = {
                {37.804400, -122.448000,  5.0},
                {37.804550, -122.450100,  5.5},
                {37.804720, -122.452300,  6.2},
                {37.804890, -122.454500,  7.0},
                {37.805060, -122.456700,  8.1},
                {37.805230, -122.458900,  9.4},
                {37.805410, -122.461100, 11.0},
                {37.805590, -122.463300, 12.8},
                {37.805780, -122.465400, 14.5},
                {37.806020, -122.467300, 16.0},
                {37.806380, -122.468800, 17.2},
                {37.806900, -122.469400, 15.8},
                {37.807250, -122.468200, 13.4},
                {37.807100, -122.466000, 11.5},
                {37.806850, -122.463800, 10.2},
                {37.806580, -122.461600,  9.0},
                {37.806300, -122.459400,  8.2},
                {37.806020, -122.457200,  7.5},
                {37.805740, -122.455000,  6.8},
                {37.805450, -122.452800,  6.1},
                {37.805180, -122.450700,  5.6},
                {37.804920, -122.448800,  5.2},
                {37.804650, -122.447900,  5.0},
                {37.804450, -122.447950,  5.0},
                {37.804400, -122.448000,  5.0}
        };

        List<TrackPoint> pts = new ArrayList<>(route.length);
        double distM = 0.0;
        int hrTotal = 0;
        int hrPeak = 0;
        long stepMs = durationMs / (route.length - 1);

        for (int i = 0; i < route.length; i++) {
            double progress = (double) i / (route.length - 1);
            // Warmup -> steady aerobic -> slight climb peak -> cool down
            int hr = (int) Math.round(128 + 34 * Math.sin(progress * Math.PI) + (i % 3) * 2);
            hrTotal += hr;
            if (hr > hrPeak) hrPeak = hr;
            if (i > 0) {
                distM += haversineMeters(route[i - 1][0], route[i - 1][1], route[i][0], route[i][1]);
            }
            pts.add(new TrackPoint(startMs + i * stepMs, route[i][0], route[i][1], route[i][2], hr));
        }

        int avgHr = Math.round((float) hrTotal / route.length);
        int estSteps = (int) Math.round(distM / 0.94);
        String id = generateWorkoutId("Run", startMs);

        WorkoutRecord rec = new WorkoutRecord(
                id, "Run", startMs, startMs + durationMs,
                estSteps, avgHr, hrPeak, distM, pts);
        persistWorkout(rec);
        savedWorkouts.add(0, rec);
        notifyListeners();
        return rec;
    }

    private void resetSessionInternal() {
        stopSensorsAndLocation();
        WorkoutTrackingService.stop(appCtx);
        mainHandler.removeCallbacks(tickRunnable);
        sessionState = SessionState.IDLE;
        accumulatedActiveMs = 0L;
        activeSegmentStartMs = 0L;
        liveHrBpm = 0;
        hrSum = 0L;
        hrSamples = 0;
        maxHrBpm = 0;
        accumulatedStepsBeforeSeg = 0;
        segmentStepBaseline = -1;
        lastKnownCumulativeSteps = -1;
        liveSteps = 0;
        preGpsDistanceM = 0.0;
        gpsDistanceM = 0.0;
        hasLastGps = false;
        lastGpsTimeMs = 0L;
        lastAnyGpsFixWallMs = 0L;
        consecutiveRejectedGps = 0;
        pendingNewSegment = false;
        gpsPointCount = 0;
        activePoints.clear();
    }

    // ------------------------------------------------------------------ Getters & Storage

    public synchronized SessionState getSessionState() {
        return sessionState;
    }

    public synchronized String getActiveType() {
        return activeType;
    }

    public synchronized void setSelectedType(String type) {
        if (sessionState == SessionState.IDLE) {
            activeType = normalizeType(type);
            notifyListeners();
        }
    }

    public synchronized long getElapsedMs() {
        if (sessionState == SessionState.RECORDING) {
            return accumulatedActiveMs + Math.max(0L, SystemClock.elapsedRealtime() - activeSegmentStartMs);
        }
        return accumulatedActiveMs;
    }

    public synchronized int getLiveHrBpm() {
        return liveHrBpm;
    }

    public synchronized int getAvgHrBpm() {
        return hrSamples > 0 ? (int) Math.round((double) hrSum / hrSamples) : liveHrBpm;
    }

    public synchronized int getMaxHrBpm() {
        return maxHrBpm;
    }

    public synchronized int getLiveSteps() {
        return liveSteps;
    }

    public synchronized double getLiveDistanceM() {
        return computeLiveDistanceM(gpsPointCount, preGpsDistanceM, gpsDistanceM, activeType, liveSteps);
    }

    public synchronized boolean isGpsActive() {
        return gpsActive;
    }

    public synchronized boolean isGpsLocked() {
        return gpsPointCount > 0;
    }

    public synchronized String getModeBadgeText() {
        if (sessionState == SessionState.IDLE) {
            return hasLocationPermission() ? "GPS Ready" : "Indoor Ready";
        }
        if (gpsPointCount > 0) return "GPS Locked";
        if (gpsActive) return "GPS Acquiring…";
        return "Indoor Mode";
    }

    public File getWorkoutsDir() {
        return workoutsDir;
    }

    public synchronized List<WorkoutRecord> listWorkouts() {
        return Collections.unmodifiableList(new ArrayList<>(savedWorkouts));
    }

    public synchronized WorkoutRecord findWorkoutById(String id) {
        if (id == null || id.isEmpty()) return null;
        for (WorkoutRecord w : savedWorkouts) {
            if (id.equals(w.id)) return w;
        }
        return null;
    }

    public synchronized boolean deleteWorkout(String id) {
        if (id == null || id.isEmpty()) return false;
        boolean removed = false;
        for (int i = 0; i < savedWorkouts.size(); i++) {
            if (id.equals(savedWorkouts.get(i).id)) {
                savedWorkouts.remove(i);
                removed = true;
                break;
            }
        }
        File jf = new File(workoutsDir, id + ".json");
        File gf = new File(workoutsDir, id + ".gpx");
        if (jf.exists()) {
            //noinspection ResultOfMethodCallIgnored
            jf.delete();
        }
        if (gf.exists()) {
            //noinspection ResultOfMethodCallIgnored
            gf.delete();
        }
        if (removed) notifyListeners();
        return removed;
    }

    private void loadSavedWorkouts() {
        File[] files = workoutsDir.listFiles();
        if (files == null) return;
        List<WorkoutRecord> loaded = new ArrayList<>();
        for (File f : files) {
            if (!f.isFile() || !f.getName().endsWith(".json")) continue;
            try {
                byte[] data = Files.readAllBytes(f.toPath());
                WorkoutRecord rec = workoutFromJson(new String(data, StandardCharsets.UTF_8));
                if (rec != null) loaded.add(rec);
            } catch (IOException ignored) {
            }
        }
        loaded.sort(Comparator.comparingLong((WorkoutRecord w) -> w.startMs).reversed());
        synchronized (this) {
            savedWorkouts.clear();
            savedWorkouts.addAll(loaded);
        }
    }

    private void persistWorkout(WorkoutRecord rec) {
        if (!workoutsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            workoutsDir.mkdirs();
        }
        writeUtf8File(new File(workoutsDir, rec.id + ".json"), workoutToJson(rec));
        writeUtf8File(new File(workoutsDir, rec.id + ".gpx"), toGpx(rec));
    }

    private static void writeUtf8File(File file, String content) {
        if (file == null || content == null) return;
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
            fos.flush();
            try {
                fos.getFD().sync();
            } catch (IOException ignored) {
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write(bytes);
                fos.flush();
            } catch (IOException ignored) {
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    private static String normalizeType(String type) {
        if (type != null) {
            for (String valid : WORKOUT_TYPES) {
                if (valid.equalsIgnoreCase(type.trim())) return valid;
            }
        }
        return "Walk";
    }

    private static String generateWorkoutId(String type, long startMs) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return type.toLowerCase(Locale.US) + "_" + fmt.format(new Date(startMs))
                + "_" + Long.toHexString(startMs & 0xFFFFL);
    }

    // ------------------------------------------------------------------ Sensors & GPS Wiring

    public boolean hasLocationPermission() {
        return appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    public boolean hasBodySensorsPermission() {
        return appCtx.checkSelfPermission(Manifest.permission.BODY_SENSORS)
                == PackageManager.PERMISSION_GRANTED;
    }

    public boolean hasActivityRecognitionPermission() {
        return appCtx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("MissingPermission")
    private void startSensorsAndLocation() {
        stopSensorsAndLocation();

        if (sensorManager != null) {
            sensorBridge = new SensorBridge();
            hrSensorRegistered = sensorBridge.registerHr(sensorManager);
            stepSensorRegistered = sensorBridge.registerStep(sensorManager);
        }

        startGpsOnly();
    }

    @SuppressLint("MissingPermission")
    private void startHrAndGpsSensors() {
        if (sensorManager != null) {
            if (sensorBridge == null) {
                sensorBridge = new SensorBridge();
            }
            if (!hrSensorRegistered) {
                hrSensorRegistered = sensorBridge.registerHr(sensorManager);
            }
            if (!stepSensorRegistered) {
                stepSensorRegistered = sensorBridge.registerStep(sensorManager);
            }
        }
        startGpsOnly();
    }

    private void stopHrAndGpsSensors() {
        if (sensorManager != null && sensorBridge != null && hrSensorRegistered) {
            sensorBridge.unregisterHr(sensorManager);
        }
        hrSensorRegistered = false;
        stopGpsOnly();
    }

    @SuppressLint("MissingPermission")
    private void startGpsOnly() {
        stopGpsOnly();
        gpsActive = false;
        if (locationManager != null && hasLocationPermission()) {
            locationBridge = new LocationBridge();
            gpsActive = locationBridge.startGps(locationManager);
            if (!gpsActive) locationBridge = null;
        }
    }

    private void stopGpsOnly() {
        if (locationManager != null && locationBridge != null) {
            locationBridge.stopGps(locationManager);
        }
        locationBridge = null;
        gpsActive = false;
    }

    private void stopSensorsAndLocation() {
        if (sensorManager != null && sensorBridge != null) {
            sensorBridge.unregisterAll(sensorManager);
        }
        sensorBridge = null;
        hrSensorRegistered = false;
        stepSensorRegistered = false;

        stopGpsOnly();
    }

    private synchronized void onHeartRateOffWrist() {
        if (liveHrBpm != 0) {
            liveHrBpm = 0;
            notifyListeners();
        }
    }

    private synchronized void onHeartRateSample(int bpm) {
        if (sessionState != SessionState.RECORDING) return;
        if (bpm <= 0) {
            if (liveHrBpm != 0) {
                liveHrBpm = 0;
                notifyListeners();
            }
            return;
        }
        if (bpm > 240) return;

        liveHrBpm = bpm;
        hrSum += bpm;
        hrSamples++;
        if (bpm > maxHrBpm) maxHrBpm = bpm;

        long now = System.currentTimeMillis();
        // Record indoor HR time-series samples whenever GPS isn't supplying track points
        if (now - lastAnyGpsFixWallMs > 10_000L && now - lastIndoorPointMs >= INDOOR_SAMPLE_INTERVAL_MS) {
            activePoints.add(new TrackPoint(now, Double.NaN, Double.NaN, 0.0, bpm, false));
            lastIndoorPointMs = now;
        }
        notifyListeners();
    }

    private synchronized void onStepCounterEvent(int cumulativeSteps) {
        lastKnownCumulativeSteps = cumulativeSteps;
        if (sessionState != SessionState.RECORDING) return;
        if (segmentStepBaseline < 0 || cumulativeSteps < segmentStepBaseline) {
            segmentStepBaseline = cumulativeSteps;
        }
        liveSteps = accumulatedStepsBeforeSeg + Math.max(0, cumulativeSteps - segmentStepBaseline);
        notifyListeners();
    }

    private static long computeLocationAgeMs(Location loc) {
        long elapsedNanos = loc.getElapsedRealtimeNanos();
        if (elapsedNanos > 0L) {
            return Math.max(0L, (SystemClock.elapsedRealtimeNanos() - elapsedNanos) / 1_000_000L);
        }
        long t = loc.getTime();
        if (t > 0L) {
            return Math.max(0L, System.currentTimeMillis() - t);
        }
        return 0L;
    }

    private synchronized void onLocationSample(Location loc) {
        if (sessionState != SessionState.RECORDING || loc == null) return;
        if (loc.hasAccuracy() && loc.getAccuracy() > 50f) return;

        // Reject stale cached initial fixes when establishing a new GPS anchor
        if (!hasLastGps && computeLocationAgeMs(loc) > MAX_INITIAL_GPS_AGE_MS) {
            return;
        }

        double lat = loc.getLatitude();
        double lon = loc.getLongitude();
        double alt = loc.hasAltitude() ? loc.getAltitude() : 0.0;
        long nowWall = System.currentTimeMillis();
        long tMs = loc.getTime() > 0L ? loc.getTime() : nowWall;

        if (!hasLastGps) {
            boolean startsSeg = pendingNewSegment && gpsPointCount > 0;
            if (gpsPointCount == 0) {
                // Snapshot pre-GPS indoor stride distance so total distance never drops on lock
                preGpsDistanceM = computeStrideDistanceM(activeType, liveSteps);
            }
            pendingNewSegment = false;
            lastGpsLat = lat;
            lastGpsLon = lon;
            lastGpsTimeMs = tMs;
            lastAnyGpsFixWallMs = nowWall;
            hasLastGps = true;
            consecutiveRejectedGps = 0;
            gpsPointCount++;
            activePoints.add(new TrackPoint(tMs, lat, lon, alt, liveHrBpm, startsSeg));
            notifyListeners();
            return;
        }

        double deltaM = haversineMeters(lastGpsLat, lastGpsLon, lat, lon);
        double dtSec = Math.max(0.5, (tMs - lastGpsTimeMs) / 1000.0);
        // Reject impossible GPS teleport spikes (> 45 m/s), but re-anchor after 4 consecutive
        // rejections so a single wild initial fix can never permanently lock out tracking.
        if (deltaM / dtSec > 45.0) {
            consecutiveRejectedGps++;
            if (consecutiveRejectedGps >= MAX_CONSECUTIVE_GPS_REJECTS) {
                lastGpsLat = lat;
                lastGpsLon = lon;
                lastGpsTimeMs = tMs;
                lastAnyGpsFixWallMs = nowWall;
                consecutiveRejectedGps = 0;
                gpsPointCount++;
                activePoints.add(new TrackPoint(tMs, lat, lon, alt, liveHrBpm, true));
                notifyListeners();
            }
            return;
        }

        consecutiveRejectedGps = 0;
        lastAnyGpsFixWallMs = nowWall;

        // Only advance the GPS anchor once movement reaches >= 1.5 m (prevents slow-walk creep)
        if (deltaM >= MIN_GPS_STEP_METERS) {
            gpsDistanceM += deltaM;
            lastGpsLat = lat;
            lastGpsLon = lon;
            lastGpsTimeMs = tMs;
            gpsPointCount++;
            activePoints.add(new TrackPoint(tMs, lat, lon, alt, liveHrBpm, false));
            notifyListeners();
        }
    }

    private final class SensorBridge implements SensorEventListener {
        private Sensor hrSensor;
        private Sensor stepSensor;

        boolean registerHr(SensorManager sm) {
            try {
                hrSensor = sm.getDefaultSensor(Sensor.TYPE_HEART_RATE);
                return hrSensor != null && sm.registerListener(this, hrSensor, SensorManager.SENSOR_DELAY_NORMAL);
            } catch (SecurityException ignored) {
                return false;
            }
        }

        boolean registerStep(SensorManager sm) {
            try {
                stepSensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
                return stepSensor != null && sm.registerListener(this, stepSensor, SensorManager.SENSOR_DELAY_UI);
            } catch (SecurityException ignored) {
                return false;
            }
        }

        void unregisterHr(SensorManager sm) {
            try {
                if (hrSensor != null) {
                    sm.unregisterListener(this, hrSensor);
                }
            } catch (Throwable ignored) {
            }
        }

        void unregisterAll(SensorManager sm) {
            try {
                sm.unregisterListener(this);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event == null || event.values == null || event.values.length == 0) return;
            int type = event.sensor.getType();
            if (type == Sensor.TYPE_HEART_RATE) {
                if (event.accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT) {
                    onHeartRateOffWrist();
                    return;
                }
                onHeartRateSample(Math.round(event.values[0]));
            } else if (type == Sensor.TYPE_STEP_COUNTER) {
                onStepCounterEvent(Math.round(event.values[0]));
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            if (sensor != null && sensor.getType() == Sensor.TYPE_HEART_RATE
                    && accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT) {
                onHeartRateOffWrist();
            }
        }
    }

    private final class LocationBridge implements LocationListener {
        @SuppressLint("MissingPermission")
        boolean startGps(LocationManager lm) {
            try {
                List<String> providers = lm.getAllProviders();
                if (providers != null && providers.contains(LocationManager.GPS_PROVIDER)
                        && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(
                            LocationManager.GPS_PROVIDER,
                            2000L,
                            3.0f,
                            this,
                            Looper.getMainLooper());
                    return true;
                }
            } catch (SecurityException | IllegalArgumentException ignored) {
            }
            return false;
        }

        void stopGps(LocationManager lm) {
            try {
                lm.removeUpdates(this);
            } catch (Throwable ignored) {
            }
        }

        @Override
        public void onLocationChanged(Location location) {
            onLocationSample(location);
        }

        @Override
        public void onProviderEnabled(String provider) {
            if (LocationManager.GPS_PROVIDER.equals(provider)) {
                synchronized (FitnessTrackerEngine.this) {
                    if (sessionState == SessionState.RECORDING && locationBridge == this) {
                        gpsActive = true;
                    }
                }
                notifyListeners();
            }
        }

        @Override
        public void onProviderDisabled(String provider) {
            if (LocationManager.GPS_PROVIDER.equals(provider)) {
                synchronized (FitnessTrackerEngine.this) {
                    gpsActive = false;
                }
                notifyListeners();
            }
        }
    }
}
