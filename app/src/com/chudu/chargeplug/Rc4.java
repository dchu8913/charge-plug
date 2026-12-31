package com.chudu.chargeplug;

/** Minimal RC4 implementation for the Xiaomi cloud API (skips first 1024 bytes). */
final class Rc4 {
    private Rc4() {}

    static byte[] crypt(byte[] key, byte[] data) {
        int[] s = new int[256];
        for (int i = 0; i < 256; i++) s[i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + s[i] + (key[i % key.length] & 0xff)) & 0xff;
            int t = s[i]; s[i] = s[j]; s[j] = t;
        }
        int a = 0, b = 0;
        // Drop first 1024 keystream bytes, matching the Xiaomi cloud protocol.
        for (int n = 0; n < 1024; n++) {
            a = (a + 1) & 0xff;
            b = (b + s[a]) & 0xff;
            int t = s[a]; s[a] = s[b]; s[b] = t;
        }
        byte[] out = new byte[data.length];
        for (int n = 0; n < data.length; n++) {
            a = (a + 1) & 0xff;
            b = (b + s[a]) & 0xff;
            int t = s[a]; s[a] = s[b]; s[b] = t;
            int k = s[(s[a] + s[b]) & 0xff];
            out[n] = (byte) ((data[n] & 0xff) ^ k);
        }
        return out;
    }
}
