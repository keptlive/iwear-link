package com.iwearlink.watch;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java Apple Media Service (AMS v1.0) binary codec & state tracker.
 *
 * Lets a Wear OS watch display the active iOS track (title, artist, album, app, playback state,
 * volume) and control playback (play/pause, next, previous, volume up/down) over BLE.
 */
public final class AmsProtocol {

    public static final UUID SERVICE_UUID          = UUID.fromString("89D3502B-D01F-49FF-983E-44E2D0F0032A");
    public static final UUID REMOTE_COMMAND_UUID   = UUID.fromString("9B3C81D8-57B1-4A8A-B8DF-0E56F7CA51C2");
    public static final UUID ENTITY_UPDATE_UUID    = UUID.fromString("2F7CABCE-808D-411F-9A0C-BB92BA96C102");
    public static final UUID ENTITY_ATTRIBUTE_UUID = UUID.fromString("C6B2F38C-49DF-481D-A638-B60936A1B73B");

    // Remote Command IDs
    public static final int CMD_PLAY              = 0;
    public static final int CMD_PAUSE             = 1;
    public static final int CMD_TOGGLE_PLAY_PAUSE = 2;
    public static final int CMD_NEXT_TRACK        = 3;
    public static final int CMD_PREV_TRACK        = 4;
    public static final int CMD_VOLUME_UP         = 5;
    public static final int CMD_VOLUME_DOWN       = 6;

    // Entity IDs
    public static final int ENTITY_PLAYER = 0;
    public static final int ENTITY_QUEUE  = 1;
    public static final int ENTITY_TRACK  = 2;

    // Player Attribute IDs
    public static final int PLAYER_ATTR_NAME          = 0;
    public static final int PLAYER_ATTR_PLAYBACK_INFO = 1;
    public static final int PLAYER_ATTR_VOLUME        = 2;

    // Track Attribute IDs
    public static final int TRACK_ATTR_ARTIST   = 0;
    public static final int TRACK_ATTR_ALBUM    = 1;
    public static final int TRACK_ATTR_TITLE    = 2;
    public static final int TRACK_ATTR_DURATION = 3;

    // Playback States
    public static final int STATE_PAUSED       = 0;
    public static final int STATE_PLAYING      = 1;
    public static final int STATE_REWINDING    = 2;
    public static final int STATE_FAST_FORWARD = 3;

    public static final int UPDATE_FLAG_TRUNCATED = 1 << 0;

    public static byte[] buildRemoteCommand(int commandId) {
        return new byte[]{(byte) (commandId & 0xFF)};
    }

    /** Registers for Player Name, PlaybackInfo, and Volume updates. */
    public static byte[] buildRegisterPlayerUpdates() {
        return new byte[]{
                ENTITY_PLAYER,
                PLAYER_ATTR_NAME,
                PLAYER_ATTR_PLAYBACK_INFO,
                PLAYER_ATTR_VOLUME
        };
    }

    /** Registers for Track Artist, Album, Title, and Duration updates. */
    public static byte[] buildRegisterTrackUpdates() {
        return new byte[]{
                ENTITY_TRACK,
                TRACK_ATTR_ARTIST,
                TRACK_ATTR_ALBUM,
                TRACK_ATTR_TITLE,
                TRACK_ATTR_DURATION
        };
    }

    /** Requests the full non-truncated value via Entity Attribute characteristic. */
    public static byte[] buildReadAttribute(int entityId, int attrId) {
        return new byte[]{(byte) (entityId & 0xFF), (byte) (attrId & 0xFF)};
    }

    /** Live media playback snapshot driven by AMS Entity Update notifications. */
    public static final class MediaState {
        public volatile String playerName = "";
        public volatile int playbackState = STATE_PAUSED;
        public volatile float playbackRate = 0f;
        public volatile float elapsedSec = 0f;
        public volatile float volume01 = 0.5f;
        public volatile String artist = "";
        public volatile String album = "";
        public volatile String title = "";
        public volatile float durationSec = 0f;
        public final Set<Integer> supportedCommands = ConcurrentHashMap.newKeySet();

        public boolean isPlaying() {
            return playbackState == STATE_PLAYING;
        }

