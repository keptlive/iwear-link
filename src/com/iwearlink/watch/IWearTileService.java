package com.iwearlink.watch;

import androidx.annotation.NonNull;
import androidx.concurrent.futures.CallbackToFutureAdapter;
import androidx.wear.protolayout.ActionBuilders;
import androidx.wear.protolayout.ColorBuilders;
import androidx.wear.protolayout.DimensionBuilders;
import androidx.wear.protolayout.LayoutElementBuilders;
import androidx.wear.protolayout.ModifiersBuilders;
import androidx.wear.protolayout.ResourceBuilders;
import androidx.wear.protolayout.TimelineBuilders;
import androidx.wear.tiles.RequestBuilders;
import androidx.wear.tiles.TileBuilders;
import androidx.wear.tiles.TileService;

import com.google.common.util.concurrent.ListenableFuture;

/**
 * Native Wear OS Tile for iWear Link Pro.
 *
 * Pure black (#000000) round-safe AMOLED layout displaying live iPhone link & battery status
 * (reading from {@link IosBridgeEngine} with automatic SharedPreferences snapshot fallback)
 * and crisp quick-launch pills for the 5 core tabs plus Setup.
 */
public final class IWearTileService extends TileService {

    public static final String EXTRA_TAB = "com.iwearlink.watch.EXTRA_TAB";

    private static final String TARGET_PACKAGE  = "com.iwearlink.watch";
    private static final String TARGET_ACTIVITY = "com.iwearlink.watch.MainActivity";
    private static final String RESOURCES_VERSION = "2.0.0";
    private static final long REFRESH_INTERVAL_MS = 15L * 60L * 1000L;

    // iWear Link Pro AMOLED palette
    private static final int COL_BG      = 0xFF000000;
    private static final int COL_CARD    = 0xFF121821;
    private static final int COL_CARD_HI = 0xFF1C2736;
    private static final int COL_LINE    = 0xFF263547;
    private static final int COL_CYAN    = 0xFF38BDF8;
    private static final int COL_EMERALD = 0xFF34D399;
    private static final int COL_WHITE   = 0xFFF2F6FA;
    private static final int COL_MUTED   = 0xFF8EA1B5;
    private static final int COL_INK     = 0xFF061018;

