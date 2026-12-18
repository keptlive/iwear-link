import com.iwearlink.watch.FitnessTrackerEngine;
import com.iwearlink.watch.LocalWifiPortalServer;
import com.iwearlink.watch.QrMatrix;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Host JVM unit tests for Module 3:
 *  - Pure-Java ISO/IEC 18004 QR Code encoder (Versions 1..5, Byte Mode, EC Level L)
 *    including full format BCH(15,5) check, zigzag data extraction, and GF(256) RS syndrome check
 *  - FitnessTrackerEngine math (Haversine, pace), GPX 1.1 XML, CSV, and JSON round-trip
 *  - LocalWifiPortalServer token authentication and path-traversal filename validation
 *
 * Run:
 *   javac -source 17 -target 17 -cp /root/android-sdk/android-35/android.jar -d /tmp/sub3-test \
 *     src/com/iwearlink/watch/QrMatrix.java \
 *     src/com/iwearlink/watch/FitnessTrackerEngine.java \
 *     src/com/iwearlink/watch/LocalWifiPortalServer.java \
 *     tests/FitnessAndQrTest.java
 *   java -cp /tmp/sub3-test FitnessAndQrTest
 */
public final class FitnessAndQrTest {

    private static int checks = 0;

    private static void check(boolean cond, String what) {
        checks++;
        if (!cond) throw new AssertionError("FAILED: " + what);
    }

    public static void main(String[] args) {
        testQrMatrixAllVersions();
        testQrMatrixErrors();
        testFitnessMathAndExport();
        testPortalSecurityHelpers();
        System.out.println("IWEAR_FITNESS_QR_VERIFIED checks=" + checks);
    }

    // ------------------------------------------------------------------ 1. QR Matrix Verification

    private static void testQrMatrixAllVersions() {
        // Exact boundary payloads across Versions 1, 2, 3, 4
        String[] payloads = {
                "",                                                                               // V1 (0 bytes)
                "Hi",                                                                             // V1 (2 bytes)
                "12345678901234567",                                                              // V1 max (17 bytes)
                "123456789012345678",                                                             // V2 min (18 bytes)
                "http://192.168.1.42:8787/?t=ab",                                                 // V2 (30 bytes)
                "http://192.168.1.42:8787/?t=a1b2",                                               // V2 max (32 bytes)
                "http://192.168.1.42:8787/?t=a1b2c3",                                             // V3 typical (34 bytes)
                "http://192.168.123.234:8787/workout/run01.gpx?t=a1b2c",                          // V3 max (53 bytes)
                "http://192.168.123.234:8787/workout/run01.gpx?t=a1b2c3",                         // V4 min (54 bytes)
                "http://192.168.123.234:8787/workout/run_20261218_190000_ab123.gpx?t=a1b2c37890"  // V4 max (78 bytes)
        };
        // Sanity check our boundary lengths match ISO 18004 Level L byte capacities
        check(payloads[2].length() == 17 && payloads[3].length() == 18, "V1/V2 byte boundary 17/18");
        check(payloads[5].length() == 32 && payloads[6].length() == 34, "V2/V3 byte boundary 32/34");
        check(payloads[7].length() == 53 && payloads[8].length() == 54, "V3/V4 byte boundary 53/54");
        check(payloads[9].length() == 78, "V4 max byte boundary 78");
        int[] expectedVersion = {1, 1, 1, 2, 2, 2, 3, 3, 4, 4};
        int[] expectedSize    = {21, 21, 21, 25, 25, 25, 29, 29, 33, 33};
        int[] dataCodewords   = {0, 19, 34, 55, 80, 108};
        int[] ecCodewords     = {0,  7, 10, 15, 20,  26};

        for (int idx = 0; idx < payloads.length; idx++) {
            String text = payloads[idx];
            QrMatrix qr = QrMatrix.encode(text);
            int ver = expectedVersion[idx];
            int sz = expectedSize[idx];

            check(qr.version == ver, "QR version for len=" + text.length() + " got " + qr.version);
            check(qr.size == sz, "QR size for V" + ver + " got " + qr.size);
            check(qr.maskPattern >= 0 && qr.maskPattern <= 7, "valid mask " + qr.maskPattern);

            // Out-of-bounds quiet zone returns false cleanly
            check(!qr.get(-1, 0) && !qr.get(0, -1) && !qr.get(sz, 0) && !qr.get(0, sz),
                    "quiet/OOB bounds safe for V" + ver);

            // All 3 finder patterns + 1-module white separators
            verifyFinderAndSeparator(qr, 3, 3);
            verifyFinderAndSeparator(qr, sz - 4, 3);
            verifyFinderAndSeparator(qr, 3, sz - 4);

            // Fixed dark module at (8, size - 8)
            check(qr.get(8, sz - 8), "fixed dark module at (8," + (sz - 8) + ")");

            // Timing patterns between finders
            for (int i = 8; i <= sz - 9; i++) {
                boolean expectedDark = (i % 2 == 0);
                check(qr.get(i, 6) == expectedDark, "horizontal timing at x=" + i);
                check(qr.get(6, i) == expectedDark, "vertical timing at y=" + i);
            }

            // Alignment pattern for Versions >= 2
            if (ver >= 2) {
                int c = sz - 7;
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        int d = Math.max(Math.abs(dx), Math.abs(dy));
                        check(qr.get(c + dx, c + dy) == (d != 1),
                                "alignment V" + ver + " (" + (c + dx) + "," + (c + dy) + ")");
                    }
                }
            }