        public boolean hasTrack() {
            return !title.isEmpty() || !artist.isEmpty() || !playerName.isEmpty();
        }

        public void reset() {
            playerName = "";
            playbackState = STATE_PAUSED;
            playbackRate = 0f;
            elapsedSec = 0f;
            volume01 = 0.5f;
            artist = "";
            album = "";
            title = "";
            durationSec = 0f;
            supportedCommands.clear();
        }

        /** Parses a Remote Command notify packet (list of supported command IDs). */
        public void applySupportedCommands(byte[] data) {
            supportedCommands.clear();
            if (data == null) return;
            for (byte b : data) supportedCommands.add(b & 0xFF);
        }

        /**
         * Parses an Entity Update notify packet: [entityId, attrId, flags, utf8Value...].
         * Returns true if truncated (caller may read full string from Entity Attribute).
         */
        public boolean applyEntityUpdate(byte[] data) {
            if (data == null || data.length < 3) return false;
            int entity = data[0] & 0xFF;
            int attr = data[1] & 0xFF;
            int flags = data[2] & 0xFF;
            String val = (data.length > 3)
                    ? new String(data, 3, data.length - 3, StandardCharsets.UTF_8)
                    : "";
            applyAttributeValue(entity, attr, val);
            return (flags & UPDATE_FLAG_TRUNCATED) != 0;
        }

        public void applyAttributeValue(int entity, int attr, String val) {
            if (val == null) val = "";
            if (entity == ENTITY_PLAYER) {
                switch (attr) {
                    case PLAYER_ATTR_NAME:
                        playerName = val;
                        break;
                    case PLAYER_ATTR_PLAYBACK_INFO: {
                        // Format: "state,rate,elapsed" (e.g. "1,1.0,42.5"); empty string clears stale playback info
                        String trimmed = val.trim();
                        if (trimmed.isEmpty()) {
                            playbackState = STATE_PAUSED;
                            playbackRate = 0f;
                            elapsedSec = 0f;
                            break;
                        }
                        String[] parts = trimmed.split(",", -1);
                        if (parts.length >= 1) {
                            String p0 = parts[0].trim();
                            if (p0.isEmpty()) {
                                playbackState = STATE_PAUSED;
                            } else {
                                try { playbackState = Integer.parseInt(p0); } catch (NumberFormatException ignored) {}
                            }
                        }
                        if (parts.length >= 2) {
                            String p1 = parts[1].trim();
                            if (p1.isEmpty()) {
                                playbackRate = 0f;
                            } else {
                                try {
                                    float r = Float.parseFloat(p1);
                                    if (Float.isFinite(r)) playbackRate = r;
                                } catch (NumberFormatException ignored) {}
                            }
                        }
                        if (parts.length >= 3) {
                            String p2 = parts[2].trim();
                            if (p2.isEmpty()) {
                                elapsedSec = 0f;
                            } else {
                                try {
                                    float e = Float.parseFloat(p2);
                                    if (Float.isFinite(e)) elapsedSec = Math.max(0f, e);
                                } catch (NumberFormatException ignored) {}
                            }
                        }
                        break;
                    }
                    case PLAYER_ATTR_VOLUME: {
                        String trimmed = val.trim();
                        if (!trimmed.isEmpty()) {
                            try {
                                float v = Float.parseFloat(trimmed);
                                if (Float.isFinite(v)) {
                                    volume01 = Math.max(0f, Math.min(1f, v));
                                }
                            } catch (NumberFormatException ignored) {}
                        }
                        break;
                    }
                    default:
                        break;
                }
            } else if (entity == ENTITY_TRACK) {
                switch (attr) {
                    case TRACK_ATTR_ARTIST:
                        artist = val;
                        break;
                    case TRACK_ATTR_ALBUM:
                        album = val;
                        break;
                    case TRACK_ATTR_TITLE:
                        title = val;
                        break;
                    case TRACK_ATTR_DURATION: {
                        String trimmed = val.trim();
                        if (trimmed.isEmpty()) {
                            durationSec = 0f;
                        } else {
                            try {
                                float d = Float.parseFloat(trimmed);
                                if (Float.isFinite(d)) {
                                    durationSec = Math.max(0f, d);
                                }
                            } catch (NumberFormatException ignored) {}
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        }
    }
}
