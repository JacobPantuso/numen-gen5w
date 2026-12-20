package numen;

import java.io.UnsupportedEncodingException;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The protocol's keys and MACs (docs/protocol.md, "Keys" and "Handshake"). All keys 32 bytes. */
final class Crypto {
    private static final SecureRandom RNG = new SecureRandom();

    private Crypto() {}

    static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    static byte[] bytes(String s) {
        try {
            return s.getBytes("UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);   // UTF-8 is always there
        }
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int at = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, at, p.length);
            at += p.length;
        }
        return out;
    }

    /** HMAC-SHA256 over the concatenation of parts */
    static byte[] hmac(byte[] key, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) mac.update(p);
            return mac.doFinal();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** HKDF-SHA256 (RFC 5869): extract with salt, expand with info */
    static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) {
        byte[] prk = hmac(salt.length == 0 ? new byte[32] : salt, ikm);
        byte[] out = new byte[len];
        byte[] t = new byte[0];
        int pos = 0;
        for (int i = 1; pos < len; i++) {
            t = hmac(prk, t, info, new byte[]{(byte) i});
            int n = Math.min(t.length, len - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    /** S = HKDF(K, nc || np, "numen-session-v1") */
    static byte[] sessionKey(byte[] k, byte[] nc, byte[] np) {
        return hkdf(k, concat(nc, np), bytes("numen-session-v1"), 32);
    }

    /** L = HKDF(s, nc || np, "numen-link-v1 " || carId || phoneId), raw ids */
    static byte[] linkKey(byte[] s, byte[] nc, byte[] np, byte[] carId, byte[] phoneId) {
        return hkdf(s, concat(nc, np), concat(bytes("numen-link-v1 "), carId, phoneId), 32);
    }

    /** the phone's auth MAC: HMAC(K, "numen-auth-p" || nc || np) */
    static byte[] phoneAuthMac(byte[] k, byte[] nc, byte[] np) {
        return hmac(k, bytes("numen-auth-p"), nc, np);
    }

    /** the head unit's auth_ok MAC: HMAC(K, "numen-auth-c" || nc || np) */
    static byte[] carAuthMac(byte[] k, byte[] nc, byte[] np) {
        return hmac(k, bytes("numen-auth-c"), nc, np);
    }

    /** a session frame's tag: HMAC(S, dir || counter || json) */
    static byte[] frameTag(byte[] s, byte dir, byte[] counter, byte[] json) {
        return hmac(s, new byte[]{dir}, counter, json);
    }

    /** constant-time equality for MACs: the time depends on the length only, never on where the bytes differ */
    static boolean same(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return false;
        int diff = 0;
        for (int i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
        return diff == 0;
    }
}
