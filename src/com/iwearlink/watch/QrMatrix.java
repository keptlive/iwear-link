package com.iwearlink.watch;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Pure-Java ISO/IEC 18004 QR Code encoder (Byte Mode, Error Correction Level L).
 *
 * Automatically selects the smallest QR version fitting the UTF-8 payload:
 *  - Version 1 (21x21): up to 17 bytes  (19 data,  7 EC codewords)
 *  - Version 2 (25x25): up to 32 bytes  (34 data, 10 EC codewords)
 *  - Version 3 (29x29): up to 53 bytes  (55 data, 15 EC codewords)
 *  - Version 4 (33x33): up to 78 bytes  (80 data, 20 EC codewords)
 *  - Version 5 (37x37): up to 106 bytes (108 data, 26 EC codewords)
 *
 * Implements GF(256) (primitive polynomial 0x11D) Reed-Solomon ECC, finder + separator + timing +
 * alignment + dark function patterns, ISO 18004 penalty evaluation across masks 0..7, and
 * BCH(15,5) masked format information. Zero Android dependencies for clean host JVM testing.
 */
public final class QrMatrix {

    /** GF(256) primitive polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D). */
    public static final int GF_POLY = 0x11D;

    /** Format information XOR mask per ISO/IEC 18004 Table C.1. */
    public static final int FORMAT_MASK = 0x5412;

    /** EC Level L format indicator bits (binary 01). */
    public static final int EC_LEVEL_L_BITS = 0b01;

    // Indexed by QR version (1..5; index 0 unused). All five are single-block at EC Level L.
    private static final int[] MAX_BYTES       = {0, 17, 32, 53, 78, 106};
    private static final int[] DATA_CODEWORDS  = {0, 19, 34, 55, 80, 108};
    private static final int[] EC_CODEWORDS    = {0,  7, 10, 15, 20,  26};

    private static final int MAX_VERSION = 5;

    /** Matrix width and height in modules (21, 25, 29, 33, or 37). */
    public final int size;

    /** Selected QR version (1..5). */
    public final int version;

    /** Selected mask pattern index (0..7) with the lowest ISO 18004 penalty. */
    public final int maskPattern;

    // modules[y][x] == true means dark module.
    private final boolean[][] modules;

    private QrMatrix(int version, int size, int maskPattern, boolean[][] modules) {
        this.version = version;
        this.size = size;
        this.maskPattern = maskPattern;
        this.modules = modules;
    }

    /** Returns true if the module at (x, y) is dark; returns false if out of bounds. */
    public boolean get(int x, int y) {
        if (x < 0 || x >= size || y < 0 || y >= size) return false;
        return modules[y][x];
    }

    /** Maximum UTF-8 byte capacity supported by this encoder. */
    public static int maxByteCapacity() {
        return MAX_BYTES[MAX_VERSION];
    }

    /**
     * Encodes the given text as an ISO/IEC 18004 Byte-Mode QR code at Error Correction Level L.
     *
     * @throws IllegalArgumentException if text is null or exceeds supported byte capacity
     */
    public static QrMatrix encode(String text) {
        if (text == null) {
            throw new IllegalArgumentException("QR text must not be null");
        }
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        int ver = selectVersion(payload.length);
        if (ver < 0) {
            throw new IllegalArgumentException(
                    "Payload too long for QR V1-V" + MAX_VERSION + " Level L: "
                            + payload.length + " bytes (max " + MAX_BYTES[MAX_VERSION] + ")");
        }

        int dataLen = DATA_CODEWORDS[ver];
        int ecLen = EC_CODEWORDS[ver];
        int dim = 4 * ver + 17;

        // 1. Build Byte-Mode data codewords (mode 0100 + 8-bit count + UTF-8 bytes + terminator + pad)
        byte[] dataCw = encodeDataCodewords(payload, dataLen);

        // 2. Compute GF(256) Reed-Solomon error correction codewords
        byte[] ecCw = computeReedSolomon(dataCw, ecLen);

        // 3. Single block for Versions 1..5 at Level L: concatenate data + ECC
        byte[] allCw = new byte[dataLen + ecLen];
        System.arraycopy(dataCw, 0, allCw, 0, dataLen);
        System.arraycopy(ecCw, 0, allCw, dataLen, ecLen);

        // 4. Lay down fixed function patterns & reserve format info positions
        boolean[][] base = new boolean[dim][dim];
        boolean[][] isFunction = new boolean[dim][dim];
        drawFunctionPatterns(ver, dim, base, isFunction);

        // 5. Place data + ECC bits in standard upward/downward 2-column zigzag order
        placeCodewords(dim, allCw, base, isFunction);

        // 6. Evaluate all 8 mask patterns and select the one with the lowest penalty
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] bestModules = null;

