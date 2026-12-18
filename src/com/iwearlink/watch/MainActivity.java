package com.iwearlink.watch;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Round-screen AMOLED Wear OS interface for iWear Link Pro v2.0.0.
 *
 * Pure black (#000000) edge-to-edge canvas with circular safe insets and horizontally scrollable
 * quick-switch tabs across the complete iPhone independence suite:
 *  - Alerts  : Apple ANCS notification inbox, 3-step pairing hero, and tap-to-inspect actions
 *  - Media   : Apple AMS Now Playing (track/artist, play/pause, skip, volume)
 *  - Shutter : Zero-iOS-app Bluetooth HID Camera Shutter, self-timer, burst, and slide remote
 *  - Fit     : Standalone Heart Rate, Steps & GPS workout recorder + Wi-Fi Safari GPX/CSV QR export
 *  - Memo    : Offline .m4a wrist voice recorder & quick checklists + Wi-Fi Safari QR transfer
 *  - Setup   : Pairing, Find My iPhone ping, Quiet Hours, per-app mute list, diagnostics & OffGrid Watch suite link
 */
public final class MainActivity extends Activity implements IosBridgeEngine.Listener {

    public static final String EXTRA_TAB = IWearTileService.EXTRA_TAB;
    public static final String EXTRA_FROM_SUITE = "com.iwearlink.watch.EXTRA_FROM_SUITE";
    private static final String OFFGRID_PACKAGE = "com.iwearlink.offgrid";
    private static final String OFFGRID_EXTRA_FROM_SUITE = "com.iwearlink.offgrid.EXTRA_FROM_SUITE";

    private static final int REQ_BT_PERMS      = 401;
    private static final int REQ_FITNESS_PERMS = 402;
    private static final int REQ_MIC_PERM      = 403;

    private static final int C_BG       = 0xFF000000;
    private static final int C_CARD     = 0xFF121821;
    private static final int C_CARD_HI  = 0xFF1C2736;
    private static final int C_LINE     = 0xFF263547;
    private static final int C_WHITE    = 0xFFF2F6FA;
    private static final int C_MUTED    = 0xFF8EA1B5;
    private static final int C_DIM      = 0xFF5D7187;
    private static final int C_CYAN     = 0xFF38BDF8;
    private static final int C_EMERALD  = 0xFF34D399;
    private static final int C_VIOLET   = 0xFFA78BFA;
    private static final int C_AMBER    = 0xFFF59E0B;
    private static final int C_CORAL    = 0xFFEF4444;
    private static final int C_INK      = 0xFF061018;

    private static final int TAB_ALERTS  = 0;
    private static final int TAB_MEDIA   = 1;
    private static final int TAB_SHUTTER = 2;
    private static final int TAB_FITNESS = 3;
    private static final int TAB_MEMO    = 4;
    private static final int TAB_SETUP   = 5;
    private static final int TAB_COUNT   = 6;

    private IosBridgeEngine engine;
    private int activeTab = TAB_ALERTS;
    private AncsProtocol.NotificationDetail inspectedNotif = null;
    private boolean pendingStartPairAfterPerm = false;
    private boolean pendingShutterAfterPerm = false;

    // Modular Pro tab controllers
    private ShutterPaneBuilder shutterBuilder;
    private FitnessPaneBuilder fitnessBuilder;
    private MemoPaneBuilder memoBuilder;

    // Shared chrome
    private HorizontalScrollView navScroll;
    private final Button[] tabBtns = new Button[TAB_COUNT];
    private TextView statusPill;
    private FrameLayout contentHost;
    private final View[] tabPanes = new View[TAB_COUNT];
    private FrameLayout wifiQrOverlay;

    // Alerts pane
    private LinearLayout alertsContainer;

    // Media pane
    private TextView mediaAppTxt, mediaTitleTxt, mediaArtistTxt, mediaVolTxt;
    private Button mediaPlayBtn;
    private ProgressBar mediaVolBar;

    // Setup pane
    private Button pairBtn, pauseBtn, quietBtn, quietCallsBtn, vibBtn, autoBtn, offGridBtn;
    private LinearLayout muteAppsContainer;
    private TextView diagTxt;

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = IosBridgeEngine.get(this);

        shutterBuilder = new ShutterPaneBuilder(this, () -> {
            pendingShutterAfterPerm = true;
            requestBluetoothPermissionsOnly();
        });
        fitnessBuilder = new FitnessPaneBuilder(this, this::requestFitnessPermissions);
        memoBuilder = new MemoPaneBuilder(this, this::requestMicPermission, this::openWifiTransferOverlay);

        setContentView(buildRootLayout());
        selectTab(TAB_ALERTS);
        handleLaunchIntent(getIntent());

        if (hasAllBluetoothPermissions() && engine.autoReconnect && engine.hasPairedIphone()) {
            AncsBridgeService.start(this, false);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    private void handleLaunchIntent(Intent intent) {
        if (intent == null) return;
        long uid = intent.getLongExtra(AncsBridgeService.EXTRA_UID, -1L);
        if (uid >= 0) {
            for (AncsProtocol.NotificationDetail d : engine.notifications) {
                if (d.uid == uid) {
                    inspectedNotif = d;
                    selectTab(TAB_ALERTS);
                    return;
                }
            }
        }
        String tabExtra = intent.getStringExtra(EXTRA_TAB);
        if (tabExtra != null && !tabExtra.isEmpty()) {
            switch (tabExtra.toLowerCase(Locale.US)) {
                case "alerts":  selectTab(TAB_ALERTS);  break;
                case "media":   selectTab(TAB_MEDIA);   break;
                case "shutter": selectTab(TAB_SHUTTER); break;
                case "fitness":
                case "fit":     selectTab(TAB_FITNESS); break;
                case "memo":
                case "notes":   selectTab(TAB_MEMO);    break;
                case "setup":   selectTab(TAB_SETUP);   break;
                default: break;
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        engine.addListener(this);
        refreshUi();
    }

    @Override
    protected void onPause() {
        engine.removeListener(this);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (shutterBuilder != null) shutterBuilder.onDestroy();
        if (fitnessBuilder != null) fitnessBuilder.onDestroy();
        if (memoBuilder != null) memoBuilder.onDestroy();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ Layout

    private View buildRootLayout() {
        int sidePad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(sidePad, dp(15), sidePad, dp(10));

        // 1. Circular-safe horizontally scrollable Pro tab bar
        navScroll = new HorizontalScrollView(this);
        navScroll.setHorizontalScrollBarEnabled(false);
        navScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        nav.setPadding(dp(8), 0, dp(8), 0);

        String[] labels = {"Alerts", "Media", "Shutter", "Fit", "Memo", "Setup"};
        for (int i = 0; i < TAB_COUNT; i++) {
            final int idx = i;
            Button b = makePillButton(labels[i], C_CARD, C_MUTED, 10.5f);
            b.setPadding(dp(10), dp(5), dp(10), dp(5));
            b.setSingleLine(true);
            b.setOnClickListener(v -> {
                closeWifiTransferOverlay(false);
                inspectedNotif = null;
                selectTab(idx);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(2), 0, dp(2), 0);
            nav.addView(b, lp);
            tabBtns[i] = b;
        }
        navScroll.addView(nav);

        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        navLp.setMargins(dp(8), 0, dp(8), dp(5));
        root.addView(navScroll, navLp);

        // 2. Compact live iOS connection status pill
        statusPill = new TextView(this);
        statusPill.setTextColor(C_WHITE);
        statusPill.setTextSize(10.5f);
        statusPill.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        statusPill.setGravity(Gravity.CENTER);
        statusPill.setSingleLine(true);
        statusPill.setEllipsize(TextUtils.TruncateAt.END);
        statusPill.setPadding(dp(10), dp(4), dp(10), dp(4));
        styleRounded(statusPill, C_CARD, dp(12), C_LINE);
        statusPill.setOnClickListener(v -> {
            closeWifiTransferOverlay(false);
            if (engine.state == IosBridgeEngine.State.IDLE) {
                requestPermissionsAndStart(true);
            } else {
                selectTab(TAB_SETUP);
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.setMargins(dp(8), 0, dp(8), dp(5));
        root.addView(statusPill, stLp);

        // 3. Active tab content container + optional shared Wi-Fi QR transfer overlay
        contentHost = new FrameLayout(this);
        tabPanes[TAB_ALERTS]  = buildAlertsPane();
        tabPanes[TAB_MEDIA]   = buildMediaPane();
        tabPanes[TAB_SHUTTER] = shutterBuilder.build();
        tabPanes[TAB_FITNESS] = fitnessBuilder.build();
        tabPanes[TAB_MEMO]    = memoBuilder.build();
        tabPanes[TAB_SETUP]   = buildSetupPane();
        for (View p : tabPanes) {
            contentHost.addView(p);
        }

        wifiQrOverlay = new FrameLayout(this);
        wifiQrOverlay.setBackgroundColor(C_BG);
        wifiQrOverlay.setVisibility(View.GONE);
        contentHost.addView(wifiQrOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(contentHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private View buildAlertsPane() {
        ScrollView sv = makeRoundScrollView();
        alertsContainer = new LinearLayout(this);
        alertsContainer.setOrientation(LinearLayout.VERTICAL);
        alertsContainer.setPadding(0, dp(2), 0, dp(32));
        sv.addView(alertsContainer);
        return sv;
    }

    private View buildMediaPane() {
        ScrollView sv = makeRoundScrollView();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(2), dp(4), dp(2), dp(34));

        mediaAppTxt = new TextView(this);
        mediaAppTxt.setTextColor(C_VIOLET);
        mediaAppTxt.setTextSize(10.5f);
        mediaAppTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        mediaAppTxt.setGravity(Gravity.CENTER);
        col.addView(mediaAppTxt);

        mediaTitleTxt = new TextView(this);
        mediaTitleTxt.setTextColor(C_WHITE);
        mediaTitleTxt.setTextSize(13.5f);
        mediaTitleTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        mediaTitleTxt.setGravity(Gravity.CENTER);
        mediaTitleTxt.setMaxLines(2);
        mediaTitleTxt.setEllipsize(TextUtils.TruncateAt.END);
        mediaTitleTxt.setPadding(dp(4), dp(4), dp(4), dp(2));
        col.addView(mediaTitleTxt);

        mediaArtistTxt = new TextView(this);
        mediaArtistTxt.setTextColor(C_MUTED);
        mediaArtistTxt.setTextSize(11f);
        mediaArtistTxt.setGravity(Gravity.CENTER);
        mediaArtistTxt.setSingleLine(true);
        mediaArtistTxt.setEllipsize(TextUtils.TruncateAt.END);
        mediaArtistTxt.setPadding(dp(4), 0, dp(4), dp(10));
        col.addView(mediaArtistTxt);

        // Transport row: Prev | Play/Pause | Next
        LinearLayout tRow = new LinearLayout(this);
        tRow.setOrientation(LinearLayout.HORIZONTAL);
        tRow.setGravity(Gravity.CENTER);

        Button prevBtn = makeCircleButton("⏮", C_CARD_HI, C_WHITE, 42);
        prevBtn.setOnClickListener(v -> engine.sendMediaCommand(AmsProtocol.CMD_PREV_TRACK));

        mediaPlayBtn = makeCircleButton("▶", C_VIOLET, C_INK, 54);
        mediaPlayBtn.setTextSize(18f);
        mediaPlayBtn.setOnClickListener(v -> engine.sendMediaCommand(AmsProtocol.CMD_TOGGLE_PLAY_PAUSE));

        Button nextBtn = makeCircleButton("⏭", C_CARD_HI, C_WHITE, 42);
        nextBtn.setOnClickListener(v -> engine.sendMediaCommand(AmsProtocol.CMD_NEXT_TRACK));

        tRow.addView(prevBtn, marginLp(dp(42), dp(42), dp(6), 0));
        tRow.addView(mediaPlayBtn, marginLp(dp(54), dp(54), dp(6), 0));
        tRow.addView(nextBtn, marginLp(dp(42), dp(42), dp(6), 0));
        col.addView(tRow);

        // Volume row
        LinearLayout vRow = new LinearLayout(this);
        vRow.setOrientation(LinearLayout.HORIZONTAL);
        vRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vLp.setMargins(dp(4), dp(12), dp(4), dp(4));

        Button volDown = makePillButton("−", C_CARD_HI, C_WHITE, 14f);
        volDown.setOnClickListener(v -> engine.sendMediaCommand(AmsProtocol.CMD_VOLUME_DOWN));

        mediaVolBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mediaVolBar.setMax(100);
        mediaVolBar.setProgress(50);

        Button volUp = makePillButton("+", C_CARD_HI, C_WHITE, 14f);
        volUp.setOnClickListener(v -> engine.sendMediaCommand(AmsProtocol.CMD_VOLUME_UP));

        vRow.addView(volDown, new LinearLayout.LayoutParams(dp(36), dp(34)));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(0, dp(10), 1f);
        barLp.setMargins(dp(8), 0, dp(8), 0);
        vRow.addView(mediaVolBar, barLp);
        vRow.addView(volUp, new LinearLayout.LayoutParams(dp(36), dp(34)));
        col.addView(vRow, vLp);

        mediaVolTxt = new TextView(this);
        mediaVolTxt.setTextColor(C_DIM);
        mediaVolTxt.setTextSize(10f);
        mediaVolTxt.setGravity(Gravity.CENTER);
        col.addView(mediaVolTxt);

        sv.addView(col);
        return sv;
    }

    private View buildSetupPane() {
        ScrollView sv = makeRoundScrollView();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, dp(2), 0, dp(38));

        // Connection controls
        pairBtn = makePillButton("Pair iPhone", C_CYAN, C_INK, 12.5f);
        pairBtn.setOnClickListener(v -> requestPermissionsAndStart(true));
        col.addView(pairBtn, fullWidthLp(dp(6)));

        LinearLayout pRow = new LinearLayout(this);
        pRow.setOrientation(LinearLayout.HORIZONTAL);
        pauseBtn = makePillButton("Pause", C_CARD_HI, C_WHITE, 11f);
        pauseBtn.setOnClickListener(v -> {
            if (engine.state == IosBridgeEngine.State.IDLE) requestPermissionsAndStart(false);
            else AncsBridgeService.stop(this);
        });
        Button forgetBtn = makePillButton("Forget", C_CARD_HI, C_CORAL, 11f);
        forgetBtn.setOnClickListener(v -> {
            engine.forgetPairedIphone();
            toast("Cleared paired iPhone");
        });
        pRow.addView(pauseBtn, weightMarginLp(1f, dp(3)));
        pRow.addView(forgetBtn, weightMarginLp(1f, dp(3)));
        col.addView(pRow, fullWidthLp(dp(6)));

        // Pro Quick Tools: Find My iPhone + Wi-Fi Safari Export
        Button findBtn = makePillButton("Find My iPhone (Ping)", C_CARD_HI, C_EMERALD, 11f);
        findBtn.setOnClickListener(v -> toast(engine.pingIphoneFindAlert()));
        col.addView(findBtn, fullWidthLp(dp(5)));

        Button wifiBtn = makePillButton("Wi-Fi Safari Transfer (QR)", C_CARD_HI, C_CYAN, 11f);
        wifiBtn.setOnClickListener(v -> openWifiTransferOverlay());
        col.addView(wifiBtn, fullWidthLp(dp(8)));

        // Quiet Hours & Haptics
        col.addView(makeSectionHeader("Quiet Hours & Haptics"));
        quietBtn = makePillButton("Quiet: Off", C_CARD, C_WHITE, 11f);
        quietBtn.setOnClickListener(v -> cycleQuietPreset());
        col.addView(quietBtn, fullWidthLp(dp(5)));

        quietCallsBtn = makePillButton("Allow calls in Quiet: On", C_CARD, C_MUTED, 10.5f);
        quietCallsBtn.setOnClickListener(v -> {
            engine.filter.setQuietHours(
                    engine.filter.isQuietHoursEnabled(),
                    engine.filter.getQuietStartHour(),
                    engine.filter.getQuietEndHour(),
                    !engine.filter.isAllowCallsInQuiet());
            engine.saveFilterPrefs();
        });
        col.addView(quietCallsBtn, fullWidthLp(dp(5)));

        LinearLayout hRow = new LinearLayout(this);
        hRow.setOrientation(LinearLayout.HORIZONTAL);
        vibBtn = makePillButton("Buzz: Crisp", C_CARD, C_WHITE, 10.5f);
        vibBtn.setOnClickListener(v -> {
            IosBridgeEngine.VibrationMode[] vals = IosBridgeEngine.VibrationMode.values();
            engine.vibrationMode = vals[(engine.vibrationMode.ordinal() + 1) % vals.length];
            engine.saveFilterPrefs();
        });
        autoBtn = makePillButton("Auto: On", C_CARD, C_EMERALD, 10.5f);
        autoBtn.setOnClickListener(v -> {
            engine.autoReconnect = !engine.autoReconnect;
            engine.saveFilterPrefs();
        });
        hRow.addView(vibBtn, weightMarginLp(1f, dp(3)));
        hRow.addView(autoBtn, weightMarginLp(1f, dp(3)));
        col.addView(hRow, fullWidthLp(dp(8)));

        // Per-App Mute List
        col.addView(makeSectionHeader("iOS App Filters"));
        muteAppsContainer = new LinearLayout(this);
        muteAppsContainer.setOrientation(LinearLayout.VERTICAL);
        col.addView(muteAppsContainer, fullWidthLp(dp(8)));

        // Sister App Companion Link: OffGrid Watch (LoRa Mesh)
        col.addView(makeSectionHeader("Companion Watch App"));
        LinearLayout suiteCard = new LinearLayout(this);
        suiteCard.setOrientation(LinearLayout.VERTICAL);
        suiteCard.setPadding(dp(10), dp(9), dp(10), dp(9));
        styleRounded(suiteCard, C_CARD, dp(12), C_LINE);

        TextView sTitle = new TextView(this);
        sTitle.setText("OffGrid Watch · LoRa Mesh");
        sTitle.setTextColor(C_WHITE);
        sTitle.setTextSize(11.5f);
        sTitle.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        suiteCard.addView(sTitle);

        TextView sSub = new TextView(this);
        sSub.setText("Off-grid LoRa messaging with a Heltec V4 radio — no phone or cell service needed.");
        sSub.setTextColor(C_MUTED);
        sSub.setTextSize(10f);
        sSub.setPadding(0, dp(2), 0, dp(7));
        suiteCard.addView(sSub);

        offGridBtn = makePillButton("Open OffGrid Watch", C_CARD_HI, C_EMERALD, 11f);
        offGridBtn.setOnClickListener(v -> launchOrInstallOffGridWatch());
        suiteCard.addView(offGridBtn);
        col.addView(suiteCard, fullWidthLp(dp(8)));

        // Diagnostics & Demo Test button
        col.addView(makeSectionHeader("Link Status"));
        diagTxt = new TextView(this);
        diagTxt.setTextColor(C_MUTED);
        diagTxt.setTextSize(10f);
        diagTxt.setTypeface(Typeface.MONOSPACE);
        diagTxt.setPadding(dp(10), dp(8), dp(10), dp(8));
        styleRounded(diagTxt, C_CARD, dp(10), C_LINE);
        col.addView(diagTxt, fullWidthLp(dp(6)));

        Button testBtn = makePillButton("Preview sample alert", C_CARD_HI, C_CYAN, 11f);
        testBtn.setOnClickListener(v -> injectSampleNotification());
        col.addView(testBtn, fullWidthLp(dp(4)));

        sv.addView(col);
        return sv;
    }

    // ------------------------------------------------------------------ Shared Wi-Fi QR Overlay

    private void openWifiTransferOverlay() {
        LocalWifiPortalServer srv = LocalWifiPortalServer.get(this);
        String url = srv.isRunning() ? srv.getShareUrl() : srv.startPortal();
        if (url == null || url.isEmpty()) {
            toast("Connect watch to Wi-Fi to export to iPhone");
            return;
        }
        wifiQrOverlay.removeAllViews();
        ScrollView sv = makeRoundScrollView();
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, dp(2), 0, dp(32));

        View qrCard = FitnessPaneBuilder.buildQrCard(
                this, url, "Scan on iPhone Camera", () -> closeWifiTransferOverlay(true));
        wrap.addView(qrCard, fullWidthLp(dp(6)));

        Button hideBtn = makePillButton("Keep Running & Back", C_CARD, C_MUTED, 10.5f);
        hideBtn.setOnClickListener(v -> closeWifiTransferOverlay(false));
        wrap.addView(hideBtn, fullWidthLp(0));

        sv.addView(wrap);
        wifiQrOverlay.addView(sv);
        wifiQrOverlay.setVisibility(View.VISIBLE);
    }

    private void closeWifiTransferOverlay(boolean stopServer) {
        if (stopServer) {
            LocalWifiPortalServer.get(this).stopPortal();
        }
        if (wifiQrOverlay != null) {
            wifiQrOverlay.setVisibility(View.GONE);
            wifiQrOverlay.removeAllViews();
        }
    }

    // ------------------------------------------------------------------ Sister App Link (OffGrid Watch)

    private boolean isOffGridWatchInstalled() {
        try {
            return getPackageManager().getLaunchIntentForPackage(OFFGRID_PACKAGE) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void launchOrInstallOffGridWatch() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(OFFGRID_PACKAGE);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                launch.putExtra(OFFGRID_EXTRA_FROM_SUITE, getPackageName());
                startActivity(launch);
                return;
            }
        } catch (Throwable ignored) {}

        try {
            Intent market = new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + OFFGRID_PACKAGE));
            market.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(market);
        } catch (Throwable e) {
            try {
                Intent web = new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=" + OFFGRID_PACKAGE));
                web.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(web);
            } catch (Throwable ignored) {
                toast("Search Google Play for OffGrid Watch");
            }
        }
    }

    // ------------------------------------------------------------------ UI Refresh

    private void selectTab(int idx) {
        if (idx < 0 || idx >= TAB_COUNT) idx = TAB_ALERTS;
        activeTab = idx;
        for (int i = 0; i < TAB_COUNT; i++) {
            tabPanes[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
            boolean active = (i == idx);
            int accent = tabAccent(i);
            styleRounded(tabBtns[i], active ? C_CARD_HI : C_CARD, dp(12), active ? accent : C_LINE);
            tabBtns[i].setTextColor(active ? C_WHITE : C_MUTED);
        }
        final Button targetBtn = tabBtns[idx];
        navScroll.post(() -> {
            int centerX = targetBtn.getLeft() - (navScroll.getWidth() - targetBtn.getWidth()) / 2;
            navScroll.smoothScrollTo(Math.max(0, centerX), 0);
        });
        refreshUi();
    }

    private static int tabAccent(int idx) {
        switch (idx) {
            case TAB_MEDIA:   return C_VIOLET;
            case TAB_SHUTTER: return C_EMERALD;
            case TAB_FITNESS: return C_EMERALD;
            case TAB_MEMO:    return C_AMBER;
            default:          return C_CYAN;
        }
    }

    private void refreshUi() {
        int dotCol = (engine.state == IosBridgeEngine.State.CONNECTED) ? C_EMERALD
                : (engine.state == IosBridgeEngine.State.IDLE ? C_DIM : C_CYAN);
        String name = engine.pairedName.isEmpty() ? "iPhone" : engine.pairedName;
        String bat = (engine.iphoneBatteryPct >= 0) ? (" · " + engine.iphoneBatteryPct + "%") : "";
        String quietTag = engine.filter.isQuietHoursEnabled() ? " · Quiet" : "";
        String label = (engine.state == IosBridgeEngine.State.CONNECTED)
                ? ("● " + name + bat + quietTag)
                : ("○ " + engine.state.label);
        statusPill.setText(label);
        statusPill.setTextColor(dotCol == C_DIM ? C_MUTED : C_WHITE);
        styleRounded(statusPill, C_CARD, dp(12), dotCol);

        switch (activeTab) {
            case TAB_ALERTS:  refreshAlertsPane(); break;
            case TAB_MEDIA:   refreshMediaPane();  break;
            case TAB_SHUTTER: shutterBuilder.refresh(); break;
            case TAB_FITNESS: fitnessBuilder.refresh(); break;
            case TAB_MEMO:    memoBuilder.refresh();    break;
            case TAB_SETUP:   refreshSetupPane();  break;
            default: break;
        }
    }

    private void refreshAlertsPane() {
        alertsContainer.removeAllViews();

        if (inspectedNotif != null) {
            renderNotificationDetail(inspectedNotif);
            return;
        }

        if (engine.activeIncomingCall != null) {
            AncsProtocol.NotificationDetail call = engine.activeIncomingCall;
            Button callBtn = makePillButton("Incoming Call: " + call.title, C_EMERALD, C_INK, 12f);
            callBtn.setOnClickListener(v -> {
                Intent ci = new Intent(this, IncomingCallActivity.class);
                ci.putExtra(AncsBridgeService.EXTRA_UID, call.uid);
                startActivity(ci);
            });
            alertsContainer.addView(callBtn, fullWidthLp(dp(8)));
        }

        if (engine.notifications.isEmpty()) {
            LinearLayout hero = new LinearLayout(this);
            hero.setOrientation(LinearLayout.VERTICAL);
            hero.setPadding(dp(12), dp(10), dp(12), dp(12));
            styleRounded(hero, C_CARD, dp(14), C_LINE);

            TextView title = new TextView(this);
            title.setText(engine.state == IosBridgeEngine.State.CONNECTED
                    ? "Connected & Listening"
                    : "Pair Your iPhone");
            title.setTextColor(C_WHITE);
            title.setTextSize(13f);
            title.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            title.setGravity(Gravity.CENTER);
            hero.addView(title);

            TextView body = new TextView(this);
            body.setText(engine.state == IosBridgeEngine.State.CONNECTED
                    ? "iPhone messages, calls, and alerts appear here automatically."
                    : "1. Tap Pair iPhone below\n2. Open iPhone Settings › Bluetooth\n3. Tap this watch & Allow Notifications");
            body.setTextColor(C_MUTED);
            body.setTextSize(10.8f);
            body.setPadding(0, dp(6), 0, dp(10));
            body.setGravity(Gravity.CENTER);
            hero.addView(body);

            if (engine.state != IosBridgeEngine.State.CONNECTED) {
                Button cta = makePillButton(
                        engine.state == IosBridgeEngine.State.ADVERTISING ? "Pairing Active…" : "Pair iPhone",
                        C_CYAN, C_INK, 12.5f);
                cta.setOnClickListener(v -> requestPermissionsAndStart(true));
                hero.addView(cta);
            }
            alertsContainer.addView(hero, fullWidthLp(dp(6)));
            return;
        }

        if (engine.notifications.size() >= 2) {
            Button clr = makePillButton("Clear watch inbox (" + engine.notifications.size() + ")", C_CARD, C_MUTED, 10.5f);
            clr.setOnClickListener(v -> engine.clearInboxLocally());
            alertsContainer.addView(clr, fullWidthLp(dp(6)));
        }

        for (final AncsProtocol.NotificationDetail d : engine.notifications) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(11), dp(8), dp(11), dp(8));
            styleRounded(card, C_CARD, dp(12), (categoryColor(d.categoryId) & 0x66FFFFFF) | 0x22000000);

            LinearLayout hdr = new LinearLayout(this);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            TextView app = new TextView(this);
            app.setText(d.appName);
            app.setTextColor(categoryColor(d.categoryId));
            app.setTextSize(10.5f);
            app.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            app.setSingleLine(true);

            TextView time = new TextView(this);
            time.setText(AncsProtocol.formatShortTime(d.rawDate));
            time.setTextColor(C_DIM);
            time.setTextSize(10f);
            time.setGravity(Gravity.END);

            hdr.addView(app, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            hdr.addView(time);
            card.addView(hdr);

            if (!d.title.isEmpty()) {
                TextView ttl = new TextView(this);
                ttl.setText(d.title);
                ttl.setTextColor(C_WHITE);
                ttl.setTextSize(12.5f);
                ttl.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
                ttl.setSingleLine(true);
                ttl.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(ttl);
            }
            if (!d.message.isEmpty()) {
                TextView msg = new TextView(this);
                msg.setText(d.message);
                msg.setTextColor(C_MUTED);
                msg.setTextSize(11f);
                msg.setMaxLines(2);
                msg.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(msg);
            }
            card.setOnClickListener(v -> {
                inspectedNotif = d;
                refreshAlertsPane();
            });
            alertsContainer.addView(card, fullWidthLp(dp(6)));
        }
    }

    private void renderNotificationDetail(final AncsProtocol.NotificationDetail d) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        styleRounded(card, C_CARD, dp(14), categoryColor(d.categoryId));

        TextView app = new TextView(this);
        String t = AncsProtocol.formatShortTime(d.rawDate);
        app.setText(d.appName + (t.isEmpty() ? "" : (" · " + t)));
        app.setTextColor(categoryColor(d.categoryId));
        app.setTextSize(11f);
        app.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        card.addView(app);

        if (!d.title.isEmpty()) {
            TextView ttl = new TextView(this);
            ttl.setText(d.title);
            ttl.setTextColor(C_WHITE);
            ttl.setTextSize(14f);
            ttl.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
            ttl.setPadding(0, dp(3), 0, dp(2));
            card.addView(ttl);
        }
        if (!d.subtitle.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(d.subtitle);
            sub.setTextColor(C_MUTED);
            sub.setTextSize(11.5f);
            card.addView(sub);
        }
        if (!d.message.isEmpty()) {
            TextView msg = new TextView(this);
            msg.setText(d.message);
            msg.setTextColor(C_WHITE);
            msg.setTextSize(12f);
            msg.setPadding(0, dp(4), 0, dp(10));
            card.addView(msg);
        }

        if (d.hasPositiveAction()) {
            String posLbl = d.positiveLabel.isEmpty() ? (d.isIncomingCall() ? "Answer" : "Accept") : d.positiveLabel;
            Button pos = makePillButton(posLbl, C_EMERALD, C_INK, 12f);
            pos.setOnClickListener(v -> {
                engine.performNotificationAction(d.uid, true);
                inspectedNotif = null;
                refreshAlertsPane();
            });
            card.addView(pos, fullWidthLp(dp(5)));
        }

        String negLbl = d.negativeLabel.isEmpty() ? "Dismiss on iPhone" : (d.negativeLabel + " on iPhone");
        Button neg = makePillButton(negLbl, C_CARD_HI, C_CORAL, 11.5f);
        neg.setOnClickListener(v -> {
            engine.performNotificationAction(d.uid, false);
            inspectedNotif = null;
            refreshAlertsPane();
        });
        card.addView(neg, fullWidthLp(dp(5)));

        if (!d.appId.isEmpty()) {
            boolean muted = engine.filter.isMuted(d.appId);
            Button mute = makePillButton(muted ? ("Unmute " + d.appName) : ("Mute " + d.appName),
                    C_CARD_HI, C_AMBER, 11f);
            mute.setOnClickListener(v -> {
                boolean nowMuted = engine.filter.toggleMute(d.appId);
                engine.saveFilterPrefs();
                toast(nowMuted ? ("Muted " + d.appName) : ("Unmuted " + d.appName));
                inspectedNotif = null;
                refreshAlertsPane();
            });
            card.addView(mute, fullWidthLp(dp(5)));
        }

        Button back = makePillButton("Back to inbox", C_BG, C_MUTED, 11f);
        back.setOnClickListener(v -> {
            inspectedNotif = null;
            refreshAlertsPane();
        });
        card.addView(back, fullWidthLp(0));

        alertsContainer.addView(card, fullWidthLp(dp(6)));
    }

    private void refreshMediaPane() {
        if (engine.media.hasTrack()) {
            mediaAppTxt.setText(engine.media.playerName.isEmpty() ? "iPhone Media" : engine.media.playerName);
            mediaTitleTxt.setText(engine.media.title.isEmpty() ? "Playing on iPhone" : engine.media.title);
            String sub = engine.media.artist;
            if (!engine.media.album.isEmpty()) {
                sub = sub.isEmpty() ? engine.media.album : (sub + " · " + engine.media.album);
            }
            mediaArtistTxt.setText(sub);
            mediaPlayBtn.setText(engine.media.isPlaying() ? "⏸" : "▶");
        } else {
            mediaAppTxt.setText(engine.amsReady ? "Apple Media Ready" : "Connect iPhone for Media");
            mediaTitleTxt.setText("Nothing Playing");
            mediaArtistTxt.setText("Start music or a podcast on iPhone");
            mediaPlayBtn.setText("▶");
        }
        int volPct = Math.round(engine.media.volume01 * 100f);
        mediaVolBar.setProgress(volPct);
        mediaVolTxt.setText("Volume " + volPct + "%");
    }

    private void refreshSetupPane() {
        pairBtn.setText(engine.state == IosBridgeEngine.State.CONNECTED ? "Re-pair iPhone" : "Pair iPhone");
        pauseBtn.setText(engine.state == IosBridgeEngine.State.IDLE ? "Resume" : "Pause");

        if (engine.filter.isQuietHoursEnabled()) {
            quietBtn.setText(String.format(Locale.US, "Quiet: %02d:00–%02d:00",
                    engine.filter.getQuietStartHour(), engine.filter.getQuietEndHour()));
            quietBtn.setTextColor(C_AMBER);
        } else {
            quietBtn.setText("Quiet Hours: Off");
            quietBtn.setTextColor(C_WHITE);
        }
        quietCallsBtn.setText("Calls in Quiet: " + (engine.filter.isAllowCallsInQuiet() ? "Allow" : "Silent"));
        quietCallsBtn.setTextColor(engine.filter.isAllowCallsInQuiet() ? C_EMERALD : C_MUTED);
        vibBtn.setText("Buzz: " + engine.vibrationMode.label);
        autoBtn.setText("Auto: " + (engine.autoReconnect ? "On" : "Off"));
        autoBtn.setTextColor(engine.autoReconnect ? C_EMERALD : C_MUTED);

        boolean offGridInstalled = isOffGridWatchInstalled();
        offGridBtn.setText(offGridInstalled ? "Open OffGrid Watch" : "Get OffGrid Watch on Play");
        offGridBtn.setTextColor(offGridInstalled ? C_EMERALD : C_CYAN);
        styleRounded(offGridBtn, C_CARD_HI, dp(16), offGridInstalled ? C_EMERALD : C_CYAN);

        muteAppsContainer.removeAllViews();
        Map<String, String> known = engine.getKnownAppsSnapshot();
        if (known.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("Apps appear here automatically as iPhone alerts arrive.");
            empty.setTextColor(C_DIM);
            empty.setTextSize(10.5f);
            empty.setPadding(dp(6), dp(2), dp(6), dp(4));
            muteAppsContainer.addView(empty);
        } else {
            for (final Map.Entry<String, String> e : known.entrySet()) {
                boolean muted = engine.filter.isMuted(e.getKey());
                Button ab = makePillButton(
                        e.getValue() + "  ·  " + (muted ? "Muted" : "Active"),
                        C_CARD, muted ? C_AMBER : C_WHITE, 11f);
                ab.setOnClickListener(v -> {
                    engine.filter.toggleMute(e.getKey());
                    engine.saveFilterPrefs();
                    refreshSetupPane();
                });
                muteAppsContainer.addView(ab, fullWidthLp(dp(4)));
            }
        }

        StringBuilder d = new StringBuilder();
        d.append("State: ").append(engine.state.label).append('\n');
        d.append("ANCS:  ").append(engine.ancsReady ? "Ready" : "Waiting")
         .append("  |  AMS: ").append(engine.amsReady ? "Ready" : "Waiting").append('\n');
        d.append("iPhone: ").append(engine.iphoneBatteryPct >= 0 ? (engine.iphoneBatteryPct + "%") : "--")
         .append("  |  Rx: ").append(engine.rxNotificationsTotal);
        if (engine.gattCacheRefreshCount > 0) {
            d.append("\nCache Fix: ").append(engine.gattCacheRefreshCount);
        }
        if (engine.lastDiagnosticHint != null && !engine.lastDiagnosticHint.isEmpty()) {
            d.append("\nHint: ").append(engine.lastDiagnosticHint);
        }
        diagTxt.setText(d.toString());
    }

    private void cycleQuietPreset() {
        if (!engine.filter.isQuietHoursEnabled()) {
            engine.filter.setQuietHours(true, 22, 7, engine.filter.isAllowCallsInQuiet());
        } else if (engine.filter.getQuietStartHour() == 22) {
            engine.filter.setQuietHours(true, 23, 7, engine.filter.isAllowCallsInQuiet());
        } else if (engine.filter.getQuietStartHour() == 23) {
            engine.filter.setQuietHours(true, 21, 8, engine.filter.isAllowCallsInQuiet());
        } else {
            engine.filter.setQuietHours(false, 22, 7, engine.filter.isAllowCallsInQuiet());
        }
        engine.saveFilterPrefs();
        refreshSetupPane();
    }

    private void injectSampleNotification() {
        long uid = System.currentTimeMillis() & 0x7FFFFFFFL;
        AncsProtocol.NotificationDetail sample = new AncsProtocol.NotificationDetail(
                uid, AncsProtocol.CAT_SOCIAL,
                AncsProtocol.FLAG_NEGATIVE_ACTION,
                "com.apple.MobileSMS", "Messages",
                "Alex (Sample)", "",
                "Meet by the riverfront at 5:30?",
                "20261218T141500", "", "Clear",
                System.currentTimeMillis()
        );
        engine.notifications.add(0, sample);
        inspectedNotif = null;
        selectTab(TAB_ALERTS);
        toast("Sample alert added");
    }

    // ------------------------------------------------------------------ Permissions

    private String[] requiredBluetoothPermissions() {
        List<String> list = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            list.add(Manifest.permission.BLUETOOTH_ADVERTISE);
            list.add(Manifest.permission.BLUETOOTH_CONNECT);
            list.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return list.toArray(new String[0]);
    }

    private boolean hasAllBluetoothPermissions() {
        for (String p : requiredBluetoothPermissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void requestPermissionsAndStart(boolean pairMode) {
        if (hasAllBluetoothPermissions()) {
            AncsBridgeService.start(this, pairMode);
            if (pairMode) toast("Open iPhone Settings › Bluetooth");
            return;
        }
        pendingStartPairAfterPerm = pairMode;
        pendingShutterAfterPerm = false;
        requestPermissions(requiredBluetoothPermissions(), REQ_BT_PERMS);
    }

    private void requestBluetoothPermissionsOnly() {
        if (hasAllBluetoothPermissions()) {
            CameraShutterEngine.get(this).start();
            shutterBuilder.refresh();
            return;
        }
        requestPermissions(requiredBluetoothPermissions(), REQ_BT_PERMS);
    }

    private void requestFitnessPermissions() {
        String[] perms = {
                Manifest.permission.BODY_SENSORS,
                Manifest.permission.ACTIVITY_RECOGNITION,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
        };
        requestPermissions(perms, REQ_FITNESS_PERMS);
    }

    private void requestMicPermission() {
        requestPermissions(new String[]{ Manifest.permission.RECORD_AUDIO }, REQ_MIC_PERM);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT_PERMS) {
            if (hasAllBluetoothPermissions()) {
                if (pendingShutterAfterPerm) {
                    pendingShutterAfterPerm = false;
                    CameraShutterEngine.get(this).start();
                    shutterBuilder.refresh();
                } else {
                    AncsBridgeService.start(this, pendingStartPairAfterPerm);
                }
            } else {
                toast("Grant Bluetooth & Notification permissions");
            }
        } else if (requestCode == REQ_FITNESS_PERMS) {
            fitnessBuilder.refresh();
        } else if (requestCode == REQ_MIC_PERM) {
            memoBuilder.refresh();
        }
    }

    // ------------------------------------------------------------------ Engine Listener

    @Override
    public void onStateChanged() {
        runOnUiThread(this::refreshUi);
    }

    @Override
    public void onNotificationAlert(AncsProtocol.NotificationDetail detail, BridgeFilter.Decision decision) {
        runOnUiThread(this::refreshUi);
    }

    @Override
    public void onNotificationRemoved(long uid) {
        runOnUiThread(() -> {
            if (inspectedNotif != null && inspectedNotif.uid == uid) inspectedNotif = null;
            refreshUi();
        });
    }

    // ------------------------------------------------------------------ Widget Helpers

    private ScrollView makeRoundScrollView() {
        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        sv.setFocusable(true);
        sv.setFocusableInTouchMode(true);
        return sv;
    }

    private TextView makeSectionHeader(String title) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(C_MUTED);
        tv.setTextSize(10.5f);
        tv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        tv.setPadding(dp(4), dp(4), dp(4), dp(4));
        return tv;
    }

    private Button makePillButton(String text, int bg, int fg, float textSp) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(textSp);
        b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), dp(9), dp(10), dp(9));
        styleRounded(b, bg, dp(16), C_LINE);
        return b;
    }

    private Button makeCircleButton(String text, int bg, int fg, int sizeDp) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(15f);
        b.setPadding(0, 0, 0, 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        styleRounded(b, bg, dp(sizeDp / 2f), bg);
        return b;
    }

    private void styleRounded(View v, int fill, int radiusPx, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeCol != fill) d.setStroke(dp(1), strokeCol);
        v.setBackground(d);
    }

    private LinearLayout.LayoutParams fullWidthLp(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, bottomMarginPx);
        return lp;
    }

    private LinearLayout.LayoutParams weightMarginLp(float w, int sidePx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.setMargins(sidePx, 0, sidePx, 0);
        return lp;
    }

    private LinearLayout.LayoutParams marginLp(int w, int h, int sidePx, int vPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.setMargins(sidePx, vPx, sidePx, vPx);
        return lp;
    }

    private static int categoryColor(int categoryId) {
        switch (categoryId) {
            case AncsProtocol.CAT_INCOMING_CALL: return C_EMERALD;
            case AncsProtocol.CAT_MISSED_CALL:   return C_CORAL;
            case AncsProtocol.CAT_SOCIAL:        return C_CYAN;
            case AncsProtocol.CAT_EMAIL:         return C_VIOLET;
            case AncsProtocol.CAT_SCHEDULE:      return C_AMBER;
            default:                             return C_CYAN;
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
