import com.iwearlink.watch.AmsProtocol;
import com.iwearlink.watch.AncsProtocol;
import com.iwearlink.watch.BridgeFilter;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Host JVM unit tests for Apple ANCS v1.1, Apple AMS v1.0, and BridgeFilter.
 *
 * Run:
 *   javac -d /tmp/iwt src/com/iwearlink/watch/AncsProtocol.java src/com/iwearlink/watch/AmsProtocol.java \
 *         src/com/iwearlink/watch/BridgeFilter.java tests/ProtocolTest.java
 *   java -cp /tmp/iwt ProtocolTest
 */
public final class ProtocolTest {

    private static int checks = 0;

    private static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
    }

    private static byte[] buildTuple(int attrId, String val) {
        byte[] vb = val.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[3 + vb.length];
        out[0] = (byte) attrId;
        out[1] = (byte) (vb.length & 0xFF);
        out[2] = (byte) ((vb.length >> 8) & 0xFF);
        System.arraycopy(vb, 0, out, 3, vb.length);
        return out;
    }

    public static void main(String[] args) throws Exception {
        // 1. ANCS Notification Source 8-byte LE decode
        byte[] callPkt = new byte[]{
                0x00, // Added
                (byte) (AncsProtocol.FLAG_IMPORTANT | AncsProtocol.FLAG_POSITIVE_ACTION | AncsProtocol.FLAG_NEGATIVE_ACTION),
                AncsProtocol.CAT_INCOMING_CALL,
                1,
                0x78, 0x56, 0x34, 0x12 // UID = 0x12345678 LE
        };
        AncsProtocol.NotificationEvent ev = AncsProtocol.parseNotificationSource(callPkt);
        check(ev != null, "valid 8-byte event");
        check(ev.eventId == AncsProtocol.EVENT_ADDED && ev.isIncomingCall(), "incoming call parsed");
        check(ev.hasPositiveAction() && ev.hasNegativeAction() && !ev.isPreExisting(), "flags decoded");
        check(ev.uid == 0x12345678L, "little-endian UID decoded: " + Long.toHexString(ev.uid));
        check(AncsProtocol.parseNotificationSource(new byte[]{0, 1, 2}) == null, "short packet rejected");

        // 2. Control Point GetNotificationAttributes omits pos/neg when flags absent
        byte[] reqNoActions = AncsProtocol.buildGetNotificationAttributes(42L, false, false);
        check(reqNoActions[0] == 0 && (reqNoActions[1] & 0xFF) == 42, "cmd 0 + uid 42");
        check(AncsProtocol.requestedAttrsFor(false, false).length == 5, "5 attrs without action flags");
        check(AncsProtocol.requestedAttrsFor(true, true).length == 7, "7 attrs with both action flags");
        byte[] reqWithActions = AncsProtocol.buildGetNotificationAttributes(42L, true, true);
        check(reqWithActions.length == reqNoActions.length + 2, "action labels add 2 bytes");
        check(reqWithActions[reqWithActions.length - 2] == AncsProtocol.ATTR_POS_LABEL
                && reqWithActions[reqWithActions.length - 1] == AncsProtocol.ATTR_NEG_LABEL, "pos/neg attr IDs appended");

        // 3. Control Point PerformNotificationAction (Answer / Decline)
        byte[] ans = AncsProtocol.buildPerformAction(0x01020304L, true);
        check(ans.length == 6 && ans[0] == 2 && ans[1] == 4 && ans[4] == 1 && ans[5] == 0, "positive action LE");
        byte[] dec = AncsProtocol.buildPerformAction(0x01020304L, false);
        check(dec[5] == 1, "negative action byte=1");

        // 4. Chunked Data Source Reassembly across tiny 7-byte BLE splits (with UTF-8 emoji!)
        ByteArrayOutputStream full = new ByteArrayOutputStream();
        full.write(AncsProtocol.CMD_GET_NOTIFICATION_ATTRS);
        full.write(new byte[]{0x78, 0x56, 0x34, 0x12});
        full.write(buildTuple(AncsProtocol.ATTR_APP_ID, "com.apple.MobileSMS"));
        full.write(buildTuple(AncsProtocol.ATTR_TITLE, "Mom"));
        full.write(buildTuple(AncsProtocol.ATTR_SUBTITLE, ""));
        full.write(buildTuple(AncsProtocol.ATTR_MESSAGE, "Dinner at 6pm! \uD83C\uDF55"));
        full.write(buildTuple(AncsProtocol.ATTR_DATE, "20261218T174500"));
        full.write(buildTuple(AncsProtocol.ATTR_POS_LABEL, "Reply"));
        full.write(buildTuple(AncsProtocol.ATTR_NEG_LABEL, "Clear"));
        byte[] wire = full.toByteArray();

        AncsProtocol.DataSourceAssembler asm = new AncsProtocol.DataSourceAssembler();
        asm.expectNotificationAttrs(7);
        AncsProtocol.DataSourceAssembler.CompletedResponse resp = null;
        for (int pos = 0; pos < wire.length; pos += 7) {
            byte[] chunk = Arrays.copyOfRange(wire, pos, Math.min(wire.length, pos + 7));
            resp = asm.feed(chunk);
            if (pos + 7 < wire.length) check(resp == null, "partial chunk stays buffered at pos=" + pos);
        }
        check(resp != null && resp.uid == 0x12345678L, "chunked reassembly completed");
        check("com.apple.MobileSMS".equals(resp.attributes.get(AncsProtocol.ATTR_APP_ID)), "app id intact");
        check("Dinner at 6pm! \uD83C\uDF55".equals(resp.attributes.get(AncsProtocol.ATTR_MESSAGE)), "UTF-8 emoji intact");
        check("17:45".equals(AncsProtocol.formatShortTime(resp.attributes.get(AncsProtocol.ATTR_DATE))), "short time parsed");
        check("Messages".equals(AncsProtocol.friendlyAppNameFallback("com.apple.MobileSMS")), "known iOS app name");

        // 5. GetAppAttributes command & Data Source response
        byte[] appCmd = AncsProtocol.buildGetAppAttributes("net.whatsapp.WhatsApp");
        check(appCmd[0] == 1 && appCmd[appCmd.length - 2] == 0 && appCmd[appCmd.length - 1] == 0, "null-terminated app attr cmd");
        ByteArrayOutputStream appResp = new ByteArrayOutputStream();
        appResp.write(AncsProtocol.CMD_GET_APP_ATTRS);
        appResp.write("net.whatsapp.WhatsApp".getBytes(StandardCharsets.UTF_8));
        appResp.write(0);
        appResp.write(buildTuple(AncsProtocol.APP_ATTR_DISPLAY_NAME, "WhatsApp"));
        asm.expectAppAttrs(1);
        AncsProtocol.DataSourceAssembler.CompletedResponse ar = asm.feed(appResp.toByteArray());
        check(ar != null && "net.whatsapp.WhatsApp".equals(ar.appId) && "WhatsApp".equals(ar.attributes.get(0)), "app attr parsed");

        // 6. Apple AMS Media State
        AmsProtocol.MediaState ms = new AmsProtocol.MediaState();
        ms.applySupportedCommands(new byte[]{0, 1, 2, 3, 4, 5, 6});
        check(ms.supportedCommands.contains(AmsProtocol.CMD_NEXT_TRACK), "AMS supported commands");
        byte[] trackTitle = concat(new byte[]{AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_TITLE, 0}, "Midnight City");
        byte[] trackArtist = concat(new byte[]{AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_ARTIST, 0}, "M83");
        byte[] playInfo = concat(new byte[]{AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_PLAYBACK_INFO, 0}, "1,1.0,42.5");
        byte[] vol = concat(new byte[]{AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_VOLUME, 0}, "0.75");
        check(!ms.applyEntityUpdate(trackTitle), "non-truncated title");
        ms.applyEntityUpdate(trackArtist);
        ms.applyEntityUpdate(playInfo);
        ms.applyEntityUpdate(vol);
        check("Midnight City".equals(ms.title) && "M83".equals(ms.artist), "AMS track metadata");
        check(ms.isPlaying() && Math.abs(ms.volume01 - 0.75f) < 0.01f, "AMS playback + volume");
        byte[] trunc = concat(new byte[]{AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_ALBUM, AmsProtocol.UPDATE_FLAG_TRUNCATED}, "Hurry Up...");
        check(ms.applyEntityUpdate(trunc), "truncated flag reported");

        // 7. BridgeFilter: per-app mute, pre-existing suppression, overnight Quiet Hours + call override
        BridgeFilter bf = new BridgeFilter();
        bf.setQuietHours(true, 22, 7, true);
        check(bf.isQuietAtHour(23) && bf.isQuietAtHour(0) && bf.isQuietAtHour(6), "overnight quiet active");
        check(!bf.isQuietAtHour(7) && !bf.isQuietAtHour(14) && !bf.isQuietAtHour(21), "daytime active");

        AncsProtocol.NotificationEvent sms = new AncsProtocol.NotificationEvent(
                AncsProtocol.EVENT_ADDED, AncsProtocol.FLAG_NEGATIVE_ACTION, AncsProtocol.CAT_SOCIAL, 1, 100L);
        AncsProtocol.NotificationEvent pre = new AncsProtocol.NotificationEvent(
                AncsProtocol.EVENT_ADDED, AncsProtocol.FLAG_PRE_EXISTING, AncsProtocol.CAT_SOCIAL, 1, 101L);
        check(bf.evaluate(sms, "com.apple.MobileSMS", 14) == BridgeFilter.Decision.ALERT_BUZZ, "daytime SMS buzzes");
        check(bf.evaluate(sms, "com.apple.MobileSMS", 23) == BridgeFilter.Decision.SILENT_LOG_ONLY, "quiet hours silences SMS");
        check(bf.evaluate(pre, "com.apple.MobileSMS", 14) == BridgeFilter.Decision.SILENT_LOG_ONLY, "pre-existing never buzzes");
        check(bf.evaluate(ev, "com.apple.mobilephone", 23) == BridgeFilter.Decision.ALERT_INCOMING_CALL, "call breaks through quiet hours");

        bf.toggleMute("com.burbn.instagram");
        check(bf.evaluate(sms, "com.burbn.instagram", 14) == BridgeFilter.Decision.MUTED_DROP, "muted app dropped");
        bf.setQuietHours(true, 22, 7, false);
        check(bf.evaluate(ev, "com.apple.mobilephone", 23) == BridgeFilter.Decision.SILENT_LOG_ONLY, "call silenced when allowCalls=false");

        System.out.println("IWEAR_PROTOCOL_VERIFIED checks=" + checks);
    }

    private static byte[] concat(byte[] head, String utf8) {
        byte[] b = utf8.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[head.length + b.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(b, 0, out, head.length, b.length);
        return out;
    }
}
