package ru.rtcmux.app.core;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class Crypto {
    private static final int[] B3_IV = {
        0x6A09E667, 0xBB67AE85, 0x3C6EF372, 0xA54FF53A,
        0x510E527F, 0x9B05688C, 0x1F83D9AB, 0x5BE0CD19
    };
    private static final int[] MSG_PERM = {2, 6, 3, 10, 7, 0, 4, 13, 1, 11, 12, 5, 9, 14, 15, 8};
    private static final int FLAG_CHUNK_START = 1;
    private static final int FLAG_CHUNK_END = 2;
    private static final int FLAG_ROOT = 8;
    private static final int FLAG_DERIVE_KEY_CONTEXT = 32;
    private static final int FLAG_DERIVE_KEY_MATERIAL = 64;

    private final SecretKeySpec sendKey;
    private final SecretKeySpec recvKey;
    private final byte[] sendSalt = new byte[4];
    private final AtomicLong sendCounter = new AtomicLong(0);

    private static final int REPLAY_WORDS = 256;
    private static final long REPLAY_WINDOW = 16384L;
    private final Object replayLock = new Object();
    private final byte[] recvSalt = new byte[4];
    private final long[] replayBitmap = new long[REPLAY_WORDS];
    private long replayHighest = 0;
    private boolean replayInit = false;

    private final ThreadLocal<Cipher> encCipher = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("ChaCha20-Poly1305");
        } catch (Exception e) {
            throw new RuntimeException("ChaCha20-Poly1305 unavailable", e);
        }
    });

    private final ThreadLocal<Cipher> decCipher = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("ChaCha20-Poly1305");
        } catch (Exception e) {
            throw new RuntimeException("ChaCha20-Poly1305 unavailable", e);
        }
    });

    public Crypto(byte[] psk) {
        if (psk == null || psk.length != 32) {
            throw new IllegalArgumentException("PSK must be 32 bytes");
        }
        byte[] c2s = blake3DeriveKey("rtcmux-v1-client-to-server", psk);
        byte[] s2c = blake3DeriveKey("rtcmux-v1-server-to-client", psk);
        this.sendKey = new SecretKeySpec(c2s, "ChaCha20");
        this.recvKey = new SecretKeySpec(s2c, "ChaCha20");
        new SecureRandom().nextBytes(this.sendSalt);
    }

    public byte[] seal(byte[] plaintext) throws Exception {
        long ctr = sendCounter.incrementAndGet();
        byte[] header = new byte[14];
        header[0] = 'R';
        header[1] = 'M';
        System.arraycopy(sendSalt, 0, header, 2, 4);
        putLongBE(header, 6, ctr);

        byte[] nonce = new byte[12];
        System.arraycopy(header, 2, nonce, 0, 12);

        Cipher c = encCipher.get();
        c.init(Cipher.ENCRYPT_MODE, sendKey, new IvParameterSpec(nonce));
        c.updateAAD(header);
        byte[] ctTag = c.doFinal(plaintext);

        byte[] out = new byte[14 + ctTag.length];
        System.arraycopy(header, 0, out, 0, 14);
        System.arraycopy(ctTag, 0, out, 14, ctTag.length);
        return out;
    }

    public byte[] open(byte[] packet) throws Exception {
        if (packet.length < 30 || packet[0] != 'R' || packet[1] != 'M') {
            throw new IllegalArgumentException("Bad rtcmux header");
        }
        byte[] nonce = Arrays.copyOfRange(packet, 2, 14);
        Cipher c = decCipher.get();
        c.init(Cipher.DECRYPT_MODE, recvKey, new IvParameterSpec(nonce));
        c.updateAAD(packet, 0, 14);
        byte[] pt = c.doFinal(packet, 14, packet.length - 14);

        long counter = getLongBE(packet, 6);
        synchronized (replayLock) {
            if (!acceptReplay(packet, counter)) {
                throw new IllegalArgumentException("Duplicate/replayed packet");
            }
        }
        return pt;
    }

    private boolean acceptReplay(byte[] pkt, long counter) {
        if (counter <= 0) return false;
        boolean sameSalt = replayInit
                && pkt[2] == recvSalt[0] && pkt[3] == recvSalt[1]
                && pkt[4] == recvSalt[2] && pkt[5] == recvSalt[3];
        if (!sameSalt) {
            replayInit = true;
            System.arraycopy(pkt, 2, recvSalt, 0, 4);
            Arrays.fill(replayBitmap, 0L);
            replayBitmap[0] = 1L;
            replayHighest = counter;
            return true;
        }
        if (counter > replayHighest) {
            long shift = counter - replayHighest;
            shiftBitmap(shift);
            replayBitmap[0] |= 1L;
            replayHighest = counter;
            return true;
        }
        long delta = replayHighest - counter;
        if (delta >= REPLAY_WINDOW) return false;
        int word = (int) (delta / 64L);
        long bit = 1L << (delta % 64L);
        if ((replayBitmap[word] & bit) != 0L) return false;
        replayBitmap[word] |= bit;
        return true;
    }

    private void shiftBitmap(long shift) {
        if (shift >= REPLAY_WINDOW) {
            Arrays.fill(replayBitmap, 0L);
            return;
        }
        int ws = (int) (shift / 64L);
        int bs = (int) (shift % 64L);
        long[] next = new long[REPLAY_WORDS];
        for (int i = 0; i < REPLAY_WORDS; i++) {
            if (i + ws < REPLAY_WORDS) next[i + ws] |= (replayBitmap[i] << bs);
            if (bs > 0 && i + ws + 1 < REPLAY_WORDS) next[i + ws + 1] |= (replayBitmap[i] >>> (64 - bs));
        }
        System.arraycopy(next, 0, replayBitmap, 0, REPLAY_WORDS);
    }

    private static long getLongBE(byte[] b, int o) {
        return ((long) (b[o] & 0xFF) << 56)
                | ((long) (b[o + 1] & 0xFF) << 48)
                | ((long) (b[o + 2] & 0xFF) << 40)
                | ((long) (b[o + 3] & 0xFF) << 32)
                | ((long) (b[o + 4] & 0xFF) << 24)
                | ((long) (b[o + 5] & 0xFF) << 16)
                | ((long) (b[o + 6] & 0xFF) << 8)
                | ((long) (b[o + 7] & 0xFF));
    }

    public static byte[] blake3DeriveKey(String context, byte[] keyMaterial) {
        byte[] ctxBytes = context.getBytes(StandardCharsets.UTF_8);
        if (ctxBytes.length > 64 || keyMaterial.length > 64) {
            throw new IllegalArgumentException("BLAKE3 single-block derive_key limit exceeded");
        }
        int[] ctxCv = b3Compress(
                B3_IV,
                ctxBytes,
                0L,
                ctxBytes.length,
                FLAG_CHUNK_START | FLAG_CHUNK_END | FLAG_ROOT | FLAG_DERIVE_KEY_CONTEXT
        );
        int[] outWords = b3Compress(
                ctxCv,
                keyMaterial,
                0L,
                keyMaterial.length,
                FLAG_CHUNK_START | FLAG_CHUNK_END | FLAG_ROOT | FLAG_DERIVE_KEY_MATERIAL
        );
        ByteBuffer bb = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 8; i++) {
            bb.putInt(outWords[i]);
        }
        return bb.array();
    }

    private static int[] b3Compress(int[] cv, byte[] block, long counter, int blockLen, int flags) {
        byte[] padded = new byte[64];
        System.arraycopy(block, 0, padded, 0, block.length);
        int[] m = new int[16];
        ByteBuffer bb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < 16; i++) {
            m[i] = bb.getInt();
        }
        int[] s = {
            cv[0], cv[1], cv[2], cv[3], cv[4], cv[5], cv[6], cv[7],
            B3_IV[0], B3_IV[1], B3_IV[2], B3_IV[3],
            (int) counter, (int) (counter >>> 32), blockLen, flags
        };
        for (int r = 0; r < 7; r++) {
            g(s, 0, 4, 8, 12, m[0], m[1]);
            g(s, 1, 5, 9, 13, m[2], m[3]);
            g(s, 2, 6, 10, 14, m[4], m[5]);
            g(s, 3, 7, 11, 15, m[6], m[7]);
            g(s, 0, 5, 10, 15, m[8], m[9]);
            g(s, 1, 6, 11, 12, m[10], m[11]);
            g(s, 2, 7, 8, 13, m[12], m[13]);
            g(s, 3, 4, 9, 14, m[14], m[15]);
            if (r < 6) {
                int[] next = new int[16];
                for (int i = 0; i < 16; i++) {
                    next[i] = m[MSG_PERM[i]];
                }
                m = next;
            }
        }
        int[] out = new int[8];
        for (int i = 0; i < 8; i++) {
            out[i] = s[i] ^ s[i + 8];
        }
        return out;
    }

    private static void g(int[] s, int a, int b, int c, int d, int mx, int my) {
        s[a] = s[a] + s[b] + mx;
        s[d] = Integer.rotateRight(s[d] ^ s[a], 16);
        s[c] = s[c] + s[d];
        s[b] = Integer.rotateRight(s[b] ^ s[c], 12);
        s[a] = s[a] + s[b] + my;
        s[d] = Integer.rotateRight(s[d] ^ s[a], 8);
        s[c] = s[c] + s[d];
        s[b] = Integer.rotateRight(s[b] ^ s[c], 7);
    }

    private static void putLongBE(byte[] dst, int off, long v) {
        dst[off] = (byte) (v >>> 56);
        dst[off + 1] = (byte) (v >>> 48);
        dst[off + 2] = (byte) (v >>> 40);
        dst[off + 3] = (byte) (v >>> 32);
        dst[off + 4] = (byte) (v >>> 24);
        dst[off + 5] = (byte) (v >>> 16);
        dst[off + 6] = (byte) (v >>> 8);
        dst[off + 7] = (byte) v;
    }
}
