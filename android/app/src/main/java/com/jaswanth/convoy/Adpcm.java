package com.jaswanth.convoy;

/**
 * IMA ADPCM codec (4 bits per sample, 4:1 compression of 16-bit PCM).
 * 16 kHz mono voice becomes ~64 kbps, fine on mobile data.
 *
 * Frame layout: [predictor lo][predictor hi][step index][0] + packed nibbles (low nibble first).
 * Every frame carries its own decoder state, so a lost packet never corrupts the next one.
 */
public final class Adpcm {
    private static final int[] INDEX_TABLE = {-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8};
    private static final int[] STEP_TABLE = {
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
            19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
            50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
            130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
            337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
            5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    };

    /** Encoder keeps its step index between frames so quality doesn't re-adapt each frame. */
    public static final class Encoder {
        private int index = 0;

        public byte[] encode(short[] pcm, int count) {
            byte[] out = new byte[4 + (count + 1) / 2];
            int pred = pcm[0];
            int idx = index;
            out[0] = (byte) (pred & 0xff);
            out[1] = (byte) ((pred >> 8) & 0xff);
            out[2] = (byte) idx;
            out[3] = 0;
            for (int i = 0; i < count; i++) {
                int step = STEP_TABLE[idx];
                int diff = pcm[i] - pred;
                int code = 0;
                if (diff < 0) {
                    code = 8;
                    diff = -diff;
                }
                int vpdiff = step >> 3;
                if (diff >= step) {
                    code |= 4;
                    diff -= step;
                    vpdiff += step;
                }
                step >>= 1;
                if (diff >= step) {
                    code |= 2;
                    diff -= step;
                    vpdiff += step;
                }
                step >>= 1;
                if (diff >= step) {
                    code |= 1;
                    vpdiff += step;
                }
                pred += (code & 8) != 0 ? -vpdiff : vpdiff;
                if (pred > 32767) pred = 32767;
                else if (pred < -32768) pred = -32768;
                idx += INDEX_TABLE[code];
                if (idx < 0) idx = 0;
                else if (idx > 88) idx = 88;
                int b = 4 + (i >> 1);
                if ((i & 1) == 0) out[b] = (byte) code;
                else out[b] = (byte) (out[b] | (code << 4));
            }
            index = idx;
            return out;
        }
    }

    /** Decodes one frame. Returns null if the frame is malformed. */
    public static short[] decode(byte[] in) {
        if (in == null || in.length < 5) return null;
        int pred = (short) ((in[0] & 0xff) | ((in[1] & 0xff) << 8));
        int idx = in[2] & 0xff;
        if (idx > 88) return null;
        int count = (in.length - 4) * 2;
        short[] out = new short[count];
        for (int i = 0; i < count; i++) {
            int b = in[4 + (i >> 1)] & 0xff;
            int code = (i & 1) == 0 ? (b & 0x0f) : (b >> 4);
            int step = STEP_TABLE[idx];
            int vpdiff = step >> 3;
            if ((code & 4) != 0) vpdiff += step;
            if ((code & 2) != 0) vpdiff += step >> 1;
            if ((code & 1) != 0) vpdiff += step >> 2;
            pred += (code & 8) != 0 ? -vpdiff : vpdiff;
            if (pred > 32767) pred = 32767;
            else if (pred < -32768) pred = -32768;
            idx += INDEX_TABLE[code];
            if (idx < 0) idx = 0;
            else if (idx > 88) idx = 88;
            out[i] = (short) pred;
        }
        return out;
    }

    private Adpcm() {
    }
}
