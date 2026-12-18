package com.iwearlink.watch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Handles Wear OS notification action buttons (Dismiss / Answer / Decline) via BroadcastReceiver
 * so tapping a notification action never triggers Android 12+/14+ background service start restrictions.
 */
public final class AncsActionReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (action == null) return;

        long uid = intent.getLongExtra(AncsBridgeService.EXTRA_UID, -1L);
        if (uid < 0) return;

        boolean isAnswer  = AncsBridgeService.ACTION_ANSWER.equals(action);
        boolean isDecline = AncsBridgeService.ACTION_DECLINE.equals(action);
        boolean isDismiss = AncsBridgeService.ACTION_DISMISS.equals(action);
        if (!isAnswer && !isDecline && !isDismiss) return;

        AncsBridgeService.cancelWearNotification(context, uid);
        if (isAnswer || isDecline) {
            AncsBridgeService.cancelVibration(context);
        }

        IosBridgeEngine eng = IosBridgeEngine.peekInstance();
        if (eng != null) {
            eng.performNotificationAction(uid, isAnswer);
        }
    }
}