            // Format Info Copies 1 & 2 match + BCH(15,5) check
            int fmt1 = readFormatCopy1(qr);
            int fmt2 = readFormatCopy2(qr);
            check(fmt1 == fmt2, "format info copies match: " + Integer.toHexString(fmt1)
                    + " vs " + Integer.toHexString(fmt2));
            int unmaskedFmt = fmt1 ^ QrMatrix.FORMAT_MASK;
            check(bch15_5Remainder(unmaskedFmt) == 0, "format BCH(15,5) syndrome == 0");
            int ecBits = (unmaskedFmt >>> 13) & 0b11;
            int maskBits = (unmaskedFmt >>> 10) & 0b111;
            check(ecBits == QrMatrix.EC_LEVEL_L_BITS, "format EC level is L (01)");
            check(maskBits == qr.maskPattern, "format mask matches qr.maskPattern");

            // Full ISO 18004 round-trip decode: unmask, extract codewords, verify RS syndromes & payload
            int nData = dataCodewords[ver];
            int nEc = ecCodewords[ver];
            byte[] cw = extractCodewords(qr, ver, maskBits, nData + nEc);
            verifyReedSolomonSyndromes(cw, nEc);
            byte[] decodedPayload = decodeByteModePayload(cw, nData);
            byte[] origPayload = text.getBytes(StandardCharsets.UTF_8);
            check(Arrays.equals(origPayload, decodedPayload),
                    "QR V" + ver + " round-trip decoded payload matches '" + text + "'");
        }
    }

    private static void testQrMatrixErrors() {
        boolean nullThrew = false;
        try {
            QrMatrix.encode(null);
        } catch (IllegalArgumentException e) {
            nullThrew = true;
        }
        check(nullThrew, "QrMatrix.encode(null) throws IllegalArgumentException");

        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 150; i++) tooLong.append('A');
        boolean overThrew = false;
        try {
            QrMatrix.encode(tooLong.toString());
        } catch (IllegalArgumentException e) {
            overThrew = true;
        }
        check(overThrew, "QrMatrix.encode(>capacity) throws IllegalArgumentException");

        // Verify ISO 18004 Table C.1 known format constant for Level L, Mask 0 == 0x77C4
        check(QrMatrix.computeFormatBits(QrMatrix.EC_LEVEL_L_BITS, 0) == 0x77C4,
                "ISO 18004 Table C.1 format(L,0) == 0x77C4");
        check(QrMatrix.computeFormatBits(QrMatrix.EC_LEVEL_L_BITS, 1) == 0x72F3,
                "ISO 18004 Table C.1 format(L,1) == 0x72F3");
    }

    private static void verifyFinderAndSeparator(QrMatrix qr, int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            int y = cy + dy;
            if (y < 0 || y >= qr.size) continue;
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx;
                if (x < 0 || x >= qr.size) continue;
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                boolean expectedDark = (dist != 2 && dist != 4);
                check(qr.get(x, y) == expectedDark,
                        "finder/sep at (" + x + "," + y + ") center (" + cx + "," + cy + ")");
            }
        }
    }

    private static int readFormatCopy1(QrMatrix qr) {
        int bits = 0;
        for (int i = 0; i <= 5; i++) if (qr.get(8, i)) bits |= (1 << i);
        if (qr.get(8, 7)) bits |= (1 << 6);
        if (qr.get(8, 8)) bits |= (1 << 7);
        if (qr.get(7, 8)) bits |= (1 << 8);
        for (int i = 9; i < 15; i++) if (qr.get(14 - i, 8)) bits |= (1 << i);
        return bits;
    }

    private static int readFormatCopy2(QrMatrix qr) {
        int bits = 0;
        for (int i = 0; i < 8; i++) if (qr.get(qr.size - 1 - i, 8)) bits |= (1 << i);
        for (int i = 8; i < 15; i++) if (qr.get(8, qr.size - 15 + i)) bits |= (1 << i);
        return bits;
    }

    private static int bch15_5Remainder(int word15) {
        int r = word15;
        for (int bit = 14; bit >= 10; bit--) {
            if (((r >>> bit) & 1) != 0) {
                r ^= (0x537 << (bit - 10));
            }
        }
        return r;
    }

    private static boolean isFunctionModule(int ver, int sz, int x, int y) {
        // Timing
        if (x == 6 || y == 6) return true;
        // Finders + separators + format areas
        if (x <= 8 && y <= 8) return true;
        if (x >= sz - 8 && y <= 8) return true;
        if (x <= 8 && y >= sz - 8) return true;
        // Alignment (V2..V5)
        if (ver >= 2) {
            int c = sz - 7;
            if (Math.abs(x - c) <= 2 && Math.abs(y - c) <= 2) return true;
        }
        return false;
    }

    private static byte[] extractCodewords(QrMatrix qr, int ver, int mask, int totalCodewords) {
        byte[] out = new byte[totalCodewords];
        int bitIdx = 0;
        int totalBits = totalCodewords * 8;
        boolean upward = true;
        for (int right = qr.size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < qr.size; vert++) {
                int y = upward ? (qr.size - 1 - vert) : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!isFunctionModule(ver, qr.size, x, y) && bitIdx < totalBits) {
                        boolean bit = qr.get(x, y) ^ QrMatrix.maskBit(mask, x, y);
                        if (bit) {
                            out[bitIdx >>> 3] |= (byte) (1 << (7 - (bitIdx & 7)));
                        }
                        bitIdx++;
                    }
                }
            }
            upward = !upward;
        }
        check(bitIdx == totalBits, "extracted all " + totalBits + " bits");
        return out;
    }

    private static void verifyReedSolomonSyndromes(byte[] codewords, int ecCount) {
        int alphaPow = 1; // alpha^0
        for (int k = 0; k < ecCount; k++) {
            int eval = 0;
            for (byte b : codewords) {
                eval = QrMatrix.gfMul(eval, alphaPow) ^ (b & 0xFF);
            }
            check(eval == 0, "RS syndrome S_" + k + " == 0 (got " + eval + ")");
            alphaPow = QrMatrix.gfMul(alphaPow, 2);
        }
    }

    private static byte[] decodeByteModePayload(byte[] cw, int nData) {
        int mode = (cw[0] & 0xF0) >>> 4;
        check(mode == 0b0100, "Byte mode indicator 0100");
        int len = ((cw[0] & 0x0F) << 4) | ((cw[1] & 0xF0) >>> 4);
        check(len <= nData - 2, "decoded byte count within data capacity: " + len);
        byte[] payload = new byte[len];
        for (int i = 0; i < len; i++) {
            int hi = (cw[1 + i] & 0x0F) << 4;
            int lo = (cw[2 + i] & 0xF0) >>> 4;
            payload[i] = (byte) (hi | lo);
        }
        return payload;
    }

    // ------------------------------------------------------------------ 2. Fitness Math & Exports

    private static void testFitnessMathAndExport() {
        // Haversine checks
        check(FitnessTrackerEngine.haversineMeters(37.7749, -122.4194, 37.7749, -122.4194) == 0.0,
                "haversine identical point == 0");
        double oneDegLat = FitnessTrackerEngine.haversineMeters(0.0, 0.0, 1.0, 0.0);
        check(Math.abs(oneDegLat - 111194.9) < 200.0, "1 deg lat ~111.19 km: " + oneDegLat);
        double dAB = FitnessTrackerEngine.haversineMeters(37.8044, -122.4480, 37.8069, -122.4694);
        double dBA = FitnessTrackerEngine.haversineMeters(37.8069, -122.4694, 37.8044, -122.4480);
        check(Math.abs(dAB - dBA) < 1e-6, "haversine symmetry");
        check(dAB > 1800.0 && dAB < 2000.0, "SF Marina span ~1.9 km: " + dAB);
        check(FitnessTrackerEngine.haversineMeters(Double.NaN, 0.0, 1.0, 0.0) == 0.0, "haversine NaN safe");

        // Pace formatting
        check("5:00 /km".equals(FitnessTrackerEngine.formatPacePerKm(1000.0, 300_000L)), "5:00 /km pace");
        check("5:06 /km".equals(FitnessTrackerEngine.formatPacePerKm(5000.0, 1_530_000L)), "5:06 /km pace");
        check("--:-- /km".equals(FitnessTrackerEngine.formatPacePerKm(0.0, 60_000L)), "zero dist pace");
        check("--:-- /km".equals(FitnessTrackerEngine.formatPacePerKm(500.0, 0L)), "zero time pace");
        check("05:07".equals(FitnessTrackerEngine.formatDuration(307_000L)), "formatDuration MM:SS");
        check("1:02:03".equals(FitnessTrackerEngine.formatDuration(3_723_000L)), "formatDuration H:MM:SS");

        // GPX 1.1 & CSV export (including XML escaping & indoor NaN trackpoint handling)
        long t0 = 1797620400000L; // 2026-12-18T19:00:00Z
        List<FitnessTrackerEngine.TrackPoint> pts = Arrays.asList(
                new FitnessTrackerEngine.TrackPoint(t0, 37.774900, -122.419400, 15.2, 142),
                new FitnessTrackerEngine.TrackPoint(t0 + 60_000L, 37.779400, -122.419400, 18.7, 156),
                new FitnessTrackerEngine.TrackPoint(t0 + 120_000L, Double.NaN, Double.NaN, 0.0, 148)
        );
        FitnessTrackerEngine.WorkoutRecord w = new FitnessTrackerEngine.WorkoutRecord(
                "run_test_1", "Run & <Trail>", t0, t0 + 300_000L, 1250, 149, 156, 1000.0, pts);

        String gpx = FitnessTrackerEngine.toGpx(w);
        check(gpx.startsWith("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"), "GPX XML prolog");
        check(gpx.contains("<gpx version=\"1.1\""), "GPX 1.1 root");
        check(gpx.contains("Run &amp; &lt;Trail&gt;"), "GPX XML-escaped name");
        check(gpx.contains("<trkpt lat=\"37.774900\" lon=\"-122.419400\">"), "GPX trkpt coords");
        check(gpx.contains("<ele>15.2</ele>"), "GPX elevation");
        check(gpx.contains("<time>2026-12-18T19:00:00Z</time>"), "GPX ISO-8601 UTC time");
        check(gpx.contains("<gpxtpx:hr>142</gpxtpx:hr>"), "GPX HR extension");
        check(!gpx.contains("NaN"), "GPX omits NaN indoor points cleanly");

        String csv = FitnessTrackerEngine.toCsv(w);
        check(csv.contains("# iWear Link Pro Workout Export"), "CSV summary comment");
        check(csv.contains("\ntimestamp_iso,lat,lon,alt_m,hr_bpm\n"), "CSV standard header");
        check(csv.contains("2026-12-18T19:00:00Z,37.774900,-122.419400,15.2,142"), "CSV GPS+HR row");
        check(csv.contains("2026-12-18T19:02:00Z,,,0.0,148"), "CSV indoor NaN row omits coords cleanly");

        // JSON persistence round-trip
        String json = FitnessTrackerEngine.workoutToJson(w);
        FitnessTrackerEngine.WorkoutRecord back = FitnessTrackerEngine.workoutFromJson(json);
        check(back != null, "JSON round-trip parsed");
        check(w.id.equals(back.id) && w.type.equals(back.type), "JSON id & type preserved");
        check(w.steps == back.steps && w.avgHr == back.avgHr && w.maxHr == back.maxHr, "JSON metrics preserved");
        check(Math.abs(w.distanceM - back.distanceM) < 0.05, "JSON distance preserved");
        check(back.points.size() == 3, "JSON 3 trackpoints preserved");
        check(Math.abs(back.points.get(0).lat - 37.774900) < 1e-5 && back.points.get(0).hrBpm == 142,
                "JSON first point intact");
        check(!back.points.get(2).hasValidCoords() && back.points.get(2).hrBpm == 148,
                "JSON indoor NaN point round-tripped");
    }

    // ------------------------------------------------------------------ 3. Portal Auth & Sanitization

    private static void testPortalSecurityHelpers() {
        String tok = "a1b2c3";
        check(LocalWifiPortalServer.isValidTokenRequest("/?t=a1b2c3", tok), "root token valid");
        check(LocalWifiPortalServer.isValidTokenRequest("/workout/run_1.gpx?t=a1b2c3", tok), "workout token valid");
        check(LocalWifiPortalServer.isValidTokenRequest("/memo/m1.m4a?dl=1&t=a1b2c3", tok), "second param token valid");
        check(LocalWifiPortalServer.isValidTokenRequest("/memo/m1.m4a?t=a1b2c3&dl=1#top", tok), "first param + fragment valid");

        check(!LocalWifiPortalServer.isValidTokenRequest("/", tok), "missing query rejected");
        check(!LocalWifiPortalServer.isValidTokenRequest("/?t=dead00", tok), "wrong token rejected");
        check(!LocalWifiPortalServer.isValidTokenRequest("/?token=a1b2c3", tok), "wrong key name rejected");
        check(!LocalWifiPortalServer.isValidTokenRequest("/?t=a1b2c3extra", tok), "prefix-extended token rejected");
        check(!LocalWifiPortalServer.isValidTokenRequest("/?t=a1b2c3&t=a1b2c3", tok), "duplicate t param rejected");
        check(!LocalWifiPortalServer.isValidTokenRequest("/?t=a1b2c3", ""), "empty expected token rejected");
        check(!LocalWifiPortalServer.isValidTokenRequest(null, tok), "null target rejected");

        // Safe filenames accepted
        check("memo_20261218_191500.m4a".equals(
                LocalWifiPortalServer.sanitizeFilename("memo_20261218_191500.m4a")), "valid m4a accepted");
        check("checklists.txt".equals(
                LocalWifiPortalServer.sanitizeFilename("checklists.txt")), "valid txt accepted");
        check("memos_index.json".equals(
                LocalWifiPortalServer.sanitizeFilename("memos_index.json")), "valid json accepted");
        check("Morning Run.m4a".equals(
                LocalWifiPortalServer.sanitizeFilename("Morning%20Run.m4a")), "valid %20 filename accepted");

        // Path traversal & unsafe filenames strictly rejected
        String[] badNames = {
                null,
                "",
                "..",
                ".hidden",
                "../secret.txt",
                "..\\secret.txt",
                "sub/file.m4a",
                "sub\\file.m4a",
                "a..b.m4a",
                "..%2fetc%2fpasswd",
                "%2e%2e%2fsecret.txt",
                "%252e%252e%252fsecret.txt",
                "bad\0null.m4a",
                "bad%00null.m4a",
                "bad%ZZescape.m4a",
                " LeadingSpace.txt",
                "shell;rm.txt"
        };
        for (String bad : badNames) {
            check(LocalWifiPortalServer.sanitizeFilename(bad) == null,
                    "unsafe filename rejected: " + bad);
        }
    }
}
