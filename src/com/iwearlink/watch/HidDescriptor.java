package com.iwearlink.watch;

import java.util.HashMap;
import java.util.Map;

/**
 * Pure-Java USB/Bluetooth HID composite report descriptor and report frame builders
 * for iWear Link Pro's zero-app-required iPhone Camera Shutter & Presentation Clicker.
 *
 * <p>Zero Android imports so every byte of the descriptor and every HID input frame can be
 * verified directly on the host JVM.
 *
 * <ul>
 *   <li><b>Report ID 1 (Consumer Control, 1 byte):</b> Volume Up (iOS Camera Shutter / Video
 *       Start-Stop), Volume Down, Play/Pause, Next Track, Previous Track + 3-bit padding.</li>
 *   <li><b>Report ID 2 (Keyboard, 8 bytes):</b> Boot-style keyboard report (modifier byte,
 *       reserved byte, 6 keycode slots) for Keynote / PowerPoint / Google Slides navigation.</li>
 * </ul>
 */
public final class HidDescriptor {

    private HidDescriptor() {}

    // ------------------------------------------------------------------ Report IDs & Sizes

    public static final int REPORT_ID_CONSUMER = 1;
    public static final int REPORT_ID_KEYBOARD = 2;

    public static final int CONSUMER_REPORT_LEN = 1;
    public static final int KEYBOARD_REPORT_LEN = 8;

    // ------------------------------------------------------------------ Consumer Bitmasks (Report ID 1)

    /** Bit 0 (Usage 0xE9 Volume Increment) — triggers iPhone Camera shutter & video toggle. */
    public static final int CONSUMER_VOLUME_UP   = 0x01;
    /** Bit 1 (Usage 0xEA Volume Decrement) — alternate camera shutter / volume down. */
    public static final int CONSUMER_VOLUME_DOWN = 0x02;
    /** Bit 2 (Usage 0xCD Play/Pause). */
    public static final int CONSUMER_PLAY_PAUSE  = 0x04;
    /** Bit 3 (Usage 0xB5 Scan Next Track). */
    public static final int CONSUMER_NEXT_TRACK  = 0x08;
    /** Bit 4 (Usage 0xB6 Scan Previous Track). */
    public static final int CONSUMER_PREV_TRACK  = 0x10;
    /** Valid 5-bit mask; bits 5-7 are constant padding and always cleared. */
    public static final int CONSUMER_VALID_MASK  = 0x1F;

    // ------------------------------------------------------------------ Keyboard Modifiers & Usages (Report ID 2)

    public static final byte MOD_NONE       = 0x00;
    public static final byte MOD_LEFT_CTRL  = 0x01;
    public static final byte MOD_LEFT_SHIFT = 0x02;
    public static final byte MOD_LEFT_ALT   = 0x04;
    public static final byte MOD_LEFT_GUI   = 0x08;

    public static final byte KEY_NONE  = 0x00;
    /** 'B' — toggles black screen in Apple Keynote and Microsoft PowerPoint. */
    public static final byte KEY_B     = 0x05;
    public static final byte KEY_ENTER = 0x28;
    public static final byte KEY_ESC   = 0x29;
    public static final byte KEY_SPACE = 0x2C;
    /** Right Arrow — next slide in Keynote, PowerPoint, and Google Slides. */
    public static final byte KEY_RIGHT = 0x4F;
    /** Left Arrow — previous slide. */
    public static final byte KEY_LEFT  = 0x50;

    // ------------------------------------------------------------------ Shutter Timer & Burst Bounds

    public static final int[] TIMER_OPTIONS_SEC = { 0, 3, 5, 10 };
    public static final int[] BURST_OPTIONS     = { 1, 3, 5 };

    public static final int MIN_DELAY_SEC   = 0;
    public static final int MAX_DELAY_SEC   = 10;
    public static final int MIN_BURST_COUNT = 1;
    public static final int MAX_BURST_COUNT = 5;

    /** Duration a virtual HID button/key is held before sending its release report. */
    public static final long KEY_HOLD_MS       = 80L;
    /** Spacing between consecutive shutter triggers in burst mode. */
    public static final long BURST_INTERVAL_MS = 550L;

    // ------------------------------------------------------------------ Composite HID Report Descriptor

