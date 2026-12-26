package app.ssmcp.relay;

import java.nio.charset.StandardCharsets;

/** Verifies pure-Java QR decoding on real authorization URLs, grayscale camera frames, and RS error correction. */
public final class QrDecoderTest {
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
        return (a == 0 || b == 0) ? 0 : GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    // Minimal reference V4-L (33x33, 80 data + 20 ecc) QR encoder for test vector generation
    private static boolean[] encodeV4L(String text) {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        int dim = 33, dataCap = 80, eccLen = 20;
        byte[] data = new byte[dataCap];
        int bitPos = 0;
        bitPos = putBits(data, bitPos, 0b0100, 4);
        bitPos = putBits(data, bitPos, payload.length, 8);
        for (byte b : payload) bitPos = putBits(data, bitPos, b & 0xFF, 8);
        int term = Math.min(4, dataCap * 8 - bitPos);
        bitPos = putBits(data, bitPos, 0, term);
        while ((bitPos & 7) != 0) bitPos = putBits(data, bitPos, 0, 1);
        int bytePos = bitPos / 8;
        int[] pad = {0xEC, 0x11};
        for (int i = 0; bytePos < dataCap; i++, bytePos++) data[bytePos] = (byte) pad[i & 1];

        // RS generator
        int[] gen = {1};
        int root = 1;
        for (int i = 0; i < eccLen; i++) {
            int[] next = new int[gen.length + 1];
            for (int j = 0; j < gen.length; j++) {
                next[j] ^= gen[j];
                next[j + 1] ^= gfMul(gen[j], root);
            }
            gen = next;
            root = gfMul(root, 2);
        }
        int[] rem = new int[eccLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, eccLen - 1);
            rem[eccLen - 1] = 0;
            for (int i = 0; i < eccLen; i++) rem[i] ^= gfMul(gen[i + 1], factor);
        }
        byte[] all = new byte[dataCap + eccLen];
        System.arraycopy(data, 0, all, 0, dataCap);
        for (int i = 0; i < eccLen; i++) all[dataCap + i] = (byte) rem[i];

        boolean[] m = new boolean[dim * dim];
        boolean[] fn = new boolean[dim * dim];
        for (int i = 0; i < dim; i++) { setFn(m, fn, dim, 6, i, i % 2 == 0); setFn(m, fn, dim, i, 6, i % 2 == 0); }
        drawFinder(m, fn, dim, 3, 3);
        drawFinder(m, fn, dim, dim - 4, 3);
        drawFinder(m, fn, dim, 3, dim - 4);
        for (int dy = -2; dy <= 2; dy++)
            for (int dx = -2; dx <= 2; dx++)
                setFn(m, fn, dim, 26 + dx, 26 + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
        for (int i = 0; i <= 8; i++) if (i != 6) { setFn(m, fn, dim, 8, i, false); setFn(m, fn, dim, i, 8, false); }
        for (int i = 0; i < 8; i++) setFn(m, fn, dim, dim - 1 - i, 8, false);
        for (int i = 0; i < 7; i++) setFn(m, fn, dim, 8, dim - 1 - i, false);
        setFn(m, fn, dim, 8, dim - 8, true);

        int bIdx = 0;
        for (int right = dim - 1; right >= 1; right -= 2) {
            if (right == 6) right--;
            boolean up = ((right + 1) & 2) == 0;
            for (int step = 0; step < dim; step++) {
                int y = up ? (dim - 1 - step) : step;
                for (int dx = 0; dx < 2; dx++) {
                    int x = right - dx;
                    if (!fn[y * dim + x]) {
                        boolean dark = bIdx < all.length * 8 && ((all[bIdx >> 3] >> (7 - (bIdx & 7))) & 1) != 0;
                        m[y * dim + x] = dark ^ ((x + y) % 2 == 0); // mask 0
                        bIdx++;
                    }
                }
            }
        }
        // Format bits for EC=L (01), mask=0 -> 0x77C4
        int fmt = 0x77C4;
        for (int i = 0; i <= 5; i++) m[i * dim + 8] = ((fmt >> i) & 1) != 0;
        m[7 * dim + 8] = ((fmt >> 6) & 1) != 0;
        m[8 * dim + 8] = ((fmt >> 7) & 1) != 0;
        m[8 * dim + 7] = ((fmt >> 8) & 1) != 0;
        for (int i = 9; i < 15; i++) m[8 * dim + (14 - i)] = ((fmt >> i) & 1) != 0;
        for (int i = 0; i < 8; i++) m[8 * dim + (dim - 1 - i)] = ((fmt >> i) & 1) != 0;
        for (int i = 8; i < 15; i++) m[(dim - 15 + i) * dim + 8] = ((fmt >> i) & 1) != 0;
        m[(dim - 8) * dim + 8] = true;
        return m;
    }

