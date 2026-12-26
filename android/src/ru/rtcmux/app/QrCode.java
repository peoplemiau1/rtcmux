package ru.rtcmux.app;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Compact ISO 18004 QR Code encoder (byte mode, ECC Level L, Versions 1..12).
 * Zero external dependencies.
 */
public final class QrCode {
    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) {
            EXP[i] = EXP[i - 255];
        }
    }

    // {dataCw, ecPerBlock, g1Blocks, g1Data, g2Blocks, g2Data} for ECC Level L, versions 1..12
    private static final int[][] EC_L = {
            null,
            {19, 7, 1, 19, 0, 0},
            {34, 10, 1, 34, 0, 0},
            {55, 15, 1, 55, 0, 0},
            {80, 20, 1, 80, 0, 0},
            {108, 26, 1, 108, 0, 0},
            {136, 18, 2, 68, 0, 0},
            {156, 20, 2, 78, 0, 0},
            {194, 24, 2, 97, 0, 0},
            {232, 30, 2, 116, 0, 0},
            {274, 18, 2, 68, 2, 69},
            {324, 20, 4, 81, 0, 0},
            {370, 24, 2, 92, 2, 93}
    };

    private static final int[][] ALIGN_POS = {
            null,
            {},
            {6, 18},
            {6, 22},
            {6, 26},
            {6, 30},
            {6, 34},
            {6, 22, 38},
            {6, 24, 42},
            {6, 26, 46},
            {6, 28, 50},
            {6, 30, 54},
            {6, 32, 58}
    };

    public final int size;
    private final boolean[][] modules;

    private QrCode(int size, boolean[][] modules) {
        this.size = size;
        this.modules = modules;
    }

    public boolean get(int x, int y) {
        return modules[y][x];
    }

    public static QrCode encode(String text) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        int version = -1;
        for (int v = 1; v <= 12; v++) {
            int headerBits = 4 + (v <= 9 ? 8 : 16);
            int maxBytes = (EC_L[v][0] * 8 - headerBits) / 8;
            if (raw.length <= maxBytes) {
                version = v;
                break;
            }
        }
        if (version < 0) {
            throw new IllegalArgumentException("Payload too long for QR");
        }

        int[] spec = EC_L[version];
        int dataCw = spec[0];
        int ecPerBlock = spec[1];
        int g1Blocks = spec[2];
        int g1Data = spec[3];
        int g2Blocks = spec[4];
        int g2Data = spec[5];

        // Encode byte-mode bit stream
        byte[] data = new byte[dataCw];
        int bitPos = 0;
        bitPos = appendBits(data, bitPos, 0b0100, 4);
        bitPos = appendBits(data, bitPos, raw.length, version <= 9 ? 8 : 16);
        for (byte b : raw) {
            bitPos = appendBits(data, bitPos, b & 0xFF, 8);
        }
        int totalDataBits = dataCw * 8;
        int termLen = Math.min(4, totalDataBits - bitPos);
        bitPos = appendBits(data, bitPos, 0, termLen);
        while ((bitPos & 7) != 0) {
            bitPos = appendBits(data, bitPos, 0, 1);
        }
        int bytePos = bitPos / 8;
        boolean alt = true;
        while (bytePos < dataCw) {
            data[bytePos++] = (byte) (alt ? 0xEC : 0x11);
            alt = !alt;
        }

        // Split blocks and compute RS error correction
        int numBlocks = g1Blocks + g2Blocks;
        byte[][] dataBlocks = new byte[numBlocks][];
        byte[][] ecBlocks = new byte[numBlocks][];
        byte[] gen = rsGenerator(ecPerBlock);
        int offset = 0;
        for (int i = 0; i < numBlocks; i++) {
            int len = i < g1Blocks ? g1Data : g2Data;
            byte[] block = Arrays.copyOfRange(data, offset, offset + len);
            offset += len;
            dataBlocks[i] = block;
            ecBlocks[i] = rsRemainder(block, gen);
        }

        // Interleave data and EC codewords
        int totalCw = dataCw + numBlocks * ecPerBlock;
        byte[] interleaved = new byte[totalCw];
        int out = 0;
        int maxBlockLen = Math.max(g1Data, g2Data);
        for (int i = 0; i < maxBlockLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                if (i < dataBlocks[b].length) {
                    interleaved[out++] = dataBlocks[b][i];
                }
            }
        }
        for (int i = 0; i < ecPerBlock; i++) {
            for (int b = 0; b < numBlocks; b++) {
                interleaved[out++] = ecBlocks[b][i];
            }
        }

        int size = 17 + version * 4;
        boolean[][] base = new boolean[size][size];
        boolean[][] isFunc = new boolean[size][size];

        drawFunctionPatterns(base, isFunc, version, size);
        drawDataBits(base, isFunc, interleaved, size);

        // Pick lowest-penalty mask
        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        boolean[][] best = null;
        for (int m = 0; m < 8; m++) {
            boolean[][] cand = copyMatrix(base, size);
            applyMask(cand, isFunc, m, size);
            drawFormatBits(cand, m, size);
            if (version >= 7) {
                drawVersionBits(cand, version, size);
            }
            int pen = computePenalty(cand, size);
            if (pen < bestPenalty) {
                bestPenalty = pen;
                bestMask = m;
                best = cand;
            }
        }
        if (best == null) {
            best = base;
            drawFormatBits(best, bestMask, size);
        }
        return new QrCode(size, best);
    }

    private static int appendBits(byte[] buf, int bitPos, int val, int len) {
        for (int i = len - 1; i >= 0; i--) {
            if (((val >>> i) & 1) != 0) {
                buf[bitPos >>> 3] |= (byte) (1 << (7 - (bitPos & 7)));
            }
            bitPos++;
        }
        return bitPos;
    }

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    private static byte[] rsGenerator(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                result[j] = (byte) gfMul(result[j] & 0xFF, root);
                if (j + 1 < degree) {
                    result[j] ^= result[j + 1];
                }
            }
            root = gfMul(root, 0x02);
        }
        return result;
    }

    private static byte[] rsRemainder(byte[] data, byte[] gen) {
        byte[] rem = new byte[gen.length];
        for (byte b : data) {
            int factor = (b ^ rem[0]) & 0xFF;
            System.arraycopy(rem, 1, rem, 0, rem.length - 1);
            rem[rem.length - 1] = 0;
            for (int j = 0; j < gen.length; j++) {
                rem[j] ^= (byte) gfMul(gen[j] & 0xFF, factor);
            }
        }
        return rem;
    }

    private static void setFunc(boolean[][] m, boolean[][] f, int x, int y, boolean dark) {
        m[y][x] = dark;
        f[y][x] = true;
    }

    private static void drawFinder(boolean[][] m, boolean[][] f, int ox, int oy, int size) {
        for (int dy = -1; dy <= 7; dy++) {
            for (int dx = -1; dx <= 7; dx++) {
                int x = ox + dx;
                int y = oy + dy;
                if (x < 0 || y < 0 || x >= size || y >= size) continue;
                boolean dark = dx >= 0 && dx <= 6 && dy >= 0 && dy <= 6 && (
                        dx == 0 || dx == 6 || dy == 0 || dy == 6 ||
                                (dx >= 2 && dx <= 4 && dy >= 2 && dy <= 4)
                );
                setFunc(m, f, x, y, dark);
            }
        }
    }

    private static void drawAlignment(boolean[][] m, boolean[][] f, int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunc(m, f, cx + dx, cy + dy, dist != 1);
            }
        }
    }

    private static void drawFunctionPatterns(boolean[][] m, boolean[][] f, int version, int size) {
        drawFinder(m, f, 0, 0, size);
        drawFinder(m, f, size - 7, 0, size);
        drawFinder(m, f, 0, size - 7, size);

        // Timing patterns
        for (int i = 8; i < size - 8; i++) {
            setFunc(m, f, i, 6, (i & 1) == 0);
            setFunc(m, f, 6, i, (i & 1) == 0);
        }

        // Alignment patterns
        int[] pos = ALIGN_POS[version];
        for (int i = 0; i < pos.length; i++) {
            for (int j = 0; j < pos.length; j++) {
                if ((i == 0 && j == 0)
                        || (i == 0 && j == pos.length - 1)
                        || (i == pos.length - 1 && j == 0)) {
                    continue;
                }
                drawAlignment(m, f, pos[i], pos[j]);
            }
        }

        // Reserve format info modules
        for (int i = 0; i <= 5; i++) setFunc(m, f, 8, i, false);
        setFunc(m, f, 8, 7, false);
        setFunc(m, f, 8, 8, false);
        setFunc(m, f, 7, 8, false);
        for (int i = 0; i <= 5; i++) setFunc(m, f, 5 - i, 8, false);
        for (int i = 0; i < 8; i++) setFunc(m, f, size - 1 - i, 8, false);
        for (int i = 0; i < 7; i++) setFunc(m, f, 8, size - 1 - i, false);
        // Dark module
        setFunc(m, f, 8, size - 8, true);

        // Reserve version info modules for V7+
        if (version >= 7) {
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 3; j++) {
                    setFunc(m, f, size - 11 + j, i, false);
                    setFunc(m, f, i, size - 11 + j, false);
                }
            }
        }
    }

    private static void drawDataBits(boolean[][] m, boolean[][] f, byte[] data, int size) {
        int bitIdx = 0;
        int totalBits = data.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? (size - 1 - vert) : vert;
                    if (!f[y][x] && bitIdx < totalBits) {
                        boolean dark = ((data[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                        m[y][x] = dark;
                        bitIdx++;
                    }
                }
            }
        }
    }

    private static void applyMask(boolean[][] m, boolean[][] f, int mask, int size) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (f[y][x]) continue;
                boolean inv;
                switch (mask) {
                    case 0: inv = ((x + y) & 1) == 0; break;
                    case 1: inv = (y & 1) == 0; break;
                    case 2: inv = (x % 3) == 0; break;
                    case 3: inv = ((x + y) % 3) == 0; break;
                    case 4: inv = (((x / 3) + (y / 2)) & 1) == 0; break;
                    case 5: inv = ((x * y) % 2 + (x * y) % 3) == 0; break;
                    case 6: inv = (((x * y) % 2 + (x * y) % 3) & 1) == 0; break;
                    default: inv = (((x + y) % 2 + (x * y) % 3) & 1) == 0; break;
                }
                if (inv) m[y][x] = !m[y][x];
            }
        }
    }

    private static void drawFormatBits(boolean[][] m, int mask, int size) {
        // ECC Level L = 01
        int data = (0b01 << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ (((rem >>> 9) & 1) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        for (int i = 0; i <= 5; i++) m[i][8] = ((bits >>> i) & 1) != 0;
        m[7][8] = ((bits >>> 6) & 1) != 0;
        m[8][8] = ((bits >>> 7) & 1) != 0;
        m[8][7] = ((bits >>> 8) & 1) != 0;
        for (int i = 9; i < 15; i++) m[8][14 - i] = ((bits >>> i) & 1) != 0;

        for (int i = 0; i < 8; i++) m[8][size - 1 - i] = ((bits >>> i) & 1) != 0;
        for (int i = 8; i < 15; i++) m[size - 15 + i][8] = ((bits >>> i) & 1) != 0;
    }

    private static void drawVersionBits(boolean[][] m, int version, int size) {
        int rem = version;
        for (int i = 0; i < 12; i++) {
            rem = (rem << 1) ^ (((rem >>> 11) & 1) * 0x1F25);
        }
        int bits = (version << 12) | rem;
        for (int i = 0; i < 18; i++) {
            boolean bit = ((bits >>> i) & 1) != 0;
            int a = size - 11 + (i % 3);
            int b = i / 3;
            m[b][a] = bit;
            m[a][b] = bit;
        }
    }

    private static int computePenalty(boolean[][] m, int size) {
        int score = 0;
        // Rule 1: runs >= 5
        for (int y = 0; y < size; y++) {
            boolean last = m[y][0];
            int run = 1;
            for (int x = 1; x < size; x++) {
                if (m[y][x] == last) {
                    run++;
                } else {
                    if (run >= 5) score += 3 + (run - 5);
                    last = m[y][x];
                    run = 1;
                }
            }
            if (run >= 5) score += 3 + (run - 5);
        }
        for (int x = 0; x < size; x++) {
            boolean last = m[0][x];
            int run = 1;
            for (int y = 1; y < size; y++) {
                if (m[y][x] == last) {
                    run++;
                } else {
                    if (run >= 5) score += 3 + (run - 5);
                    last = m[y][x];
                    run = 1;
                }
            }
            if (run >= 5) score += 3 + (run - 5);
        }
        // Rule 2: 2x2 blocks
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = m[y][x];
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) {
                    score += 3;
                }
            }
        }
        // Rule 4: dark balance
        int dark = 0;
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (m[y][x]) dark++;
            }
        }
        int total = size * size;
        int k = Math.abs(dark * 20 - total * 10) / total;
        score += k * 10;
        return score;
    }

    private static boolean[][] copyMatrix(boolean[][] src, int size) {
        boolean[][] out = new boolean[size][size];
        for (int y = 0; y < size; y++) {
            System.arraycopy(src[y], 0, out[y], 0, size);
        }
        return out;
    }
}