        for (int mask = 0; mask < 8; mask++) {
            boolean[][] candidate = copyGrid(base);
            applyMask(dim, mask, candidate, isFunction);
            drawFormatBits(dim, EC_LEVEL_L_BITS, mask, candidate);
            int penalty = computePenalty(dim, candidate);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
                bestModules = candidate;
            }
        }

        return new QrMatrix(ver, dim, bestMask, bestModules);
    }

    /** Renders a compact ASCII preview (useful for debugging and logs). */
    public String toAscii() {
        StringBuilder sb = new StringBuilder((size + 3) * (size + 2) * 2);
        for (int y = -1; y <= size; y++) {
            for (int x = -1; x <= size; x++) {
                sb.append(get(x, y) ? "##" : "  ");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ Encoding & ECC

    private static int selectVersion(int byteLen) {
        for (int v = 1; v <= MAX_VERSION; v++) {
            if (byteLen <= MAX_BYTES[v]) return v;
        }
        return -1;
    }

    private static byte[] encodeDataCodewords(byte[] payload, int dataCodewordCount) {
        int capacityBits = dataCodewordCount * 8;
        BitWriter bw = new BitWriter(capacityBits);

        // Byte mode indicator: 0100 (4 bits)
        bw.appendBits(0b0100, 4);
        // Character count indicator: 8 bits for Versions 1..9 in Byte mode
        bw.appendBits(payload.length, 8);
        // Payload bytes
        for (byte b : payload) {
            bw.appendBits(b & 0xFF, 8);
        }
        // Terminator: up to 4 zero bits
        int termBits = Math.min(4, capacityBits - bw.bitLength());
        if (termBits > 0) {
            bw.appendBits(0, termBits);
        }
        // Pad to byte boundary
        int rem = bw.bitLength() & 7;
        if (rem != 0) {
            bw.appendBits(0, 8 - rem);
        }
        // Pad bytes: alternating 0xEC and 0x11
        int padIdx = 0;
        while (bw.bitLength() < capacityBits) {
            bw.appendBits((padIdx & 1) == 0 ? 0xEC : 0x11, 8);
            padIdx++;
        }
        return bw.toByteArray();
    }

    /** Multiplies two elements in GF(256) modulo primitive polynomial 0x11D. */
    public static int gfMul(int a, int b) {
        int x = a & 0xFF;
        int y = b & 0xFF;
        int res = 0;
        for (int i = 0; i < 8; i++) {
            if ((y & 1) != 0) res ^= x;
            boolean hi = (x & 0x80) != 0;
            x = (x << 1) & 0xFF;
            if (hi) x ^= (GF_POLY & 0xFF);
            y >>>= 1;
        }
        return res;
    }

    /**
     * Computes {@code ecCount} Reed-Solomon error correction bytes for {@code data} over GF(256)
     * with generator polynomial prod_{i=0}^{ecCount-1} (x - alpha^i), alpha = 2.
     */
    public static byte[] computeReedSolomon(byte[] data, int ecCount) {
        // Generator polynomial coefficients from x^ecCount (index 0, always 1) down to x^0 (index ecCount)
        int[] gen = new int[ecCount + 1];
        gen[0] = 1;
        int root = 1; // alpha^0
        for (int i = 0; i < ecCount; i++) {
            for (int j = i + 1; j >= 1; j--) {
                gen[j] ^= gfMul(gen[j - 1], root);
            }
            root = gfMul(root, 2); // alpha^(i+1)
        }

        int[] rem = new int[ecCount];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecCount - 1);
            rem[ecCount - 1] = 0;
            if (factor != 0) {
                for (int i = 0; i < ecCount; i++) {
                    rem[i] ^= gfMul(gen[i + 1], factor);
                }
            }
        }

        byte[] out = new byte[ecCount];
        for (int i = 0; i < ecCount; i++) {
            out[i] = (byte) rem[i];
        }
        return out;
    }

    /** Computes the 15-bit masked BCH(15,5) format information word for EC level & mask 0..7. */
    public static int computeFormatBits(int ecLevelBits, int mask) {
        int data5 = ((ecLevelBits & 0b11) << 3) | (mask & 0b111);
        int rem = data5;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ (((rem >>> 9) & 1) * 0x537);
        }
        return (((data5 << 10) | rem) ^ FORMAT_MASK) & 0x7FFF;
    }

    // ------------------------------------------------------------------ Matrix Construction

    private static void setFunction(boolean[][] grid, boolean[][] isFunc, int x, int y, boolean dark) {
        grid[y][x] = dark;
        isFunc[y][x] = true;
    }

    private static void drawFunctionPatterns(int version, int size, boolean[][] grid, boolean[][] isFunc) {
        // 1. Timing patterns along row 6 and column 6
        for (int i = 0; i < size; i++) {
            boolean dark = (i & 1) == 0;
            setFunction(grid, isFunc, 6, i, dark);
            setFunction(grid, isFunc, i, 6, dark);
        }

        // 2. Three 7x7 finder patterns + 1-module light separators
        drawFinderPattern(size, grid, isFunc, 3, 3);
        drawFinderPattern(size, grid, isFunc, size - 4, 3);
        drawFinderPattern(size, grid, isFunc, 3, size - 4);

        // 3. 5x5 Alignment pattern for Versions 2..5 (single center at (size - 7, size - 7))
        if (version >= 2) {
            int center = size - 7;
            for (int dy = -2; dy <= 2; dy++) {
                for (int dx = -2; dx <= 2; dx++) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    setFunction(grid, isFunc, center + dx, center + dy, dist != 1);
                }
            }
        }

        // 4. Reserve all 30 format information modules (values written per mask) + fixed dark module
        reserveFormatAreas(size, grid, isFunc);
        setFunction(grid, isFunc, 8, size - 8, true);
    }

    private static void drawFinderPattern(int size, boolean[][] grid, boolean[][] isFunc, int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            int yy = cy + dy;
            if (yy < 0 || yy >= size) continue;
            for (int dx = -4; dx <= 4; dx++) {
                int xx = cx + dx;
                if (xx < 0 || xx >= size) continue;
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunction(grid, isFunc, xx, yy, dist != 2 && dist != 4);
            }
        }
    }

    private static void reserveFormatAreas(int size, boolean[][] grid, boolean[][] isFunc) {
        for (int i = 0; i <= 5; i++) {
            setFunction(grid, isFunc, 8, i, false);
            setFunction(grid, isFunc, i, 8, false);
        }
        setFunction(grid, isFunc, 8, 7, false);
        setFunction(grid, isFunc, 8, 8, false);
        setFunction(grid, isFunc, 7, 8, false);
        for (int i = 0; i < 8; i++) {
            setFunction(grid, isFunc, size - 1 - i, 8, false);
        }
        for (int i = 0; i < 7; i++) {
            setFunction(grid, isFunc, 8, size - 7 + i, false);
        }
    }

    private static void drawFormatBits(int size, int ecLevelBits, int mask, boolean[][] grid) {
        int bits = computeFormatBits(ecLevelBits, mask);

        // Copy 1: around top-left finder (bit 0 at (8,0) .. bit 14 at (0,8))
        for (int i = 0; i <= 5; i++) {
            grid[i][8] = ((bits >>> i) & 1) != 0;
        }
        grid[7][8] = ((bits >>> 6) & 1) != 0;
        grid[8][8] = ((bits >>> 7) & 1) != 0;
        grid[8][7] = ((bits >>> 8) & 1) != 0;
        for (int i = 9; i < 15; i++) {
            grid[8][14 - i] = ((bits >>> i) & 1) != 0;
        }

        // Copy 2: below top-right finder (bits 0..7) and right of bottom-left finder (bits 8..14)
        for (int i = 0; i < 8; i++) {
            grid[8][size - 1 - i] = ((bits >>> i) & 1) != 0;
        }
        for (int i = 8; i < 15; i++) {
            grid[size - 15 + i][8] = ((bits >>> i) & 1) != 0;
        }

        // Fixed always-dark module
        grid[size - 8][8] = true;
    }

    private static void placeCodewords(int size, byte[] allCw, boolean[][] grid, boolean[][] isFunc) {
        int bitIdx = 0;
        int totalBits = allCw.length * 8;
        boolean upward = true;

        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5; // Skip vertical timing pattern column
            for (int vert = 0; vert < size; vert++) {
                int y = upward ? (size - 1 - vert) : vert;
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    if (!isFunc[y][x]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = ((allCw[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        grid[y][x] = dark;
                    }
                }
            }
            upward = !upward;
        }
    }

    // ------------------------------------------------------------------ Masking & Penalty

    /** ISO/IEC 18004 Table 10 data mask predicate (x = col, y = row). */
    public static boolean maskBit(int mask, int x, int y) {
        switch (mask) {
            case 0: return ((y + x) & 1) == 0;
            case 1: return (y & 1) == 0;
            case 2: return (x % 3) == 0;
            case 3: return ((y + x) % 3) == 0;
            case 4: return (((y / 2) + (x / 3)) & 1) == 0;
            case 5: return ((y * x) % 2 + (y * x) % 3) == 0;
            case 6: return ((((y * x) % 2) + ((y * x) % 3)) & 1) == 0;
            case 7: return ((((y + x) % 2) + ((y * x) % 3)) & 1) == 0;
            default: throw new IllegalArgumentException("Invalid QR mask: " + mask);
        }
    }

    private static void applyMask(int size, int mask, boolean[][] grid, boolean[][] isFunc) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (!isFunc[y][x] && maskBit(mask, x, y)) {
                    grid[y][x] = !grid[y][x];
                }
            }
        }
    }

    private static int computePenalty(int size, boolean[][] grid) {
        int penalty = 0;

        // Rule 1: Adjacent modules in row/col of same color (run >= 5 -> 3 + (run - 5))
        for (int y = 0; y < size; y++) {
            boolean runColor = grid[y][0];
            int runLen = 1;
            for (int x = 1; x < size; x++) {
                if (grid[y][x] == runColor) {
                    runLen++;
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5);
                    runColor = grid[y][x];
                    runLen = 1;
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5);
        }
        for (int x = 0; x < size; x++) {
            boolean runColor = grid[0][x];
            int runLen = 1;
            for (int y = 1; y < size; y++) {
                if (grid[y][x] == runColor) {
                    runLen++;
                } else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5);
                    runColor = grid[y][x];
                    runLen = 1;
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5);
        }

        // Rule 2: 2x2 blocks of identical color (+3 each)
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = grid[y][x];
                if (c == grid[y][x + 1] && c == grid[y + 1][x] && c == grid[y + 1][x + 1]) {
                    penalty += 3;
                }
            }
        }

        // Rule 3: Finder-like 1:1:3:1:1 patterns with 4 light modules on either side (+40 each)
        for (int y = 0; y < size; y++) {
            for (int x = 0; x <= size - 11; x++) {
                if (matchesFinderLikeRow(grid, y, x)) penalty += 40;
            }
        }
        for (int x = 0; x < size; x++) {
            for (int y = 0; y <= size - 11; y++) {
                if (matchesFinderLikeCol(grid, x, y)) penalty += 40;
            }
        }

        // Rule 4: Balance of dark vs light modules (+10 per 5% deviation from 50%)
        int dark = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (grid[y][x]) dark++;
            }
        }
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total;
        penalty += k * 10;

        return penalty;
    }

    private static boolean matchesFinderLikeRow(boolean[][] g, int y, int x) {
        // 10111010000
        boolean a = g[y][x] && !g[y][x + 1] && g[y][x + 2] && g[y][x + 3] && g[y][x + 4]
                && !g[y][x + 5] && g[y][x + 6] && !g[y][x + 7] && !g[y][x + 8] && !g[y][x + 9] && !g[y][x + 10];
        if (a) return true;
        // 00001011101
        return !g[y][x] && !g[y][x + 1] && !g[y][x + 2] && !g[y][x + 3]
                && g[y][x + 4] && !g[y][x + 5] && g[y][x + 6] && g[y][x + 7] && g[y][x + 8]
                && !g[y][x + 9] && g[y][x + 10];
    }

    private static boolean matchesFinderLikeCol(boolean[][] g, int x, int y) {
        // 10111010000
        boolean a = g[y][x] && !g[y + 1][x] && g[y + 2][x] && g[y + 3][x] && g[y + 4][x]
                && !g[y + 5][x] && g[y + 6][x] && !g[y + 7][x] && !g[y + 8][x] && !g[y + 9][x] && !g[y + 10][x];
        if (a) return true;
        // 00001011101
        return !g[y][x] && !g[y + 1][x] && !g[y + 2][x] && !g[y + 3][x]
                && g[y + 4][x] && !g[y + 5][x] && g[y + 6][x] && g[y + 7][x] && g[y + 8][x]
                && !g[y + 9][x] && g[y + 10][x];
    }

    private static boolean[][] copyGrid(boolean[][] src) {
        boolean[][] out = new boolean[src.length][];
        for (int i = 0; i < src.length; i++) {
            out[i] = Arrays.copyOf(src[i], src[i].length);
        }
        return out;
    }

    private static final class BitWriter {
        private final byte[] buf;
        private int bitLen = 0;

        BitWriter(int capacityBits) {
            this.buf = new byte[(capacityBits + 7) / 8];
        }

        int bitLength() {
            return bitLen;
        }

        void appendBits(int value, int count) {
            for (int i = count - 1; i >= 0; i--) {
                int bit = (value >>> i) & 1;
                if (bit != 0) {
                    buf[bitLen >>> 3] |= (byte) (1 << (7 - (bitLen & 7)));
                }
                bitLen++;
            }
        }

        byte[] toByteArray() {
            return buf;
        }
    }
}
