package com.iwearlink.watch;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.RemoteException;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.wear.watchface.complications.data.ComplicationData;
import androidx.wear.watchface.complications.data.ComplicationText;
import androidx.wear.watchface.complications.data.ComplicationType;
import androidx.wear.watchface.complications.data.LongTextComplicationData;
import androidx.wear.watchface.complications.data.MonochromaticImage;
import androidx.wear.watchface.complications.data.PlainComplicationText;
import androidx.wear.watchface.complications.data.RangedValueComplicationData;
import androidx.wear.watchface.complications.data.ShortTextComplicationData;
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceService;
import androidx.wear.watchface.complications.datasource.ComplicationRequest;

/**
 * Native Wear OS Watch Face Complication data source displaying live iPhone battery level and
 * connection status from {@link IosBridgeEngine} (with SharedPreferences snapshot fallback).
 *
 * Supports SHORT_TEXT, RANGED_VALUE (0-100% battery ring), and LONG_TEXT slots.
 */
public final class IphoneBatteryComplicationService extends ComplicationDataSourceService {

    private static final float PREVIEW_BATTERY = 86f;

    @Nullable
    @Override
    public ComplicationData getPreviewData(@NonNull ComplicationType type) {
        MonochromaticImage icon = buildLinkIcon();
        switch (type) {
            case SHORT_TEXT: {
                ShortTextComplicationData.Builder b = new ShortTextComplicationData.Builder(
                        plain("86%"),
                        plain("iPhone battery 86 percent"))
                        .setTitle(plain("iPhone"));
                if (icon != null) b.setMonochromaticImage(icon);
                return b.build();
            }
            case RANGED_VALUE: {
                RangedValueComplicationData.Builder b = new RangedValueComplicationData.Builder(
                        PREVIEW_BATTERY,
                        0f,
                        100f,
                        plain("iPhone battery 86 percent"))
                        .setText(plain("86%"))
                        .setTitle(plain("iPhone"));
                if (icon != null) b.setMonochromaticImage(icon);
                return b.build();
            }
            case LONG_TEXT: {
                LongTextComplicationData.Builder b = new LongTextComplicationData.Builder(
                        plain("iPhone \u00B7 86%"),
                        plain("iPhone connected, battery 86 percent"))
                        .setTitle(plain("iWear Link"));
                if (icon != null) b.setMonochromaticImage(icon);
                return b.build();
            }
            default:
                return null;
        }
    }

    @Override
    public void onComplicationRequest(
            @NonNull ComplicationRequest request,
            @NonNull ComplicationRequestListener listener) {
        IosBridgeEngine.WearSnapshot snap = IosBridgeEngine.readWearSnapshot(getApplicationContext());
        PendingIntent tapAction = buildLaunchIntent(request.getComplicationInstanceId(), snap.connected);
        ComplicationData data = buildComplicationData(request.getComplicationType(), snap, tapAction);
        try {
            listener.onComplicationData(data);
        } catch (RemoteException ignored) {}
    }

    @Nullable
    private ComplicationData buildComplicationData(
            @NonNull ComplicationType type,
            @NonNull IosBridgeEngine.WearSnapshot snap,
            @NonNull PendingIntent tapAction) {
        String shortText = IosBridgeEngine.formatComplicationShortText(snap.connected, snap.batteryPct);
        String shortTitle = snap.connected ? "iPhone" : "iWear";
        String desc = buildContentDescription(snap);
        MonochromaticImage icon = buildLinkIcon();

        switch (type) {
            case SHORT_TEXT: {
                ShortTextComplicationData.Builder b = new ShortTextComplicationData.Builder(
                        plain(shortText),
                        plain(desc))
                        .setTitle(plain(shortTitle))
                        .setTapAction(tapAction);
                if (icon != null) b.setMonochromaticImage(icon);
                return b.build();
            }
            case RANGED_VALUE: {
                float value = (snap.connected && snap.batteryPct >= 0)
                        ? Math.max(0f, Math.min(100f, (float) snap.batteryPct))
                        : 0f;
                RangedValueComplicationData.Builder b = new RangedValueComplicationData.Builder(
                        value,
                        0f,
                        100f,
                        plain(desc))
                        .setText(plain(shortText))
                        .setTitle(plain(shortTitle))
                        .setTapAction(tapAction);
                if (icon != null) b.setMonochromaticImage(icon);
                return b.build();
            }
            case LONG_TEXT: {
                String longText = IosBridgeEngine.formatComplicationLongText(
                        snap.connected, snap.iphoneName, snap.batteryPct, snap.unreadCount);
                LongTextComplicationData.Builder b = new LongTextComplicationData.Builder(
                        plain(longText),
                        plain(desc))
                        .setTitle(plain("iWear Link"))
                        .setTapAction(tapAction);
                if (icon != null) b.setMonochromaticImage(icon);
                return b.build();
            }
            default:
                return null;
        }
    }

    private PendingIntent buildLaunchIntent(int complicationInstanceId, boolean connected) {
        Intent launch = new Intent(this, MainActivity.class);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        launch.putExtra(IWearTileService.EXTRA_TAB, connected ? "alerts" : "setup");
        return PendingIntent.getActivity(
                this,
                5000 + complicationInstanceId,
                launch,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Nullable
    private MonochromaticImage buildLinkIcon() {
        try {
            Icon ic = Icon.createWithResource(this, R.drawable.ic_notif);
            return new MonochromaticImage.Builder(ic)
                    .setAmbientImage(ic)
                    .build();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String buildContentDescription(IosBridgeEngine.WearSnapshot snap) {
        String name = (snap.iphoneName != null && !snap.iphoneName.trim().isEmpty())
                ? snap.iphoneName.trim() : "iPhone";
        if (!snap.connected) {
            return name + " disconnected. Tap to open iWear Link.";
        }
        if (snap.batteryPct >= 0) {
            return name + " connected, battery " + Math.min(100, snap.batteryPct) + " percent.";
        }
        return name + " connected.";
    }

    private static ComplicationText plain(String text) {
        return new PlainComplicationText.Builder(text).build();
    }
}
