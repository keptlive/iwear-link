package com.iwearlink.watch;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * Self-contained round-AMOLED Wear OS UI pane for the Bluetooth HID iPhone Camera Shutter
 * and Presentation Clicker.
 *
 * <p>Uses lazy HID lifecycle via {@link #onTabSelected()}, {@link #onTabUnselected()},
 * {@link #onResume()}, {@link #onPause()}, and {@link #onDestroy()} so the watch only holds
 * a Bluetooth HID keyboard connection when the Shutter tab is active (preventing iOS from
 * hiding the iPhone's virtual keyboard while the user is on other tabs or away from the app).
 */
public final class ShutterPaneBuilder implements CameraShutterEngine.Listener {

    private static final int C_BG      = 0xFF000000;
    private static final int C_CARD    = 0xFF121821;
    private static final int C_CARD_HI = 0xFF1C2736;
    private static final int C_LINE    = 0xFF263547;
    private static final int C_WHITE   = 0xFFF2F6FA;
    private static final int C_MUTED   = 0xFF8EA1B5;
    private static final int C_CYAN    = 0xFF38BDF8;
    private static final int C_EMERALD = 0xFF34D399;
    private static final int C_AMBER   = 0xFFF59E0B;
    private static final int C_CORAL   = 0xFFEF4444;
    private static final int C_INK     = 0xFF061018;

    private static final String[] TIMER_LABELS = { "Now", "3s", "5s", "10s" };
    private static final String[] BURST_LABELS = { "1x", "3x", "5x" };

    private final Activity activity;
    private final Runnable onRequestBtPermission;
    private final CameraShutterEngine engine;

    private boolean destroyed = false;
    private boolean tabSelected = false;
    private boolean hostPickerExpanded = false;
    private int refreshGen = 0;

    // Views
    private ScrollView rootView;
    private LinearLayout connCard;
    private TextView connBadgeTxt;
    private TextView connSubTxt;
    private Button hostPickerBtn;
    private Button reconnectBtn;
    private Button pairDiscoverableBtn;
    private LinearLayout hostListContainer;

    private FrameLayout shutterOuterRing;
    private LinearLayout shutterInnerDisc;
    private TextView shutterPrimaryTxt;
    private TextView shutterSubTxt;

    private final Button[] timerChips = new Button[HidDescriptor.TIMER_OPTIONS_SEC.length];
    private final Button[] burstChips = new Button[HidDescriptor.BURST_OPTIONS.length];

    private Button slidePrevBtn;
    private Button slideNextBtn;
    private Button slideBlackBtn;

    public ShutterPaneBuilder(Activity activity, Runnable onRequestBtPermission) {
        this.activity = activity;
        this.onRequestBtPermission = onRequestBtPermission;
        this.engine = CameraShutterEngine.get(activity);
    }

    /**
     * Builds the circular-inset ScrollView pane without eagerly starting the HID profile.
     * HID is started lazily when {@link #onTabSelected()} or {@link #onResume()} (while selected) runs.
     */
    public View build() {
        destroyed = false;

        rootView = new ScrollView(activity);
        rootView.setBackgroundColor(C_BG);
        rootView.setVerticalScrollBarEnabled(false);
        rootView.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        rootView.setFocusable(true);
        rootView.setFocusableInTouchMode(true);

        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(4), dp(2), dp(4), dp(36));

        // 1. Live Connection Badge + Bonded Host Picker / Reconnect / Pair Discoverable
        col.addView(buildConnectionCard(), fullWidthLp(dp(10)));

        // 2. Giant 96dp Tactile Circular SHUTTER Button
        col.addView(buildShutterHero(), centerWrapLp(dp(2), dp(10)));

        // 3. Timer Selector Chips (Now | 3s | 5s | 10s)
        col.addView(makeSectionLabel("TIMER"), fullWidthLp(dp(3)));
        col.addView(buildTimerRow(), fullWidthLp(dp(8)));

        // 4. Burst Toggle (1x | 3x | 5x)
        col.addView(makeSectionLabel("BURST"), fullWidthLp(dp(3)));
        col.addView(buildBurstRow(), fullWidthLp(dp(10)));

        // 5. Compact Presentation Clicker Card (◀ Prev | Next ▶ | Black)
        col.addView(buildPresentationCard(), fullWidthLp(dp(10)));

        // 6. Short 2-line iPhone Camera tip
        TextView tip = new TextView(activity);
        tip.setText("Open iPhone Camera app. Watch sends Bluetooth Volume-Up shutter — no iPhone app needed.");
        tip.setTextColor(C_MUTED);
        tip.setTextSize(10f);
        tip.setGravity(Gravity.CENTER);
        tip.setLineSpacing(dp(2), 1.0f);
        tip.setPadding(dp(8), dp(2), dp(8), dp(6));
        col.addView(tip, fullWidthLp(0));

        rootView.addView(col, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        engine.addListener(this);
        refresh();
        return rootView;
    }

    // ------------------------------------------------------------------ Lazy HID Lifecycle

    /** Called when the user selects the Shutter tab: starts HID if BT Connect permission is granted. */
    public void onTabSelected() {
        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        tabSelected = true;
        engine.addListener(this);
        int before = refreshGen;
        if (engine.hasBluetoothPermission()) {
            engine.start();
        }
        if (refreshGen == before) {
            refresh();
        }
    }

    /**
     * Called when the user leaves the Shutter tab: stops HID immediately (unless a countdown or
     * burst is currently active) so iOS restores the iPhone on-screen virtual keyboard.
     */
    public void onTabUnselected() {
        tabSelected = false;
        if (destroyed) return;
        if (!engine.isCountdownOrBurstActive()) {
            engine.stop();
        }
    }

    /** Called from Activity.onResume(): attaches listener, refreshes UI, and starts HID if selected. */
    public void onResume() {
        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        engine.addListener(this);
        int before = refreshGen;
        if (tabSelected && engine.hasBluetoothPermission()) {
            engine.start();
        }
        if (refreshGen == before) {
            refresh();
        }
    }

    /** Called from Activity.onPause(): detaches listener and stops HID if no countdown/burst is active. */
    public void onPause() {
        engine.removeListener(this);
        if (!engine.isCountdownOrBurstActive()) {
            engine.stop();
        }
    }

    /** Detaches listeners and releases the HID profile cleanly unless undergoing a config change. */
    public void onDestroy() {
        if (destroyed) return;
        destroyed = true;
        tabSelected = false;
        engine.removeListener(this);
        if (!activity.isChangingConfigurations()) {
            engine.cancelCountdown();
            engine.stop();
        }
    }

    /** Refreshes all connection indicators, shutter button state, chips, and host picker rows. */
    public void refresh() {
        if (destroyed || rootView == null || activity.isFinishing() || activity.isDestroyed()) return;
        refreshGen++;

        boolean hasPerm = engine.hasBluetoothPermission();
        boolean connected = engine.hostConnected;
        boolean connecting = engine.hostConnecting;
        int cd = engine.countdownRemainingSec;
        boolean bursting = engine.burstInProgress;

        // 1. Connection badge card
        if (connected) {
            String hostName = (engine.connectedHostName != null && !engine.connectedHostName.isEmpty())
                    ? engine.connectedHostName
                    : "HID Host";
            connBadgeTxt.setText("● " + hostName + " Ready");
            connBadgeTxt.setTextColor(C_EMERALD);
            styleRounded(connCard, C_CARD, dp(14), C_EMERALD);
        } else if (connecting) {
            connBadgeTxt.setText("◌ Connecting HID…");
            connBadgeTxt.setTextColor(C_AMBER);
            styleRounded(connCard, C_CARD, dp(14), C_AMBER);
        } else {
            connBadgeTxt.setText("Connect to iPhone Bluetooth");
            connBadgeTxt.setTextColor(C_AMBER);
            styleRounded(connCard, C_CARD, dp(14), C_LINE);
        }

        StringBuilder sub = new StringBuilder();
        sub.append(engine.statusText != null ? engine.statusText : "");
        if (engine.shotsTaken > 0) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(engine.shotsTaken).append(engine.shotsTaken == 1 ? " shot" : " shots");
        }
        connSubTxt.setText(sub.toString());

        hostPickerBtn.setText(hostPickerExpanded ? "Hosts ▴" : "Hosts ▾");
        if (!hasPerm) {
            reconnectBtn.setText("Grant BT");
            styleRounded(reconnectBtn, C_CYAN, dp(12), C_CYAN);
            reconnectBtn.setTextColor(C_INK);
        } else if (connected) {
            reconnectBtn.setText("Disconnect");
            styleRounded(reconnectBtn, C_CARD_HI, dp(12), C_LINE);
            reconnectBtn.setTextColor(C_MUTED);
        } else {
            reconnectBtn.setText("Reconnect");
            styleRounded(reconnectBtn, C_EMERALD, dp(12), C_EMERALD);
            reconnectBtn.setTextColor(C_INK);
        }

        pairDiscoverableBtn.setVisibility((!connected || hostPickerExpanded) ? View.VISIBLE : View.GONE);

        rebuildHostPickerList(hasPerm);

        // 2. Giant 96dp circular SHUTTER button
        if (cd > 0) {
            int ringColor = HidDescriptor.isCountdownHapticTick(cd) ? C_CORAL : C_AMBER;
            styleOval(shutterOuterRing, C_BG, dp(3.5f), ringColor);
            styleOval(shutterInnerDisc, ringColor, 0, ringColor);
            shutterPrimaryTxt.setText(String.valueOf(cd));
            shutterPrimaryTxt.setTextSize(32f);
            shutterPrimaryTxt.setTextColor(C_INK);
            shutterSubTxt.setText("TAP CANCEL");
            shutterSubTxt.setTextColor(C_INK);
        } else if (bursting) {
            styleOval(shutterOuterRing, C_BG, dp(3.5f), C_CYAN);
            styleOval(shutterInnerDisc, C_CYAN, 0, C_CYAN);
            shutterPrimaryTxt.setText("BURST");
            shutterPrimaryTxt.setTextSize(13f);
            shutterPrimaryTxt.setTextColor(C_INK);
            shutterSubTxt.setText("TAP STOP");
            shutterSubTxt.setTextColor(C_INK);
        } else if (connected) {
            styleOval(shutterOuterRing, C_BG, dp(3.5f), C_EMERALD);
            styleOval(shutterInnerDisc, C_EMERALD, 0, C_EMERALD);
            shutterPrimaryTxt.setText("SHUTTER");
            shutterPrimaryTxt.setTextSize(12.5f);
            shutterPrimaryTxt.setTextColor(C_INK);
            shutterSubTxt.setText(formatShutterModeTag());
            shutterSubTxt.setTextColor(C_INK);
        } else {
            styleOval(shutterOuterRing, C_BG, dp(3f), C_CYAN);
            styleOval(shutterInnerDisc, C_CARD_HI, dp(1.5f), C_CYAN);
            shutterPrimaryTxt.setText("SHUTTER");
            shutterPrimaryTxt.setTextSize(12f);
            shutterPrimaryTxt.setTextColor(C_WHITE);
            shutterSubTxt.setText(hasPerm ? "CONNECT" : "ALLOW BT");
            shutterSubTxt.setTextColor(C_CYAN);
        }

        // 3. Timer selector chips
        for (int i = 0; i < timerChips.length; i++) {
            boolean active = (engine.selectedDelaySec == HidDescriptor.TIMER_OPTIONS_SEC[i]);
            Button b = timerChips[i];
            styleRounded(b, active ? C_CYAN : C_CARD, dp(12), active ? C_CYAN : C_LINE);
            b.setTextColor(active ? C_INK : C_MUTED);
        }

        // 4. Burst toggle chips
        for (int i = 0; i < burstChips.length; i++) {
            boolean active = (engine.selectedBurst == HidDescriptor.BURST_OPTIONS[i]);
            Button b = burstChips[i];
            styleRounded(b, active ? C_EMERALD : C_CARD, dp(12), active ? C_EMERALD : C_LINE);
            b.setTextColor(active ? C_INK : C_MUTED);
        }

        // 5. Presentation clicker emphasis
        float clickerAlpha = connected ? 1.0f : 0.72f;
        slidePrevBtn.setAlpha(clickerAlpha);
        slideNextBtn.setAlpha(clickerAlpha);
        slideBlackBtn.setAlpha(clickerAlpha);
    }

    @Override
    public void onShutterStateChanged() {
        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
            refresh();
        });
    }

    // ------------------------------------------------------------------ Section Builders

    private View buildConnectionCard() {
        connCard = new LinearLayout(activity);
        connCard.setOrientation(LinearLayout.VERTICAL);
        connCard.setPadding(dp(10), dp(8), dp(10), dp(8));
        styleRounded(connCard, C_CARD, dp(14), C_LINE);

        connBadgeTxt = new TextView(activity);
        connBadgeTxt.setTextSize(11f);
        connBadgeTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        connBadgeTxt.setGravity(Gravity.CENTER);
        connBadgeTxt.setSingleLine(true);
        connBadgeTxt.setEllipsize(TextUtils.TruncateAt.END);
        connCard.addView(connBadgeTxt, fullWidthLp(dp(2)));

        connSubTxt = new TextView(activity);
        connSubTxt.setTextColor(C_MUTED);
        connSubTxt.setTextSize(9.5f);
        connSubTxt.setGravity(Gravity.CENTER);
        connSubTxt.setSingleLine(true);
        connSubTxt.setEllipsize(TextUtils.TruncateAt.END);
        connCard.addView(connSubTxt, fullWidthLp(dp(6)));

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER);

        hostPickerBtn = makeCompactButton("Hosts ▾", C_CARD_HI, C_WHITE, 10f);
        hostPickerBtn.setOnClickListener(v -> {
            if (!engine.hasBluetoothPermission()) {
                requestBtPermission();
                return;
            }
            hostPickerExpanded = !hostPickerExpanded;
            refresh();
        });

        reconnectBtn = makeCompactButton("Reconnect", C_EMERALD, C_INK, 10f);
        reconnectBtn.setOnClickListener(v -> {
            if (!engine.hasBluetoothPermission()) {
                requestBtPermission();
                return;
            }
            if (engine.hostConnected) {
                engine.disconnectHost();
            } else {
                boolean started = engine.reconnectPreferredHost();
                if (!started && !hostPickerExpanded) {
                    hostPickerExpanded = true;
                    refresh();
                }
            }
        });

        btnRow.addView(hostPickerBtn, weightMarginLp(1f, dp(3)));
        btnRow.addView(reconnectBtn, weightMarginLp(1.2f, dp(3)));
        connCard.addView(btnRow, fullWidthLp(0));

        pairDiscoverableBtn = makeCompactButton("Pair iPhone (Discoverable)", C_CARD_HI, C_CYAN, 10f);
        styleRounded(pairDiscoverableBtn, C_CARD_HI, dp(12), C_CYAN);
        pairDiscoverableBtn.setSingleLine(true);
        pairDiscoverableBtn.setEllipsize(TextUtils.TruncateAt.END);
        pairDiscoverableBtn.setOnClickListener(v -> launchDiscoverablePairing());
        LinearLayout.LayoutParams pairLp = fullWidthLp(0);
        pairLp.topMargin = dp(6);
        connCard.addView(pairDiscoverableBtn, pairLp);

        hostListContainer = new LinearLayout(activity);
        hostListContainer.setOrientation(LinearLayout.VERTICAL);
        hostListContainer.setVisibility(View.GONE);
        LinearLayout.LayoutParams hlLp = fullWidthLp(0);
        hlLp.topMargin = dp(6);
        connCard.addView(hostListContainer, hlLp);

        return connCard;
    }

    private void rebuildHostPickerList(boolean hasPerm) {
        hostListContainer.removeAllViews();
        if (!hostPickerExpanded) {
            hostListContainer.setVisibility(View.GONE);
            return;
        }
        hostListContainer.setVisibility(View.VISIBLE);

        if (!hasPerm) {
            Button grant = makeCompactButton("Grant Bluetooth Permission", C_CYAN, C_INK, 10f);
            grant.setOnClickListener(v -> requestBtPermission());
            hostListContainer.addView(grant, fullWidthLp(dp(3)));
            return;
        }

        List<BluetoothDevice> hosts = engine.getBondedHosts();
        String activeAddr = engine.getConnectedHostAddress();

        if (hosts.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No paired Bluetooth hosts found. Tap Pair iPhone (Discoverable) above, then connect in iPhone Settings › Bluetooth.");
            empty.setTextColor(C_MUTED);
            empty.setTextSize(9.5f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(4), dp(2), dp(4), dp(5));
            hostListContainer.addView(empty, fullWidthLp(dp(4)));

            Button btSettings = makeCompactButton("Open Bluetooth Settings", C_CARD_HI, C_MUTED, 10f);
            btSettings.setOnClickListener(v -> openBluetoothSettings());
            hostListContainer.addView(btSettings, fullWidthLp(0));
            return;
        }

        int shown = Math.min(hosts.size(), 5);
        for (int i = 0; i < shown; i++) {
            final BluetoothDevice dev = hosts.get(i);
            String name = CameraShutterEngine.safeDeviceName(dev);
            boolean isBleOnly = !CameraShutterEngine.isHidCapableDeviceType(
                    CameraShutterEngine.safeDeviceType(dev));
            boolean isActive = engine.hostConnected
                    && dev.getAddress() != null
                    && dev.getAddress().equals(activeAddr);

            String label;
            if (isActive) {
                label = "● " + name;
            } else if (isBleOnly) {
                label = name + " (BLE only)";
            } else {
                label = name;
            }

            int bg = isActive ? C_CARD_HI : C_BG;
            int fg = isActive ? C_EMERALD : (isBleOnly ? C_MUTED : C_WHITE);
            int stroke = isActive ? C_EMERALD : C_LINE;

            Button row = makeCompactButton(label, bg, fg, 10f);
            row.setSingleLine(true);
            row.setEllipsize(TextUtils.TruncateAt.END);
            styleRounded(row, bg, dp(10), stroke);
            row.setOnClickListener(v -> {
                if (isBleOnly) {
                    engine.connectToHost(dev);
                    toast("BLE-only bond — tap Pair iPhone (Discoverable)");
                } else {
                    hostPickerExpanded = false;
                    int before = refreshGen;
                    engine.connectToHost(dev);
                    if (refreshGen == before) {
                        refresh();
                    }
                }
            });
            hostListContainer.addView(row, fullWidthLp(dp(4)));
        }

        Button btSettings = makeCompactButton("+ Watch Bluetooth Settings", C_CARD_HI, C_MUTED, 9.5f);
        btSettings.setOnClickListener(v -> openBluetoothSettings());
        hostListContainer.addView(btSettings, fullWidthLp(0));
    }

    private View buildShutterHero() {
        int outerPx = dp(96);
        int innerPx = dp(80);

        shutterOuterRing = new FrameLayout(activity);
        shutterOuterRing.setClickable(true);
        shutterOuterRing.setFocusable(true);
        shutterOuterRing.setContentDescription("Camera Shutter");
        styleOval(shutterOuterRing, C_BG, dp(3.5f), C_EMERALD);

        shutterInnerDisc = new LinearLayout(activity);
        shutterInnerDisc.setOrientation(LinearLayout.VERTICAL);
        shutterInnerDisc.setGravity(Gravity.CENTER);
        styleOval(shutterInnerDisc, C_EMERALD, 0, C_EMERALD);

        shutterPrimaryTxt = new TextView(activity);
        shutterPrimaryTxt.setText("SHUTTER");
        shutterPrimaryTxt.setTextColor(C_INK);
        shutterPrimaryTxt.setTextSize(12.5f);
        shutterPrimaryTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        shutterPrimaryTxt.setGravity(Gravity.CENTER);
        shutterInnerDisc.addView(shutterPrimaryTxt);

        shutterSubTxt = new TextView(activity);
        shutterSubTxt.setText("NOW · 1X");
        shutterSubTxt.setTextColor(C_INK);
        shutterSubTxt.setTextSize(9f);
        shutterSubTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        shutterSubTxt.setGravity(Gravity.CENTER);
        shutterInnerDisc.addView(shutterSubTxt);

        FrameLayout.LayoutParams innerLp = new FrameLayout.LayoutParams(innerPx, innerPx, Gravity.CENTER);
        shutterOuterRing.addView(shutterInnerDisc, innerLp);

        shutterOuterRing.setLayoutParams(new LinearLayout.LayoutParams(outerPx, outerPx));
        shutterOuterRing.setOnClickListener(v -> onShutterTapped());
        return shutterOuterRing;
    }

    private View buildTimerRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);

        for (int i = 0; i < HidDescriptor.TIMER_OPTIONS_SEC.length; i++) {
            final int delaySec = HidDescriptor.TIMER_OPTIONS_SEC[i];
            Button chip = makeCompactButton(TIMER_LABELS[i], C_CARD, C_MUTED, 10.5f);
            chip.setOnClickListener(v -> engine.setSelectedDelaySec(delaySec));
            timerChips[i] = chip;
            row.addView(chip, weightMarginLp(1f, dp(2)));
        }
        return row;
    }

    private View buildBurstRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);

        for (int i = 0; i < HidDescriptor.BURST_OPTIONS.length; i++) {
            final int burst = HidDescriptor.BURST_OPTIONS[i];
            Button chip = makeCompactButton(BURST_LABELS[i], C_CARD, C_MUTED, 10.5f);
            chip.setOnClickListener(v -> engine.setSelectedBurst(burst));
            burstChips[i] = chip;
            row.addView(chip, weightMarginLp(1f, dp(2.5f)));
        }
        return row;
    }

    private View buildPresentationCard() {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(9), dp(8), dp(9), dp(9));
        styleRounded(card, C_CARD, dp(14), C_LINE);

        TextView title = new TextView(activity);
        title.setText("PRESENTATION CLICKER");
        title.setTextColor(C_MUTED);
        title.setTextSize(9.5f);
        title.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        card.addView(title, fullWidthLp(dp(6)));

        LinearLayout navRow = new LinearLayout(activity);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setGravity(Gravity.CENTER);

        slidePrevBtn = makeCompactButton("◀ Prev", C_CARD_HI, C_WHITE, 11f);
        slidePrevBtn.setPadding(dp(6), dp(9), dp(6), dp(9));
        slidePrevBtn.setOnClickListener(v -> runProtectedHidAction(() -> engine.sendSlidePrev()));

        slideNextBtn = makeCompactButton("Next ▶", C_CYAN, C_INK, 11f);
        slideNextBtn.setPadding(dp(6), dp(9), dp(6), dp(9));
        styleRounded(slideNextBtn, C_CYAN, dp(12), C_CYAN);
        slideNextBtn.setOnClickListener(v -> runProtectedHidAction(() -> engine.sendSlideNext()));

        navRow.addView(slidePrevBtn, weightMarginLp(1f, dp(3)));
        navRow.addView(slideNextBtn, weightMarginLp(1.25f, dp(3)));
        card.addView(navRow, fullWidthLp(dp(6)));

        slideBlackBtn = makeCompactButton("Black", C_CARD_HI, C_AMBER, 10.5f);
        slideBlackBtn.setPadding(dp(8), dp(7), dp(8), dp(7));
        slideBlackBtn.setOnClickListener(v -> runProtectedHidAction(() -> engine.sendSlideBlackout()));
        card.addView(slideBlackBtn, fullWidthLp(0));

        return card;
    }

    // ------------------------------------------------------------------ Interactions

    private void onShutterTapped() {
        animateShutterPulse();

        if (engine.isCountdownOrBurstActive()) {
            engine.cancelCountdown();
            return;
        }
        if (!engine.hasBluetoothPermission()) {
            requestBtPermission();
            return;
        }
        if (!engine.hostConnected) {
            hostPickerExpanded = true;
            int before = refreshGen;
            engine.reconnectPreferredHost();
            if (refreshGen == before) {
                refresh();
            }
            toast("Connect iPhone Bluetooth first");
            return;
        }

        if (engine.selectedDelaySec == 0 && engine.selectedBurst == 1) {
            engine.snapNow();
        } else {
            engine.triggerWithTimer(engine.selectedDelaySec, engine.selectedBurst);
        }
    }

    private void runProtectedHidAction(Runnable action) {
        if (!engine.hasBluetoothPermission()) {
            requestBtPermission();
            return;
        }
        if (!engine.hostConnected) {
            hostPickerExpanded = true;
            int before = refreshGen;
            engine.reconnectPreferredHost();
            if (refreshGen == before) {
                refresh();
            }
            toast("Connect to iPhone / Mac first");
            return;
        }
        action.run();
    }

    private void launchDiscoverablePairing() {
        if (!engine.hasBluetoothPermission()) {
            requestBtPermission();
            return;
        }
        engine.start();
        try {
            Intent discoverable = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
            discoverable.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120);
            activity.startActivity(discoverable);
            toast("Open iPhone Settings › Bluetooth & tap this watch");
        } catch (Exception e) {
            openBluetoothSettings();
        }
    }

    private void requestBtPermission() {
        if (onRequestBtPermission != null) {
            onRequestBtPermission.run();
        } else {
            toast("Grant Bluetooth permission in Settings");
        }
    }

    private void openBluetoothSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            toast("Open Watch Settings › Bluetooth");
        }
    }

    private void animateShutterPulse() {
        if (destroyed || shutterOuterRing == null) return;
        shutterOuterRing.animate()
                .scaleX(0.92f)
                .scaleY(0.92f)
                .setDuration(65)
                .withEndAction(() -> {
                    if (!destroyed && shutterOuterRing != null
                            && !activity.isFinishing() && !activity.isDestroyed()) {
                        shutterOuterRing.animate().scaleX(1f).scaleY(1f).setDuration(90).start();
                    }
                })
                .start();
    }

    private String formatShutterModeTag() {
        String t = engine.selectedDelaySec == 0 ? "NOW" : (engine.selectedDelaySec + "S");
        return t + " · " + engine.selectedBurst + "X";
    }

    // ------------------------------------------------------------------ Widget Helpers

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, activity.getResources().getDisplayMetrics()));
    }

    private TextView makeSectionLabel(String title) {
        TextView tv = new TextView(activity);
        tv.setText(title);
        tv.setTextColor(C_MUTED);
        tv.setTextSize(9.5f);
        tv.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private Button makeCompactButton(String text, int bg, int fg, float textSp) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fg);
        b.setTextSize(textSp);
        b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(6), dp(6), dp(6), dp(6));
        styleRounded(b, bg, dp(12), C_LINE);
        return b;
    }

    private void styleRounded(View v, int fill, int radiusPx, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokeCol != fill) d.setStroke(dp(1), strokeCol);
        v.setBackground(d);
    }

    private void styleOval(View v, int fill, int strokePx, int strokeCol) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        if (strokePx > 0) d.setStroke(strokePx, strokeCol);
        v.setBackground(d);
    }

    private LinearLayout.LayoutParams fullWidthLp(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, bottomMarginPx);
        return lp;
    }

    private LinearLayout.LayoutParams centerWrapLp(int topPx, int bottomPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(96), dp(96));
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.setMargins(0, topPx, 0, bottomPx);
        return lp;
    }

    private LinearLayout.LayoutParams weightMarginLp(float w, int sidePx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
        lp.setMargins(sidePx, 0, sidePx, 0);
        return lp;
    }

    private void toast(String msg) {
        if (destroyed || activity.isFinishing() || activity.isDestroyed()) return;
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }
}
