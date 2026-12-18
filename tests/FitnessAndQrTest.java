import com.iwearlink.watch.FitnessTrackerEngine;
import com.iwearlink.watch.LocalWifiPortalServer;
import com.iwearlink.watch.QrMatrix;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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

    public static void main(String[] args) throws Exception {
        testQrMatrixAllVersions();
        testQrMatrixErrors();
        testFitnessMathAndExport();
        testGpxMultiSegmentAndMonotonicDistance();
        testPortalSecurityHelpers();
        testLanInterfaceScoring();
        testMultiClientPortalAndMemoFiltering();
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

    // ------------------------------------------------------------------ 4. Audit #3 Regressions

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    private static void testGpxMultiSegmentAndMonotonicDistance() {
        long t0 = 1797620400000L; // 2026-12-18T19:00:00Z
        List<FitnessTrackerEngine.TrackPoint> pts = Arrays.asList(
                new FitnessTrackerEngine.TrackPoint(t0, 37.774900, -122.419400, 10.0, 138, false),
                new FitnessTrackerEngine.TrackPoint(t0 + 60_000L, 37.775900, -122.419400, 11.0, 144, false),
                new FitnessTrackerEngine.TrackPoint(t0 + 180_000L, Double.NaN, Double.NaN, 0.0, 130, false),
                // Pause break -> newSegment = true starts a second <trkseg>
                new FitnessTrackerEngine.TrackPoint(t0 + 420_000L, 37.780000, -122.425000, 15.0, 146, true),
                new FitnessTrackerEngine.TrackPoint(t0 + 480_000L, 37.781000, -122.425000, 16.0, 152, false)
        );
        // Wall clock span is 15 min (900s), active moving time is 10 min (600s)
        FitnessTrackerEngine.WorkoutRecord w = new FitnessTrackerEngine.WorkoutRecord(
                "run_pause_seg", "Run", t0, t0 + 900_000L, 600_000L,
                1800, 145, 152, 2000.0, pts);

        check(w.endMs - w.startMs == 900_000L, "wall-clock endMs preserved");
        check(w.durationMs() == 600_000L, "activeDurationMs used by durationMs()");
        check("5:00 /km".equals(FitnessTrackerEngine.formatPacePerKm(w.distanceM, w.durationMs())),
                "pace uses activeDurationMs (5:00 /km for 2km in 10min)");

        String gpx = FitnessTrackerEngine.toGpx(w);
        check(countOccurrences(gpx, "<trkseg>") == 2, "GPX emits 2 <trkseg> blocks across pause");
        check(countOccurrences(gpx, "</trkseg>") == 2, "GPX closes 2 </trkseg> blocks across pause");
        int firstClose = gpx.indexOf("</trkseg>");
        int pt2Pos = gpx.indexOf("lat=\"37.775900\"");
        int pt3Pos = gpx.indexOf("lat=\"37.780000\"");
        check(pt2Pos > 0 && pt2Pos < firstClose, "pre-pause point inside 1st <trkseg>");
        check(pt3Pos > firstClose, "post-pause point inside 2nd <trkseg>");

        // JSON round-trip preserves activeDurationMs and newSegment flags
        String json = FitnessTrackerEngine.workoutToJson(w);
        FitnessTrackerEngine.WorkoutRecord back = FitnessTrackerEngine.workoutFromJson(json);
        check(back != null, "multi-segment JSON round-trip parsed");
        check(back.endMs == t0 + 900_000L, "JSON round-trip preserves wall-clock endMs");
        check(back.durationMs() == 600_000L, "JSON round-trip preserves activeDurationMs");
        check(!back.points.get(0).newSegment && back.points.get(3).newSegment,
                "JSON round-trip preserves TrackPoint.newSegment");
        String gpxBack = FitnessTrackerEngine.toGpx(back);
        check(countOccurrences(gpxBack, "<trkseg>") == 2, "GPX after JSON round-trip keeps 2 <trkseg>");

        // Leading newSegment=true on very first GPS point must not emit an empty leading <trkseg>
        List<FitnessTrackerEngine.TrackPoint> leadPts = Arrays.asList(
                new FitnessTrackerEngine.TrackPoint(t0, 37.774900, -122.419400, 10.0, 130, true),
                new FitnessTrackerEngine.TrackPoint(t0 + 10_000L, 37.775100, -122.419400, 10.0, 132, false)
        );
        FitnessTrackerEngine.WorkoutRecord leadW = new FitnessTrackerEngine.WorkoutRecord(
                "lead_seg", "Walk", t0, t0 + 60_000L, 50, 131, 132, 30.0, leadPts);
        check(countOccurrences(FitnessTrackerEngine.toGpx(leadW), "<trkseg>") == 1,
                "leading newSegment=true does not emit empty <trkseg>");

        // Monotonic pre-GPS distance math: indoor stride snapshot preserved on GPS lock
        double d0 = FitnessTrackerEngine.computeLiveDistanceM(0, 0.0, 0.0, "Run", 0);
        double d1 = FitnessTrackerEngine.computeLiveDistanceM(0, 0.0, 0.0, "Run", 200);
        check(d0 == 0.0 && Math.abs(d1 - 190.0) < 1e-6, "pre-GPS Run 200 steps == 190.0m");
        // Snapshot preGpsDistanceM = d1 when first GPS fix locks (gpsPointCount == 1, gpsDistanceM == 0)
        double dLock = FitnessTrackerEngine.computeLiveDistanceM(1, d1, 0.0, "Run", 200);
        check(Math.abs(dLock - 190.0) < 1e-6 && dLock >= d1,
                "first GPS lock preserves pre-GPS distance monotonically");
        // After GPS tracks 42.5m outdoors, total distance = preGpsDistanceM + gpsDistanceM
        double dMove = FitnessTrackerEngine.computeLiveDistanceM(2, d1, 42.5, "Run", 260);
        check(Math.abs(dMove - 232.5) < 1e-6 && dMove > dLock,
                "post-lock GPS distance adds on top of preGpsDistanceM monotonically");
        check(Math.abs(FitnessTrackerEngine.computeStrideDistanceM("Walk", 100) - 72.0) < 1e-6,
                "Walk stride 0.72m");
        check(Math.abs(FitnessTrackerEngine.computeStrideDistanceM("Hike", 100) - 70.0) < 1e-6,
                "Hike stride 0.70m");
        check(FitnessTrackerEngine.computeStrideDistanceM("Cycle", 100) == 0.0,
                "Cycle stride 0.0m");
    }

    private static void testLanInterfaceScoring() {
        String[] rejected = {
                null, "", "lo", "lo0",
                "rmnet", "rmnet0", "rmnet_data0", "v4-rmnet_data0", "r_rmnet_data0",
                "ccmni0", "tun0", "tun1", "ppp0", "dummy0",
                "bt-pan", "bnep0", "p2p0", "p2p-wlan0-0"
        };
        for (String ifName : rejected) {
            check(LocalWifiPortalServer.scoreInterfaceForLan(ifName, true) < 0,
                    "reject non-LAN interface (site-local): " + ifName);
            check(LocalWifiPortalServer.scoreInterfaceForLan(ifName, false) < 0,
                    "reject non-LAN interface (non-site-local): " + ifName);
        }

        int wlanLocal = LocalWifiPortalServer.scoreInterfaceForLan("wlan0", true);
        int wlanPub   = LocalWifiPortalServer.scoreInterfaceForLan("wlan0", false);
        int ethLocal  = LocalWifiPortalServer.scoreInterfaceForLan("eth0", true);
        int ethPub    = LocalWifiPortalServer.scoreInterfaceForLan("eth0", false);
        check(wlanLocal > 0 && wlanPub > 0 && ethLocal > 0 && ethPub > 0,
                "valid LAN interfaces return > 0");
        check(wlanLocal > wlanPub, "site-local wlan0 outscores non-site-local wlan0");
        check(wlanLocal > ethLocal && ethLocal > ethPub, "wlan0 preferred over eth0");
    }

    private static void testMultiClientPortalAndMemoFiltering() throws Exception {
        // Static internal/temp filename filter checks
        check(LocalWifiPortalServer.isInternalOrTempMemoFile("memos_index.json"),
                "memos_index.json flagged internal");
        check(LocalWifiPortalServer.isInternalOrTempMemoFile("checklists.json"),
                "checklists.json flagged internal");
        check(LocalWifiPortalServer.isInternalOrTempMemoFile("MEMOS_INDEX.JSON"),
                "uppercase MEMOS_INDEX.JSON flagged internal");
        check(LocalWifiPortalServer.isInternalOrTempMemoFile("rec_01.m4a.part"),
                ".part file flagged temp");
        check(LocalWifiPortalServer.isInternalOrTempMemoFile("checklists.txt.tmp"),
                ".tmp file flagged temp");
        check(!LocalWifiPortalServer.isInternalOrTempMemoFile("memo_01.m4a"),
                "valid .m4a allowed");
        check(!LocalWifiPortalServer.isInternalOrTempMemoFile("voice_01.wav"),
                "valid .wav allowed");
        check(!LocalWifiPortalServer.isInternalOrTempMemoFile("checklists.txt"),
                "valid checklists.txt allowed");

        Path tmpRoot = Files.createTempDirectory("iwear-portal-test");
        File rootDir = tmpRoot.toFile();
        File memosDir = new File(rootDir, "memos");
        File workoutsDir = new File(rootDir, "workouts");
        check(memosDir.mkdirs() && workoutsDir.mkdirs(), "created temp test dirs");

        // Populate memos directory with valid, internal, partial, and 0-byte files
        Files.write(new File(memosDir, "memos_index.json").toPath(),
                "{\"memos\":[]}".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(memosDir, "checklists.json").toPath(),
                "{\"items\":[]}".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(memosDir, "inprogress.m4a.part").toPath(),
                "partial-data".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(memosDir, "empty_zero.m4a").toPath(), new byte[0]);
        Files.write(new File(memosDir, "voice_clip.wav").toPath(),
                "RIFF01234567WAVE".getBytes(StandardCharsets.ISO_8859_1));
        Files.write(new File(memosDir, "checklists.txt").toPath(),
                "- [ ] Buy watch strap\n".getBytes(StandardCharsets.UTF_8));

        // Populate workout with space in ID to verify percentEncodePathSegment in HTML links
        long t0 = 1797620400000L;
        FitnessTrackerEngine.WorkoutRecord sampleW = new FitnessTrackerEngine.WorkoutRecord(
                "morning run 1", "Run", t0, t0 + 300_000L, 600, 140, 155, 1000.0,
                Arrays.asList(new FitnessTrackerEngine.TrackPoint(t0, 37.7749, -122.4194, 10.0, 140)));
        Files.write(new File(workoutsDir, "morning run 1.json").toPath(),
                FitnessTrackerEngine.workoutToJson(sampleW).getBytes(StandardCharsets.UTF_8));

        LocalWifiPortalServer portal = LocalWifiPortalServer.createForTesting(rootDir);
        ExecutorService clientPool = Executors.newFixedThreadPool(3);
        Socket idleClient = null;
        try {
            String url = portal.startPortal();
            check(url != null && portal.isRunning(), "test portal started");
            int port = portal.getPort();
            String tok = portal.getToken();
            check(port > 0 && tok != null && tok.length() == 6, "bound port and 6-hex token");

            // Client 1: connect & remain completely idle (would block single-threaded server for 5s!)
            idleClient = new Socket();
            idleClient.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            idleClient.setSoTimeout(3000);

            // Launch Client 2 (HTML index) and Client 3 (case-insensitive Range GET) in parallel
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            long tStart = System.nanoTime();

            Future<String> htmlFuture = clientPool.submit(() -> {
                ready.countDown();
                go.await(2, TimeUnit.SECONDS);
                return sendHttpRequest(port, "GET /?t=" + tok + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            });
            Future<String> rangeFuture = clientPool.submit(() -> {
                ready.countDown();
                go.await(2, TimeUnit.SECONDS);
                return sendHttpRequest(port,
                        "GET /memo/voice_clip.wav?t=" + tok + " HTTP/1.1\r\n"
                                + "Host: localhost\r\n"
                                + "Range: BYTES=4-7\r\n\r\n");
            });

            check(ready.await(2, TimeUnit.SECONDS), "parallel test clients ready");
            go.countDown();

            String htmlResp = htmlFuture.get(2500, TimeUnit.MILLISECONDS);
            String rangeResp = rangeFuture.get(2500, TimeUnit.MILLISECONDS);
            long elapsedMs = (System.nanoTime() - tStart) / 1_000_000L;
            check(elapsedMs < 2500L,
                    "concurrent requests succeeded without deadlock while idle client held socket ("
                            + elapsedMs + "ms)");

            // Verify HTML portal content & exclusions & dynamic extension & percent-encoding
            check(htmlResp.startsWith("HTTP/1.1 200 OK"), "HTML portal returns 200 OK");
            check(htmlResp.contains("voice_clip.wav"), "HTML lists valid .wav memo");
            check(htmlResp.contains("Download .wav"), "HTML uses dynamic .wav extension label");
            check(!htmlResp.contains("Download .m4a"), "HTML does not hardcode .m4a for .wav file");
            check(htmlResp.contains("checklists.txt"), "HTML lists checklists.txt");
            check(htmlResp.contains("/workout/morning%20run%201.gpx?t=" + tok),
                    "HTML percent-encodes workout ID in GPX link");
            check(htmlResp.contains("/workout/morning%20run%201.csv?t=" + tok),
                    "HTML percent-encodes workout ID in CSV link");
            check(!htmlResp.contains("memos_index.json"), "HTML excludes memos_index.json");
            check(!htmlResp.contains("checklists.json"), "HTML excludes checklists.json");
            check(!htmlResp.contains("inprogress.m4a.part"), "HTML excludes *.part file");
            check(!htmlResp.contains("empty_zero.m4a"), "HTML excludes 0-byte file");

            // Verify case-insensitive Range: BYTES=4-7 partial content
            check(rangeResp.startsWith("HTTP/1.1 206 Partial Content"),
                    "case-insensitive Range returns 206 Partial Content");
            check(rangeResp.contains("Content-Range: bytes 4-7/16"),
                    "206 Content-Range matches bytes 4-7/16");
            check(rangeResp.endsWith("\r\n\r\n0123"), "206 body delivers exact requested 4 bytes");

            // Verify direct route exclusions for internal, .part, and 0-byte files
            String idxResp = sendHttpRequest(port,
                    "GET /memo/memos_index.json?t=" + tok + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            check(idxResp.startsWith("HTTP/1.1 403 Forbidden"), "direct memos_index.json returns 403");

            String chkJsonResp = sendHttpRequest(port,
                    "GET /memo/checklists.json?t=" + tok + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            check(chkJsonResp.startsWith("HTTP/1.1 403 Forbidden"), "direct checklists.json returns 403");

            String partResp = sendHttpRequest(port,
                    "GET /memo/inprogress.m4a.part?t=" + tok + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            check(partResp.startsWith("HTTP/1.1 403 Forbidden"), "direct .part file returns 403");

            String zeroResp = sendHttpRequest(port,
                    "GET /memo/empty_zero.m4a?t=" + tok + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            check(zeroResp.startsWith("HTTP/1.1 404 Not Found"), "direct 0-byte file returns 404");

            String chkTxtResp = sendHttpRequest(port,
                    "GET /memo/checklists.txt?t=" + tok + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            check(chkTxtResp.startsWith("HTTP/1.1 200 OK") && chkTxtResp.contains("Buy watch strap"),
                    "direct checklists.txt returns 200 OK with content");

            String badTokResp = sendHttpRequest(port,
                    "GET /?t=000000 HTTP/1.1\r\nHost: localhost\r\n\r\n");
            check(badTokResp.startsWith("HTTP/1.1 403 Forbidden"), "invalid token returns 403");

            // Stopping the portal must cleanly close tracked active idle client sockets
            portal.stopPortal();
            check(!portal.isRunning(), "portal stopped cleanly");
            boolean idleClosed = false;
            try {
                int r = idleClient.getInputStream().read();
                idleClosed = (r == -1);
            } catch (IOException expectedOnClose) {
                idleClosed = true;
            }
            check(idleClosed, "stopPortal() closed tracked active idle client socket");

            // Restarting portal creates a working fresh session
            String url2 = portal.startPortal();
            check(url2 != null && portal.isRunning(), "portal restarted cleanly");
            String ok2 = sendHttpRequest(portal.getPort(),
                    "GET /?t=" + portal.getToken() + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
            check(ok2.startsWith("HTTP/1.1 200 OK"), "restarted portal serves 200 OK");
        } finally {
            portal.stopPortal();
            if (idleClient != null) {
                try { idleClient.close(); } catch (IOException ignored) {}
            }
            clientPool.shutdownNow();
            deleteRecursively(rootDir);
        }
    }

    private static String sendHttpRequest(int port, String rawReq) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
            s.setSoTimeout(2500);
            OutputStream out = s.getOutputStream();
            out.write(rawReq.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) != -1) {
                buf.write(chunk, 0, n);
            }
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
