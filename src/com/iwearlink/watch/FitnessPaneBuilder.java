package com.iwearlink.watch;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Round-AMOLED Wear OS Fitness & Local Wi-Fi QR Exporter UI pane for iWear Link Pro.
 *
 * Matches iWear Link's pure-black (#000000) circular-safe card palette and exposes a reusable
 * {@link #buildQrCard(Activity, String, String, Runnable)} helper so Voice Memos or MainActivity
 * can render the same scannable black-on-white Wi-Fi transfer QR card.
 */
public final class FitnessPaneBuilder {

    private static final int C_BG      = 0xFF000000;
    private static final int C_CARD    = 0xFF121821;
    private static final int C_CARD_HI = 0xFF1C2736;
    private static final int C_LINE    = 0xFF263547;
    private static final int C_WHITE   = 0xFFF2F6FA;
    private static final int C_MUTED   = 0xFF8EA1B5;
    private static final int C_DIM     = 0xFF5D7187;
    private static final int C_CYAN    = 0xFF38BDF8;
    private static final int C_EMERALD = 0xFF34D399;
    private static final int C_CORAL   = 0xFFEF4444;
    private static final int C_AMBER   = 0xFFF59E0B;
    private static final int C_INK     = 0xFF061018;

    private final Activity activity;
    private final Runnable onRequestFitnessPerms;
    private final Runnable onOpenFullScreenQr;
    private final FitnessTrackerEngine engine;
    private final LocalWifiPortalServer portal;

    private volatile boolean destroyed = false;
    private boolean listenersAttached = false;
    private int selectedTypeIdx = 0;
    private boolean permPromptedOnce = false;
    private String renderedQrUrl = null;
    private int renderedWorkoutSignature = -1;
    private FitnessTrackerEngine.SessionState lastStyledState = null;
    private int lastStyledPortalMode = -1;

    // Live UI widgets
    private Button typeChipBtn;
    private TextView modeBadgeTxt;
    private TextView timerTxt;
    private TextView paceTxt;
    private TextView hrValTxt;
    private TextView stepsValTxt;
    private TextView distValTxt;

    private LinearLayout actionRow;
    private Button startBtn;
    private Button pauseResumeBtn;
    private Button finishBtn;
    private Button discardBtn;
    private Button permHintBtn;

    private Button wifiShareToggleBtn;
    private LinearLayout qrSlot;

    private TextView savedHeaderTxt;
    private LinearLayout recentListContainer;

    private final FitnessTrackerEngine.Listener fitnessListener;
    private final LocalWifiPortalServer.Listener portalListener;

    public FitnessPaneBuilder(Activity activity, Runnable onRequestFitnessPerms) {
        this(activity, onRequestFitnessPerms, null);
    }

    public FitnessPaneBuilder(Activity activity, Runnable onRequestFitnessPerms,
                              Runnable onOpenFullScreenQr) {
        this.activity = activity;
        this.onRequestFitnessPerms = onRequestFitnessPerms;
        this.onOpenFullScreenQr = onOpenFullScreenQr;
        this.engine = FitnessTrackerEngine.get(activity);
        this.portal = LocalWifiPortalServer.get(activity);
        this.fitnessListener = () -> {
            if (isActivityGone()) return;
            this.activity.runOnUiThread(() -> {
                if (!isActivityGone()) refresh();
            });
        };
        this.portalListener = () -> {
            if (isActivityGone()) return;
            this.activity.runOnUiThread(() -> {
                if (!isActivityGone()) refresh();
            });
        };
    }

    /** Builds the scrollable round-safe Wear OS Fitness & Wi-Fi QR Export pane. */
    public View build() {
        destroyed = false;
        lastStyledState = null;
        lastStyledPortalMode = -1;
        renderedQrUrl = null;
        renderedWorkoutSignature = -1;
        syncSelectedTypeFromEngine();
        attachListeners();

        ScrollView sv = new ScrollView(activity);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        sv.setBackgroundColor(C_BG);

        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 40));

        // 1. Live workout telemetry card
        col.addView(buildLiveMetricsCard(), fullWidthLp(dp(activity, 8)));

        // 2. Primary workout controls (Start / Pause-Resume / Finish / Discard)
        actionRow = new LinearLayout(activity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER);

        startBtn = makePillButton(activity, "▶ Start Workout", C_EMERALD, C_INK, 12f);
        startBtn.setOnClickListener(v -> handleStartClicked());

        pauseResumeBtn = makePillButton(activity, "Pause", C_AMBER, C_INK, 11.5f);
        pauseResumeBtn.setOnClickListener(v -> {
            if (engine.getSessionState() == FitnessTrackerEngine.SessionState.RECORDING) {
                engine.pauseWorkout();
            } else if (engine.getSessionState() == FitnessTrackerEngine.SessionState.PAUSED) {
                engine.resumeWorkout();
            }
        });

        finishBtn = makePillButton(activity, "Finish", C_CORAL, C_WHITE, 11.5f);
        finishBtn.setOnClickListener(v -> {
            FitnessTrackerEngine.WorkoutRecord saved = engine.finishAndSaveWorkout();
            if (saved != null) {
                toast("Saved " + saved.type + " (" + String.format(Locale.US, "%.2f km", saved.distanceM / 1000.0) + ")");
            }
            refresh();
        });

        actionRow.addView(startBtn, weightMarginLp(1f, dp(activity, 2)));
        actionRow.addView(pauseResumeBtn, weightMarginLp(1f, dp(activity, 2)));
        actionRow.addView(finishBtn, weightMarginLp(1f, dp(activity, 2)));
        col.addView(actionRow, fullWidthLp(dp(activity, 6)));

        discardBtn = makePillButton(activity, "Discard Session", C_CARD_HI, C_MUTED, 10.5f);
        discardBtn.setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6));
        discardBtn.setOnClickListener(v -> {
            engine.discardWorkout();
            toast("Workout discarded");
        });
        col.addView(discardBtn, fullWidthLp(dp(activity, 6)));

        permHintBtn = makePillButton(activity, "Enable HR & GPS Sensors", C_CARD_HI, C_AMBER, 10f);
        permHintBtn.setPadding(dp(activity, 8), dp(activity, 6), dp(activity, 8), dp(activity, 6));
        permHintBtn.setOnClickListener(v -> {
            if (onRequestFitnessPerms != null) {
                onRequestFitnessPerms.run();
            } else {
                toast("Grant Body Sensors & Location in Watch Settings");
            }
        });
        col.addView(permHintBtn, fullWidthLp(dp(activity, 8)));

        // 3. Prominent Local Wi-Fi QR Export toggle + live QR card slot
        wifiShareToggleBtn = makePillButton(activity, "Export to iPhone (Wi-Fi QR)", C_CYAN, C_INK, 11.5f);
        wifiShareToggleBtn.setOnClickListener(v -> toggleWifiPortal());
        col.addView(wifiShareToggleBtn, fullWidthLp(dp(activity, 6)));

        qrSlot = new LinearLayout(activity);
        qrSlot.setOrientation(LinearLayout.VERTICAL);
        col.addView(qrSlot, fullWidthLp(dp(activity, 8)));

        // 4. Saved Workouts header + Demo button + recent list
        LinearLayout histHdr = new LinearLayout(activity);
        histHdr.setOrientation(LinearLayout.HORIZONTAL);
        histHdr.setGravity(Gravity.CENTER_VERTICAL);

        savedHeaderTxt = new TextView(activity);
        savedHeaderTxt.setTextColor(C_MUTED);
        savedHeaderTxt.setTextSize(10.5f);
        savedHeaderTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        histHdr.addView(savedHeaderTxt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button demoBtn = makePillButton(activity, "+ Demo", C_CARD_HI, C_CYAN, 10f);
        demoBtn.setPadding(dp(activity, 9), dp(activity, 4), dp(activity, 9), dp(activity, 4));
        demoBtn.setOnClickListener(v -> {
            engine.addSampleDemoWorkout();
            toast("Demo 3.2 km Run added");
            refresh();
        });
        histHdr.addView(demoBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(histHdr, fullWidthLp(dp(activity, 6)));

        recentListContainer = new LinearLayout(activity);
        recentListContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(recentListContainer, fullWidthLp(dp(activity, 6)));

        sv.addView(col);
        refresh();
        return sv;
    }

    /** Refreshes live telemetry, button states, Wi-Fi QR card, and recent workouts list. */
    public void refresh() {
        if (isActivityGone() || timerTxt == null) return;

        syncSelectedTypeFromEngine();

        FitnessTrackerEngine.SessionState st = engine.getSessionState();
        boolean isIdle = (st == FitnessTrackerEngine.SessionState.IDLE);
        boolean isRecording = (st == FitnessTrackerEngine.SessionState.RECORDING);
        boolean isPaused = (st == FitnessTrackerEngine.SessionState.PAUSED);
        boolean stateChanged = (st != lastStyledState);

        // Sync active type label
        String activeType = isIdle ? FitnessTrackerEngine.WORKOUT_TYPES[selectedTypeIdx] : engine.getActiveType();
        typeChipBtn.setText(isIdle ? (activeType + " ▾") : activeType);
        typeChipBtn.setEnabled(isIdle);
        if (stateChanged) {
            styleRounded(activity, typeChipBtn, isIdle ? C_CARD_HI : C_CARD, dp(activity, 12),
                    isRecording ? C_EMERALD : C_LINE);
        }

        String badge = engine.getModeBadgeText();
        modeBadgeTxt.setText(badge);
        if (engine.isGpsLocked()) {
            modeBadgeTxt.setTextColor(C_EMERALD);
        } else if (isRecording) {
            modeBadgeTxt.setTextColor(C_AMBER);
        } else {
            modeBadgeTxt.setTextColor(C_MUTED);
        }

        long elapsedMs = engine.getElapsedMs();
        double distM = engine.getLiveDistanceM();
        int hr = engine.getLiveHrBpm();
        int steps = engine.getLiveSteps();

        timerTxt.setText(FitnessTrackerEngine.formatDuration(elapsedMs));
        timerTxt.setTextColor(isPaused ? C_AMBER : C_WHITE);
        paceTxt.setText(FitnessTrackerEngine.formatPacePerKm(distM, elapsedMs));

        hrValTxt.setText(hr > 0 ? ("♥ " + hr) : "♥ --");
        stepsValTxt.setText(String.format(Locale.US, "%,d", steps));
        distValTxt.setText(String.format(Locale.US, "%.2f", distM / 1000.0));

        // Control visibility & cached rounded backgrounds (avoid 1Hz GradientDrawable churn)
        if (stateChanged) {
            startBtn.setVisibility(isIdle ? View.VISIBLE : View.GONE);
            pauseResumeBtn.setVisibility(isIdle ? View.GONE : View.VISIBLE);
            finishBtn.setVisibility(isIdle ? View.GONE : View.VISIBLE);
            discardBtn.setVisibility(isPaused ? View.VISIBLE : View.GONE);

            if (isRecording) {
                pauseResumeBtn.setText("Pause");
                styleRounded(activity, pauseResumeBtn, C_AMBER, dp(activity, 16), C_AMBER);
            } else if (isPaused) {
                pauseResumeBtn.setText("Resume");
                styleRounded(activity, pauseResumeBtn, C_EMERALD, dp(activity, 16), C_EMERALD);
            }
            lastStyledState = st;
        }

        boolean needsPerm = hasMissingFitnessPerms();
        permHintBtn.setVisibility((isIdle && needsPerm) ? View.VISIBLE : View.GONE);

        // Local Wi-Fi QR Portal state
        boolean portalUp = portal.isRunning();
        String url = portalUp ? portal.getShareUrl() : null;
        if (onOpenFullScreenQr != null) {
            int portalMode = portalUp ? 2 : 0;
            if (portalMode != lastStyledPortalMode) {
                if (portalUp) {
                    wifiShareToggleBtn.setText("Show Wi-Fi QR (Active)");
                    wifiShareToggleBtn.setTextColor(C_INK);
                    styleRounded(activity, wifiShareToggleBtn, C_EMERALD, dp(activity, 16), C_EMERALD);
                } else {
                    wifiShareToggleBtn.setText("Export to iPhone (Wi-Fi QR)");
                    wifiShareToggleBtn.setTextColor(C_INK);
                    styleRounded(activity, wifiShareToggleBtn, C_CYAN, dp(activity, 16), C_CYAN);
                }
                lastStyledPortalMode = portalMode;
            }
            if (renderedQrUrl != null) {
                qrSlot.removeAllViews();
                renderedQrUrl = null;
            }
            qrSlot.setVisibility(View.GONE);
        } else if (portalUp && url != null) {
            int portalMode = 1;
            if (portalMode != lastStyledPortalMode) {
                wifiShareToggleBtn.setText("Stop Wi-Fi Share");
                wifiShareToggleBtn.setTextColor(C_WHITE);
                styleRounded(activity, wifiShareToggleBtn, C_CORAL, dp(activity, 16), C_CORAL);
                lastStyledPortalMode = portalMode;
            }
            if (!url.equals(renderedQrUrl)) {
                qrSlot.removeAllViews();
                qrSlot.addView(buildQrCard(
                        activity,
                        url,
                        "Scan with iPhone Camera",
                        () -> {
                            portal.stopPortal();
                            refresh();
                        }),
                        fullWidthLp(0));
                renderedQrUrl = url;
            }
            qrSlot.setVisibility(View.VISIBLE);
        } else {
            int portalMode = 0;
            if (portalMode != lastStyledPortalMode) {
                wifiShareToggleBtn.setText("Export to iPhone (Wi-Fi QR)");
                wifiShareToggleBtn.setTextColor(C_INK);
                styleRounded(activity, wifiShareToggleBtn, C_CYAN, dp(activity, 16), C_CYAN);
                lastStyledPortalMode = portalMode;
            }
            if (renderedQrUrl != null) {
                qrSlot.removeAllViews();
                renderedQrUrl = null;
            }
            qrSlot.setVisibility(View.GONE);
        }

        // Saved workouts list (only rebuild view children when count or top workout changes)
        List<FitnessTrackerEngine.WorkoutRecord> saved = engine.listWorkouts();
        savedHeaderTxt.setText("Saved Workouts (" + saved.size() + ")");
        int sig = saved.size() * 31 + (saved.isEmpty() ? 0 : saved.get(0).id.hashCode());
        if (sig != renderedWorkoutSignature) {
            renderedWorkoutSignature = sig;
            rebuildRecentWorkoutsList(saved);
        }
    }

    /** Re-attaches live listeners and refreshes UI when the hosting Activity resumes. */
    public void onResume() {
        if (isActivityGone()) return;
        attachListeners();
        refresh();
    }

    /** Detaches live listeners while the hosting Activity is paused to save battery & UI wakeups. */
    public void onPause() {
        detachListeners();
    }

    /** Detaches listeners permanently when the hosting Activity is destroyed. */
    public void onDestroy() {
        destroyed = true;
        detachListeners();
    }

    private void attachListeners() {
        if (destroyed || listenersAttached) return;
        engine.addListener(fitnessListener);
        portal.addListener(portalListener);
        listenersAttached = true;
    }

    private void detachListeners() {
        if (!listenersAttached) return;
        engine.removeListener(fitnessListener);
        portal.removeListener(portalListener);
        listenersAttached = false;
    }

    private boolean isActivityGone() {
        return destroyed || activity == null || activity.isFinishing() || activity.isDestroyed();
    }

    private void syncSelectedTypeFromEngine() {
        String engType = engine.getActiveType();
        if (engType == null) return;
        for (int i = 0; i < FitnessTrackerEngine.WORKOUT_TYPES.length; i++) {
            if (FitnessTrackerEngine.WORKOUT_TYPES[i].equalsIgnoreCase(engType)) {
                selectedTypeIdx = i;
                return;
            }
        }
    }

    private boolean hasMissingFitnessPerms() {
        return !engine.hasBodySensorsPermission()
                || !engine.hasActivityRecognitionPermission()
                || !engine.hasLocationPermission();
    }

    // ------------------------------------------------------------------ Static Reusable QR Helpers

    /**
     * Renders a {@link QrMatrix} into a crisp, pixel-aligned black-on-white Android {@link Bitmap}
     * with a standard 4-module ISO/IEC 18004 white quiet zone for instant iPhone Camera lock-on.
     */
    public static Bitmap renderQrBitmap(QrMatrix qr, int targetSizePx) {
        if (qr == null) throw new IllegalArgumentException("QrMatrix must not be null");
        final int quiet = 4;
        int totalModules = qr.size + quiet * 2;
        int scale = Math.max(1, targetSizePx / totalModules);
        int dim = totalModules * scale;

        int[] pixels = new int[dim * dim];
        java.util.Arrays.fill(pixels, 0xFFFFFFFF);

        for (int my = 0; my < qr.size; my++) {
            int py0 = (my + quiet) * scale;
            for (int mx = 0; mx < qr.size; mx++) {
                if (!qr.get(mx, my)) continue;
                int px0 = (mx + quiet) * scale;
                for (int dy = 0; dy < scale; dy++) {
                    int rowOff = (py0 + dy) * dim + px0;
                    for (int dx = 0; dx < scale; dx++) {
                        pixels[rowOff + dx] = 0xFF000000;
                    }
                }
            }
        }

        Bitmap bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pixels, 0, dim, 0, 0, dim, dim);
        return bmp;
    }

    /**
     * Builds a reusable dark-AMOLED card containing a crisp scannable black-on-white QR code,
     * the share URL, and a Stop button. Safe to embed in Fitness, Voice Memos, or MainActivity.
     */
    public static View buildQrCard(Activity activity, String url, String title, Runnable onStop) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(activity, 10), dp(activity, 10), dp(activity, 10), dp(activity, 10));
        styleRounded(activity, card, C_CARD, dp(activity, 16), C_CYAN);

        TextView titleTv = new TextView(activity);
        titleTv.setText(title != null && !title.isEmpty() ? title : "Scan with iPhone Camera");
        titleTv.setTextColor(C_CYAN);
        titleTv.setTextSize(11f);
        titleTv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        titleTv.setGravity(Gravity.CENTER);
        card.addView(titleTv, fullWidthLp(dp(activity, 6)));

        if (url != null && !url.isEmpty()) {
            try {
                QrMatrix qr = QrMatrix.encode(url);
                DisplayMetrics dm = activity.getResources().getDisplayMetrics();
                int minDim = Math.min(dm.widthPixels, dm.heightPixels);
                int qrOuterPx = Math.min(dp(activity, 134), Math.round(minDim * 0.56f));
                int qrInnerPx = Math.max(dp(activity, 64), qrOuterPx - dp(activity, 8));
                Bitmap bmp = renderQrBitmap(qr, qrInnerPx);

                BitmapDrawable bd = new BitmapDrawable(activity.getResources(), bmp);
                bd.setFilterBitmap(false);
                bd.setAntiAlias(false);

                ImageView iv = new ImageView(activity);
                iv.setImageDrawable(bd);
                iv.setScaleType(ImageView.ScaleType.CENTER);
                iv.setPadding(dp(activity, 4), dp(activity, 4), dp(activity, 4), dp(activity, 4));
                styleRounded(activity, iv, 0xFFFFFFFF, dp(activity, 10), 0xFFFFFFFF);

                LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(qrOuterPx, qrOuterPx);
                qrLp.setMargins(0, dp(activity, 2), 0, dp(activity, 6));
                card.addView(iv, qrLp);
            } catch (IllegalArgumentException err) {
                TextView errTv = new TextView(activity);
                errTv.setText("QR unavailable: " + err.getMessage());
                errTv.setTextColor(C_CORAL);
                errTv.setTextSize(10f);
                errTv.setGravity(Gravity.CENTER);
                card.addView(errTv, fullWidthLp(dp(activity, 6)));
            }

            TextView urlTv = new TextView(activity);
            urlTv.setText(url);
            urlTv.setTextColor(C_WHITE);
            urlTv.setTextSize(9.5f);
            urlTv.setTypeface(Typeface.MONOSPACE);
            urlTv.setGravity(Gravity.CENTER);
            card.addView(urlTv, fullWidthLp(dp(activity, 4)));

            if (url.contains("127.0.0.1")) {
                TextView wifiWarn = new TextView(activity);
                wifiWarn.setText("Connect watch to same Wi-Fi as iPhone");
                wifiWarn.setTextColor(C_AMBER);
                wifiWarn.setTextSize(9.5f);
                wifiWarn.setGravity(Gravity.CENTER);
                card.addView(wifiWarn, fullWidthLp(dp(activity, 4)));
            }
        }

        TextView hintTv = new TextView(activity);
        hintTv.setText("Local Wi-Fi only · Auto-stops in 10 min");
        hintTv.setTextColor(C_MUTED);
        hintTv.setTextSize(9.5f);
        hintTv.setGravity(Gravity.CENTER);
        card.addView(hintTv, fullWidthLp(dp(activity, 8)));

        if (onStop != null) {
            Button stopBtn = makePillButton(activity, "Stop Sharing", C_CARD_HI, C_CORAL, 10.5f);
            stopBtn.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
            stopBtn.setOnClickListener(v -> onStop.run());
            card.addView(stopBtn, fullWidthLp(0));
        }

        return card;
    }

    // ------------------------------------------------------------------ Internal UI Builders

    private View buildLiveMetricsCard() {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(activity, 10), dp(activity, 10), dp(activity, 10), dp(activity, 10));
        styleRounded(activity, card, C_CARD, dp(activity, 16), C_LINE);

        // Top row: Activity type chip + GPS/Indoor mode badge
        LinearLayout topRow = new LinearLayout(activity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        typeChipBtn = makePillButton(activity, "Walk ▾", C_CARD_HI, C_CYAN, 10.5f);
        typeChipBtn.setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4));
        typeChipBtn.setOnClickListener(v -> {
            if (engine.getSessionState() == FitnessTrackerEngine.SessionState.IDLE) {
                selectedTypeIdx = (selectedTypeIdx + 1) % FitnessTrackerEngine.WORKOUT_TYPES.length;
                engine.setSelectedType(FitnessTrackerEngine.WORKOUT_TYPES[selectedTypeIdx]);
                refresh();
            }
        });
        topRow.addView(typeChipBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        modeBadgeTxt = new TextView(activity);
        modeBadgeTxt.setTextColor(C_MUTED);
        modeBadgeTxt.setTextSize(9.5f);
        modeBadgeTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        modeBadgeTxt.setGravity(Gravity.END);
        modeBadgeTxt.setSingleLine(true);
        modeBadgeTxt.setEllipsize(TextUtils.TruncateAt.END);
        topRow.addView(modeBadgeTxt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(topRow, fullWidthLp(dp(activity, 6)));

        // Hero duration + pace
        timerTxt = new TextView(activity);
        timerTxt.setText("00:00");
        timerTxt.setTextColor(C_WHITE);
        timerTxt.setTextSize(24f);
        timerTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        timerTxt.setGravity(Gravity.CENTER);
        card.addView(timerTxt, fullWidthLp(0));

        paceTxt = new TextView(activity);
        paceTxt.setText("--:-- /km");
        paceTxt.setTextColor(C_CYAN);
        paceTxt.setTextSize(10.5f);
        paceTxt.setGravity(Gravity.CENTER);
        card.addView(paceTxt, fullWidthLp(dp(activity, 8)));

        // 3-column metrics strip: HR | Steps | Dist (km)
        LinearLayout metricsRow = new LinearLayout(activity);
        metricsRow.setOrientation(LinearLayout.HORIZONTAL);
        metricsRow.setGravity(Gravity.CENTER);

        hrValTxt = addMetricColumn(metricsRow, "♥ --", "BPM", C_CORAL);
        stepsValTxt = addMetricColumn(metricsRow, "0", "STEPS", C_EMERALD);
        distValTxt = addMetricColumn(metricsRow, "0.00", "KM", C_CYAN);

        card.addView(metricsRow, fullWidthLp(0));
        return card;
    }

    private TextView addMetricColumn(LinearLayout parent, String initVal, String label, int valColor) {
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(activity, 4), dp(activity, 5), dp(activity, 4), dp(activity, 5));
        styleRounded(activity, col, C_CARD_HI, dp(activity, 10), C_CARD_HI);

        TextView valTv = new TextView(activity);
        valTv.setText(initVal);
        valTv.setTextColor(valColor);
        valTv.setTextSize(12.5f);
        valTv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        valTv.setSingleLine(true);
        valTv.setGravity(Gravity.CENTER);
        col.addView(valTv);

        TextView lblTv = new TextView(activity);
        lblTv.setText(label);
        lblTv.setTextColor(C_DIM);
        lblTv.setTextSize(8.5f);
        lblTv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        lblTv.setGravity(Gravity.CENTER);
        col.addView(lblTv);

        parent.addView(col, weightMarginLp(1f, dp(activity, 2)));
        return valTv;
    }

    private void rebuildRecentWorkoutsList(List<FitnessTrackerEngine.WorkoutRecord> saved) {
        recentListContainer.removeAllViews();
        if (saved.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No saved workouts yet.\nTap Start or + Demo, then scan QR with iPhone.");
            empty.setTextColor(C_DIM);
            empty.setTextSize(10.5f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(activity, 8), dp(activity, 10), dp(activity, 8), dp(activity, 10));
            styleRounded(activity, empty, C_CARD, dp(activity, 12), C_LINE);
            recentListContainer.addView(empty, fullWidthLp(0));
            return;
        }

        SimpleDateFormat dateFmt = new SimpleDateFormat("MMM d HH:mm", Locale.US);
        int limit = Math.min(5, saved.size());
        for (int i = 0; i < limit; i++) {
            final FitnessTrackerEngine.WorkoutRecord w = saved.get(i);
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 8), dp(activity, 8));
            styleRounded(activity, row, C_CARD, dp(activity, 12), C_LINE);

            LinearLayout info = new LinearLayout(activity);
            info.setOrientation(LinearLayout.VERTICAL);

            TextView top = new TextView(activity);
            top.setText(String.format(Locale.US, "%s · %.2f km · %s",
                    w.type, w.distanceM / 1000.0, FitnessTrackerEngine.formatDuration(w.durationMs())));
            top.setTextColor(C_WHITE);
            top.setTextSize(11f);
            top.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            top.setSingleLine(true);
            top.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(top);

            TextView sub = new TextView(activity);
            String hrStr = w.avgHr > 0 ? ("♥ " + w.avgHr) : "♥ --";
            sub.setText(dateFmt.format(new Date(w.startMs)) + " · " + hrStr + " · " + w.steps + " st");
            sub.setTextColor(C_MUTED);
            sub.setTextSize(9.5f);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(sub);

            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button del = makePillButton(activity, "×", C_CARD_HI, C_MUTED, 11f);
            del.setPadding(dp(activity, 8), dp(activity, 3), dp(activity, 8), dp(activity, 3));
            del.setOnClickListener(v -> {
                engine.deleteWorkout(w.id);
                toast("Deleted workout");
                refresh();
            });
            row.addView(del, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            recentListContainer.addView(row, fullWidthLp(dp(activity, 5)));
        }
    }

    private void handleStartClicked() {
        if (hasMissingFitnessPerms() && !permPromptedOnce && onRequestFitnessPerms != null) {
            permPromptedOnce = true;
            onRequestFitnessPerms.run();
            toast("Grant Sensors, Activity & GPS, or tap Start again");
            return;
        }
        String type = FitnessTrackerEngine.WORKOUT_TYPES[selectedTypeIdx];
        engine.startWorkout(type);
        toast(type + " started");
        refresh();
    }

    private void toggleWifiPortal() {
        if (onOpenFullScreenQr != null) {
            onOpenFullScreenQr.run();
            return;
        }
        if (portal.isRunning()) {
            portal.stopPortal();
            toast("Wi-Fi Share stopped");
        } else {
            String url = portal.startPortal();
            if (url == null) {
                toast("Could not start local Wi-Fi portal");
            } else {
                toast("Scan QR with iPhone Camera");
            }
        }
        refresh();
    }

    // ------------------------------------------------------------------ Widget Helpers

    private static int dp(Activity act, float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, act.getResources().getDisplayMetrics()));
    }

    private static Button makePillButton(Activity act, String text, int bg, int fg, float textSp) {
        Button b = new Button(act);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(textSp);
        b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));
        styleRounded(act, b, bg, dp(act, 16), C_LINE);
        return b;
    }

    private static void styleRounded(Activity act, View v, int fill, int radiusPx, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeCol != fill) d.setStroke(dp(act, 1), strokeCol);
        v.setBackground(d);
    }

    private static LinearLayout.LayoutParams fullWidthLp(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, bottomMarginPx);
        return lp;
    }

    private static LinearLayout.LayoutParams weightMarginLp(float w, int sidePx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.setMargins(sidePx, 0, sidePx, 0);
        return lp;
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }
}
