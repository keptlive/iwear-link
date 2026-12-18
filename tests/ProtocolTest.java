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

        // 8. Regression: BridgeFilter EVENT_MODIFIED -> SILENT_LOG_ONLY (Maps/Live Activities/Mail updates never buzz)
        bf.setQuietHours(false, 22, 7, true);
        AncsProtocol.NotificationEvent modAlert = new AncsProtocol.NotificationEvent(
                AncsProtocol.EVENT_MODIFIED, AncsProtocol.FLAG_IMPORTANT, AncsProtocol.CAT_LOCATION, 1, 200L);
        AncsProtocol.NotificationEvent modCall = new AncsProtocol.NotificationEvent(
                AncsProtocol.EVENT_MODIFIED, AncsProtocol.FLAG_IMPORTANT, AncsProtocol.CAT_INCOMING_CALL, 1, 201L);
        check(bf.evaluate(modAlert, "com.apple.Maps", 14) == BridgeFilter.Decision.SILENT_LOG_ONLY,
                "EVENT_MODIFIED alert is SILENT_LOG_ONLY");
        check(bf.evaluate(modCall, "com.apple.mobilephone", 14) == BridgeFilter.Decision.SILENT_LOG_ONLY,
                "EVENT_MODIFIED call does not re-pop full-screen ring");
        check(bf.evaluate(modAlert, "com.burbn.instagram", 14) == BridgeFilter.Decision.MUTED_DROP,
                "EVENT_MODIFIED from muted app is still MUTED_DROP");

        // 9. Regression: DataSourceAssembler stray-chunk resilience & oversized-tuple fail-fast
        asm.expectNotificationAttrs(7);
        check(asm.feed(new byte[]{0x05, 0x11, 0x22, 0x33}) == null, "stray wrong-cmd chunk returns null");
        check(asm.isExpecting(), "stray wrong-cmd chunk preserves expectedCmd/expectedAttrCount");
        AncsProtocol.DataSourceAssembler.CompletedResponse recovered = null;
        for (int pos = 0; pos < wire.length; pos += 11) {
            byte[] chunk = Arrays.copyOfRange(wire, pos, Math.min(wire.length, pos + 11));
            recovered = asm.feed(chunk);
        }
        check(recovered != null && recovered.uid == 0x12345678L, "valid response succeeds right after stray chunk");
        check("Mom".equals(recovered.attributes.get(AncsProtocol.ATTR_TITLE)), "recovered title intact");

        // Oversized tuple length (> MAX_REASSEMBLY_BYTES) fails fast without wiping expectation
        asm.expectNotificationAttrs(1);
        byte[] corruptTuple = new byte[]{
                AncsProtocol.CMD_GET_NOTIFICATION_ATTRS,
                0x01, 0x00, 0x00, 0x00,      // uid = 1
                AncsProtocol.ATTR_TITLE,     // attrId
                (byte) 0xFF, (byte) 0xFF,    // len = 65535 > MAX_REASSEMBLY_BYTES
                'x', 'y'
        };
        check(asm.feed(corruptTuple) == null, "oversized tuple length fails fast");
        check(asm.isExpecting(), "oversized tuple discards corrupt buffer while keeping expectation");
        ByteArrayOutputStream validSingle = new ByteArrayOutputStream();
        validSingle.write(AncsProtocol.CMD_GET_NOTIFICATION_ATTRS);
        validSingle.write(new byte[]{0x09, 0x00, 0x00, 0x00});
        validSingle.write(buildTuple(AncsProtocol.ATTR_TITLE, "Recovered"));
        AncsProtocol.DataSourceAssembler.CompletedResponse afterOverflow = asm.feed(validSingle.toByteArray());
        check(afterOverflow != null && afterOverflow.uid == 9L
                && "Recovered".equals(afterOverflow.attributes.get(AncsProtocol.ATTR_TITLE)),
                "fresh valid response parses cleanly after oversized-tuple fail-fast");

        // 10. Regression: AmsProtocol empty-string reset & NaN/Infinity rejection
        AmsProtocol.MediaState ams = new AmsProtocol.MediaState();
        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_PLAYBACK_INFO, "1,1.5,42.5");
        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_VOLUME, "0.75");
        ams.applyAttributeValue(AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_DURATION, "240.0");
        check(ams.isPlaying() && ams.playbackRate == 1.5f && ams.elapsedSec == 42.5f, "AMS initial playback state");
        check(Math.abs(ams.volume01 - 0.75f) < 0.001f && ams.durationSec == 240.0f, "AMS initial vol & duration");

        // NaN / Infinity / -Infinity must be rejected cleanly without corrupting finite fields
        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_VOLUME, "NaN");
        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_VOLUME, "Infinity");
        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_VOLUME, "-Infinity");
        check(Float.isFinite(ams.volume01) && Math.abs(ams.volume01 - 0.75f) < 0.001f, "AMS volume rejects NaN/Inf");

        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_PLAYBACK_INFO, "1,NaN,Infinity");
        check(Float.isFinite(ams.playbackRate) && ams.playbackRate == 1.5f, "AMS playbackRate rejects NaN");
        check(Float.isFinite(ams.elapsedSec) && ams.elapsedSec == 42.5f, "AMS elapsedSec rejects Infinity");

        ams.applyAttributeValue(AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_DURATION, "NaN");
        ams.applyAttributeValue(AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_DURATION, "Infinity");
        ams.applyAttributeValue(AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_DURATION, "-Infinity");
        check(Float.isFinite(ams.durationSec) && ams.durationSec == 240.0f, "AMS duration rejects NaN/Inf");

        // Empty string "" resets stale playbackState/playbackRate/elapsedSec & durationSec
        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_PLAYBACK_INFO, "");
        check(ams.playbackState == AmsProtocol.STATE_PAUSED && !ams.isPlaying(), "empty playbackInfo resets state to PAUSED");
        check(ams.playbackRate == 0f && ams.elapsedSec == 0f, "empty playbackInfo resets rate & elapsedSec");

        ams.applyAttributeValue(AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_DURATION, "");
        check(ams.durationSec == 0f, "empty duration resets durationSec to 0");

        // Negative elapsed/duration clamp to 0
        ams.applyAttributeValue(AmsProtocol.ENTITY_PLAYER, AmsProtocol.PLAYER_ATTR_PLAYBACK_INFO, "1,1.0,-5.0");
        ams.applyAttributeValue(AmsProtocol.ENTITY_TRACK, AmsProtocol.TRACK_ATTR_DURATION, "-12.0");
        check(ams.elapsedSec == 0f && ams.durationSec == 0f, "negative elapsed/duration clamp to 0");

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
