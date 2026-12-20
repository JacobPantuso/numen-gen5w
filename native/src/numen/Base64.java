package numen;

/** Base64 (RFC 4648): standard with padding, and the URL-safe form without padding. Decoding takes both alphabets. */
final class Base64 {
    private static final String STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    private static final String URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

    private Base64() {}

    static String encode(byte[] b) {
        return enc(b, STD, true);
    }

    static String urlEncode(byte[] b) {
        return enc(b, URL, false);
    }

    private static String enc(byte[] b, String alpha, boolean pad) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        for (; i + 2 < b.length; i += 3) {
            int v = ((b[i] & 0xff) << 16) | ((b[i + 1] & 0xff) << 8) | (b[i + 2] & 0xff);
            sb.append(alpha.charAt(v >>> 18 & 63)).append(alpha.charAt(v >>> 12 & 63))
                    .append(alpha.charAt(v >>> 6 & 63)).append(alpha.charAt(v & 63));
        }
        int rest = b.length - i;
        if (rest == 1) {
            int v = (b[i] & 0xff) << 16;
            sb.append(alpha.charAt(v >>> 18 & 63)).append(alpha.charAt(v >>> 12 & 63));
            if (pad) sb.append("==");
        } else if (rest == 2) {
            int v = ((b[i] & 0xff) << 16) | ((b[i + 1] & 0xff) << 8);
            sb.append(alpha.charAt(v >>> 18 & 63)).append(alpha.charAt(v >>> 12 & 63))
                    .append(alpha.charAt(v >>> 6 & 63));
            if (pad) sb.append('=');
        }
        return sb.toString();
    }

    /** @throws IllegalArgumentException on a character outside both alphabets or a length no encoder produces */
    static byte[] decode(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '=') end--;
        if (end % 4 == 1) throw new IllegalArgumentException("base64 length");
        byte[] out = new byte[end * 6 / 8];
        int bits = 0, acc = 0, n = 0;
        for (int i = 0; i < end; i++) {
            acc = (acc << 6) | value(s.charAt(i));
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[n++] = (byte) (acc >>> bits);
                acc &= (1 << bits) - 1;
            }
        }
        byte[] r = new byte[n];
        System.arraycopy(out, 0, r, 0, n);
        return r;
    }

    private static int value(char c) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == '+' || c == '-') return 62;
        if (c == '/' || c == '_') return 63;
        throw new IllegalArgumentException("base64 character");
    }
}
