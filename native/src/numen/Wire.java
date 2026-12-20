package numen;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Framing (docs/protocol.md, "Framing"): u32 big-endian length, then the body. A session body is
 * u64 counter || JSON || 32-byte tag, with tag = HMAC(S, dir || counter || JSON).
 */
final class Wire {
    static final int MAX_BODY = 64 * 1024;
    static final byte DIR_CAR = 0x01, DIR_PHONE = 0x02;
    static final int TAG = 32;

    private Wire() {}

    static byte[] read(InputStream in) throws IOException {
        byte[] head = readFully(in, 4);
        int n = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16) | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
        if (n < 0 || n > MAX_BODY) throw new IOException("frame length " + n);
        return readFully(in, n);
    }

    static void write(OutputStream out, byte[] body) throws IOException {
        if (body.length > MAX_BODY) throw new IOException("frame too big");
        byte[] head = {
                (byte) (body.length >>> 24), (byte) (body.length >>> 16), (byte) (body.length >>> 8), (byte) body.length};
        out.write(head);
        out.write(body);
        out.flush();
    }

    static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        while (got < n) {
            int r = in.read(b, got, n - got);
            if (r < 0) throw new IOException("closed");
            got += r;
        }
        return b;
    }

    /** the session's keys and counters for one connection; sends with sendDir, accepts only recvDir */
    static final class Session {
        private final byte[] key;
        private final byte sendDir, recvDir;
        private long sent, received;

        Session(byte[] key, byte sendDir, byte recvDir) {
            this.key = key;
            this.sendDir = sendDir;
            this.recvDir = recvDir;
        }

        /** the body of the next frame carrying json */
        byte[] seal(String json) {
            byte[] j = Crypto.bytes(json);
            byte[] counter = counter(++sent);
            byte[] tag = Crypto.frameTag(key, sendDir, counter, j);
            return Crypto.concat(counter, j, tag);
        }

        /** the JSON of a received frame body; a bad tag or a counter not above the last one is an IOException */
        String open(byte[] body) throws IOException {
            if (body.length < 8 + TAG) throw new IOException("short session frame");
            byte[] counter = new byte[8];
            System.arraycopy(body, 0, counter, 0, 8);
            byte[] j = new byte[body.length - 8 - TAG];
            System.arraycopy(body, 8, j, 0, j.length);
            byte[] tag = new byte[TAG];
            System.arraycopy(body, body.length - TAG, tag, 0, TAG);
            if (!Crypto.same(Crypto.frameTag(key, recvDir, counter, j), tag)) throw new IOException("bad tag");
            long c = 0;
            for (int i = 0; i < 8; i++) c = (c << 8) | (counter[i] & 0xff);
            if (c <= received) throw new IOException("counter");
            received = c;
            return new String(j, "UTF-8");
        }

        private static byte[] counter(long c) {
            byte[] b = new byte[8];
            for (int i = 7; i >= 0; i--) {
                b[i] = (byte) c;
                c >>>= 8;
            }
            return b;
        }
    }
}