    /**
     * USB HID 1.11 composite report descriptor declaring:
     * <ol>
     *   <li>Report ID 1: Consumer Control (5 x 1-bit usages + 3-bit constant pad = 1 byte)</li>
     *   <li>Report ID 2: Keyboard (modifier + reserved + 6 keycodes = 8 bytes)</li>
     * </ol>
     */
    public static final byte[] REPORT_DESCRIPTOR = new byte[] {
            // --- Report ID 1: Consumer Control (1 byte) ---
            0x05, 0x0C,        // Usage Page (Consumer Devices)
            0x09, 0x01,        // Usage (Consumer Control)
            (byte) 0xA1, 0x01, // Collection (Application)
            (byte) 0x85, 0x01, //   Report ID (1)
            0x15, 0x00,        //   Logical Minimum (0)
            0x25, 0x01,        //   Logical Maximum (1)
            0x75, 0x01,        //   Report Size (1)
            (byte) 0x95, 0x05, //   Report Count (5)
            0x09, (byte) 0xE9, //   Usage (Volume Increment)     [bit 0]
            0x09, (byte) 0xEA, //   Usage (Volume Decrement)     [bit 1]
            0x09, (byte) 0xCD, //   Usage (Play/Pause)           [bit 2]
            0x09, (byte) 0xB5, //   Usage (Scan Next Track)      [bit 3]
            0x09, (byte) 0xB6, //   Usage (Scan Previous Track)  [bit 4]
            (byte) 0x81, 0x02, //   Input (Data, Var, Abs)
            0x75, 0x03,        //   Report Size (3)
            (byte) 0x95, 0x01, //   Report Count (1)
            (byte) 0x81, 0x03, //   Input (Const, Var, Abs)      [bits 5-7 pad]
            (byte) 0xC0,       // End Collection

            // --- Report ID 2: Keyboard (8 bytes) ---
            0x05, 0x01,        // Usage Page (Generic Desktop)
            0x09, 0x06,        // Usage (Keyboard)
            (byte) 0xA1, 0x01, // Collection (Application)
            (byte) 0x85, 0x02, //   Report ID (2)
            0x05, 0x07,        //   Usage Page (Keyboard/Keypad)
            0x19, (byte) 0xE0, //   Usage Minimum (Left Control)
            0x29, (byte) 0xE7, //   Usage Maximum (Right GUI)
            0x15, 0x00,        //   Logical Minimum (0)
            0x25, 0x01,        //   Logical Maximum (1)
            0x75, 0x01,        //   Report Size (1)
            (byte) 0x95, 0x08, //   Report Count (8)
            (byte) 0x81, 0x02, //   Input (Data, Var, Abs)       [byte 0: modifiers]
            (byte) 0x95, 0x01, //   Report Count (1)
            0x75, 0x08,        //   Report Size (8)
            (byte) 0x81, 0x01, //   Input (Const, Array, Abs)    [byte 1: reserved]
            (byte) 0x95, 0x06, //   Report Count (6)
            0x75, 0x08,        //   Report Size (8)
            0x15, 0x00,        //   Logical Minimum (0)
            0x25, 0x65,        //   Logical Maximum (101)
            0x05, 0x07,        //   Usage Page (Keyboard/Keypad)
            0x19, 0x00,        //   Usage Minimum (0)
            0x29, 0x65,        //   Usage Maximum (101)
            (byte) 0x81, 0x00, //   Input (Data, Array, Abs)     [bytes 2-7: 6 keycodes]
            (byte) 0xC0        // End Collection
    };

    // ------------------------------------------------------------------ Report Frame Builders

    /** Builds a 1-byte Consumer Control input report (Report ID 1) with padding bits masked off. */
    public static byte[] consumerPress(int mask) {
        return new byte[] { (byte) (mask & CONSUMER_VALID_MASK) };
    }

    /** Builds a 1-byte Consumer Control release (all keys up) report. */
    public static byte[] consumerRelease() {
        return new byte[] { 0x00 };
    }

    /** Builds an 8-byte boot-style Keyboard input report (Report ID 2). */
    public static byte[] keyboardPress(byte modifier, byte keyCode) {
        return new byte[] { modifier, 0x00, keyCode, 0x00, 0x00, 0x00, 0x00, 0x00 };
    }

    /** Builds an 8-byte Keyboard release (all keys up) report. */
    public static byte[] keyboardRelease() {
        return new byte[KEYBOARD_REPORT_LEN];
    }

    // ------------------------------------------------------------------ Timer & Burst Helpers

    /** Clamps a countdown delay in seconds to [{@link #MIN_DELAY_SEC}, {@link #MAX_DELAY_SEC}]. */
    public static int clampDelaySec(int delaySec) {
        if (delaySec < MIN_DELAY_SEC) return MIN_DELAY_SEC;
        if (delaySec > MAX_DELAY_SEC) return MAX_DELAY_SEC;
        return delaySec;
    }

    /** Clamps a burst shot count to [{@link #MIN_BURST_COUNT}, {@link #MAX_BURST_COUNT}]. */
    public static int clampBurstCount(int burstCount) {
        if (burstCount < MIN_BURST_COUNT) return MIN_BURST_COUNT;
        if (burstCount > MAX_BURST_COUNT) return MAX_BURST_COUNT;
        return burstCount;
    }

    /** Returns true during the final 3 countdown seconds (3, 2, 1) when haptic ticks play. */
    public static boolean isCountdownHapticTick(int remainingSec) {
        return remainingSec >= 1 && remainingSec <= 3;
    }

