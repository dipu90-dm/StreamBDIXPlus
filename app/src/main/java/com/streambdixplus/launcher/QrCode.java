package com.streambdixplus.launcher;

import java.nio.charset.Charset;

/**
 * Minimal QR Code generator: byte mode, error-correction level M, versions 1 to 6 (up to 106 bytes).
 * Enough for the Stremio manifest link, and it needs no library.
 */
final class QrCode {

    // Level M tables for versions 1..6: total codewords, error-correction codewords per block, block count.
    private static final int[] TOTAL = {0, 26, 44, 70, 100, 134, 172};
    private static final int[] ECC_PER_BLOCK = {0, 10, 16, 26, 18, 24, 16};
    private static final int[] BLOCKS = {0, 1, 1, 1, 2, 2, 4};

    private final int size;
    private final boolean[][] modules;       // [y][x], true = dark
    private final boolean[][] isFunction;

    /** Returns the module matrix ([y][x], true = dark) or null if the text is too long. */
    static boolean[][] encode(String text) {
        byte[] data = text.getBytes(Charset.forName("UTF-8"));
        for (int version = 1; version <= 6; version++) {
            int dataCodewords = TOTAL[version] - ECC_PER_BLOCK[version] * BLOCKS[version];
            if (data.length <= dataCodewords - 2) {
                return new QrCode(version, data).modules;
            }
        }
        return null;
    }

