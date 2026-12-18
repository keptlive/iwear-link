package com.iwearlink.watch;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Full-screen round Wear OS incoming iPhone call overlay.
 * Wakes the AMOLED screen and wires Answer / Decline directly to Apple ANCS PerformNotificationAction.
 */
public final class IncomingCallActivity extends Activity implements IosBridgeEngine.Listener {

    private IosBridgeEngine engine;
    private long callUid = -1L;
    private TextView callerTxt, subTxt;

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        engine = IosBridgeEngine.get(this);
        callUid = getIntent().getLongExtra(AncsBridgeService.EXTRA_UID, -1L);
        AncsProtocol.NotificationDetail call = resolveCall();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);
        root.setGravity(Gravity.CENTER);
        root.setPadding(dp(22), dp(24), dp(22), dp(22));

        TextView badge = new TextView(this);
        badge.setText("Incoming Call");
        badge.setTextColor(0xFF34D399);
        badge.setTextSize(11.5f);
        badge.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        root.addView(badge);

        callerTxt = new TextView(this);
        callerTxt.setText(call != null && !call.title.isEmpty() ? call.title : "iPhone Caller");
        callerTxt.setTextColor(0xFFF2F6FA);
        callerTxt.setTextSize(18f);
        callerTxt.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        callerTxt.setGravity(Gravity.CENTER);
        callerTxt.setMaxLines(2);
        callerTxt.setEllipsize(TextUtils.TruncateAt.END);
        callerTxt.setPadding(0, dp(8), 0, dp(4));
        root.addView(callerTxt);

        subTxt = new TextView(this);
        subTxt.setText(call != null ? call.appName : "Phone");
        subTxt.setTextColor(0xFF8EA1B5);
        subTxt.setTextSize(11.5f);
        subTxt.setGravity(Gravity.CENTER);
        subTxt.setPadding(0, 0, 0, dp(16));
        root.addView(subTxt);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);

        Button decline = makeRoundAction("✕", 0xFFEF4444, 0xFFFFFFFF);
        decline.setContentDescription("Decline call");
        decline.setOnClickListener(v -> {
            if (callUid >= 0) engine.performNotificationAction(callUid, false);
            finish();
        });

        Button answer = makeRoundAction("✓", 0xFF22C55E, 0xFF04140A);
        answer.setContentDescription("Answer call");
        answer.setOnClickListener(v -> {
            if (callUid >= 0) engine.performNotificationAction(callUid, true);
            finish();
        });

        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(dp(58), dp(58));
        lp1.setMargins(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(dp(58), dp(58));
        lp2.setMargins(dp(12), 0, dp(12), 0);
        row.addView(decline, lp1);
        row.addView(answer, lp2);
        root.addView(row);

        setContentView(root);
    }

    private AncsProtocol.NotificationDetail resolveCall() {
        if (engine.activeIncomingCall != null && (callUid < 0 || engine.activeIncomingCall.uid == callUid)) {
            callUid = engine.activeIncomingCall.uid;
            return engine.activeIncomingCall;
        }
        for (AncsProtocol.NotificationDetail d : engine.notifications) {
            if (d.uid == callUid) return d;
        }
        return null;
    }

    private Button makeRoundAction(String glyph, int bg, int fg) {
        Button b = new Button(this);
        b.setText(glyph);
        b.setTextColor(fg);
        b.setTextSize(22f);
        b.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        b.setPadding(0, 0, 0, 0);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(bg);
        b.setBackground(d);
        return b;
    }

    @Override
    protected void onResume() {
        super.onResume();
        engine.addListener(this);
    }

    @Override
    protected void onPause() {
        engine.removeListener(this);
        super.onPause();
    }

    @Override public void onStateChanged() {}
    @Override public void onNotificationAlert(AncsProtocol.NotificationDetail detail, BridgeFilter.Decision decision) {}

    @Override
    public void onNotificationRemoved(long uid) {
        if (uid == callUid) {
            runOnUiThread(this::finish);
        }
    }
}