    private static int putBits(byte[] out, int bitPos, int val, int n) {
        for (int i = n - 1; i >= 0; i--) {
            if (((val >> i) & 1) != 0) out[bitPos >> 3] |= (byte) (1 << (7 - (bitPos & 7)));
            bitPos++;
        }
        return bitPos;
    }

    private static void setFn(boolean[] m, boolean[] fn, int dim, int x, int y, boolean dark) {
        m[y * dim + x] = dark; fn[y * dim + x] = true;
    }

    private static void drawFinder(boolean[] m, boolean[] fn, int dim, int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x >= 0 && y >= 0 && x < dim && y < dim) {
                    int dist = Math.max(Math.abs(dx), Math.abs(dy));
                    setFn(m, fn, dim, x, y, dist != 2 && dist != 4);
                }
            }
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        String[] urls = {
            "https://ssmcp.lmm.best/oauth/device?user_code=ABCD-EFGH",
            "https://relay.example.org/oauth/verify?user_code=WXYZ-2345"
        };
        for (String url : urls) {
            boolean[] mat = encodeV4L(url);
            // 1. Direct matrix decode
            String direct = QrDecoder.decodeMatrix(mat, 33);
            check(url.equals(direct), "Matrix decode mismatch: " + direct);

            // 2. Reed-Solomon error correction (corrupt 3 data bits)
            boolean[] noisy = mat.clone();
            noisy[20 * 33 + 20] = !noisy[20 * 33 + 20];
            noisy[22 * 33 + 22] = !noisy[22 * 33 + 22];
            noisy[24 * 33 + 24] = !noisy[24 * 33 + 24];
            String corrected = QrDecoder.decodeMatrix(noisy, 33);
            check(url.equals(corrected), "RS correction mismatch: " + corrected);

            // 3. Grayscale camera frame decode with stride padding & quiet zone
            int scale = 8, margin = 32;
            int w = 33 * scale + margin * 2;
            int h = 33 * scale + margin * 2;
            int stride = w + 16;
            byte[] yPlane = new byte[stride * h];
            java.util.Arrays.fill(yPlane, (byte) 235);
            for (int my = 0; my < 33; my++) {
                for (int mx = 0; mx < 33; mx++) {
                    if (mat[my * 33 + mx]) {
                        for (int dy = 0; dy < scale; dy++) {
                            int row = (margin + my * scale + dy) * stride;
                            for (int dx = 0; dx < scale; dx++) {
                                yPlane[row + margin + mx * scale + dx] = (byte) 24;
                            }
                        }
                    }
                }
            }
            String frameDecoded = QrDecoder.decode(yPlane, w, h, stride);
            check(url.equals(frameDecoded), "Grayscale camera frame decode mismatch: " + frameDecoded);

            // 4. DeviceApproval integration
            DeviceApproval approval = DeviceApproval.parse(frameDecoded, "https://ssmcp.lmm.best/oauth/device");
            check(url.equals(approval.url), "DeviceApproval url mismatch: " + approval.url);
        }
    }
}