    /** Computes elapsed time in ms from trigger until the final burst shot fires. */
    public static long totalSequenceDurationMs(int delaySec, int burstCount) {
        int d = clampDelaySec(delaySec);
        int b = clampBurstCount(burstCount);
        return d * 1000L + (b - 1) * BURST_INTERVAL_MS;
    }

    // ------------------------------------------------------------------ Structural Descriptor Validator

    /**
     * Validates a composite USB/Bluetooth HID report descriptor structurally per USB HID 1.11:
     * <ul>
     *   <li>Every short/long item is complete and within array bounds</li>
     *   <li>Usage Page is declared before opening a Collection</li>
     *   <li>Every Collection (0xA1) is properly balanced by an End Collection (0xC0)</li>
     *   <li>No invalid Report ID 0; both Report ID 1 and Report ID 2 are declared</li>
     *   <li>Every Input item sits inside a Collection with positive Report Size &amp; Count,
     *       and total input bits for Report IDs 1 and 2 are byte-aligned (&gt; 0 and divisible by 8)</li>
     * </ul>
     */
    public static boolean isValidDescriptor(byte[] desc) {
        Map<Integer, Integer> inputBits = parseInputBitsByReportId(desc);
        if (inputBits == null) return false;
        Integer r1Bits = inputBits.get(REPORT_ID_CONSUMER);
        Integer r2Bits = inputBits.get(REPORT_ID_KEYBOARD);
        if (r1Bits == null || r2Bits == null) return false;
        return r1Bits > 0 && (r1Bits % 8) == 0
                && r2Bits > 0 && (r2Bits % 8) == 0;
    }

    /**
     * Parses a HID report descriptor and returns the input payload size in bytes for the given
     * {@code reportId}, or {@code -1} if the descriptor is invalid, the ID is absent, or the
     * total input bit count is not byte-aligned.
     */
    public static int inputReportByteLength(byte[] desc, int reportId) {
        Map<Integer, Integer> inputBits = parseInputBitsByReportId(desc);
        if (inputBits == null) return -1;
        Integer bits = inputBits.get(reportId);
        if (bits == null || bits <= 0 || (bits % 8) != 0) return -1;
        return bits / 8;
    }

    private static Map<Integer, Integer> parseInputBitsByReportId(byte[] desc) {
        if (desc == null || desc.length == 0) return null;

        boolean sawUsagePage = false;
        int collectionDepth = 0;
        int collectionCount = 0;
        int currentReportId = -1;
        int reportSize = 0;
        int reportCount = 0;
        Map<Integer, Integer> inputBitsByReport = new HashMap<>();

        int i = 0;
        while (i < desc.length) {
            int prefix = desc[i] & 0xFF;

            // Long item (0xFE)
            if (prefix == 0xFE) {
                if (i + 2 >= desc.length) return null;
                int longLen = desc[i + 1] & 0xFF;
                if (i + 3 + longLen > desc.length) return null;
                i += 3 + longLen;
                continue;
            }

            int sizeCode = prefix & 0x03;
            int dataLen = (sizeCode == 3) ? 4 : sizeCode;
            int type = (prefix >> 2) & 0x03;
            int tag = (prefix >> 4) & 0x0F;

            if (i + 1 + dataLen > desc.length) return null;

            int val = 0;
            for (int b = 0; b < dataLen; b++) {
                val |= (desc[i + 1 + b] & 0xFF) << (8 * b);
            }

            if (type == 1) { // Global item
                if (tag == 0x0) { // Usage Page
                    if (dataLen == 0) return null;
                    sawUsagePage = true;
                } else if (tag == 0x7) { // Report Size
                    if (dataLen == 0) return null;
                    reportSize = val;
                } else if (tag == 0x8) { // Report ID
                    if (dataLen != 1 || val == 0) return null;
                    currentReportId = val;
                    inputBitsByReport.putIfAbsent(currentReportId, 0);
                } else if (tag == 0x9) { // Report Count
                    if (dataLen == 0) return null;
                    reportCount = val;
                }
            } else if (type == 0) { // Main item
                if (tag == 0xA) { // Collection
                    if (!sawUsagePage || dataLen == 0) return null;
                    collectionDepth++;
                    collectionCount++;
                } else if (tag == 0xC) { // End Collection
                    if (dataLen != 0) return null;
                    collectionDepth--;
                    if (collectionDepth < 0) return null;
                } else if (tag == 0x8) { // Input
                    if (collectionDepth <= 0 || reportSize <= 0 || reportCount <= 0) return null;
                    if (currentReportId > 0) {
                        int prev = inputBitsByReport.getOrDefault(currentReportId, 0);
                        inputBitsByReport.put(currentReportId, prev + (reportSize * reportCount));
                    }
                }
            }

            i += 1 + dataLen;
        }

        if (!sawUsagePage || collectionDepth != 0 || collectionCount == 0) {
            return null;
        }
        return inputBitsByReport;
    }
}
