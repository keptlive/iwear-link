import com.iwearlink.watch.CameraShutterEngine;
import com.iwearlink.watch.HidDescriptor;

import java.util.Arrays;

/**
 * Host JVM unit tests for Module 2 (Bluetooth HID Camera Shutter & Presentation Clicker):
 * composite HID Report Descriptor bytes, structural validator, Report IDs 1 & 2,
 * Consumer Control & Keyboard input frames, timer/burst bounds, and Classic vs BLE-only
 * device type classification.
 *
 * Run:
 *   javac -cp /root/android-sdk/android-35/android.jar -d /tmp/fix2-check \
 *     src/com/iwearlink/watch/HidDescriptor.java \
 *     src/com/iwearlink/watch/CameraShutterEngine.java \
 *     tests/HidShutterTest.java
 *   java -cp /tmp/fix2-check:/root/android-sdk/android-35/android.jar HidShutterTest
 */
public final class HidShutterTest {

    private static int checks = 0;

    private static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
    }

    private static boolean containsSubsequence(byte[] haystack, int... pattern) {
        outer:
        for (int i = 0; i <= haystack.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if ((haystack[i + j] & 0xFF) != (pattern[j] & 0xFF)) continue outer;
            }
            return true;
        }
        return false;
    }

    public static void main(String[] args) {
        byte[] desc = HidDescriptor.REPORT_DESCRIPTOR;

        // 1. Composite HID descriptor basic validity & byte-aligned input report sizes
        check(desc != null && desc.length == 82,
                "composite descriptor length should be 82 bytes (35 Consumer + 47 Keyboard; got "
                        + (desc == null ? -1 : desc.length) + ")");
        check(HidDescriptor.isValidDescriptor(desc), "production REPORT_DESCRIPTOR passes structural validation");
        check(HidDescriptor.inputReportByteLength(desc, HidDescriptor.REPORT_ID_CONSUMER) == 1,
                "Report ID 1 (Consumer Control) is exactly 1 byte (5 bits + 3-bit pad)");
        check(HidDescriptor.inputReportByteLength(desc, HidDescriptor.REPORT_ID_KEYBOARD) == 8,
                "Report ID 2 (Boot Keyboard) is exactly 8 bytes (modifier + reserved + 6 keys)");
        check(HidDescriptor.inputReportByteLength(desc, 3) == -1,
                "undeclared Report ID 3 returns -1");

        // 2. Exact Usage Pages, Report IDs, and Consumer Control usages in bit order
        check(containsSubsequence(desc, 0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x85, 0x01),
                "Consumer Control Application Collection with Report ID 1");
        check(containsSubsequence(desc,
                0x09, 0xE9, // bit 0: Volume Increment (iPhone Camera Shutter)
                0x09, 0xEA, // bit 1: Volume Decrement
                0x09, 0xCD, // bit 2: Play/Pause
                0x09, 0xB5, // bit 3: Scan Next Track
                0x09, 0xB6  // bit 4: Scan Previous Track
        ), "Consumer usages declared in exact bitmask order 0..4");
        check(containsSubsequence(desc, 0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x02),
                "Generic Desktop Keyboard Application Collection with Report ID 2");
        check(containsSubsequence(desc, 0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7),
                "Keyboard modifier range 0xE0..0xE7 declared");

        // 3. Structural validator rejects malformed descriptors
        check(!HidDescriptor.isValidDescriptor(null), "null descriptor rejected");
        check(!HidDescriptor.isValidDescriptor(new byte[0]), "empty descriptor rejected");

        // Missing final End Collection (unbalanced Collection/End Collection)
        byte[] missingEnd = Arrays.copyOf(desc, desc.length - 1);
        check(!HidDescriptor.isValidDescriptor(missingEnd), "unbalanced missing End Collection rejected");

        // Extra End Collection (negative nesting depth)
        byte[] extraEnd = Arrays.copyOf(desc, desc.length + 1);
        extraEnd[desc.length] = (byte) 0xC0;
        check(!HidDescriptor.isValidDescriptor(extraEnd), "extra End Collection rejected");

        // Only Report ID 1 (missing Keyboard Report ID 2)
        byte[] onlyConsumer = Arrays.copyOf(desc, 35);
        check(!HidDescriptor.isValidDescriptor(onlyConsumer), "descriptor missing Report ID 2 rejected");

        // Truncated item mid-descriptor
        byte[] truncated = Arrays.copyOf(desc, 7);
        check(!HidDescriptor.isValidDescriptor(truncated), "truncated HID item rejected");

        // Invalid Report ID 0 (forbidden by USB HID 1.11)
        byte[] reportIdZero = desc.clone();
        reportIdZero[7] = 0x00;
        check(!HidDescriptor.isValidDescriptor(reportIdZero), "Report ID 0 rejected");

        // Collection without preceding Usage Page
        byte[] noUsagePage = new byte[] {
                (byte) 0xA1, 0x01, (byte) 0x85, 0x01, 0x75, 0x08, (byte) 0x95, 0x01, (byte) 0x81, 0x02, (byte) 0xC0,
                (byte) 0xA1, 0x01, (byte) 0x85, 0x02, 0x75, 0x08, (byte) 0x95, 0x08, (byte) 0x81, 0x02, (byte) 0xC0
        };
        check(!HidDescriptor.isValidDescriptor(noUsagePage), "descriptor without Usage Page rejected");

        // Non-byte-aligned Consumer report (5 bits without 3-bit padding)
        byte[] unaligned = new byte[] {
                0x05, 0x0C, 0x09, 0x01, (byte) 0xA1, 0x01, (byte) 0x85, 0x01,
                0x75, 0x01, (byte) 0x95, 0x05, (byte) 0x81, 0x02, (byte) 0xC0,
                0x05, 0x01, 0x09, 0x06, (byte) 0xA1, 0x01, (byte) 0x85, 0x02,
                0x75, 0x08, (byte) 0x95, 0x08, (byte) 0x81, 0x00, (byte) 0xC0
        };
        check(!HidDescriptor.isValidDescriptor(unaligned), "non-byte-aligned 5-bit report rejected");

        // 4. Consumer Control frame builders (Report ID 1)
        byte[] volUp = HidDescriptor.consumerPress(HidDescriptor.CONSUMER_VOLUME_UP);
        check(volUp.length == 1 && volUp[0] == 0x01, "Volume Up shutter frame == [0x01]");
        check(Arrays.equals(HidDescriptor.consumerPress(HidDescriptor.CONSUMER_VOLUME_DOWN), new byte[]{0x02}),
                "Volume Down frame == [0x02]");
        check(Arrays.equals(HidDescriptor.consumerPress(HidDescriptor.CONSUMER_PLAY_PAUSE), new byte[]{0x04}),
                "Play/Pause frame == [0x04]");
        check(Arrays.equals(HidDescriptor.consumerPress(HidDescriptor.CONSUMER_NEXT_TRACK), new byte[]{0x08}),
                "Scan Next Track frame == [0x08]");
        check(Arrays.equals(HidDescriptor.consumerPress(HidDescriptor.CONSUMER_PREV_TRACK), new byte[]{0x10}),
                "Scan Previous Track frame == [0x10]");
        check(Arrays.equals(HidDescriptor.consumerPress(0xFF), new byte[]{0x1F}),
                "Consumer padding bits 5-7 masked to zero");
        byte[] cRel = HidDescriptor.consumerRelease();
        check(cRel.length == 1 && cRel[0] == 0x00, "Consumer release frame == [0x00]");

        // 5. Keyboard frame builders (Report ID 2 — 8-byte boot layout)
        byte[] nextSlide = HidDescriptor.keyboardPress(HidDescriptor.MOD_NONE, HidDescriptor.KEY_RIGHT);
        check(Arrays.equals(nextSlide, new byte[]{0x00, 0x00, 0x4F, 0x00, 0x00, 0x00, 0x00, 0x00}),
                "Next slide KEY_RIGHT (0x4F) 8-byte frame");
        byte[] prevSlide = HidDescriptor.keyboardPress(HidDescriptor.MOD_NONE, HidDescriptor.KEY_LEFT);
        check(Arrays.equals(prevSlide, new byte[]{0x00, 0x00, 0x50, 0x00, 0x00, 0x00, 0x00, 0x00}),
                "Prev slide KEY_LEFT (0x50) 8-byte frame");
        byte[] blackout = HidDescriptor.keyboardPress(HidDescriptor.MOD_NONE, HidDescriptor.KEY_B);
        check(Arrays.equals(blackout, new byte[]{0x00, 0x00, 0x05, 0x00, 0x00, 0x00, 0x00, 0x00}),
                "Blackout KEY_B (0x05) 8-byte frame");
        byte[] shiftEsc = HidDescriptor.keyboardPress(HidDescriptor.MOD_LEFT_SHIFT, HidDescriptor.KEY_ESC);
        check(shiftEsc.length == 8 && shiftEsc[0] == 0x02 && shiftEsc[1] == 0x00 && shiftEsc[2] == 0x29,
                "Modifier byte preserved & reserved byte stays 0x00");
        check(HidDescriptor.KEY_SPACE == 0x2C && HidDescriptor.KEY_ENTER == 0x28,
                "KEY_SPACE (0x2C) and KEY_ENTER (0x28) constants verified");
        byte[] kRel = HidDescriptor.keyboardRelease();
        check(Arrays.equals(kRel, new byte[8]), "Keyboard release frame is 8 zero bytes");

        // Fresh copy guarantee (mutating returned frames does not affect subsequent calls)
        volUp[0] = 0x7F;
        kRel[2] = 0x4F;
        check(HidDescriptor.consumerRelease()[0] == 0x00 && HidDescriptor.keyboardRelease()[2] == 0x00,
                "Builder methods return fresh defensive arrays");

        // 6. Burst & timer bounds, presets, and haptic tick window
        check(Arrays.equals(HidDescriptor.TIMER_OPTIONS_SEC, new int[]{0, 3, 5, 10}),
                "Timer presets match 0s, 3s, 5s, 10s");
        check(Arrays.equals(HidDescriptor.BURST_OPTIONS, new int[]{1, 3, 5}),
                "Burst presets match 1x, 3x, 5x");
        check(HidDescriptor.clampDelaySec(-5) == 0 && HidDescriptor.clampDelaySec(0) == 0
                        && HidDescriptor.clampDelaySec(3) == 3 && HidDescriptor.clampDelaySec(10) == 10
                        && HidDescriptor.clampDelaySec(99) == 10,
                "Delay seconds clamped to [0, 10]");
        check(HidDescriptor.clampBurstCount(-2) == 1 && HidDescriptor.clampBurstCount(0) == 1
                        && HidDescriptor.clampBurstCount(1) == 1 && HidDescriptor.clampBurstCount(3) == 3
                        && HidDescriptor.clampBurstCount(5) == 5 && HidDescriptor.clampBurstCount(20) == 5,
                "Burst count clamped to [1, 5]");
        check(!HidDescriptor.isCountdownHapticTick(10) && !HidDescriptor.isCountdownHapticTick(4)
                        && HidDescriptor.isCountdownHapticTick(3) && HidDescriptor.isCountdownHapticTick(2)
                        && HidDescriptor.isCountdownHapticTick(1) && !HidDescriptor.isCountdownHapticTick(0),
                "Haptic ticks trigger strictly on final 3 countdown seconds (3, 2, 1)");
        check(HidDescriptor.KEY_HOLD_MS == 80L && HidDescriptor.BURST_INTERVAL_MS == 550L
                        && HidDescriptor.KEY_HOLD_MS < HidDescriptor.BURST_INTERVAL_MS,
                "Hold (80ms) < Burst spacing (550ms) prevents overlapping press/release");
        check(HidDescriptor.totalSequenceDurationMs(0, 1) == 0L
                        && HidDescriptor.totalSequenceDurationMs(3, 1) == 3000L
                        && HidDescriptor.totalSequenceDurationMs(5, 3) == 6100L
                        && HidDescriptor.totalSequenceDurationMs(10, 5) == 12200L,
                "Total timer+burst sequence durations computed accurately");

        // 7. Regression tests: Classic/Dual vs BLE-only (DEVICE_TYPE_LE = 2) HID capability check
        check(CameraShutterEngine.isHidCapableDeviceType(0 /* DEVICE_TYPE_UNKNOWN */),
                "DEVICE_TYPE_UNKNOWN (0) permitted for HID connect");
        check(CameraShutterEngine.isHidCapableDeviceType(1 /* DEVICE_TYPE_CLASSIC */),
                "DEVICE_TYPE_CLASSIC (1) permitted for HID connect");
        check(!CameraShutterEngine.isHidCapableDeviceType(2 /* DEVICE_TYPE_LE */),
                "DEVICE_TYPE_LE (2) strictly rejected for Classic HID connect");
        check(CameraShutterEngine.isHidCapableDeviceType(3 /* DEVICE_TYPE_DUAL */),
                "DEVICE_TYPE_DUAL (3) permitted for HID connect");
        check(!CameraShutterEngine.isHidCapableDeviceType(-1)
                        && !CameraShutterEngine.isHidCapableDeviceType(4)
                        && !CameraShutterEngine.isHidCapableDeviceType(99),
                "Unknown out-of-range deviceType values rejected");
        check("BLE-only bond — tap Make Discoverable & pair in iPhone BT"
                        .equals(CameraShutterEngine.STATUS_BLE_ONLY_REFUSED),
                "BLE-only refusal status guidance string matches spec");

        System.out.println("IWEAR_HID_SHUTTER_VERIFIED checks=" + checks);
    }
}
