package app.ssmcp.relay;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java ISO/IEC 18004 QR Code decoder (Versions 1..10, EC Levels L/M/Q/H, Byte/Alnum/Numeric).
 * Zero third-party dependencies for pure Android SDK builds.
 */
final class QrDecoder {
    private static final int[] FORMAT_VALID = {
        0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4AA0,
        0x77C4, 0x72F3, 0x7DAA, 0x789D, 0x662F, 0x6318, 0x6C41, 0x6976,
        0x1689, 0x13BE, 0x1CE7, 0x19D0, 0x0762, 0x0255, 0x0D0C, 0x083B,
        0x355F, 0x3068, 0x3F31, 0x3A06, 0x24B4, 0x2183, 0x2EDA, 0x2BED
    };

    private static final int[][] ALIGN = {
        {}, {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34},
        {6, 22, 38}, {6, 24, 42}, {6, 26, 46}, {6, 28, 50}
    };

    // Per-version, per-EC-format-index (0=M, 1=L, 2=H, 3=Q): {eccPerBlock, g1Blocks, g1Data, g2Blocks, g2Data}
    private static final int[][][] RS_SPEC = {
        null,
        {{10,1,16,0,0}, {7,1,19,0,0},  {17,1,9,0,0},  {13,1,13,0,0}}, // V1
        {{16,1,28,0,0}, {10,1,34,0,0}, {28,1,16,0,0}, {22,1,22,0,0}}, // V2
        {{26,1,44,0,0}, {15,1,55,0,0}, {22,2,13,0,0}, {18,2,17,0,0}}, // V3
        {{18,2,32,0,0}, {20,1,80,0,0}, {16,4,9,0,0},  {26,2,24,0,0}}, // V4
        {{24,2,43,0,0}, {26,1,108,0,0},{22,2,11,2,12},{18,2,15,2,16}},// V5
        {{16,4,27,0,0}, {18,2,68,0,0}, {28,4,15,0,0}, {24,4,19,0,0}}, // V6
        {{18,4,31,0,0}, {20,2,78,0,0}, {26,4,13,1,14},{18,2,14,4,15}},// V7
        {{22,2,38,2,39},{24,2,97,0,0}, {26,4,14,2,15},{22,4,18,2,19}},// V8
        {{22,3,36,2,37},{30,2,116,0,0},{24,4,12,4,13},{20,4,16,4,17}},// V9
        {{26,4,43,1,44},{18,2,68,2,69},{28,6,15,2,16},{24,6,19,2,20}},// V10
    };

    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];
    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) GF_EXP[i] = GF_EXP[i - 255];
    }

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    private static int gfInv(int a) {
        return GF_EXP[255 - GF_LOG[a]];
    }

    /** Decode a QR code directly from a grayscale luminance buffer (e.g. Camera2 Y plane). */
    static String decode(byte[] yPlane, int width, int height, int rowStride) {
        if (yPlane == null || width < 21 || height < 21 || rowStride < width) return null;
        boolean[] bits = binarizeAdaptive(yPlane, width, height, rowStride);
        String result = decodeBinary(bits, width, height);
        if (result != null) return result;
        // Fallback: try global threshold (handles high-contrast screens / synthetic renders)
        bits = binarizeGlobal(yPlane, width, height, rowStride);
        return decodeBinary(bits, width, height);
    }

    /** Decode directly from a known square module matrix (useful for tests). */
    static String decodeMatrix(boolean[] matrix, int dim) {
        if (dim < 21 || (dim - 17) % 4 != 0) return null;
        int version = (dim - 17) / 4;
        if (version < 1 || version > 10) return null;
        return extractAndDecode(matrix, dim, version);
    }

    private static boolean[] binarizeAdaptive(byte[] yPlane, int w, int h, int stride) {
        long[] integral = new long[(w + 1) * (h + 1)];
        for (int y = 0; y < h; y++) {
            long rowSum = 0;
            int srcOff = y * stride;
            int dstOff = (y + 1) * (w + 1);
            int prevOff = y * (w + 1);
            for (int x = 0; x < w; x++) {
                rowSum += (yPlane[srcOff + x] & 0xFF);
                integral[dstOff + x + 1] = integral[prevOff + x + 1] + rowSum;
            }
        }
        int half = Math.max(12, Math.min(w, h) / 14);
        boolean[] out = new boolean[w * h];
        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - half);
            int y1 = Math.min(h, y + half + 1);
            int srcOff = y * stride;
            int dstOff = y * w;
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - half);
                int x1 = Math.min(w, x + half + 1);
                long sum = integral[y1 * (w + 1) + x1]
                         - integral[y0 * (w + 1) + x1]
                         - integral[y1 * (w + 1) + x0]
                         + integral[y0 * (w + 1) + x0];
                int count = (x1 - x0) * (y1 - y0);
                int val = yPlane[srcOff + x] & 0xFF;
                out[dstOff + x] = (long) val * count < sum * 90 / 100;
            }
        }
        return out;
    }

    private static boolean[] binarizeGlobal(byte[] yPlane, int w, int h, int stride) {
        int min = 255, max = 0;
        for (int y = 0; y < h; y += 2) {
            int off = y * stride;
            for (int x = 0; x < w; x += 2) {
                int v = yPlane[off + x] & 0xFF;
                if (v < min) min = v;
                if (v > max) max = v;
            }
        }
        int thresh = (min + max) / 2;
        boolean[] out = new boolean[w * h];
        for (int y = 0; y < h; y++) {
            int off = y * stride;
            int dst = y * w;
            for (int x = 0; x < w; x++) {
                out[dst + x] = (yPlane[off + x] & 0xFF) < thresh;
            }
        }
        return out;
    }

    private static final class Finder {
        double x, y, modSize;
        int count;
        Finder(double x, double y, double modSize) {
            this.x = x; this.y = y; this.modSize = modSize; this.count = 1;
        }
        void combine(double nx, double ny, double nm) {
            int c = count + 1;
            x = (x * count + nx) / c;
            y = (y * count + ny) / c;
            modSize = (modSize * count + nm) / c;
            count = c;
        }
    }

    private static boolean matchesFinderRatio(int[] s) {
        int total = s[0] + s[1] + s[2] + s[3] + s[4];
        if (total < 7) return false;
        double mod = total / 7.0;
        double tol = mod * 0.65;
        return Math.abs(mod - s[0]) < tol
            && Math.abs(mod - s[1]) < tol
            && Math.abs(3 * mod - s[2]) < 3 * tol
            && Math.abs(mod - s[3]) < tol
            && Math.abs(mod - s[4]) < tol;
    }

    private static double crossCheckVertical(boolean[] bits, int w, int h, int startY, int cx, int maxCount, int origTotal) {
        int[] s = new int[5];
        int y = startY;
        while (y >= 0 && bits[y * w + cx]) { s[2]++; y--; }
        if (y < 0) return -1;
        while (y >= 0 && !bits[y * w + cx] && s[1] <= maxCount) { s[1]++; y--; }
        if (y < 0 || s[1] > maxCount) return -1;
        while (y >= 0 && bits[y * w + cx] && s[0] <= maxCount) { s[0]++; y--; }
        if (s[0] > maxCount) return -1;

        y = startY + 1;
        while (y < h && bits[y * w + cx]) { s[2]++; y++; }
        if (y == h) return -1;
        while (y < h && !bits[y * w + cx] && s[3] < maxCount) { s[3]++; y++; }
        if (y == h || s[3] >= maxCount) return -1;
        while (y < h && bits[y * w + cx] && s[4] < maxCount) { s[4]++; y++; }
        if (s[4] >= maxCount) return -1;

        int total = s[0] + s[1] + s[2] + s[3] + s[4];
        if (5 * Math.abs(total - origTotal) >= 2 * origTotal) return -1;
        if (!matchesFinderRatio(s)) return -1;
        return (y - s[4] - s[3]) - s[2] / 2.0;
    }

    private static double crossCheckHorizontal(boolean[] bits, int w, int h, int startX, int cy, int maxCount, int origTotal) {
        int[] s = new int[5];
        int x = startX;
        while (x >= 0 && bits[cy * w + x]) { s[2]++; x--; }
        if (x < 0) return -1;
        while (x >= 0 && !bits[cy * w + x] && s[1] <= maxCount) { s[1]++; x--; }
        if (x < 0 || s[1] > maxCount) return -1;
        while (x >= 0 && bits[cy * w + x] && s[0] <= maxCount) { s[0]++; x--; }
        if (s[0] > maxCount) return -1;

        x = startX + 1;
        while (x < w && bits[cy * w + x]) { s[2]++; x++; }
        if (x == w) return -1;
        while (x < w && !bits[cy * w + x] && s[3] < maxCount) { s[3]++; x++; }
        if (x == w || s[3] >= maxCount) return -1;
        while (x < w && bits[cy * w + x] && s[4] < maxCount) { s[4]++; x++; }
        if (s[4] >= maxCount) return -1;

        int total = s[0] + s[1] + s[2] + s[3] + s[4];
        if (5 * Math.abs(total - origTotal) >= 2 * origTotal) return -1;
        if (!matchesFinderRatio(s)) return -1;
        return (x - s[4] - s[3]) - s[2] / 2.0;
    }

    private static List<Finder> findFinders(boolean[] bits, int w, int h) {
        List<Finder> found = new ArrayList<>();
        int step = Math.max(1, Math.min(w, h) / 160);
        int[] s = new int[5];
        for (int y = step - 1; y < h; y += step) {
            Arrays.fill(s, 0);
            int state = 0;
            int rowOff = y * w;
            for (int x = 0; x < w; x++) {
                if (bits[rowOff + x]) {
                    if ((state & 1) == 1) state++;
                    s[state]++;
                } else {
                    if ((state & 1) == 0) {
                        if (state == 4) {
                            if (matchesFinderRatio(s)) {
                                handleCandidate(bits, w, h, s, y, x, found);
                                state = 0;
                                Arrays.fill(s, 0);
                            } else {
                                s[0] = s[2]; s[1] = s[3]; s[2] = s[4]; s[3] = 1; s[4] = 0;
                                state = 3;
                            }
                        } else {
                            state++;
                            s[state]++;
                        }
                    } else {
                        s[state]++;
                    }
                }
            }
            if (state == 4 && matchesFinderRatio(s)) {
                handleCandidate(bits, w, h, s, y, w, found);
            }
        }
        return found;
    }

    private static void handleCandidate(boolean[] bits, int w, int h, int[] s, int y, int endX, List<Finder> found) {
        int total = s[0] + s[1] + s[2] + s[3] + s[4];
        double cx = (endX - s[4] - s[3]) - s[2] / 2.0;
        int ix = (int) cx;
        if (ix < 0 || ix >= w) return;
        double cy = crossCheckVertical(bits, w, h, y, ix, s[2], total);
        if (cy < 0) return;
        int iy = (int) cy;
        if (iy < 0 || iy >= h) return;
        cx = crossCheckHorizontal(bits, w, h, ix, iy, s[2], total);
        if (cx < 0) return;
        double mod = total / 7.0;
        for (Finder f : found) {
            if (Math.abs(f.x - cx) <= mod * 2.5 && Math.abs(f.y - cy) <= mod * 2.5
                && Math.abs(f.modSize - mod) <= Math.max(1.5, mod * 0.5)) {
                f.combine(cx, cy, mod);
                return;
            }
        }
        found.add(new Finder(cx, cy, mod));
    }

    private static String decodeBinary(boolean[] bits, int w, int h) {
        List<Finder> finders = findFinders(bits, w, h);
        if (finders.size() < 3) return null;
        finders.sort((a, b) -> Integer.compare(b.count, a.count));
        int limit = Math.min(finders.size(), 6);
        for (int i = 0; i < limit; i++) {
            for (int j = i + 1; j < limit; j++) {
                for (int k = j + 1; k < limit; k++) {
                    String decoded = tryTriple(bits, w, h, finders.get(i), finders.get(j), finders.get(k));
                    if (decoded != null) return decoded;
                }
            }
        }
        return null;
    }

    private static double dist(Finder a, Finder b) {
        return Math.hypot(a.x - b.x, a.y - b.y);
    }

    private static String tryTriple(boolean[] bits, int w, int h, Finder a, Finder b, Finder c) {
        double dab = dist(a, b), dbc = dist(b, c), dca = dist(c, a);
        Finder tl, p1, p2;
        if (dbc >= dab && dbc >= dca) { tl = a; p1 = b; p2 = c; }
        else if (dca >= dab && dca >= dbc) { tl = b; p1 = a; p2 = c; }
        else { tl = c; p1 = a; p2 = b; }

        // Ensure cross product (TR - TL) x (BL - TL) > 0 in screen coords (y down)
        Finder tr, bl;
        double cross = (p1.x - tl.x) * (p2.y - tl.y) - (p1.y - tl.y) * (p2.x - tl.x);
        if (cross > 0) { tr = p1; bl = p2; } else { tr = p2; bl = p1; }

        double mod = (tl.modSize + tr.modSize + bl.modSize) / 3.0;
        if (mod < 1.0) return null;
        double dTop = dist(tl, tr), dLeft = dist(tl, bl);
        int estDim = (int) Math.round(((dTop + dLeft) / 2.0) / mod) + 7;
        int baseVersion = Math.max(1, Math.min(10, Math.round((estDim - 17) / 4.0f)));

        for (int dv : new int[]{0, -1, 1}) {
            int version = baseVersion + dv;
            if (version < 1 || version > 10) continue;
            int dim = 17 + 4 * version;
            double brX = tr.x + bl.x - tl.x;
            double brY = tr.y + bl.y - tl.y;

            // Sample using affine mapping from (3.5, 3.5), (dim-3.5, 3.5), (3.5, dim-3.5)
            double span = dim - 7.0;
            double ux = (tr.x - tl.x) / span;
            double uy = (tr.y - tl.y) / span;
            double vx = (bl.x - tl.x) / span;
            double vy = (bl.y - tl.y) / span;
            double ox = tl.x - 3.5 * ux - 3.5 * vx;
            double oy = tl.y - 3.5 * uy - 3.5 * vy;

            boolean[] matrix = new boolean[dim * dim];
            for (int my = 0; my < dim; my++) {
                for (int mx = 0; mx < dim; mx++) {
                    int sx = (int) Math.round(ox + (mx + 0.5) * ux + (my + 0.5) * vx);
                    int sy = (int) Math.round(oy + (mx + 0.5) * uy + (my + 0.5) * vy);
                    if (sx >= 0 && sx < w && sy >= 0 && sy < h) {
                        matrix[my * dim + mx] = bits[sy * w + sx];
                    }
                }
            }
            String decoded = extractAndDecode(matrix, dim, version);
            if (decoded != null) return decoded;
            // Also try slight perspective correction if alignment pattern is found
            if (version >= 2) {
                double predAx = ox + (dim - 6.5) * ux + (dim - 6.5) * vx;
                double predAy = oy + (dim - 6.5) * uy + (dim - 6.5) * vy;
                double[] aligned = findAlignment(bits, w, h, predAx, predAy, mod);
                if (aligned != null) {
                    boolean[] persp = samplePerspective(bits, w, h, dim, tl.x, tl.y, tr.x, tr.y, bl.x, bl.y, aligned[0], aligned[1]);
                    if (persp != null) {
                        decoded = extractAndDecode(persp, dim, version);
                        if (decoded != null) return decoded;
                    }
                }
            }
            letUnused(brX, brY);
        }
        return null;
    }

    private static void letUnused(double a, double b) {}

    private static double[] findAlignment(boolean[] bits, int w, int h, double px, double py, double mod) {
        int rad = (int) Math.ceil(mod * 4.0);
        int x0 = Math.max(1, (int) px - rad), x1 = Math.min(w - 2, (int) px + rad);
        int y0 = Math.max(1, (int) py - rad), y1 = Math.min(h - 2, (int) py + rad);
        double bestDist = Double.MAX_VALUE;
        double[] best = null;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                if (!bits[y * w + x]) continue;
                int m = Math.max(1, (int) Math.round(mod));
                if (x - 2*m < 0 || x + 2*m >= w || y - 2*m < 0 || y + 2*m >= h) continue;
                if (!bits[y * w + (x - m)] && !bits[y * w + (x + m)]
                    && !bits[(y - m) * w + x] && !bits[(y + m) * w + x]
                    && bits[y * w + (x - 2*m)] && bits[y * w + (x + 2*m)]
                    && bits[(y - 2*m) * w + x] && bits[(y + 2*m) * w + x]) {
                    double d = Math.hypot(x - px, y - py);
                    if (d < bestDist) {
                        bestDist = d;
                        best = new double[]{x, y};
                    }
                }
            }
        }
        return best;
    }

    private static boolean[] samplePerspective(
            boolean[] bits, int w, int h, int dim,
            double x0, double y0, double x1, double y1,
            double x2, double y2, double x3, double y3) {
        // Solve 8x8 homography from (3.5,3.5), (dim-3.5,3.5), (3.5,dim-3.5), (dim-6.5,dim-6.5)
        double[][] src = {
            {3.5, 3.5}, {dim - 3.5, 3.5}, {3.5, dim - 3.5}, {dim - 6.5, dim - 6.5}
        };
        double[][] dst = {
            {x0, y0}, {x1, y1}, {x2, y2}, {x3, y3}
        };
        double[] H = solveHomography(src, dst);
        if (H == null) return null;
        boolean[] matrix = new boolean[dim * dim];
        for (int my = 0; my < dim; my++) {
            for (int mx = 0; mx < dim; mx++) {
                double u = mx + 0.5, v = my + 0.5;
                double denom = H[6] * u + H[7] * v + 1.0;
                if (Math.abs(denom) < 1e-9) continue;
                int sx = (int) Math.round((H[0] * u + H[1] * v + H[2]) / denom);
                int sy = (int) Math.round((H[3] * u + H[4] * v + H[5]) / denom);
                if (sx >= 0 && sx < w && sy >= 0 && sy < h) {
                    matrix[my * dim + mx] = bits[sy * w + sx];
                }
            }
        }
        return matrix;
    }

    private static double[] solveHomography(double[][] s, double[][] d) {
        double[][] a = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double u = s[i][0], v = s[i][1], x = d[i][0], y = d[i][1];
            a[2*i]   = new double[]{u, v, 1, 0, 0, 0, -x*u, -x*v, x};
            a[2*i+1] = new double[]{0, 0, 0, u, v, 1, -y*u, -y*v, y};
        }
        for (int col = 0; col < 8; col++) {
            int piv = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(a[r][col]) > Math.abs(a[piv][col])) piv = r;
            }
            if (Math.abs(a[piv][col]) < 1e-12) return null;
            double[] tmp = a[col]; a[col] = a[piv]; a[piv] = tmp;
            double div = a[col][col];
            for (int j = col; j <= 8; j++) a[col][j] /= div;
            for (int r = 0; r < 8; r++) {
                if (r == col) continue;
                double f = a[r][col];
                for (int j = col; j <= 8; j++) a[r][j] -= f * a[col][j];
            }
        }
        double[] h = new double[8];
        for (int i = 0; i < 8; i++) h[i] = a[i][8];
        return h;
    }

    private static int readFormat(boolean[] m, int dim) {
        int f1 = 0;
        for (int i = 0; i <= 5; i++) f1 |= (m[i * dim + 8] ? 1 : 0) << i;
        f1 |= (m[7 * dim + 8] ? 1 : 0) << 6;
        f1 |= (m[8 * dim + 8] ? 1 : 0) << 7;
        f1 |= (m[8 * dim + 7] ? 1 : 0) << 8;
        for (int i = 9; i < 15; i++) f1 |= (m[8 * dim + (14 - i)] ? 1 : 0) << i;

        int f2 = 0;
        for (int i = 0; i < 8; i++) f2 |= (m[8 * dim + (dim - 1 - i)] ? 1 : 0) << i;
        for (int i = 8; i < 15; i++) f2 |= (m[(dim - 15 + i) * dim + 8] ? 1 : 0) << i;

        int bestIdx = -1, bestDist = 4;
        for (int idx = 0; idx < FORMAT_VALID.length; idx++) {
            int d1 = Integer.bitCount(f1 ^ FORMAT_VALID[idx]);
            int d2 = Integer.bitCount(f2 ^ FORMAT_VALID[idx]);
            int d = Math.min(d1, d2);
            if (d < bestDist) {
                bestDist = d;
                bestIdx = idx;
            }
        }
        return bestIdx;
    }

    private static boolean[] buildFunctionMask(int dim, int version) {
        boolean[] fn = new boolean[dim * dim];
        // Timing
        for (int i = 0; i < dim; i++) {
            fn[6 * dim + i] = true;
            fn[i * dim + 6] = true;
        }
        // Finders + separators + format areas
        for (int y = 0; y <= 8; y++) for (int x = 0; x <= 8; x++) fn[y * dim + x] = true;
        for (int y = 0; y <= 8; y++) for (int x = dim - 8; x < dim; x++) fn[y * dim + x] = true;
        for (int y = dim - 8; y < dim; y++) for (int x = 0; x <= 8; x++) fn[y * dim + x] = true;
        // Alignment patterns
        int[] align = ALIGN[version];
        for (int i = 0; i < align.length; i++) {
            for (int j = 0; j < align.length; j++) {
                if ((i == 0 && j == 0) || (i == 0 && j == align.length - 1) || (i == align.length - 1 && j == 0)) continue;
                int cx = align[j], cy = align[i];
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        fn[(cy + dy) * dim + (cx + dx)] = true;
                    }
                }
            }
        }
        // Version info (V7+)
        if (version >= 7) {
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 3; j++) {
                    fn[i * dim + (dim - 11 + j)] = true;
                    fn[(dim - 11 + j) * dim + i] = true;
                }
            }
        }
        return fn;
    }

    private static boolean maskBit(int mask, int x, int y) {
        switch (mask) {
            case 0: return (x + y) % 2 == 0;
            case 1: return y % 2 == 0;
            case 2: return x % 3 == 0;
            case 3: return (x + y) % 3 == 0;
            case 4: return ((y / 2) + (x / 3)) % 2 == 0;
            case 5: return ((x * y) % 2) + ((x * y) % 3) == 0;
            case 6: return (((x * y) % 2) + ((x * y) % 3)) % 2 == 0;
            case 7: return (((x + y) % 2) + ((x * y) % 3)) % 2 == 0;
            default: return false;
        }
    }

    private static String extractAndDecode(boolean[] matrix, int dim, int version) {
        int fmt = readFormat(matrix, dim);
        if (fmt < 0) return null;
        int ecIdx = (fmt >> 3) & 3;
        int mask = fmt & 7;
        int[] spec = RS_SPEC[version][ecIdx];
        int eccLen = spec[0], g1Blocks = spec[1], g1Data = spec[2], g2Blocks = spec[3], g2Data = spec[4];
        int totalBlocks = g1Blocks + g2Blocks;
        int totalCodewords = g1Blocks * (g1Data + eccLen) + g2Blocks * (g2Data + eccLen);

        boolean[] fn = buildFunctionMask(dim, version);
        byte[] raw = new byte[totalCodewords];
        int bitIdx = 0;
        int right = dim - 1;
        while (right >= 1) {
            if (right == 6) right--;
            boolean upward = ((right + 1) & 2) == 0;
            for (int step = 0; step < dim; step++) {
                int y = upward ? (dim - 1 - step) : step;
                for (int dx = 0; dx < 2; dx++) {
                    int x = right - dx;
                    if (!fn[y * dim + x]) {
                        if (bitIdx < totalCodewords * 8) {
                            boolean bit = matrix[y * dim + x] ^ maskBit(mask, x, y);
                            if (bit) raw[bitIdx >> 3] |= (byte) (1 << (7 - (bitIdx & 7)));
                            bitIdx++;
                        }
                    }
                }
            }
            right -= 2;
        }

        // De-interleave blocks
        int[][] blocks = new int[totalBlocks][];
        int[] dataLens = new int[totalBlocks];
        for (int b = 0; b < totalBlocks; b++) {
            dataLens[b] = (b < g1Blocks) ? g1Data : g2Data;
            blocks[b] = new int[dataLens[b] + eccLen];
        }
        int pos = 0;
        int maxData = Math.max(g1Data, g2Data);
        for (int i = 0; i < maxData; i++) {
            for (int b = 0; b < totalBlocks; b++) {
                if (i < dataLens[b]) blocks[b][i] = raw[pos++] & 0xFF;
            }
        }
        for (int i = 0; i < eccLen; i++) {
            for (int b = 0; b < totalBlocks; b++) {
                blocks[b][dataLens[b] + i] = raw[pos++] & 0xFF;
            }
        }

        // Reed-Solomon error correction per block
        int totalDataBytes = g1Blocks * g1Data + g2Blocks * g2Data;
        byte[] data = new byte[totalDataBytes];
        int outPos = 0;
        for (int b = 0; b < totalBlocks; b++) {
            if (!rsCorrect(blocks[b], eccLen)) return null;
            for (int i = 0; i < dataLens[b]; i++) {
                data[outPos++] = (byte) blocks[b][i];
            }
        }

        return decodePayload(data, version);
    }

    /** Reed-Solomon decoder over GF(256) with generator 0x11D (Berlekamp-Massey + Chien + Forney). */
    private static boolean rsCorrect(int[] cw, int eccLen) {
        int n = cw.length;
        int[] syn = new int[eccLen];
        boolean hasError = false;
        for (int i = 0; i < eccLen; i++) {
            int eval = 0;
            int root = GF_EXP[i];
            for (int v : cw) {
                eval = gfMul(eval, root) ^ v;
            }
            syn[i] = eval;
            if (eval != 0) hasError = true;
        }
        if (!hasError) return true;

        int[] C = new int[eccLen + 1];
        int[] B = new int[eccLen + 1];
        C[0] = 1; B[0] = 1;
        int L = 0, m = 1, b = 1;
        for (int k = 0; k < eccLen; k++) {
            int d = syn[k];
            for (int i = 1; i <= L; i++) d ^= gfMul(C[i], syn[k - i]);
            if (d == 0) {
                m++;
            } else {
                int[] T = Arrays.copyOf(C, C.length);
                int coef = gfMul(d, gfInv(b));
                for (int i = 0; i + m <= eccLen; i++) {
                    C[i + m] ^= gfMul(coef, B[i]);
                }
                if (2 * L <= k) {
                    L = k + 1 - L;
                    B = T;
                    b = d;
                    m = 1;
                } else {
                    m++;
                }
            }
        }
        if (L > eccLen / 2) return false;

        // Chien search
        List<Integer> errPos = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int xInv = GF_EXP[(255 - i) % 255];
            int eval = C[0];
            int xPow = xInv;
            for (int j = 1; j <= L; j++) {
                eval ^= gfMul(C[j], xPow);
                xPow = gfMul(xPow, xInv);
            }
            if (eval == 0) errPos.add(i);
        }
        if (errPos.size() != L) return false;

        // Omega = (S * C) mod x^eccLen
        int[] omega = new int[eccLen];
        for (int i = 0; i < eccLen; i++) {
            int v = 0;
            for (int j = 0; j <= Math.min(i, L); j++) {
                v ^= gfMul(syn[i - j], C[j]);
            }
            omega[i] = v;
        }

        // Forney algorithm
        for (int pos : errPos) {
            int xInv = GF_EXP[(255 - pos) % 255];
            int num = 0;
            int xPow = 1;
            for (int j = 0; j < eccLen; j++) {
                num ^= gfMul(omega[j], xPow);
                xPow = gfMul(xPow, xInv);
            }
            int den = 0;
            xPow = 1;
            for (int j = 1; j <= L; j += 2) {
                den ^= gfMul(C[j], xPow);
                xPow = gfMul(xPow, gfMul(xInv, xInv));
            }
            if (den == 0) return false;
            int errVal = gfMul(GF_EXP[pos], gfMul(num, gfInv(den)));
            cw[n - 1 - pos] ^= errVal;
        }

        // Re-verify syndromes are zero
        for (int i = 0; i < eccLen; i++) {
            int eval = 0, root = GF_EXP[i];
            for (int v : cw) eval = gfMul(eval, root) ^ v;
            if (eval != 0) return false;
        }
        return true;
    }

    private static final class BitReader {
        private final byte[] data;
        private int bitPos = 0;
        BitReader(byte[] data) { this.data = data; }
        int remaining() { return data.length * 8 - bitPos; }
        int read(int n) {
            if (n > remaining()) return -1;
            int v = 0;
            for (int i = 0; i < n; i++) {
                int b = (data[bitPos >> 3] >> (7 - (bitPos & 7))) & 1;
                v = (v << 1) | b;
                bitPos++;
            }
            return v;
        }
    }

    private static final String ALNUM = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";

    private static String decodePayload(byte[] data, int version) {
        BitReader r = new BitReader(data);
        StringBuilder sb = new StringBuilder();
        while (r.remaining() >= 4) {
            int mode = r.read(4);
            if (mode == 0) break; // Terminator
            if (mode == 0b0100) { // Byte mode
                int countBits = version <= 9 ? 8 : 16;
                int len = r.read(countBits);
                if (len < 0 || r.remaining() < len * 8) return null;
                byte[] bytes = new byte[len];
                for (int i = 0; i < len; i++) bytes[i] = (byte) r.read(8);
                sb.append(new String(bytes, StandardCharsets.UTF_8));
            } else if (mode == 0b0010) { // Alphanumeric
                int countBits = version <= 9 ? 9 : 11;
                int len = r.read(countBits);
                if (len < 0) return null;
                int i = 0;
                while (i + 1 < len) {
                    int v = r.read(11);
                    if (v < 0 || v >= 45 * 45) return null;
                    sb.append(ALNUM.charAt(v / 45)).append(ALNUM.charAt(v % 45));
                    i += 2;
                }
                if (i < len) {
                    int v = r.read(6);
                    if (v < 0 || v >= 45) return null;
                    sb.append(ALNUM.charAt(v));
                }
            } else if (mode == 0b0001) { // Numeric
                int countBits = version <= 9 ? 10 : 12;
                int len = r.read(countBits);
                if (len < 0) return null;
                int i = 0;
                while (i + 2 < len) {
                    int v = r.read(10);
                    if (v < 0 || v > 999) return null;
                    sb.append(String.format("%03d", v));
                    i += 3;
                }
                if (len - i == 2) {
                    int v = r.read(7);
                    if (v < 0 || v > 99) return null;
                    sb.append(String.format("%02d", v));
                } else if (len - i == 1) {
                    int v = r.read(4);
                    if (v < 0 || v > 9) return null;
                    sb.append(v);
                }
            } else {
                return null;
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }
}
