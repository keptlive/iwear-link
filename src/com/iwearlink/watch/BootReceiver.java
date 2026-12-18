package com.iwearlink.watch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Restores the persistent iPhone ANCS/AMS bridge automatically after watch reboot. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!AncsBridgeService.hasConnectedDevicePermission(context)) return;
        IosBridgeEngine eng = IosBridgeEngine.get(context);
        if (eng.autoReconnect && eng.hasPairedIphone()) {
            try {
                AncsBridgeService.start(context, false);
            } catch (Exception ignored) {}
        }
    }
}
