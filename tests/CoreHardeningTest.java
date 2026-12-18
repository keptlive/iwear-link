import android.content.SharedPreferences;

import com.iwearlink.watch.AmsProtocol;
import com.iwearlink.watch.AncsBridgeService;
import com.iwearlink.watch.IWearTileService;
import com.iwearlink.watch.IosBridgeEngine;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Host JVM unit tests for iWear Link Pro v2.0.0 BLE hardening, backoff scheduler,
 * Galaxy Watch cache/RPA diagnostics, Find-iPhone AMS sequence, and Wear OS Tile/Complication formatting.
 *
 * Run (after compiling src/ against android.jar + libs/*.jar into /tmp/sub1-check):
 *   javac -cp "/tmp/sub1-check:/root/android-sdk/android-35/android.jar:$(echo libs/*.jar | tr ' ' ':')" \
 *         -d /tmp/sub1-check tests/CoreHardeningTest.java
 *   java -cp "/tmp/sub1-check:/root/android-sdk/android-35/android.jar:$(echo libs/*.jar | tr ' ' ':')" \
 *         CoreHardeningTest
 */
public final class CoreHardeningTest {

    private static int checks = 0;

    private static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
    }

    private static void checkEq(Object actual, Object expected, String what) {
        checks++;
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED (" + what + "): expected=[" + expected + "] actual=[" + actual + "]");
        }
    }

    public static void main(String[] args) {
        // 1. Capped exponential reconnect backoff: 2s -> 4s -> 8s -> 15s -> 30s
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(-3), 2_000L, "negative attempt clamps to 2s");
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(0),  2_000L, "attempt 0 = 2s");
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(1),  4_000L, "attempt 1 = 4s");
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(2),  8_000L, "attempt 2 = 8s");
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(3), 15_000L, "attempt 3 = 15s");
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(4), 30_000L, "attempt 4 = 30s");
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(5), 30_000L, "attempt 5 capped at 30s");
        checkEq(IosBridgeEngine.computeReconnectBackoffMs(99), 30_000L, "attempt 99 capped at 30s");

        for (int a = 0; a < 4; a++) {
            check(IosBridgeEngine.computeReconnectBackoffMs(a) < IosBridgeEngine.computeReconnectBackoffMs(a + 1),
                    "strictly increasing before cap at attempt=" + a);
        }

        // 2. Reconnect jitter bounds (+/-10% around base, clamped inputs)
        checkEq(IosBridgeEngine.computeReconnectDelayWithJitterMs(0, 0.5), 2_000L, "mid jitter equals base");
        checkEq(IosBridgeEngine.computeReconnectDelayWithJitterMs(0, 0.0), 1_800L, "min jitter -10% at 2s");
        checkEq(IosBridgeEngine.computeReconnectDelayWithJitterMs(0, 1.0), 2_200L, "max jitter +10% at 2s");
        checkEq(IosBridgeEngine.computeReconnectDelayWithJitterMs(4, 0.0), 27_000L, "min jitter -10% at 30s");
        checkEq(IosBridgeEngine.computeReconnectDelayWithJitterMs(4, 1.0), 33_000L, "max jitter +10% at 30s");
        checkEq(IosBridgeEngine.computeReconnectDelayWithJitterMs(2, -5.0), 7_200L, "negative random clamped");
        checkEq(IosBridgeEngine.computeReconnectDelayWithJitterMs(2, 9.0), 8_800L, "high random clamped");

        // 3. Galaxy Watch Broadcom GATT cache error classification
        for (int s : new int[]{133, 8, 19, 22, 62}) {
            check(IosBridgeEngine.isCacheErrorStatus(s), "status " + s + " triggers GATT cache refresh");
        }
        for (int s : new int[]{0, 5, 15, 137, 257}) {
            check(!IosBridgeEngine.isCacheErrorStatus(s), "status " + s + " is not cache-refresh disconnect status");
        }

        // 4. iPhone RPA / Bond-State auth & encryption error classification
        check(IosBridgeEngine.isAuthOrEncryptionError(5), "status 5 (GATT_INSUFFICIENT_AUTHENTICATION)");
        check(IosBridgeEngine.isAuthOrEncryptionError(15), "status 15 (GATT_INSUFFICIENT_ENCRYPTION)");
        check(IosBridgeEngine.isAuthOrEncryptionError(137), "status 137 (GATT_AUTH_FAIL)");
        check(!IosBridgeEngine.isAuthOrEncryptionError(0), "status 0 not auth error");
        check(!IosBridgeEngine.isAuthOrEncryptionError(133), "status 133 not auth error");

        // 5. Hidden BluetoothGatt.refresh() reflection helper null safety
        check(!IosBridgeEngine.refreshGattCache(null), "refreshGattCache(null) safely returns false");

        // 6. Find My iPhone AMS command sequence
        int[] seqPaused = IosBridgeEngine.buildFindIphoneAmsSequence(false);
        checkEq(seqPaused.length, 6, "paused Find-iPhone sends 5 Vol+ plus Toggle Play/Pause");
        for (int i = 0; i < 5; i++) {
            checkEq(seqPaused[i], AmsProtocol.CMD_VOLUME_UP, "paused seq[" + i + "] is CMD_VOLUME_UP");
        }
        checkEq(seqPaused[5], AmsProtocol.CMD_TOGGLE_PLAY_PAUSE, "paused seq[5] toggles playback");

        int[] seqPlaying = IosBridgeEngine.buildFindIphoneAmsSequence(true);
        checkEq(seqPlaying.length, 5, "already-playing Find-iPhone sends 5 Vol+ without pausing");
        check(Arrays.stream(seqPlaying).allMatch(c -> c == AmsProtocol.CMD_VOLUME_UP),
                "already-playing seq is pure CMD_VOLUME_UP burst");

        // 7. Watch Face Complication SHORT_TEXT formatter
        checkEq(IosBridgeEngine.formatComplicationShortText(true, 84), "84%", "connected 84%");
        checkEq(IosBridgeEngine.formatComplicationShortText(true, 0), "0%", "connected 0%");
        checkEq(IosBridgeEngine.formatComplicationShortText(true, 100), "100%", "connected 100%");
        checkEq(IosBridgeEngine.formatComplicationShortText(true, 140), "100%", "connected >100 clamped");
        checkEq(IosBridgeEngine.formatComplicationShortText(true, -1), "Link", "connected unknown battery");
        checkEq(IosBridgeEngine.formatComplicationShortText(false, 84), "--", "disconnected ignores stale battery");
        checkEq(IosBridgeEngine.formatComplicationShortText(false, -1), "--", "disconnected unknown battery");
        for (String sample : new String[]{
                IosBridgeEngine.formatComplicationShortText(true, 100),
                IosBridgeEngine.formatComplicationShortText(true, -1),
                IosBridgeEngine.formatComplicationShortText(false, -1)
        }) {
            check(sample.length() <= 7, "SHORT_TEXT fits 7-char Wear OS slot: " + sample);
        }

        // 8. Wear OS Tile status line formatter
        checkEq(IosBridgeEngine.formatTileStatusLine(true, "iPhone", 84),
                "\u25CF iPhone \u00B7 84%", "connected named iPhone with battery");
        checkEq(IosBridgeEngine.formatTileStatusLine(true, "", 84),
                "\u25CF iPhone \u00B7 84%", "connected empty name defaults to iPhone");
        checkEq(IosBridgeEngine.formatTileStatusLine(true, null, 100),
                "\u25CF iPhone \u00B7 100%", "connected null name defaults to iPhone");
        checkEq(IosBridgeEngine.formatTileStatusLine(true, "Alex's iPhone", -1),
                "\u25CF Alex's iPhone \u00B7 Linked", "connected without battery");
        checkEq(IosBridgeEngine.formatTileStatusLine(false, "", -1),
                "Tap to Pair iPhone", "unpaired tile prompt");
        checkEq(IosBridgeEngine.formatTileStatusLine(false, null, -1),
                "Tap to Pair iPhone", "unpaired null name prompt");
        checkEq(IosBridgeEngine.formatTileStatusLine(false, "Alex's iPhone", -1),
                "Waiting for Alex's iPhone", "disconnected paired iPhone prompt");
        String longLine = IosBridgeEngine.formatTileStatusLine(true, "Alexander's iPhone 16 Pro Max", 72);
        check(longLine.contains("\u2026") && longLine.endsWith("72%"),
                "long iPhone name ellipsized cleanly: " + longLine);

        // 9. Watch Face Complication LONG_TEXT formatter
        checkEq(IosBridgeEngine.formatComplicationLongText(true, "iPhone", 86, 0),
                "iPhone \u00B7 86%", "long text connected 0 alerts");
        checkEq(IosBridgeEngine.formatComplicationLongText(true, "iPhone", 86, 1),
                "iPhone \u00B7 86% \u00B7 1 alert", "long text connected singular alert");
        checkEq(IosBridgeEngine.formatComplicationLongText(true, "iPhone", 86, 4),
                "iPhone \u00B7 86% \u00B7 4 alerts", "long text connected plural alerts");
        checkEq(IosBridgeEngine.formatComplicationLongText(true, "iPhone", -1, 2),
                "iPhone \u00B7 Connected \u00B7 2 alerts", "long text connected unknown battery");
        checkEq(IosBridgeEngine.formatComplicationLongText(false, "", -1, 0),
                "iWear Link \u00B7 Tap to Pair", "long text unpaired");
        checkEq(IosBridgeEngine.formatComplicationLongText(false, "iPhone 16", -1, 0),
                "iPhone 16 \u00B7 Offline", "long text offline");

        // 10. Snapshot keys, Tile intent extra contract, and WearSnapshot fallback
        checkEq(IosBridgeEngine.PREFS_NAME, "iwear_link_prefs", "prefs name");
        checkEq(IosBridgeEngine.KEY_SNAP_CONNECTED, "snap_connected", "snap_connected key");
        checkEq(IosBridgeEngine.KEY_SNAP_STATE, "snap_state", "snap_state key");
        checkEq(IosBridgeEngine.KEY_SNAP_IPHONE_NAME, "snap_iphone_name", "snap_iphone_name key");
        checkEq(IosBridgeEngine.KEY_SNAP_BATTERY_PCT, "snap_battery_pct", "snap_battery_pct key");
        checkEq(IosBridgeEngine.KEY_SNAP_UNREAD_COUNT, "snap_unread_count", "snap_unread_count key");
        checkEq(IosBridgeEngine.KEY_SNAP_UPDATED_MS, "snap_updated_ms", "snap_updated_ms key");
        checkEq(IWearTileService.EXTRA_TAB, "com.iwearlink.watch.EXTRA_TAB", "tile EXTRA_TAB contract");

        IosBridgeEngine.WearSnapshot fallback = IosBridgeEngine.readWearSnapshot(null);
        check(!fallback.connected && fallback.batteryPct == -1 && fallback.unreadCount == 0,
                "readWearSnapshot(null) safe fallback");
        IosBridgeEngine.WearSnapshot norm = new IosBridgeEngine.WearSnapshot(true, null, null, 50, -5, 123L);
        checkEq(norm.stateName, "IDLE", "WearSnapshot null state fallback");
        checkEq(norm.iphoneName, "", "WearSnapshot null name fallback");
        checkEq(norm.unreadCount, 0, "WearSnapshot clamps negative unread");

        // 11. Regression: 31-byte legacy BLE scan response device name sizing (max 29 UTF-8 bytes)
        check(!IosBridgeEngine.canFitDeviceNameInScanResponse(null), "null BT name does not fit");
        check(!IosBridgeEngine.canFitDeviceNameInScanResponse(""), "empty BT name does not fit");
        check(IosBridgeEngine.canFitDeviceNameInScanResponse("Galaxy Watch6 (1234)"), "20-byte Galaxy Watch name fits");
        check(IosBridgeEngine.canFitDeviceNameInScanResponse("12345678901234567890123456789"), "exact 29-byte ASCII fits");
        check(!IosBridgeEngine.canFitDeviceNameInScanResponse("123456789012345678901234567890"), "30-byte ASCII overflows 31-byte scanResp");
        // Multi-byte UTF-8 check: 7x 4-byte emoji = 28 bytes (fits); 8x 4-byte emoji = 32 bytes (overflows despite length()==16)
        String sevenEmoji = "\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80\uD83D\uDE80";
        String eightEmoji = sevenEmoji + "\uD83D\uDE80";
        check(IosBridgeEngine.canFitDeviceNameInScanResponse(sevenEmoji), "28-byte UTF-8 emoji name fits");
        check(!IosBridgeEngine.canFitDeviceNameInScanResponse(eightEmoji), "32-byte UTF-8 emoji name rejected");

        // 12. Regression: Cold-process readWearSnapshot safety (never shows stale Connected/battery/unread)
        check(IosBridgeEngine.peekInstance() == null, "engine singleton is absent in cold process");
        Map<String, Object> staleStore = new HashMap<>();
        staleStore.put(IosBridgeEngine.KEY_SNAP_CONNECTED, Boolean.TRUE);
        staleStore.put(IosBridgeEngine.KEY_SNAP_STATE, "CONNECTED");
        staleStore.put(IosBridgeEngine.KEY_SNAP_IPHONE_NAME, "Alex's iPhone");
        staleStore.put(IosBridgeEngine.KEY_SNAP_BATTERY_PCT, 88);
        staleStore.put(IosBridgeEngine.KEY_SNAP_UNREAD_COUNT, 7);
        staleStore.put(IosBridgeEngine.KEY_SNAP_UPDATED_MS, 999_000L);
        SharedPreferences stalePrefs = mockPrefs(staleStore);

        IosBridgeEngine.WearSnapshot cold = IosBridgeEngine.readColdWearSnapshot(stalePrefs);
        check(!cold.connected, "cold process snapshot MUST report connected=false despite stale prefs");
        checkEq(cold.stateName, IosBridgeEngine.State.IDLE.name(), "cold process stateName MUST be IDLE");
        checkEq(cold.batteryPct, -1, "cold process batteryPct MUST be -1");
        checkEq(cold.unreadCount, 0, "cold process unreadCount MUST be 0");
        checkEq(cold.iphoneName, "Alex's iPhone", "cold process preserves paired iPhone name");
        checkEq(cold.updatedMs, 999_000L, "cold process preserves updatedMs");

        Map<String, Object> fallbackNameStore = new HashMap<>();
        fallbackNameStore.put("paired_name", "Work iPhone");
        IosBridgeEngine.WearSnapshot coldFallbackName = IosBridgeEngine.readColdWearSnapshot(mockPrefs(fallbackNameStore));
        check(!coldFallbackName.connected && coldFallbackName.batteryPct == -1 && coldFallbackName.unreadCount == 0,
                "cold process fallback-name snapshot reports offline");
        checkEq(coldFallbackName.iphoneName, "Work iPhone", "cold process falls back to paired_name");

        // 13. Regression: AncsBridgeService connected-device permission guard null safety
        check(!AncsBridgeService.hasConnectedDevicePermission(null), "null context safely returns false");

        System.out.println("IWEAR_CORE_HARDENING_VERIFIED checks=" + checks);
    }

    private static SharedPreferences mockPrefs(final Map<String, Object> values) {
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(),
                new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getString".equals(name)) {
                        Object v = values.get(args[0]);
                        return (v instanceof String) ? v : args[1];
                    }
                    if ("getBoolean".equals(name)) {
                        Object v = values.get(args[0]);
                        return (v instanceof Boolean) ? v : args[1];
                    }
                    if ("getInt".equals(name)) {
                        Object v = values.get(args[0]);
                        return (v instanceof Integer) ? v : args[1];
                    }
                    if ("getLong".equals(name)) {
                        Object v = values.get(args[0]);
                        return (v instanceof Long) ? v : args[1];
                    }
                    if ("contains".equals(name)) {
                        return values.containsKey(args[0]);
                    }
                    return null;
                });
    }
}