    private QrCode(int version, byte[] payload) {
        size = version * 4 + 17;
        modules = new boolean[size][size];
        isFunction = new boolean[size][size];

        byte[] codewords = addEccAndInterleave(buildDataCodewords(version, payload), version);
        drawFunctionPatterns(version);
        drawCodewords(codewords);

        int bestMask = 0;
        int bestPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            applyMask(mask);
            drawFormatBits(mask);
            int penalty = penaltyScore();
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
            }
            applyMask(mask);       // XOR again = undo
        }
        applyMask(bestMask);
        drawFormatBits(bestMask);
    }

    // ---- data ----

    private static byte[] buildDataCodewords(int version, byte[] payload) {
        int capacityBits = (TOTAL[version] - ECC_PER_BLOCK[version] * BLOCKS[version]) * 8;
        boolean[] bits = new boolean[capacityBits];
        int[] pos = {0};
        put(bits, pos, 0x4, 4);                    // byte mode
        put(bits, pos, payload.length, 8);         // character count (8 bits for versions 1..9)
        for (byte b : payload) put(bits, pos, b & 0xFF, 8);
        pos[0] += Math.min(4, capacityBits - pos[0]);          // terminator (zeros)
        pos[0] = (pos[0] + 7) / 8 * 8;                         // byte align
        for (int pad = 0xEC; pos[0] < capacityBits; pad ^= 0xEC ^ 0x11) {
            put(bits, pos, pad, 8);
        }
        byte[] out = new byte[capacityBits / 8];
        for (int i = 0; i < capacityBits; i++) {
            if (bits[i]) out[i >>> 3] |= (byte) (1 << (7 - (i & 7)));
        }
        return out;
    }

    private static void put(boolean[] bits, int[] pos, int value, int len) {
        for (int i = len - 1; i >= 0; i--) {
            bits[pos[0]++] = ((value >>> i) & 1) != 0;
        }
    }

    private static byte[] addEccAndInterleave(byte[] data, int version) {
        int blocks = BLOCKS[version];
        int eccLen = ECC_PER_BLOCK[version];
        int dataPerBlock = data.length / blocks;          // all blocks are equal for level M, versions 1..6
        byte[] divisor = rsDivisor(eccLen);
        byte[][] dataBlocks = new byte[blocks][];
        byte[][] eccBlocks = new byte[blocks][];
        for (int b = 0; b < blocks; b++) {
            dataBlocks[b] = new byte[dataPerBlock];
            System.arraycopy(data, b * dataPerBlock, dataBlocks[b], 0, dataPerBlock);
            eccBlocks[b] = rsRemainder(dataBlocks[b], divisor);
        }
        byte[] out = new byte[TOTAL[version]];
        int k = 0;
        for (int i = 0; i < dataPerBlock; i++) {
            for (int b = 0; b < blocks; b++) out[k++] = dataBlocks[b][i];
        }
        for (int i = 0; i < eccLen; i++) {
            for (int b = 0; b < blocks; b++) out[k++] = eccBlocks[b][i];
        }
        return out;
    }

    private static byte[] rsDivisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < result.length; j++) {
                result[j] = (byte) gfMultiply(result[j] & 0xFF, root);
                if (j + 1 < result.length) result[j] ^= result[j + 1];
            }
            root = gfMultiply(root, 0x02);
        }
        return result;
    }

    private static byte[] rsRemainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ result[0]) & 0xFF;
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) {
                result[i] ^= (byte) gfMultiply(divisor[i] & 0xFF, factor);
            }
        }
        return result;
    }

    private static int gfMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    // ---- matrix ----

    private void setFunction(int x, int y, boolean dark) {
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private void drawFunctionPatterns(int version) {
        for (int i = 0; i < size; i++) {
            setFunction(6, i, i % 2 == 0);
            setFunction(i, 6, i % 2 == 0);
        }
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);
        if (version >= 2) {
            int c = size - 7;                       // the only alignment pattern for versions 2..6
            for (int dy = -2; dy <= 2; dy++) {
                for (int dx = -2; dx <= 2; dx++) {
                    setFunction(c + dx, c + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
                }
            }
        }
        drawFormatBits(0);                          // reserves the format areas
    }

    private void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                int x = cx + dx;
                int y = cy + dy;
                if (x >= 0 && x < size && y >= 0 && y < size) {
                    setFunction(x, y, dist != 2 && dist != 4);
                }
            }
        }
    }

    private void drawFormatBits(int mask) {
        int data = mask;                            // error-correction level M = 00
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) setFunction(8, i, bit(bits, i));
        setFunction(8, 7, bit(bits, 6));
        setFunction(8, 8, bit(bits, 7));
        setFunction(7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) setFunction(14 - i, 8, bit(bits, i));
        for (int i = 0; i < 8; i++) setFunction(size - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) setFunction(8, size - 15 + i, bit(bits, i));
        setFunction(8, size - 8, true);             // the always-dark module
    }

    private static boolean bit(int value, int i) {
        return ((value >>> i) & 1) != 0;
    }

    private void drawCodewords(byte[] data) {
        int i = 0;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? size - 1 - vert : vert;
                    if (!isFunction[y][x] && i < data.length * 8) {
                        modules[y][x] = bit(data[i >>> 3], 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    private void applyMask(int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                boolean invert;
                switch (mask) {
                    case 0: invert = (x + y) % 2 == 0; break;
                    case 1: invert = y % 2 == 0; break;
                    case 2: invert = x % 3 == 0; break;
                    case 3: invert = (x + y) % 3 == 0; break;
                    case 4: invert = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: invert = x * y % 2 + x * y % 3 == 0; break;
                    case 6: invert = (x * y % 2 + x * y % 3) % 2 == 0; break;
                    default: invert = ((x + y) % 2 + x * y % 3) % 2 == 0; break;
                }
                if (!isFunction[y][x] && invert) modules[y][x] = !modules[y][x];
            }
        }
    }

    private int penaltyScore() {
        int result = 0;
        // rule 1: runs of 5 or more equal modules
        for (int pass = 0; pass < 2; pass++) {
            for (int a = 0; a < size; a++) {
                int run = 1;
                for (int b = 1; b < size; b++) {
                    boolean same = pass == 0 ? modules[a][b] == modules[a][b - 1]
                                             : modules[b][a] == modules[b - 1][a];
                    if (same) {
                        run++;
                        if (run == 5) result += 3;
                        else if (run > 5) result++;
                    } else {
                        run = 1;
                    }
                }
            }
        }
        // rule 2: 2x2 blocks
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = modules[y][x];
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) result += 3;
            }
        }
        // rule 3: finder-like 1:1:3:1:1 patterns with four light modules on one side
        int[] p1 = {1, 0, 1, 1, 1, 0, 1, 0, 0, 0, 0};
        int[] p2 = {0, 0, 0, 0, 1, 0, 1, 1, 1, 0, 1};
        for (int pass = 0; pass < 2; pass++) {
            for (int a = 0; a < size; a++) {
                for (int b = 0; b + 11 <= size; b++) {
                    boolean m1 = true;
                    boolean m2 = true;
                    for (int k = 0; k < 11 && (m1 || m2); k++) {
                        boolean v = pass == 0 ? modules[a][b + k] : modules[b + k][a];
                        if (v != (p1[k] == 1)) m1 = false;
                        if (v != (p2[k] == 1)) m2 = false;
                    }
                    if (m1) result += 40;
                    if (m2) result += 40;
                }
            }
        }
        // rule 4: dark / light balance
        int dark = 0;
        for (boolean[] row : modules) for (boolean m : row) if (m) dark++;
        int total = size * size;
        int k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1;
        result += Math.max(k, 0) * 10;
        return result;
    }
}
