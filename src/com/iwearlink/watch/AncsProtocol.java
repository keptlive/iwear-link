package com.iwearlink.watch;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Pure-Java Apple Notification Center Service (ANCS v1.1) binary codec & chunked reassembler.
 *
 * Implements Apple's official ANCS specification:
 *  - Notification Source (8-byte LE event frames)
 *  - Control Point commands (GetNotificationAttributes, GetAppAttributes, PerformNotificationAction)
 *  - Chunked multi-packet Data Source reassembly across arbitrary BLE MTU boundaries
 *  - Standard iOS Battery & Current Time Service UUIDs
 *
 * Zero Android dependencies so every byte layout is verified on the host JVM (ProtocolTest).
 */
public final class AncsProtocol {

    // Apple ANCS v1.1 UUIDs
    public static final UUID SERVICE_UUID             = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0");
    public static final UUID NOTIFICATION_SOURCE_UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD");
    public static final UUID CONTROL_POINT_UUID       = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9");
    public static final UUID DATA_SOURCE_UUID         = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB");

    // Standard BLE descriptors & iOS helper services
    public static final UUID CCCD_UUID                = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB");
    public static final UUID BATTERY_SERVICE_UUID     = UUID.fromString("0000180F-0000-1000-8000-00805F9B34FB");
    public static final UUID BATTERY_LEVEL_UUID       = UUID.fromString("00002A19-0000-1000-8000-00805F9B34FB");
    public static final UUID CURRENT_TIME_SERVICE_UUID = UUID.fromString("00001805-0000-1000-8000-00805F9B34FB");
    public static final UUID CURRENT_TIME_UUID        = UUID.fromString("00002A2B-0000-1000-8000-00805F9B34FB");

    // Local GATT server pairing trigger service exposed by iWear Link on the watch
    public static final UUID WATCH_BRIDGE_SERVICE_UUID = UUID.fromString("49574C00-9B41-4A1E-8C2F-10A2B3C4D5E6");
    public static final UUID WATCH_BRIDGE_STATUS_UUID  = UUID.fromString("49574C01-9B41-4A1E-8C2F-10A2B3C4D5E6");

    // Event IDs
    public static final int EVENT_ADDED    = 0;
    public static final int EVENT_MODIFIED = 1;
    public static final int EVENT_REMOVED  = 2;

    // Event Flags
    public static final int FLAG_SILENT          = 1 << 0;
    public static final int FLAG_IMPORTANT       = 1 << 1;
    public static final int FLAG_PRE_EXISTING    = 1 << 2;
    public static final int FLAG_POSITIVE_ACTION = 1 << 3;
    public static final int FLAG_NEGATIVE_ACTION = 1 << 4;

    // Category IDs
    public static final int CAT_OTHER            = 0;
    public static final int CAT_INCOMING_CALL    = 1;
    public static final int CAT_MISSED_CALL      = 2;
    public static final int CAT_VOICEMAIL        = 3;
    public static final int CAT_SOCIAL           = 4;
    public static final int CAT_SCHEDULE         = 5;
    public static final int CAT_EMAIL            = 6;
    public static final int CAT_NEWS             = 7;
    public static final int CAT_HEALTH_FITNESS   = 8;
    public static final int CAT_BUSINESS_FINANCE = 9;
    public static final int CAT_LOCATION         = 10;
    public static final int CAT_ENTERTAINMENT    = 11;

    // Control Point Command IDs
    public static final int CMD_GET_NOTIFICATION_ATTRS = 0;
    public static final int CMD_GET_APP_ATTRS          = 1;
    public static final int CMD_PERFORM_ACTION         = 2;

    // Notification Attribute IDs
    public static final int ATTR_APP_ID        = 0;
    public static final int ATTR_TITLE         = 1;
    public static final int ATTR_SUBTITLE      = 2;
    public static final int ATTR_MESSAGE       = 3;
    public static final int ATTR_MESSAGE_SIZE  = 4;
    public static final int ATTR_DATE          = 5;
    public static final int ATTR_POS_LABEL     = 6;
    public static final int ATTR_NEG_LABEL     = 7;