    @NonNull
    @Override
    protected ListenableFuture<TileBuilders.Tile> onTileRequest(
            @NonNull RequestBuilders.TileRequest requestParams) {
        return CallbackToFutureAdapter.getFuture(completer -> {
            IosBridgeEngine.WearSnapshot snap = IosBridgeEngine.readWearSnapshot(getApplicationContext());
            TileBuilders.Tile tile = new TileBuilders.Tile.Builder()
                    .setResourcesVersion(RESOURCES_VERSION)
                    .setFreshnessIntervalMillis(REFRESH_INTERVAL_MS)
                    .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(buildLayout(snap)))
                    .build();
            completer.set(tile);
            return "iwear_tile_request";
        });
    }

    @NonNull
    @Override
    protected ListenableFuture<ResourceBuilders.Resources> onTileResourcesRequest(
            @NonNull RequestBuilders.ResourcesRequest requestParams) {
        return CallbackToFutureAdapter.getFuture(completer -> {
            completer.set(new ResourceBuilders.Resources.Builder()
                    .setVersion(RESOURCES_VERSION)
                    .build());
            return "iwear_tile_resources";
        });
    }

    private LayoutElementBuilders.LayoutElement buildLayout(IosBridgeEngine.WearSnapshot snap) {
        String statusLine = IosBridgeEngine.formatTileStatusLine(
                snap.connected, snap.iphoneName, snap.batteryPct);
        int statusColor = snap.connected ? COL_EMERALD : COL_CYAN;
        String statusTab = snap.connected ? "alerts" : "setup";

        String alertsLabel = (snap.unreadCount > 0)
                ? ("Alerts " + Math.min(99, snap.unreadCount))
                : "Alerts";

        // Status subtitle is tappable to jump directly to Alerts (when connected) or Setup (when pairing)
        LayoutElementBuilders.LayoutElement statusBox = new LayoutElementBuilders.Box.Builder()
                .setWidth(DimensionBuilders.wrap())
                .setHeight(DimensionBuilders.wrap())
                .setModifiers(new ModifiersBuilders.Modifiers.Builder()
                        .setPadding(new ModifiersBuilders.Padding.Builder()
                                .setStart(DimensionBuilders.dp(6f))
                                .setEnd(DimensionBuilders.dp(6f))
                                .setTop(DimensionBuilders.dp(1f))
                                .setBottom(DimensionBuilders.dp(1f))
                                .build())
                        .setClickable(new ModifiersBuilders.Clickable.Builder()
                                .setId("tile_status")
                                .setOnClick(launchTabAction(statusTab))
                                .build())
                        .build())
                .addContent(text(statusLine, 10.5f, statusColor, LayoutElementBuilders.FONT_WEIGHT_MEDIUM))
                .build();

        // Row 1: Alerts (primary cyan pill) + Shutter (elevated dark pill)
        LayoutElementBuilders.Row row1 = new LayoutElementBuilders.Row.Builder()
                .setWidth(DimensionBuilders.wrap())
                .setHeight(DimensionBuilders.wrap())
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .addContent(actionPill(
                        alertsLabel, 78f, 36f, 18f,
                        COL_CYAN, 0, COL_INK, 11.5f,
                        LayoutElementBuilders.FONT_WEIGHT_BOLD, "tile_alerts", "alerts"))
                .addContent(hSpacer(6f))
                .addContent(actionPill(
                        "Shutter", 76f, 36f, 18f,
                        COL_CARD_HI, COL_LINE, COL_WHITE, 11.5f,
                        LayoutElementBuilders.FONT_WEIGHT_BOLD, "tile_shutter", "shutter"))
                .build();

        // Row 2: Media + Fit + Memo (compact round-safe widths for 192dp watch faces)
        LayoutElementBuilders.Row row2 = new LayoutElementBuilders.Row.Builder()
                .setWidth(DimensionBuilders.wrap())
                .setHeight(DimensionBuilders.wrap())
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .addContent(actionPill(
                        "Media", 48f, 33f, 16.5f,
                        COL_CARD, COL_LINE, COL_WHITE, 10.5f,
                        LayoutElementBuilders.FONT_WEIGHT_BOLD, "tile_media", "media"))
                .addContent(hSpacer(4f))
                .addContent(actionPill(
                        "Fit", 42f, 33f, 16.5f,
                        COL_CARD, COL_LINE, COL_EMERALD, 10.5f,
                        LayoutElementBuilders.FONT_WEIGHT_BOLD, "tile_fit", "fitness"))
                .addContent(hSpacer(4f))
                .addContent(actionPill(
                        "Memo", 48f, 33f, 16.5f,
                        COL_CARD, COL_LINE, COL_WHITE, 10.5f,
                        LayoutElementBuilders.FONT_WEIGHT_BOLD, "tile_memo", "memo"))
                .build();

        // Bottom subtle link pill: Setup
        LayoutElementBuilders.LayoutElement setupPill = actionPill(
                "Setup", 72f, 28f, 14f,
                COL_CARD, COL_LINE, COL_MUTED, 10f,
                LayoutElementBuilders.FONT_WEIGHT_MEDIUM, "tile_setup", "setup");

        LayoutElementBuilders.Column content = new LayoutElementBuilders.Column.Builder()
                .setWidth(DimensionBuilders.wrap())
                .setHeight(DimensionBuilders.wrap())
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .addContent(text("iWear Link Pro", 13.5f, COL_WHITE, LayoutElementBuilders.FONT_WEIGHT_BOLD))
                .addContent(vSpacer(2f))
                .addContent(statusBox)
                .addContent(vSpacer(6f))
                .addContent(row1)
                .addContent(vSpacer(5f))
                .addContent(row2)
                .addContent(vSpacer(6f))
                .addContent(setupPill)
                .build();

        return new LayoutElementBuilders.Box.Builder()
                .setWidth(DimensionBuilders.expand())
                .setHeight(DimensionBuilders.expand())
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .setModifiers(new ModifiersBuilders.Modifiers.Builder()
                        .setBackground(new ModifiersBuilders.Background.Builder()
                                .setColor(ColorBuilders.argb(COL_BG))
                                .build())
                        .build())
                .addContent(content)
                .build();
    }

    private LayoutElementBuilders.LayoutElement actionPill(
            String label, float widthDp, float heightDp, float radiusDp,
            int fillColor, int borderColor, int textColor, float textSp, int weight,
            String clickId, String tabExtra) {
        ModifiersBuilders.Modifiers.Builder mods = new ModifiersBuilders.Modifiers.Builder()
                .setBackground(new ModifiersBuilders.Background.Builder()
                        .setColor(ColorBuilders.argb(fillColor))
                        .setCorner(new ModifiersBuilders.Corner.Builder()
                                .setRadius(DimensionBuilders.dp(radiusDp))
                                .build())
                        .build())
                .setClickable(new ModifiersBuilders.Clickable.Builder()
                        .setId(clickId)
                        .setOnClick(launchTabAction(tabExtra))
                        .build());

        if (borderColor != 0) {
            mods.setBorder(new ModifiersBuilders.Border.Builder()
                    .setWidth(DimensionBuilders.dp(1f))
                    .setColor(ColorBuilders.argb(borderColor))
                    .build());
        }

        return new LayoutElementBuilders.Box.Builder()
                .setWidth(DimensionBuilders.dp(widthDp))
                .setHeight(DimensionBuilders.dp(heightDp))
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .setModifiers(mods.build())
                .addContent(text(label, textSp, textColor, weight))
                .build();
    }

    private ActionBuilders.Action launchTabAction(String tab) {
        ActionBuilders.AndroidActivity activity = new ActionBuilders.AndroidActivity.Builder()
                .setPackageName(TARGET_PACKAGE)
                .setClassName(TARGET_ACTIVITY)
                .addKeyToExtraMapping(EXTRA_TAB,
                        new ActionBuilders.AndroidStringExtra.Builder()
                                .setValue(tab)
                                .build())
                .build();
        return new ActionBuilders.LaunchAction.Builder()
                .setAndroidActivity(activity)
                .build();
    }

    @SuppressWarnings("deprecation") // TEXT_OVERFLOW_ELLIPSIZE_END keeps Wear OS 3.0+ (schema 1.0) compatibility
    private static LayoutElementBuilders.LayoutElement text(String s, float sp, int color, int weight) {
        return new LayoutElementBuilders.Text.Builder()
                .setText(s)
                .setMaxLines(1)
                .setOverflow(LayoutElementBuilders.TEXT_OVERFLOW_ELLIPSIZE_END)
                .setFontStyle(new LayoutElementBuilders.FontStyle.Builder()
                        .setSize(DimensionBuilders.sp(sp))
                        .setColor(ColorBuilders.argb(color))
                        .setWeight(weight)
                        .build())
                .build();
    }

    private static LayoutElementBuilders.LayoutElement vSpacer(float dp) {
        return new LayoutElementBuilders.Spacer.Builder()
                .setWidth(DimensionBuilders.dp(1f))
                .setHeight(DimensionBuilders.dp(dp))
                .build();
    }

    private static LayoutElementBuilders.LayoutElement hSpacer(float dp) {
        return new LayoutElementBuilders.Spacer.Builder()
                .setWidth(DimensionBuilders.dp(dp))
                .setHeight(DimensionBuilders.dp(1f))
                .build();
    }
}