    // App Attribute IDs
    public static final int APP_ATTR_DISPLAY_NAME = 0;

    // Action IDs
    public static final int ACTION_POSITIVE = 0;
    public static final int ACTION_NEGATIVE = 1;

    // Attribute max lengths (requested on Control Point)
    public static final int MAX_TITLE_BYTES    = 64;
    public static final int MAX_SUBTITLE_BYTES = 48;
    public static final int MAX_MESSAGE_BYTES  = 240;

    private static final int MAX_REASSEMBLY_BYTES = 2048;

    private static final Map<String, String> KNOWN_IOS_APPS;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("com.apple.MobileSMS", "Messages");
        m.put("com.apple.mobilephone", "Phone");
        m.put("com.apple.facetime", "FaceTime");
        m.put("com.apple.mobilemail", "Mail");
        m.put("com.apple.mobilecal", "Calendar");
        m.put("com.apple.reminders", "Reminders");
        m.put("com.apple.Home", "Home");
        m.put("com.apple.Maps", "Maps");
        m.put("com.apple.weather", "Weather");
        m.put("com.apple.news", "News");
        m.put("net.whatsapp.WhatsApp", "WhatsApp");
        m.put("org.whispersystems.signal", "Signal");
        m.put("ph.telegra.Telegraph", "Telegram");
        m.put("com.google.Gmail", "Gmail");
        m.put("com.google.calendar", "Google Cal");
        m.put("com.microsoft.Office.Outlook", "Outlook");
        m.put("com.tinyspeck.chatlyio", "Slack");
        m.put("com.hammerandchisel.discord", "Discord");
        m.put("com.burbn.instagram", "Instagram");
        m.put("com.facebook.Messenger", "Messenger");
        m.put("com.facebook.Facebook", "Facebook");
        m.put("com.atebits.Tweetie2", "X");
        m.put("com.ubercab.UberClient", "Uber");
        m.put("com.ring", "Ring");
        KNOWN_IOS_APPS = Collections.unmodifiableMap(m);
    }

    /** Parsed 8-byte Notification Source frame. */
    public static final class NotificationEvent {
        public final int eventId;
        public final int eventFlags;
        public final int categoryId;
        public final int categoryCount;
        public final long uid;

        public NotificationEvent(int eventId, int eventFlags, int categoryId, int categoryCount, long uid) {
            this.eventId = eventId;
            this.eventFlags = eventFlags;
            this.categoryId = categoryId;
            this.categoryCount = categoryCount;
            this.uid = uid;
        }

        public boolean isSilent()          { return (eventFlags & FLAG_SILENT) != 0; }
        public boolean isImportant()       { return (eventFlags & FLAG_IMPORTANT) != 0; }
        public boolean isPreExisting()     { return (eventFlags & FLAG_PRE_EXISTING) != 0; }
        public boolean hasPositiveAction() { return (eventFlags & FLAG_POSITIVE_ACTION) != 0; }
        public boolean hasNegativeAction() { return (eventFlags & FLAG_NEGATIVE_ACTION) != 0; }
        public boolean isIncomingCall()    { return categoryId == CAT_INCOMING_CALL; }
    }

    /** Completed notification detail assembled from ANCS Data Source. */
    public static final class NotificationDetail {
        public final long uid;
        public final int categoryId;
        public final int eventFlags;
        public final String appId;
        public final String appName;
        public final String title;
        public final String subtitle;
        public final String message;
        public final String rawDate;
        public final String positiveLabel;
        public final String negativeLabel;
        public final long receivedAtMs;

        public NotificationDetail(long uid, int categoryId, int eventFlags,
                                  String appId, String appName, String title, String subtitle,
                                  String message, String rawDate, String positiveLabel,
                                  String negativeLabel, long receivedAtMs) {
            this.uid = uid;
            this.categoryId = categoryId;
            this.eventFlags = eventFlags;
            this.appId = appId != null ? appId : "";
            this.appName = (appName != null && !appName.isEmpty()) ? appName : friendlyAppNameFallback(this.appId);
            this.title = title != null ? title : "";
            this.subtitle = subtitle != null ? subtitle : "";
            this.message = message != null ? message : "";
            this.rawDate = rawDate != null ? rawDate : "";
            this.positiveLabel = positiveLabel != null ? positiveLabel : "";
            this.negativeLabel = negativeLabel != null ? negativeLabel : "";
            this.receivedAtMs = receivedAtMs;
        }

        public boolean isIncomingCall()    { return categoryId == CAT_INCOMING_CALL; }
        public boolean hasPositiveAction() { return (eventFlags & FLAG_POSITIVE_ACTION) != 0; }
        public boolean hasNegativeAction() { return (eventFlags & FLAG_NEGATIVE_ACTION) != 0; }

        public NotificationDetail withAppName(String resolvedName) {
            if (resolvedName == null || resolvedName.isEmpty()) return this;
            return new NotificationDetail(uid, categoryId, eventFlags, appId, resolvedName,
                    title, subtitle, message, rawDate, positiveLabel, negativeLabel, receivedAtMs);
        }
    }

    /** Parses an 8-byte ANCS Notification Source packet. Returns null if malformed. */
    public static NotificationEvent parseNotificationSource(byte[] data) {
        if (data == null || data.length < 8) return null;
        int eventId = data[0] & 0xFF;
        if (eventId > EVENT_REMOVED) return null;
        int flags = data[1] & 0xFF;
        int catId = data[2] & 0xFF;
        int catCnt = data[3] & 0xFF;
        long uid = (data[4] & 0xFFL)
                | ((data[5] & 0xFFL) << 8)
                | ((data[6] & 0xFFL) << 16)
                | ((data[7] & 0xFFL) << 24);
        return new NotificationEvent(eventId, flags, catId, catCnt, uid);
    }

    /**
     * Builds the expected list of attribute IDs for a GetNotificationAttributes request.
     * Critically only includes Positive/Negative label attrs when the event flags permit them.
     */
    public static int[] requestedAttrsFor(boolean hasPositive, boolean hasNegative) {
        List<Integer> list = new ArrayList<>(7);
        list.add(ATTR_APP_ID);
        list.add(ATTR_TITLE);
        list.add(ATTR_SUBTITLE);
        list.add(ATTR_MESSAGE);
        list.add(ATTR_DATE);
        if (hasPositive) list.add(ATTR_POS_LABEL);
        if (hasNegative) list.add(ATTR_NEG_LABEL);
        int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    /** Encodes Control Point Command 0 (GetNotificationAttributes). */
    public static byte[] buildGetNotificationAttributes(long uid, boolean hasPositive, boolean hasNegative) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32);
        out.write(CMD_GET_NOTIFICATION_ATTRS);
        writeU32Le(out, uid);
        out.write(ATTR_APP_ID);
        out.write(ATTR_TITLE);    writeU16Le(out, MAX_TITLE_BYTES);
        out.write(ATTR_SUBTITLE); writeU16Le(out, MAX_SUBTITLE_BYTES);
        out.write(ATTR_MESSAGE);  writeU16Le(out, MAX_MESSAGE_BYTES);
        out.write(ATTR_DATE);
        if (hasPositive) out.write(ATTR_POS_LABEL);
        if (hasNegative) out.write(ATTR_NEG_LABEL);
        return out.toByteArray();
    }

    /** Encodes Control Point Command 1 (GetAppAttributes -> DisplayName). */
    public static byte[] buildGetAppAttributes(String appId) {
        if (appId == null || appId.isEmpty()) return new byte[0];
        byte[] idBytes = appId.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(idBytes.length + 3);
        out.write(CMD_GET_APP_ATTRS);
        out.write(idBytes, 0, idBytes.length);
        out.write(0); // null terminator required by ANCS spec
        out.write(APP_ATTR_DISPLAY_NAME);
        return out.toByteArray();
    }

    /** Encodes Control Point Command 2 (PerformNotificationAction). */
    public static byte[] buildPerformAction(long uid, boolean positive) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(6);
        out.write(CMD_PERFORM_ACTION);
        writeU32Le(out, uid);
        out.write(positive ? ACTION_POSITIVE : ACTION_NEGATIVE);
        return out.toByteArray();
    }

    public static String categoryLabel(int categoryId) {
        switch (categoryId) {
            case CAT_INCOMING_CALL:    return "Call";
            case CAT_MISSED_CALL:      return "Missed Call";
            case CAT_VOICEMAIL:        return "Voicemail";
            case CAT_SOCIAL:           return "Social";
            case CAT_SCHEDULE:         return "Schedule";
            case CAT_EMAIL:            return "Email";
            case CAT_NEWS:             return "News";
            case CAT_HEALTH_FITNESS:   return "Health";
            case CAT_BUSINESS_FINANCE: return "Finance";
            case CAT_LOCATION:         return "Location";
            case CAT_ENTERTAINMENT:    return "Media";
            default:                   return "Alert";
        }
    }

    /** Returns a friendly display name for common iOS bundle identifiers before GetAppAttributes resolves. */
    public static String friendlyAppNameFallback(String bundleId) {
        if (bundleId == null || bundleId.isEmpty()) return "iPhone";
        String known = KNOWN_IOS_APPS.get(bundleId);
        if (known != null) return known;
        int dot = bundleId.lastIndexOf('.');
        String tail = (dot >= 0 && dot + 1 < bundleId.length()) ? bundleId.substring(dot + 1) : bundleId;
        if (tail.isEmpty()) return bundleId;
        return Character.toUpperCase(tail.charAt(0)) + tail.substring(1);
    }

    /** Formats Apple's ANCS Date (`yyyyMMdd'T'HHmmSS`, e.g. `20261218T140512`) as `14:05`. */
    public static String formatShortTime(String rawDate) {
        if (rawDate == null || rawDate.length() < 13) return "";
        int t = rawDate.indexOf('T');
        if (t < 0 || t + 5 > rawDate.length()) return "";
        String hh = rawDate.substring(t + 1, t + 3);
        String mm = rawDate.substring(t + 3, t + 5);
        return hh + ":" + mm;
    }

    /**
     * Stateful chunked reassembler for ANCS Data Source notify packets.
     * Caller sets the expected command & attribute count before writing to Control Point,
     * then feeds each incoming Data Source chunk until parse() returns a CompletedResponse.
     */
    public static final class DataSourceAssembler {
        public static final class CompletedResponse {
            public final int commandId;
            public final long uid;              // valid for CMD_GET_NOTIFICATION_ATTRS
            public final String appId;          // valid for CMD_GET_APP_ATTRS
            public final Map<Integer, String> attributes;

            CompletedResponse(int commandId, long uid, String appId, Map<Integer, String> attributes) {
                this.commandId = commandId;
                this.uid = uid;
                this.appId = appId;
                this.attributes = attributes;
            }
        }

        private static final Map<Integer, String> TUPLE_OVERFLOW = Collections.emptyMap();

        private final ByteArrayOutputStream buf = new ByteArrayOutputStream(256);
        private int expectedCmd = -1;
        private int expectedAttrCount = 0;

        public void expectNotificationAttrs(int attrCount) {
            buf.reset();
            expectedCmd = CMD_GET_NOTIFICATION_ATTRS;
            expectedAttrCount = attrCount;
        }

        public void expectAppAttrs(int attrCount) {
            buf.reset();
            expectedCmd = CMD_GET_APP_ATTRS;
            expectedAttrCount = attrCount;
        }

        public void reset() {
            buf.reset();
            expectedCmd = -1;
            expectedAttrCount = 0;
        }

        public boolean isExpecting() {
            return expectedCmd >= 0;
        }

        /** Feeds one BLE Data Source notification chunk. Returns CompletedResponse once complete, else null. */
        public CompletedResponse feed(byte[] chunk) {
            if (expectedCmd < 0 || chunk == null || chunk.length == 0) return null;
            if (buf.size() + chunk.length > MAX_REASSEMBLY_BYTES) {
                buf.reset();
                return null;
            }
            buf.write(chunk, 0, chunk.length);
            byte[] all = buf.toByteArray();
            if (all.length < 1) return null;
            int cmd = all[0] & 0xFF;
            if (cmd != expectedCmd) {
                // Stray/delayed chunk from a prior response: discard buffer ONLY, keep expecting real response.
                buf.reset();
                return null;
            }
            if (cmd == CMD_GET_NOTIFICATION_ATTRS) {
                if (all.length < 5) return null;
                long uid = (all[1] & 0xFFL)
                        | ((all[2] & 0xFFL) << 8)
                        | ((all[3] & 0xFFL) << 16)
                        | ((all[4] & 0xFFL) << 24);
                Map<Integer, String> attrs = tryParseTuples(all, 5, expectedAttrCount);
                if (attrs == TUPLE_OVERFLOW) {
                    buf.reset();
                    return null;
                }
                if (attrs == null) return null;
                reset();
                return new CompletedResponse(cmd, uid, "", attrs);
            } else if (cmd == CMD_GET_APP_ATTRS) {
                int nul = -1;
                for (int i = 1; i < all.length; i++) {
                    if (all[i] == 0) { nul = i; break; }
                }
                if (nul < 0) return null;
                String appId = new String(all, 1, nul - 1, StandardCharsets.UTF_8);
                Map<Integer, String> attrs = tryParseTuples(all, nul + 1, expectedAttrCount);
                if (attrs == TUPLE_OVERFLOW) {
                    buf.reset();
                    return null;
                }
                if (attrs == null) return null;
                reset();
                return new CompletedResponse(cmd, 0L, appId, attrs);
            }
            return null;
        }

        private static Map<Integer, String> tryParseTuples(byte[] data, int offset, int expectedCount) {
            Map<Integer, String> map = new HashMap<>();
            int pos = offset;
            int parsed = 0;
            while (parsed < expectedCount) {
                if (pos + 3 > data.length) return null; // need more chunks
                int attrId = data[pos] & 0xFF;
                int len = (data[pos + 1] & 0xFF) | ((data[pos + 2] & 0xFF) << 8);
                pos += 3;
                if (len > MAX_REASSEMBLY_BYTES || pos + len > MAX_REASSEMBLY_BYTES) {
                    return TUPLE_OVERFLOW; // fail fast on bogus/corrupt tuple length
                }
                if (pos + len > data.length) return null; // value still split across next BLE chunk
                String val = new String(data, pos, len, StandardCharsets.UTF_8);
                map.put(attrId, val);
                pos += len;
                parsed++;
            }
            return map;
        }
    }

    private static void writeU16Le(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static void writeU32Le(ByteArrayOutputStream out, long v) {
        out.write((int) (v & 0xFF));
        out.write((int) ((v >> 8) & 0xFF));
        out.write((int) ((v >> 16) & 0xFF));
        out.write((int) ((v >> 24) & 0xFF));
    }

    public static String describeSummary(NotificationDetail d) {
        if (d == null) return "";
        String t = formatShortTime(d.rawDate);
        return String.format(Locale.US, "%s%s: %s",
                d.appName, t.isEmpty() ? "" : (" (" + t + ")"),
                !d.title.isEmpty() ? d.title : d.message);
    }
}
