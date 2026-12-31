package numen;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

/** The numen package's tests on the desktop JVM: primitives, framing, the handshake against a fake phone, the session. */
public final class Tests {
    static int fails, checks;
    static volatile long T = 1000000L;   // the fake clock, ms

    static void check(String what, boolean ok) {
        checks++;
        if (!ok) fails++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    public static void main(String[] args) throws Exception {
        File logs = newDir();
        Log.setDir(logs);
        Log.setQuiet(true);
        base64();
        primitives();
        json();
        framing();
        discovery();
        pairingFlow();
        reconnectFlow();
        conditionRules();
        optionalFields();
        unsubscribedStatus();
        chargerLeases();
        silence();
        shutdownFlow();
        pairingOpenStoredPhone();
        pairingExpired();
        repairWhilePairing();
        repairRejectedWhenClosed();
        fullStoreNoPairing();
        pairExpiredStoredNotCounted();
        rateLimit();
        readyFalseReleases();
        whileOff();
        chargerRenewalsLoggedOncePerMinute();
        badHandshakes();
        unknownPhone();
        authLockout();
        pairingRefused();
        store();
        corruptFiles();
        logging();
        control();
        carValues();
        WarmTests.run();
        HmgTests.run();
        controlUids();
        System.out.println(fails == 0 ? "all " + checks + " checks passed" : fails + " of " + checks + " FAILED");
        if (fails != 0) System.exit(1);
    }

    // ---- fakes -----------------------------------------------------------------------------------------------------

    static final class FakeCar implements Car {
        int ready = 1, setting = 2, indicator = 0;
        String gear = "P";

        public int ready() { return ready; }
        public int setting() { return setting; }
        public int indicator() { return indicator; }
        public String gear() { return gear; }
        public int parked() { return gear == null ? -1 : "P".equals(gear) ? 1 : 0; }
        public List<String> caps() { return new ArrayList<String>(); }
        final Map<String, Object> vals = new java.util.LinkedHashMap<String, Object>();
        public Map<String, Object> values() { return new java.util.LinkedHashMap<String, Object>(vals); }
        @SuppressWarnings("unchecked")
        public Map<String, Object> body() { return (Map<String, Object>) vals.get("body"); }
        public List<String> probe() { return new ArrayList<String>(); }
    }

    static final class FakeCond implements Cond {
        final List<String> calls = new ArrayList<String>();
        boolean missing;
        String state = "STATE off - -1";
        String reply = "OK";

        public String request(String id, boolean auto, int km, int min, int leaseSec) throws IOException {
            if (missing) throw new IOException("no socket");
            calls.add("REQ " + id + " " + km + " " + min + " " + leaseSec);
            return reply;
        }

        public String release(String id) throws IOException {
            if (missing) throw new IOException("no socket");
            calls.add("REL " + id);
            return "OK";
        }

        public String state() throws IOException {
            if (missing) throw new IOException("no socket");
            return state;
        }

        public void close() { }
    }

    /** a byte pipe with the write end's close as end of stream */
    static final class Pipe {
        private static final int EOF = -1;
        private final LinkedBlockingQueue<Integer> q = new LinkedBlockingQueue<Integer>();

        /** true when nothing has been written to the pipe (and not read yet) */
        boolean nothingSent() {
            return q.isEmpty();
        }

        static int take(LinkedBlockingQueue<Integer> q) throws IOException {
            try {
                Integer v = q.poll(10, java.util.concurrent.TimeUnit.SECONDS);
                if (v == null) throw new IOException("timeout");
                return v;
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }

        final InputStream in = new InputStream() {
            private boolean eof;

            public int read() throws IOException {
                if (eof) return -1;
                int v = take(q);
                if (v == EOF) {
                    eof = true;
                    return -1;
                }
                return v;
            }

            public int read(byte[] b, int off, int len) throws IOException {
                int first = read();
                if (first < 0) return -1;
                b[off] = (byte) first;
                int n = 1;
                while (n < len && !q.isEmpty() && !eof) {
                    int v = take(q);
                    if (v == EOF) {
                        eof = true;
                        break;
                    }
                    b[off + n++] = (byte) v;
                }
                return n;
            }
        };
        final OutputStream out = new OutputStream() {
            public void write(int b) {
                q.add(b & 0xff);
            }

            public void close() {
                q.add(EOF);
            }
        };
    }

    static File newDir() throws IOException {
        File d = File.createTempFile("numen", "");
        if (!d.delete() || !d.mkdirs()) throw new IOException("temp dir");
        return d;
    }

    static Hub hub(File dir, FakeCar car, FakeCond cond) throws IOException {
        return new Hub(new Store(dir), car, cond, new Hub.Clock() {
            public long now() {
                return T;
            }
        });
    }

    /** runs one connection on its own thread; the result is the exception it ended with, if any */
    static Thread link(final Hub hub, final InputStream in, final OutputStream out, final Throwable[] ended) {
        Thread t = new Thread() {
            public void run() {
                try {
                    new Link(hub).run(in, out, "test", null);
                } catch (Throwable e) {
                    ended[0] = e;
                }
            }
        };
        t.setDaemon(true);
        t.start();
        return t;
    }

    static Map<String, Object> read(InputStream in) throws IOException {
        return Json.object(new String(Wire.read(in), "UTF-8"));
    }

    static void send(OutputStream out, Map<String, Object> m) throws IOException {
        Wire.write(out, Crypto.bytes(Json.write(m)));
    }

    /** the fake clock moves in steps of 5 s, each with a ping, as a phone that is still there would send */
    static void advance(Wire.Session ses, Pipe toPhone, Pipe toHu, long ms) throws Exception {
        for (long done = 0; done < ms; done += 5000) {
            T += Math.min(5000, ms - done);
            sendS(ses, toHu.out, map("t", "ping"));
            settle();
            readUntil(ses, toPhone, "pong", null, null);
        }
    }

    /** lets the daemon thread handle what was just sent (it runs on its own thread) */
    static void settle() throws InterruptedException {
        Thread.sleep(150);
    }

    static void sendS(Wire.Session ses, OutputStream out, Map<String, Object> m) throws IOException {
        Wire.write(out, ses.seal(Json.write(m)));
    }

    static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    static String b64(byte[] b) {
        return Base64.encode(b);
    }

    static byte[] unb64(Object s) {
        return Base64.decode((String) s);
    }

    static Map<String, String> query(String q) {
        Map<String, String> m = new HashMap<String, String>();
        for (String kv : q.split("&")) {
            int eq = kv.indexOf('=');
            m.put(kv.substring(0, eq), kv.substring(eq + 1));
        }
        return m;
    }

    /** the phone's half of one handshake: answers the hello with an auth using key k, returns the reply */
    static Map<String, Object> phoneAuth(Pipe toPhone, Pipe toHu, byte[] k, byte[] phoneId, String name,
                                         Map<String, Object> hello) throws IOException {
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        Map<String, Object> auth = map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", name,
                "mac", b64(Crypto.phoneAuthMac(k, nc, np)));
        send(toHu.out, auth);
        return read(toPhone.in);
    }

    /** the id a phone's condition gets on the car: the phone's own prefix, then its id */
    static String carKey(byte[] phoneId, String id) {
        return Link.Session.prefixOf(phoneId) + "." + id;
    }

    /** a call of the fake conditioning socket: cmd, then an id that ends the car's key */
    static boolean hasCall(List<String> calls, String cmd, String id) {
        for (String c : calls) if (c.startsWith(cmd + " ") && (c.contains("." + id + " ") || c.endsWith("." + id))) return true;
        return false;
    }

    static int indexOfCall(List<String> calls, String cmd, String id) {
        for (int i = 0; i < calls.size(); i++) {
            String c = calls.get(i);
            if (c.startsWith(cmd + " ") && (c.contains("." + id + " ") || c.endsWith("." + id))) return i;
        }
        return -1;
    }

    // ---- tests -----------------------------------------------------------------------------------------------------

    static void base64() {
        check("base64 encodes the RFC 4648 vectors",
                Base64.encode("".getBytes()).equals("") && Base64.encode("f".getBytes()).equals("Zg==")
                        && Base64.encode("fo".getBytes()).equals("Zm8=") && Base64.encode("foo".getBytes()).equals("Zm9v")
                        && Base64.encode("foob".getBytes()).equals("Zm9vYg==") && Base64.encode("fooba".getBytes()).equals("Zm9vYmE=")
                        && Base64.encode("foobar".getBytes()).equals("Zm9vYmFy"));
        check("base64 decodes them back", new String(Base64.decode("Zm9vYmFy")).equals("foobar")
                && new String(Base64.decode("Zm9vYg==")).equals("foob"));
        byte[] hi = {(byte) 0xfb, (byte) 0xff};
        check("url form has no padding and uses - _", Base64.urlEncode(hi).equals("-_8") && Base64.encode(hi).equals("+/8="));
        check("decode takes both alphabets", Arrays.equals(Base64.decode("-_8"), hi) && Arrays.equals(Base64.decode("+/8="), hi));
    }

    static void primitives() {
        byte[] key = new byte[20];
        Arrays.fill(key, (byte) 0x0b);
        check("HMAC-SHA256 RFC 4231 case 1", hex(Crypto.hmac(key, Crypto.bytes("Hi There")))
                .equals("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"));
        byte[] ikm = new byte[22], salt = new byte[13], info = new byte[10];
        Arrays.fill(ikm, (byte) 0x0b);
        for (int i = 0; i < 13; i++) salt[i] = (byte) i;
        for (int i = 0; i < 10; i++) info[i] = (byte) (0xf0 + i);
        check("HKDF-SHA256 RFC 5869 case 1", hex(Crypto.hkdf(ikm, salt, info, 42))
                .equals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"));
        check("constant-time compare: equal", Crypto.same(new byte[]{1, 2, 3}, new byte[]{1, 2, 3}));
        check("constant-time compare: differs in the last byte", !Crypto.same(new byte[]{1, 2, 3}, new byte[]{1, 2, 4}));
        check("constant-time compare: different lengths", !Crypto.same(new byte[]{1}, new byte[]{1, 0}));
        check("constant-time compare: null is not equal", !Crypto.same(null, new byte[1]));
    }

    static void json() {
        Map<String, Object> m = Json.object("{\"t\":\"x\",\"n\":12,\"f\":1.5,\"b\":true,\"z\":null,\"a\":[1,\"q\\\"\\n\\u0041\"]}");
        check("json parses types", "x".equals(m.get("t")) && Long.valueOf(12).equals(m.get("n")) && m.get("z") == null
                && Boolean.TRUE.equals(m.get("b")) && ((List<?>) m.get("a")).get(1).equals("q\"\nA"));
        check("json writes null and escapes", Json.write(map("a", null, "s", "x\"y")).equals("{\"a\":null,\"s\":\"x\\\"y\"}"));
        boolean bad = false;
        try {
            Json.object("{\"a\":1} x");
        } catch (IllegalArgumentException e) {
            bad = true;
        }
        check("json refuses trailing data", bad);
        check("json: 16 levels of nesting are read", nest(16).length() > 0 && Json.parse(nest(16)) != null);
        boolean deep = false;
        try {
            Json.parse(nest(17));
        } catch (IllegalArgumentException e) {
            deep = true;
        }
        check("json: 17 levels are refused", deep);
        boolean deepArr = false;
        try {
            Json.parse(nestArr(40000));
        } catch (IllegalArgumentException e) {
            deepArr = true;
        } catch (StackOverflowError e) {
            deepArr = false;
        }
        check("json: a 40000-deep array is refused, not a stack overflow", deepArr);
    }

    /** {"a":{"a":...1...}} with the given number of objects */
    static String nest(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append("{\"a\":");
        sb.append("1");
        for (int i = 0; i < n; i++) sb.append('}');
        return sb.toString();
    }

    static String nestArr(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append('[');
        for (int i = 0; i < n; i++) sb.append(']');
        return sb.toString();
    }

    static void framing() throws IOException {
        byte[] k = Crypto.random(32);
        Wire.Session car = new Wire.Session(k, Wire.DIR_CAR, Wire.DIR_PHONE);
        Wire.Session phone = new Wire.Session(k, Wire.DIR_PHONE, Wire.DIR_CAR);
        byte[] body = car.seal("{\"t\":\"pong\"}");
        check("session body is counter, json, 32-byte tag", body.length == 8 + "{\"t\":\"pong\"}".length() + 32);
        check("the other side opens it", phone.open(body).equals("{\"t\":\"pong\"}"));
        boolean replay = false;
        try {
            phone.open(body);
        } catch (IOException e) {
            replay = true;
        }
        check("a replayed counter is refused", replay);
        byte[] bad = car.seal("{\"t\":\"status\"}");
        bad[9] ^= 1;
        boolean tampered = false;
        try {
            phone.open(bad);
        } catch (IOException e) {
            tampered = true;
        }
        check("a changed byte fails the tag", tampered);
        Wire.Session same = new Wire.Session(k, Wire.DIR_CAR, Wire.DIR_PHONE);
        byte[] fromCar = same.seal("{}");
        boolean wrongDir = false;
        try {
            new Wire.Session(k, Wire.DIR_PHONE, Wire.DIR_PHONE).open(fromCar);
        } catch (IOException e) {
            wrongDir = true;
        }
        check("the car's own frame is not accepted as the phone's", wrongDir);
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        Wire.write(bo, new byte[]{1, 2, 3});
        check("frame header is u32 big-endian", Arrays.equals(bo.toByteArray(), new byte[]{0, 0, 0, 3, 1, 2, 3}));
        boolean big = false;
        try {
            Wire.read(new java.io.ByteArrayInputStream(new byte[]{0, 1, 0, 1}));
        } catch (IOException e) {
            big = true;
        }
        check("a frame over 64 KiB is refused", big);
    }

    static void discovery() {
        String arp = "IP address       HW type     Flags       HW address            Mask     Device\n"
                + "192.168.43.1      0x1         0x2         aa:bb:cc:00:00:01     *        wlan0\n"
                + "192.168.43.7      0x1         0x2         aa:bb:cc:00:00:07     *        wlan0\n"
                + "192.168.43.9      0x1         0x0         00:00:00:00:00:00     *        wlan0\n"
                + "10.0.0.4          0x1         0x2         aa:bb:cc:00:00:04     *        eth0\n";
        check("ARP: complete wlan0 entries only: " + Discovery.parseArp(arp, "wlan0"), Discovery.parseArp(arp, "wlan0")
                .equals(Arrays.asList("192.168.43.1", "192.168.43.7")));
        check("wired: resolved link-local neighbours of ncm0 only", Discovery.parseNeigh(
                "fe80::f49d:a9ff:fe9c:4c74 lladdr f6:9d:a9:9c:4c:74 REACHABLE\nfe80::1 lladdr aa:bb:cc:00:00:01 router STALE\n"
                + "fe80::2  FAILED\nfe80::3 INCOMPLETE\n2001:db8::1 lladdr aa:bb:cc:00:00:02 REACHABLE\n\n")
                .equals(Arrays.asList("fe80::f49d:a9ff:fe9c:4c74%ncm0", "fe80::1%ncm0")));
        check("wired: told by the address", Discovery.isWired("fe80::1%ncm0") && !Discovery.isWired("192.168.0.121")
                && !Discovery.isWired(null));
        check("leases: the address column", Discovery.parseLeases("1700000 aa:bb 192.168.43.20 iphone *\n")
                .equals(Arrays.asList("192.168.43.20")));
    }

    /** the whole pairing: QR, hello with pair, auth with s, auth_ok, the stored L and the paired frame */
    static void pairingFlow() throws Exception {
        File dir = newDir();
        FakeCar car = new FakeCar();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, car, cond);
        String qr = hub.openPairing();
        check("PAIR_OPEN gives a QR payload", qr.startsWith("numen://pair?v=1&car="));
        Map<String, String> q = query(qr.substring(qr.indexOf('?') + 1));
        byte[] s = Base64.decode(q.get("s"));
        byte[] pid = Base64.decode(q.get("p"));
        check("QR carries the car id, an 8-byte pairId, a 32-byte s, the name", Arrays.equals(Base64.decode(q.get("car")),
                hub.store.carId()) && pid.length == 8 && s.length == 32 && q.get("name").equals(Hub.carName().replace(" ", "%20")));

        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        check("hello: pair set, no phone field, the car's id and caps", "hello".equals(hello.get("t"))
                && b64(pid).equals(hello.get("pair")) && !hello.containsKey("phone")
                && b64(hub.store.carId()).equals(hello.get("car")) && hello.get("caps").toString().equals("[condition, whileOff, dogMode]"));
        byte[] np = Crypto.random(16);
        byte[] phoneId = Crypto.random(16);
        byte[] nc = unb64(hello.get("nc"));
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "Test iPhone",
                "mac", b64(Crypto.phoneAuthMac(s, nc, np))));
        Map<String, Object> ok = read(toPhone.in);
        check("auth_ok with the car's MAC over s", "auth_ok".equals(ok.get("t"))
                && b64(Crypto.carAuthMac(s, nc, np)).equals(ok.get("mac")));
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(s, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);
        Map<String, Object> paired = Json.object(ses.open(Wire.read(toPhone.in)));
        check("first session frame is paired, with the car's name", "paired".equals(paired.get("t"))
                && Hub.carName().equals(paired.get("name")));
        byte[] L = Crypto.linkKey(s, nc, np, hub.store.carId(), phoneId);
        Store.Phone stored = hub.store.phone(b64(phoneId));
        check("stored: name and L = HKDF over s, nc, np and the two ids", stored != null && stored.name.equals("Test iPhone")
                && Arrays.equals(stored.key, L));
        check("the pairing is single use", hub.pairing() == null);
        toHu.out.close();
        t.join(5000);
        check("the link ends when the phone closes: " + ended[0], !t.isAlive() && ended[0] == null);
        check("phones.json written with the phone", new File(dir, "phones.json").exists());
    }

    /** a stored phone connected and authenticated: returns its session, its phone id and its key */
    static final class Link0 {
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread t;
        Wire.Session ses;
        byte[] phoneId = Crypto.random(16);
        Hub hub;
        FakeCond cond;
        FakeCar car;
    }

    static Link0 connectStored(File dir, FakeCar car, FakeCond cond) throws Exception {
        Link0 l = new Link0();
        l.car = car;
        l.cond = cond;
        l.hub = hub(dir, car, cond);
        byte[] L = Crypto.random(32);
        l.hub.store.put(new Store.Phone(b64(l.phoneId), "opt", L, T));
        l.t = link(l.hub, l.toHu.in, l.toPhone.out, new Throwable[1]);
        Map<String, Object> hello = read(l.toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(l.toHu.out, map("t", "auth", "np", b64(np), "phone", b64(l.phoneId), "name", "opt", "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        read(l.toPhone.in);
        l.ses = new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);
        return l;
    }

    /** protocol.md: etaSec and distanceM may be left out. now: leaseSec/60 minutes (at least one), km the same; charger without distanceM: km = ETA minutes */
    static void optionalFields() throws Exception {
        Link0 l = connectStored(newDir(), new FakeCar(), new FakeCond());
        sendS(l.ses, l.toHu.out, map("t", "condition", "id", "o1", "mode", "now", "leaseSec", 600));
        settle();
        check("now without eta or distance: 10 km, 10 min, lease 600: " + l.cond.calls,
                l.cond.calls.contains("REQ " + carKey(l.phoneId, "o1") + " 10 10 600"));
        sendS(l.ses, l.toHu.out, map("t", "condition", "id", "o2", "mode", "charger", "etaSec", 1200, "leaseSec", 600));
        settle();
        check("charger without distance: km = ETA minutes (20): " + l.cond.calls,
                l.cond.calls.contains("REQ " + carKey(l.phoneId, "o2") + " 20 20 600"));
        sendS(l.ses, l.toHu.out, map("t", "condition", "id", "o3", "mode", "now", "etaSec", 1200, "distanceM", 38000, "leaseSec", 600));
        settle();
        check("now with both values: as given", l.cond.calls.contains("REQ " + carKey(l.phoneId, "o3") + " 38 20 600"));
        sendS(l.ses, l.toHu.out, map("t", "condition", "id", "o4", "mode", "charger", "leaseSec", 600));
        check("charger without etaSec: bad_request", "bad_request".equals(readUntil(l.ses, l.toPhone, "error", null, null).get("code")));
        sendS(l.ses, l.toHu.out, map("t", "condition", "id", "o5", "mode", "now", "leaseSec", 1801));
        check("lease over 1800 still refused without eta", "bad_request".equals(readUntil(l.ses, l.toPhone, "error", null, null).get("code")));
        l.toHu.out.close();
        l.t.join(5000);
    }

    /** protocol.md: ready and gear are in every status, subscribed or not, and in a diff when they change */
    static void unsubscribedStatus() throws Exception {
        FakeCar car = new FakeCar();
        Link0 l = connectStored(newDir(), car, new FakeCond());
        Map<String, Object> first = readUntil(l.ses, l.toPhone, "status", "ready", Boolean.TRUE);
        check("without a subscription: a status with ready and gear: " + Json.write(first),
                first.containsKey("gear") && !first.containsKey("condition") && !first.containsKey("soc"));
        T += 2000;   // the status interval is on the fake clock
        car.gear = "D";
        Map<String, Object> diff = readUntil(l.ses, l.toPhone, "status", "gear", "D");
        check("gear change is sent unsubscribed: " + Json.write(diff), !diff.containsKey("condition") && !diff.containsKey("soc"));
        l.toHu.out.close();
        l.t.join(5000);
    }

    /** a stored phone connects: hello has no pair, auth with L, subscribe, status, ping, condition, shutdown */
    static void reconnectFlow() throws Exception {
        long t0 = T;
        File dir = newDir();
        FakeCar car = new FakeCar();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, car, cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "Jacob's iPhone", L, T));

        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        check("hello has no pair while pairing is closed, and no phone field", hello.get("pair") == null && !hello.containsKey("phone"));
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "Jacob's iPhone",
                "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        Map<String, Object> ok = read(toPhone.in);
        check("auth_ok with the MAC over L", "auth_ok".equals(ok.get("t")) && b64(Crypto.carAuthMac(L, nc, np)).equals(ok.get("mac")));
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);

        sendS(ses, toHu.out, map("t", "subscribe", "fields", Arrays.asList("soc", "condition", "body", "dogMode"), "minIntervalMs", 1000));
        settle();
        Map<String, Object> full = readUntil(ses, toPhone, "status", null, null);
        check("first status after subscribe is full: " + Json.write(full), full.containsKey("ready") && full.containsKey("gear")
                && full.containsKey("soc") && !full.containsKey("rangeKm") && full.containsKey("condition"));
        check("ready true and the unknown values null", Boolean.TRUE.equals(full.get("ready")) && full.get("soc") == null);
        car.vals.put("body", wbody(true, false, Boolean.FALSE));
        hub.bodyChanged();
        Map<String, Object> pushed = readUntil(ses, toPhone, "status", null, null);
        check("a door event is sent at once, inside the interval, read live: " + Json.write(pushed),
                pushed.get("body") instanceof Map && !pushed.containsKey("soc"));
        check("dogMode is there and null before ccNC writes anything", full.containsKey("dogMode") && full.get("dogMode") == null);
        hub.dog = new DogMode("b1");
        hub.dog.update(dogFile("armed", "run-1", "b1"), 1, 0);
        hub.bodyChanged();
        Map<String, Object> dogSent = readUntil(ses, toPhone, "status", null, null);
        check("Dog Mode's start is sent at once, inside the interval: " + Json.write(dogSent),
                Json.write(dogSent.get("dogMode")).equals("{\"state\":\"armed\",\"setTempC\":21.0,\"id\":\"run-1\"}"));
        String sentFeats = hub.featuresJson();
        check("FEATURES dates the status: soc sent with no value yet, body with one, charging never: " + sentFeats,
                sentFeats.matches(".*\"soc\":\\{\"at\":[1-9][0-9]*,\"has\":false\\}.*")
                && sentFeats.matches(".*\"body\":\\{\"at\":[1-9][0-9]*,\"has\":true\\}.*")
                && sentFeats.contains("\"charging\":{\"at\":0,\"has\":false}"));

        sendS(ses, toHu.out, map("t", "ping"));
        settle();
        check("ping answered with pong", "pong".equals(readUntil(ses, toPhone, "pong", null, null).get("t")));

        sendS(ses, toHu.out, map("t", "condition", "id", "trip-1", "mode", "now", "etaSec", 1200, "distanceM", 38000, "leaseSec", 600));
        settle();
        check("condition: REQ with the car's key, km rounded up, minutes and lease: " + cond.calls,
                cond.calls.contains("REQ " + carKey(phoneId, "trip-1") + " 38 20 600"));
        cond.missing = true;
        sendS(ses, toHu.out, map("t", "condition", "id", "trip-2", "mode", "now", "etaSec", 60, "distanceM", 1000, "leaseSec", 60));
        settle();
        Map<String, Object> err = readUntil(ses, toPhone, "error", null, null);
        check("socket missing: condition_unavailable with the id", "condition_unavailable".equals(err.get("code"))
                && "trip-2".equals(err.get("id")));
        cond.missing = false;

        sendS(ses, toHu.out, map("t", "condition_stop", "id", "trip-1"));
        settle();
        check("condition_stop releases the car's key: " + cond.calls, hasCall(cond.calls, "REL", "trip-1"));

        car.ready = 0;
        readUntil(ses, toPhone, "status", "ready", Boolean.FALSE);
        Map<String, Object> bye = readUntil(ses, toPhone, "shutdown", null, null);
        check("car leaves Ready: shutdown ignition_off", "ignition_off".equals(bye.get("reason")));
        t.join(5000);
        check("the link ends after the shutdown: " + ended[0], !t.isAlive() && ended[0] == null);
        check("lastSeen is the connect time", hub.store.phone(b64(phoneId)).lastSeen == t0);
    }

    /** ids: at most 50 characters from the set; a second phone's same id is a different car key */
    static void conditionRules() throws Exception {
        File dir = newDir();
        FakeCar car = new FakeCar();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, car, cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "p", L, T));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread t = link(hub, toHu.in, toPhone.out, new Throwable[1]);
        Map<String, Object> hello = read(toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "p", "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        read(toPhone.in);
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);

        sendS(ses, toHu.out, map("t", "condition", "id", "a1", "mode", "now", "etaSec", 60, "distanceM", 1000, "leaseSec", 1801));
        check("leaseSec over 1800 is bad_request", "bad_request".equals(readUntil(ses, toPhone, "error", null, null).get("code")));
        sendS(ses, toHu.out, map("t", "condition", "id", "a1", "mode", "now", "etaSec", 14401, "distanceM", 1000, "leaseSec", 60));
        check("etaSec over 14400 is bad_request", "bad_request".equals(readUntil(ses, toPhone, "error", null, null).get("code")));
        sendS(ses, toHu.out, map("t", "condition", "id", "a1", "mode", "now", "etaSec", 60, "distanceM", 1000, "leaseSec", 1800));
        settle();
        check("leaseSec 1800 is accepted: " + cond.calls, hasCall(cond.calls, "REQ", "a1"));

        sendS(ses, toHu.out, map("t", "condition", "id", "a2", "mode", "now", "etaSec", 60, "distanceM", 1000, "leaseSec", 60));
        settle();
        int req2 = indexOfCall(cond.calls, "REQ", "a2"), rel1 = indexOfCall(cond.calls, "REL", "a1");
        check("a new id: REQ for the new id goes before REL of the old: " + cond.calls, req2 >= 0 && rel1 > req2);
        check("the old id is released once the new one is on: " + cond.calls, rel1 > 0);

        sendS(ses, toHu.out, map("t", "frobnicate"));
        check("unknown message type: bad_request", "bad_request".equals(readUntil(ses, toPhone, "error", null, null).get("code")));
        sendS(ses, toHu.out, map("t", "condition", "id", "bad id!", "mode", "now", "etaSec", 1, "distanceM", 1, "leaseSec", 1));
        check("bad id characters: bad_request", "bad_request".equals(readUntil(ses, toPhone, "error", null, null).get("code")));
        byte[] badJson = ses.seal("{\"t\":\"ping\"");   // seals fine: it's the JSON that is wrong
        Wire.write(toHu.out, badJson);
        check("malformed JSON in a valid frame: bad_request", "bad_request".equals(readUntil(ses, toPhone, "error", null, null).get("code")));
        sendS(ses, toHu.out, map("t", "ping"));
        check("the link still answers after a bad_request", "pong".equals(readUntil(ses, toPhone, "pong", null, null).get("t")));
        toHu.out.close();
        t.join(5000);
    }

    /** charger: values sent again with the time left; the lease never outlives the phone's; the ETA ends it */
    static void chargerLeases() throws Exception {
        File dir = newDir();
        FakeCar car = new FakeCar();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, car, cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "p", L, T));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread t = link(hub, toHu.in, toPhone.out, new Throwable[1]);
        Map<String, Object> hello = read(toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "p", "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        read(toPhone.in);
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);

        sendS(ses, toHu.out, map("t", "condition", "id", "lease", "mode", "charger", "etaSec", 600, "distanceM", 10000, "leaseSec", 60));
        settle();
        advance(ses, toPhone, toHu, 300000);
        int rel = indexOfCall(cond.calls, "REL", "lease");
        check("charger: lease of 60 s without renewal ends by itself, and is released: " + cond.calls, rel > 0);
        boolean sentAfter = false;
        for (int i = rel; i >= 0 && i < cond.calls.size(); i++) if (cond.calls.get(i).startsWith("REQ")) sentAfter = true;
        check("charger: nothing is sent after the release", !sentAfter);
        int firstReq = indexOfCall(cond.calls, "REQ", "lease");
        check("charger: first request had the lease of 60 s", firstReq >= 0 && cond.calls.get(firstReq).endsWith(" 60"));
        check("charger: resent every few seconds with less lease left", countCalls(cond.calls, "REQ", "lease") >= 5);

        sendS(ses, toHu.out, map("t", "condition", "id", "eta", "mode", "charger", "etaSec", 30, "distanceM", 1000, "leaseSec", 1800));
        settle();
        advance(ses, toPhone, toHu, 60000);
        check("charger: ETA reached releases it: " + cond.calls, hasCall(cond.calls, "REL", "eta"));

        sendS(ses, toHu.out, map("t", "condition", "id", "keep", "mode", "now", "etaSec", 60, "distanceM", 1000, "leaseSec", 30));
        settle();
        advance(ses, toPhone, toHu, 40000);
        check("now-mode lease runs out with no renewal and is released", hasCall(cond.calls, "REL", "keep"));
        toHu.out.close();
        t.join(5000);
    }

    static int countCalls(List<String> calls, String cmd, String id) {
        int n = 0;
        for (String c : calls) if (c.startsWith(cmd + " ") && (c.contains("." + id + " ") || c.endsWith("." + id))) n++;
        return n;
    }

    /** a phone silent for 15 s is dropped and its request released */
    static void silence() throws Exception {
        File dir = newDir();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, new FakeCar(), cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "quiet", L, T));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "quiet", "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        read(toPhone.in);
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);
        sendS(ses, toHu.out, map("t", "condition", "id", "s1", "mode", "now", "etaSec", 60, "distanceM", 1000, "leaseSec", 600));
        settle();
        T += 16000;
        t.join(5000);
        check("silent for 15 s: the link ends", !t.isAlive());
        check("and the request is released: " + cond.calls, hasCall(cond.calls, "REL", "s1"));
    }

    static void shutdownFlow() throws Exception {
        File dir = newDir();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, new FakeCar(), cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "p", L, T));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "p", "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        read(toPhone.in);
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);
        sendS(ses, toHu.out, map("t", "subscribe", "fields", Arrays.asList("condition"), "minIntervalMs", 1000));
        settle();
        readUntil(ses, toPhone, "status", null, null);
        hub.shutdown("head_unit_off");
        Map<String, Object> bye = readUntil(ses, toPhone, "shutdown", null, null);
        check("head unit shutdown: shutdown with head_unit_off", "head_unit_off".equals(bye.get("reason")));
        t.join(5000);
        check("the link ends after it", !t.isAlive());
    }

    static void pairingOpenStoredPhone() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "old", L, T));
        hub.openPairing();
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        check("pairing open: hello carries the pair", hello.get("pair") != null);
        Map<String, Object> reply = phoneAuth(toPhone, toHu, L, phoneId, "old", hello);
        check("a stored phone reconnects with L while pairing is open: auth_ok", "auth_ok".equals(reply.get("t")));
        toHu.out.close();
        t.join(5000);
        check("and it is not paired again (pairing still open)", hub.pairing() != null);
    }

    /** protocol.md step 2: a stored phone whose auth matches s while pairing is open re-pairs (same entry, new L) */
    static void repairWhilePairing() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        byte[] phoneId = Crypto.random(16);
        byte[] oldL = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "old", oldL, T));
        String qr = hub.openPairing();
        byte[] s = Base64.decode(query(qr.substring(qr.indexOf('?') + 1)).get("s"));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "new",
                "mac", b64(Crypto.phoneAuthMac(s, nc, np))));
        Map<String, Object> ok = read(toPhone.in);
        check("re-pair: a stored phone's auth over s is accepted while pairing is open", "auth_ok".equals(ok.get("t")));
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(s, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);
        Map<String, Object> paired = Json.object(ses.open(Wire.read(toPhone.in)));
        check("re-pair: the first session frame is paired", "paired".equals(paired.get("t")));
        Store.Phone now = hub.store.phone(b64(phoneId));
        check("re-pair: the same entry, now keyed by the new L", now != null && now.name.equals("new")
                && Arrays.equals(now.key, Crypto.linkKey(s, nc, np, hub.store.carId(), phoneId)));
        check("re-pair: still one phone", hub.store.phones().size() == 1);
        check("re-pair: pairing is single use", hub.pairing() == null);
        toHu.out.close();
        t.join(5000);
    }

    /** a stored phone's auth, after its link was started: the connection's own helper for the tests below */
    static Wire.Session connectStoredPhone(Hub hub, byte[] phoneId, byte[] L, Pipe toPhone, Pipe toHu, Thread[] t) throws Exception {
        t[0] = link(hub, toHu.in, toPhone.out, new Throwable[1]);
        Map<String, Object> hello = read(toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "p", "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        read(toPhone.in);
        return new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);
    }

    /** review: the QR ends between hello and auth: pair_expired is sent (not a silent close) and it is not a failed auth */
    static void pairExpiredStoredNotCounted() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "old", L, T));
        String qr = hub.openPairing();
        byte[] s = Base64.decode(query(qr.substring(qr.indexOf('?') + 1)).get("s"));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread t = link(hub, toHu.in, toPhone.out, new Throwable[1]);
        Map<String, Object> hello = read(toPhone.in);
        hub.cancelPairing();
        String before = hub.counts();
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "old", "mac", b64(Crypto.phoneAuthMac(s, nc, np))));
        Map<String, Object> reply = read(toPhone.in);
        check("QR ended between hello and auth: pair_expired, not a silent close: " + reply,
                "error".equals(reply.get("t")) && "pair_expired".equals(reply.get("code")));
        check("and it is not counted as a failed auth: " + before + " -> " + hub.counts(), hub.counts().equals(before));
        t.join(5000);
        check("the link closes after the error", !t.isAlive());
    }

    /** the rate limit: six condition / condition_stop messages a phone a minute; the seventh is rate_limited; a minute later it is back */
    static void rateLimit() throws Exception {
        File dir = newDir();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, new FakeCar(), cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "p", L, T));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread[] t = new Thread[1];
        Wire.Session ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        for (int i = 0; i < 6; i++) {
            sendS(ses, toHu.out, map("t", "condition", "id", "rl" + i, "mode", "now", "etaSec", 600, "distanceM", 10000, "leaseSec", 600));
        }
        sendS(ses, toHu.out, map("t", "condition", "id", "rl6", "mode", "now", "etaSec", 600, "distanceM", 10000, "leaseSec", 600));
        Map<String, Object> e = readUntil(ses, toPhone, "error", null, null);
        check("the seventh condition in a minute: rate_limited with its id: " + e, "rate_limited".equals(e.get("code"))
                && "rl6".equals(e.get("id")));
        settle();
        check("the six allowed were requested, the refused one was not: " + cond.calls,
                hasCall(cond.calls, "REQ", "rl0") && hasCall(cond.calls, "REQ", "rl5") && !hasCall(cond.calls, "REQ", "rl6"));
        sendS(ses, toHu.out, map("t", "condition_stop", "id", "rl0"));
        Map<String, Object> stopped = readUntil(ses, toPhone, "error", null, null);
        check("condition_stop counts too: rate_limited while the minute is full: " + stopped,
                "rate_limited".equals(stopped.get("code")));
        advance(ses, toPhone, toHu, 60000);
        sendS(ses, toHu.out, map("t", "condition", "id", "rl7", "mode", "now", "etaSec", 600, "distanceM", 10000, "leaseSec", 600));
        settle();
        check("a minute later the phone may send again: " + cond.calls, hasCall(cond.calls, "REQ", "rl7"));
        toHu.out.close();
        t[0].join(5000);
    }

    /** review: the car leaves Ready: the phone's request is released first, then the shutdown with ignition_off */
    static void readyFalseReleases() throws Exception {
        File dir = newDir();
        FakeCar car = new FakeCar();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, car, cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "p", L, T));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread[] t = new Thread[1];
        Wire.Session ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        sendS(ses, toHu.out, map("t", "condition", "id", "rf1", "mode", "now", "etaSec", 600, "distanceM", 10000, "leaseSec", 600));
        settle();
        Thread.sleep(1500);   // the car's poll (1 s) has seen READY
        check("the request is on the car: " + cond.calls, hasCall(cond.calls, "REQ", "rf1"));
        car.ready = 0;
        Map<String, Object> bye = readUntil(ses, toPhone, "shutdown", null, null);
        check("car left Ready: shutdown ignition_off", "ignition_off".equals(bye.get("reason")));
        t[0].join(5000);
        check("car left Ready: the phone's request was released: " + cond.calls, hasCall(cond.calls, "REL", "rf1"));
        check("and the release comes after the REQ", indexOfCall(cond.calls, "REL", "rf1") > indexOfCall(cond.calls, "REQ", "rf1"));
    }

    /** whileOff: the link stays when the car leaves READY, and the daemon connects outside READY only for such a phone */
    static void whileOff() throws Exception {
        File dir = newDir();
        FakeCar car = new FakeCar();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, car, cond);
        byte[] phoneId = Crypto.random(16), L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "p", L, T));
        car.ready = 0;
        check("whileOff: outside READY no phone is tried before one asks", !hub.wantsLink("a"));
        car.ready = 1;
        check("whileOff: in READY every phone is tried", hub.wantsLink("a"));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread[] t = new Thread[1];
        Wire.Session ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        sendS(ses, toHu.out, map("t", "subscribe", "fields", Arrays.<Object>asList("soc", "body"), "minIntervalMs", 60000, "whileOff", true));
        sendS(ses, toHu.out, map("t", "condition", "id", "wo1", "mode", "now", "etaSec", 600, "distanceM", 10000, "leaseSec", 600));
        settle();
        Thread.sleep(1500);
        car.ready = 0;
        Map<String, Object> off = readUntil(ses, toPhone, "status", "ready", Boolean.FALSE);
        check("whileOff: leaving READY sends the full status at once, inside the interval: " + Json.write(off),
                off.containsKey("gear") && off.containsKey("soc") && off.containsKey("body"));
        check("whileOff: and releases the conditioning: " + cond.calls, hasCall(cond.calls, "REL", "wo1"));
        sendS(ses, toHu.out, map("t", "condition", "id", "wo2", "mode", "now", "etaSec", 600, "distanceM", 10000, "leaseSec", 600));
        check("whileOff: condition is refused with not_ready", "not_ready".equals(readUntil(ses, toPhone, "error", null, null).get("code")));
        hub.bodyChanged();
        sendS(ses, toHu.out, map("t", "ping"));
        check("whileOff: the link stays open", "pong".equals(readUntil(ses, toPhone, "pong", null, null).get("t")) && t[0].isAlive());
        check("whileOff: the daemon tries phones outside READY now", hub.wantsLink("a"));
        check("whileOff: remembered over a restart", new Store(dir).whileOff(b64(phoneId)));
        hub.shutdown("head_unit_off");
        check("whileOff: the head unit going down still says so",
                "head_unit_off".equals(readUntil(ses, toPhone, "shutdown", null, null).get("reason")));
        toHu.out.close();
        t[0].join(5000);

        // connected outside READY from the start, by a phone known to keep its link
        hub = hub(dir, car, cond);
        toPhone = new Pipe();
        toHu = new Pipe();
        ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        sendS(ses, toHu.out, map("t", "subscribe", "whileOff", true));
        Map<String, Object> first = readUntil(ses, toPhone, "status", "ready", Boolean.FALSE);
        Thread.sleep(1500);
        check("whileOff: connects and stays outside READY: " + Json.write(first), t[0].isAlive());
        // the same phone with an older Numen: closed, and left alone until READY
        sendS(ses, toHu.out, map("t", "subscribe"));
        t[0].join(5000);
        check("without whileOff outside READY: closed after subscribe", !t[0].isAlive());
        check("and no longer remembered, no phone tried", !hub.store.anyWhileOff() && !hub.wantsLink("a"));

        // two phones, only one keeps its link: the other's address waits for READY
        byte[] other = Crypto.random(16);
        hub.store.put(new Store.Phone(b64(other), "q", L, T));
        hub.store.setWhileOff(b64(other), true);
        hub.waitReady("a");
        check("mixed phones: only the address that doesn't keep its link waits", !hub.wantsLink("a") && hub.wantsLink("b"));
        car.ready = 1;
        check("mixed phones: READY tries it again", hub.wantsLink("a"));
        car.ready = 0;
        check("mixed phones: and READY cleared the wait", hub.wantsLink("a"));
        hub.waitReady("a");
        car.ready = -1;
        hub.wantsLink("a");
        car.ready = 0;
        check("mixed phones: an unread READY doesn't end the wait", !hub.wantsLink("a"));
        // a second phone without whileOff, connected in READY: ignition_off, and its address (test) waits
        car.ready = 1;
        toPhone = new Pipe();
        toHu = new Pipe();
        ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        sendS(ses, toHu.out, map("t", "subscribe"));
        settle();
        Thread.sleep(1500);
        car.ready = 0;
        check("mixed phones: the one without whileOff gets ignition_off",
                "ignition_off".equals(readUntil(ses, toPhone, "shutdown", null, null).get("reason")));
        t[0].join(5000);
        String at = hub.wantsLink("test") ? "peer" : "test";
        check("mixed phones: and its address waits for READY", !hub.wantsLink(at));
        // the same address, its Numen updated through the pairing screen
        hub.openPairing();
        toPhone = new Pipe();
        toHu = new Pipe();
        ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        sendS(ses, toHu.out, map("t", "subscribe", "whileOff", true));
        settle();
        hub.cancelPairing();
        check("updated phone: its address waits no more", hub.wantsLink(at) && t[0].isAlive());
        // back to one without, on a link that was in READY: told ignition_off, not just cut
        car.ready = 1;
        Thread.sleep(1500);
        car.ready = 0;
        Thread.sleep(1500);
        sendS(ses, toHu.out, map("t", "subscribe"));
        check("whileOff taken back outside READY: ignition_off",
                "ignition_off".equals(readUntil(ses, toPhone, "shutdown", null, null).get("reason")));
        t[0].join(5000);
        // no whileOff, READY unread at connect, then 0: stays, as before 1.9.1
        car.ready = -1;
        toPhone = new Pipe();
        toHu = new Pipe();
        ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        sendS(ses, toHu.out, map("t", "subscribe"));
        settle();
        car.ready = 0;
        Thread.sleep(1800);
        check("without whileOff, READY unread and then 0: the link stays", t[0].isAlive());
        toHu.out.close();
        t[0].join(5000);
        hub.store.remove(b64(other));
        check("a removed phone is forgotten here too", !new Store(dir).anyWhileOff());
    }

    /** review: a charger's renewals (every 5 s) are logged once a minute; every renewal is still sent */
    static void chargerRenewalsLoggedOncePerMinute() throws Exception {
        File dir = newDir();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, new FakeCar(), cond);
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "p", L, T));
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread[] t = new Thread[1];
        Wire.Session ses = connectStoredPhone(hub, phoneId, L, toPhone, toHu, t);
        sendS(ses, toHu.out, map("t", "condition", "id", "logrq", "mode", "charger", "etaSec", 3000, "distanceM", 30000, "leaseSec", 1800));
        settle();
        for (int i = 0; i < 3; i++) {   // the phone's own renewals of the same id, at once: logged with the first only
            sendS(ses, toHu.out, map("t", "condition", "id", "logrq", "mode", "charger", "etaSec", 3000, "distanceM", 30000, "leaseSec", 1800));
            settle();
        }
        advance(ses, toPhone, toHu, 180000);
        int sent = countCalls(cond.calls, "REQ", "logrq");
        int logged = 0;
        for (String line : Log.tail(5000).split("\n")) if (line.contains("REQ charger " + Hub.shortId("logrq"))) logged++;
        check("charger renewals are sent: " + sent, sent >= 20);
        check("and logged at most once a minute (3 minutes: at most 4 lines): " + logged, logged >= 1 && logged <= 4);
        toHu.out.close();
        t[0].join(5000);
    }

    /** with four phones stored, pairing cannot open at all, so a re-pair never needs a fifth slot */
    static void fullStoreNoPairing() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        for (int i = 0; i < 4; i++) hub.store.put(new Store.Phone(b64(Crypto.random(16)), "p" + i, Crypto.random(32), T));
        check("full: PAIR_OPEN refuses with four phones stored", "ERR full".equals(hub.openPairing()));
        check("full: no pairing is open", hub.pairing() == null);
    }

    /** protocol.md step 2: with pairing closed a stored phone's auth over s is refused and the entry keeps its L */
    static void repairRejectedWhenClosed() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        byte[] phoneId = Crypto.random(16);
        byte[] L = Crypto.random(32);
        hub.store.put(new Store.Phone(b64(phoneId), "old", L, T));
        String qr = hub.openPairing();
        byte[] s = Base64.decode(query(qr.substring(qr.indexOf('?') + 1)).get("s"));
        hub.cancelPairing();
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "old",
                "mac", b64(Crypto.phoneAuthMac(s, nc, np))));
        t.join(5000);
        check("closed pairing: the link ends with no reply to the phone", !t.isAlive() && toPhone.nothingSent());
        check("closed pairing: the entry keeps its L", Arrays.equals(hub.store.phone(b64(phoneId)).key, L));
    }

    static void pairingExpired() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        hub.openPairing();
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Thread t = link(hub, toHu.in, toPhone.out, new Throwable[1]);
        Map<String, Object> hello = read(toPhone.in);
        check("the hello offered the pair", hello.get("pair") != null);
        T += Hub.PAIR_MS + 1;
        Map<String, Object> reply = phoneAuth(toPhone, toHu, Crypto.random(32), Crypto.random(16), "x", hello);
        check("unknown phone after its QR expired: pair_expired", "pair_expired".equals(reply.get("code")));
        t.join(5000);
        check("the link closes", !t.isAlive());
    }

    /** a handshake that is not an auth, or has sizes wrong, ends the link with an exception, and the daemon goes on */
    static void badHandshakes() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        hub.openPairing();
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        read(toPhone.in);
        Wire.write(toHu.out, Crypto.bytes("{\"t\":\"auth\""));
        t.join(5000);
        check("a handshake that is not JSON ends the link: " + ended[0], !t.isAlive() && ended[0] != null);

        Pipe toPhone2 = new Pipe(), toHu2 = new Pipe();
        Throwable[] ended2 = new Throwable[1];
        Thread t2 = link(hub, toHu2.in, toPhone2.out, ended2);
        read(toPhone2.in);
        send(toHu2.out, map("t", "auth", "np", b64(new byte[3]), "phone", b64(Crypto.random(16)), "mac", b64(new byte[32])));
        t2.join(5000);
        check("auth fields of the wrong size: refused, the link ends", !t2.isAlive() && ended2[0] != null);
        check("and it is not counted as a failed auth", !hub.paused());
    }

    static void unknownPhone() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, ended);
        Map<String, Object> hello = read(toPhone.in);
        Map<String, Object> reply = phoneAuth(toPhone, toHu, Crypto.random(32), Crypto.random(16), "x", hello);
        check("unknown phone, pairing closed: error unknown_phone", "error".equals(reply.get("t")) && "unknown_phone".equals(reply.get("code")));
        t.join(5000);
        check("and the link closes", !t.isAlive());
    }

    static void authLockout() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        String qr = hub.openPairing();
        Map<String, String> q = query(qr.substring(qr.indexOf('?') + 1));
        for (int i = 0; i < Hub.MAX_FAILS; i++) {
            Pipe toPhone = new Pipe(), toHu = new Pipe();
            Thread t = link(hub, toHu.in, toPhone.out, new Throwable[1]);
            read(toPhone.in);
            send(toHu.out, map("t", "auth", "np", b64(Crypto.random(16)), "phone", b64(Crypto.random(16)),
                    "name", "bad", "mac", b64(new byte[32])));
            t.join(5000);
        }
        check("five bad auths: pairing paused", hub.paused() && hub.pairing() == null);
        check("PAIR_OPEN refused: " + hub.openPairing(), hub.openPairing().equals("ERR paused"));
        check("the QR had its secret: " + q.get("s").length(), q.get("s") != null);
        T += Hub.PAUSE_MS + 1;
        check("after ten minutes it opens again", hub.openPairing().startsWith("numen://"));
    }

    static void pairingRefused() throws Exception {
        File dir = newDir();
        FakeCar car = new FakeCar();
        Hub hub = hub(dir, car, new FakeCond());
        for (int i = 0; i < Store.MAX_PHONES; i++) hub.store.put(new Store.Phone(b64(Crypto.random(16)), "p" + i, Crypto.random(32), T));
        check("full: PAIR_OPEN refused", hub.openPairing().equals("ERR full"));
        Store fresh = new Store(dir);
        check("the store reloads what it wrote: " + fresh.phones().size(), fresh.phones().size() == Store.MAX_PHONES);
        Hub h2 = hub(newDir(), car, new FakeCond());
        car.gear = "D";
        check("out of Park: pairing opens", h2.openPairing().startsWith("numen://"));
        car.gear = null;
        check("gear unknown on this car: allowed", h2.openPairing().startsWith("numen://"));
    }

    static void store() throws IOException {
        File dir = newDir();
        Store s = new Store(dir);
        byte[] id = Crypto.random(16);
        check("put: a new phone is added", s.put(new Store.Phone(b64(id), "one", Crypto.random(32), T)) == Store.ADDED);
        check("put: the same phoneId replaces the entry", s.put(new Store.Phone(b64(id), "one again", Crypto.random(32), T)) == Store.REPLACED
                && s.phones().size() == 1 && s.phones().get(0).name.equals("one again"));
        Store back = new Store(dir);
        check("phones.json reloads", back.phones().size() == 1 && back.phones().get(0).name.equals("one again")
                && Arrays.equals(back.phones().get(0).key, s.phones().get(0).key));
        check("car id is kept across restarts", Arrays.equals(back.carId(), s.carId()));
        check("phones.json is owner-only: " + permissions(new File(dir, "phones.json")),
                permissions(new File(dir, "phones.json")).equals("rw-------"));
        check("remove forgets it", s.remove(b64(id)) && s.phones().isEmpty());

        // a failed write leaves the store as it was: the file can't be replaced, so the put fails and nothing changes
        File dir2 = newDir();
        Store s2 = new Store(dir2);
        s2.put(new Store.Phone(b64(Crypto.random(16)), "kept", Crypto.random(32), T));
        File blocked = new File(dir2, "phones.json");
        blocked.delete();
        if (blocked.mkdir()) {
            boolean failed = false;
            try {
                s2.put(new Store.Phone(b64(Crypto.random(16)), "not kept", Crypto.random(32), T));
            } catch (IOException e) {
                failed = true;
            }
            check("a failed write throws", failed);
            check("and the in-memory list is unchanged: " + s2.phones().size(), s2.phones().size() == 1
                    && s2.phones().get(0).name.equals("kept"));
            blocked.delete();
        } else {
            check("(could not make the failure case on this file system)", true);
        }
    }

    /** a phones.json or car.json that can't be read is moved aside and logged; the daemon goes on */
    static void corruptFiles() throws IOException {
        File dir = newDir();
        java.io.FileOutputStream o = new java.io.FileOutputStream(new File(dir, "phones.json"));
        o.write("{\"phones\": [ this is not json".getBytes("UTF-8"));
        o.close();
        Store s = new Store(dir);
        check("corrupt phones.json: the store starts empty", s.phones().isEmpty());
        check("corrupt phones.json: moved to phones.json.bad", new File(dir, "phones.json.bad").exists()
                && !new File(dir, "phones.json").exists());

        File dir2 = newDir();
        java.io.FileOutputStream c = new java.io.FileOutputStream(new File(dir2, "car.json"));
        c.write("{\"carId\":\"AAAA\"}".getBytes("UTF-8"));
        c.close();
        Store s2 = new Store(dir2);
        check("corrupt car.json: a car id is made, and the bad file kept", s2.carId().length == 16
                && new File(dir2, "car.json.bad").exists());
    }

    static void logging() throws IOException {
        File dir = newDir();
        Log.setDir(dir);
        for (int i = 0; i < 12000; i++) Log.i("test", "line " + i + " padding padding padding padding padding padding padding");
        check("log rotates at 512 KB: numen.log.1 exists", new File(dir, "numen.log.1").exists());
        check("numen.log is under 512 KB after rotation: " + new File(dir, "numen.log").length(),
                new File(dir, "numen.log").length() <= Log.MAX_BYTES);
        String tail = Log.tail(3);
        check("LOG 3 gives the last three lines", tail.split("\n").length == 3 && tail.contains("line 11999"));
        check("log lines have no control characters: " + Log.clean("a\nb\tc"), Log.clean("a\nb\tc").equals("a?b?c"));
        check("log lines are capped", Log.clean(repeat('x', 1000)).length() == Log.MAX_LINE);
        Log.setDir(newDir());
    }

    static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(c);
        return sb.toString();
    }

    /** the next frame of the type, skipping others; with a key, also the value it must have */
    static Map<String, Object> readUntil(Wire.Session ses, Pipe toPhone, String type, String key, Object value) throws IOException {
        while (true) {
            Map<String, Object> m = Json.object(ses.open(Wire.read(toPhone.in)));
            if (type.equals(m.get("t")) && (key == null || value == null || value.equals(m.get(key)))) return m;
        }
    }

    static String permissions(File f) throws IOException {
        java.util.Set<java.nio.file.attribute.PosixFilePermission> p =
                java.nio.file.Files.getPosixFilePermissions(f.toPath());
        StringBuilder sb = new StringBuilder();
        for (java.nio.file.attribute.PosixFilePermission x : java.nio.file.attribute.PosixFilePermission.values()) {
            sb.append(p.contains(x) ? "rwx".charAt(x.ordinal() % 3) : '-');
        }
        return sb.toString();
    }

    /** the car's readings as the protocol sends them (values from this Ioniq 6, 2026-12-21) */
    static void carValues() {
        check("soc: 108 half-percent steps is 54 %", Double.valueOf(54.0).equals(Car.Reflect.soc(108)));
        check("soc: out of range is null", Car.Reflect.soc(255) == null && Car.Reflect.soc(-1) == null);
        check("range: electric first", Integer.valueOf(223).equals(Car.Reflect.rangeKm(223, 300, 1)));
        check("range: total when electric is 0xffff", Integer.valueOf(300).equals(Car.Reflect.rangeKm(0xffff, 300, 1)));
        check("range: miles to km", Integer.valueOf(161).equals(Car.Reflect.rangeKm(100, 100, 2)));
        check("range: none", Car.Reflect.rangeKm(-1, 65535, 1) == null);
        Map<String, Object> idle = Car.Reflect.charging(0, 0, 0, 200, 160);
        check("charging idle: " + Json.write(idle), Json.write(idle).equals(
                "{\"plugged\":null,\"plug\":null,\"active\":false,\"powerKw\":null,\"minToFull\":null,\"limitAc\":100,\"limitDc\":80}"));
        Map<String, Object> dc = Car.Reflect.charging(1, 0, 18, 200, 160);
        check("charging DC: " + Json.write(dc), Boolean.TRUE.equals(dc.get("active")) && "dc".equals(dc.get("plug"))
                && Integer.valueOf(18).equals(dc.get("minToFull")) && Boolean.TRUE.equals(dc.get("plugged")));
        check("charging AC", "ac".equals(Car.Reflect.charging(0, 1, 95, 180, 160).get("plug")));
        check("charging unreadable is null", Car.Reflect.charging(-1, -1, -1, -1, -1) == null);
        check("pack temp: 11 C", Integer.valueOf(11).equals(Managers.decodeTemp(11)));
        check("pack temp: raw byte 251 is -5 C", Integer.valueOf(-5).equals(Managers.decodeTemp(251)));
        check("pack temp: sign-extended -5", Integer.valueOf(-5).equals(Managers.decodeTemp(-5)));
        check("pack temp: 120 isn't a reading", Managers.decodeTemp(120) == null);
        check("pack temp: none before an answer", Managers.packTempMinC() == null);
        check("body: open / closed / unknown", Boolean.TRUE.equals(Managers.open(1)) && Boolean.FALSE.equals(Managers.open(0))
                && Managers.open(-1) == null && Managers.open(3) == null);
        check("body: none before the BCM is listened to", Managers.body() == null);
        walkAway();
        dogMode();
        check("car name: IONIQ 6 from the firmware", Hub.carName(Hub.firmwareField("CEEV.CAN.0000.V014.010.250818", 0), null).equals("IONIQ 6")
                && Hub.firmwareField("CEEV.CAN.0000.V014.010.250818", 5).equals("250818"));
        check("car name: Niro, EV by the powertrain, else by the code", Hub.carName("SG2", "ev").equals("Niro EV")
                && Hub.carName("SG2EV", "phev").equals("Niro") && Hub.carName("SG2EV", null).equals("Niro EV")
                && Hub.carName("SG2_E", null).equals("Niro EV") && Hub.carName("SG2", null).equals("Niro")
                && Hub.carName("SG2HEV", null).equals("Niro"));
        String evApp = "com.hkmc.daudio.app.ev3 1000 0 /data/data/x\n", phevApp = "com.hkmc.daudio.app.phev2 1000 0 /data/data/y\n";
        check("powertrain by the car's own app; neither or both: null", "ev".equals(Hub.powertrain(evApp))
                && "phev".equals(Hub.powertrain(phevApp)) && Hub.powertrain("") == null && Hub.powertrain(evApp + phevApp) == null);
        check("car name: unknown model", Hub.carName(Hub.firmwareField("OSPE.USA.0000.V016.010.260903", 0), null).equals("Your car")
                && Hub.firmwareField("", 0).equals("") && Hub.firmwareField(null, 5).equals(""));
        check("energy: Jacob's car", Json.write(Car.Reflect.energy(395928, 1, 18694, 38700))
                .equals("{\"odometerKm\":39592.8,\"packEnergyWh\":37388,\"capacityWh\":77400}"));
        check("energy: miles car converts", Double.valueOf(16.09).equals(Car.Reflect.energy(100, 2, -1, -1).get("odometerKm")));
        check("energy: nothing read: null", Car.Reflect.energy(-1, 1, -1, -1) == null);
        check("trip: signed drive, regen, scales: " + Json.write(Car.Reflect.trip(0xfff6, 100, 50, 3, 2, 7, 20, 5)),
                Json.write(Car.Reflect.trip(0xfff6, 100, 50, 3, 2, 7, 20, 5))
                        .equals("{\"driveWh\":90,\"climateWh\":50,\"electronicsWh\":30,\"batteryCareWh\":207,\"regenWh\":25}"));
        check("trip: LDC 0xff is not reported", Car.Reflect.trip(0, 0, 0, 0xff, 0, 0, 0, 0).get("electronicsWh") == null);
        check("trip: nothing read: null", Car.Reflect.trip(-1, -1, -1, -1, -1, -1, -1, -1) == null);
        check("trip: 0xffff is no value, not 65535 Wh", Car.Reflect.trip(0xffff, 0xffff, 0xffff, 0, 0, 0, 0xffff, 0xffff)
                .get("climateWh") == null && Car.Reflect.trip(0xffff, 0xffff, 0xffff, 0, 0, 0, 0xffff, 0xffff).get("driveWh") == null
                && Car.Reflect.trip(0xffff, 0xffff, 0xffff, 0, 0, 0, 0xffff, 0xffff).get("regenWh") == null);
        check("soc: 0 before the car's data is null", Car.Reflect.soc(0) == null);
        check("unread distance unit: no range, no odometer", Car.Reflect.rangeKm(230, -1, -1) == null
                && Car.Reflect.energy(395928, -1, -1, -1) == null);
        java.util.Map<String, Object> b = new java.util.LinkedHashMap<String, Object>();
        b.put("doors", Arrays.<Object>asList(Boolean.FALSE, Boolean.TRUE, null, Boolean.FALSE));
        b.put("locked", Boolean.FALSE);
        check("body JSON: " + Json.write(b), Json.write(b).equals("{\"doors\":[false,true,null,false],\"locked\":false}"));
    }

    static void control() throws Exception {
        Hub hub = hub(newDir(), new FakeCar(), new FakeCond());
        check("PHONES on an empty store", Ctl.command(hub, "PHONES").equals("{\"phones\":[]}"));
        check("REMOVE of an unknown id", Ctl.command(hub, "REMOVE abc").equals("ERR not_found"));
        check("PAIR_CANCEL", Ctl.command(hub, "PAIR_CANCEL").equals("OK"));
        check("STATE line: " + Ctl.command(hub, "STATE"), Ctl.command(hub, "STATE").startsWith("STATE pairing=closed phones=0"));
        check("COND reads the socket", Ctl.command(hub, "COND").equals("STATE off - -1"));
        check("LOG with a count", Ctl.command(hub, "LOG 5").length() >= 0);
        check("LOG 0 is refused", Ctl.command(hub, "LOG 0").equals("ERR bad_request"));
        check("unknown command", Ctl.command(hub, "UNPAIR").equals("ERR unknown_command"));
        String feats = Ctl.command(hub, "FEATURES");
        check("FEATURES before any status: " + feats, feats.matches("\\{\"condition\":\\{\"at\":[1-9][0-9]*\\},"
                + "\"soc\":\\{\"at\":0,\"has\":false\\},\"charging\":\\{\"at\":0,\"has\":false\\},"
                + "\"body\":\\{\"at\":0,\"has\":false\\}\\}"));
        hub.featureSent("soc", true, 1234);
        hub.featureSent("body", false, 99);
        feats = Ctl.command(hub, "FEATURES");
        check("FEATURES after status: " + feats, feats.contains("\"soc\":{\"at\":1234,\"has\":true}")
                && feats.contains("\"body\":{\"at\":99,\"has\":false}") && feats.contains("\"charging\":{\"at\":0,\"has\":false}"));
        check("FEATURES parses", Json.object(feats).containsKey("condition"));
        final long[] clock = {1000};
        FakeCond fc = new FakeCond();
        Hub timed = new Hub(new Store(newDir()), new FakeCar(), fc, new Hub.Clock() {
            public long now() {
                return clock[0];
            }
        });
        timed.condState();
        fc.state = "STATE active numen 540";
        clock[0] = 2000;
        timed.condState();
        fc.state = "STATE active numen 530";
        clock[0] = 12000;
        check("FEATURES: the lease seconds don't count as a change: " + timed.featuresJson(),
                timed.featuresJson().startsWith("{\"condition\":{\"at\":2000}"));
        fc.state = "STATE active - -1";
        clock[0] = 15000;
        check("FEATURES: a new source does", timed.featuresJson().startsWith("{\"condition\":{\"at\":15000}"));
        check("PAIR_OPEN then CANCEL", Ctl.command(hub, "PAIR_OPEN").startsWith("numen://") && Ctl.command(hub, "PAIR_CANCEL").equals("OK")
                && hub.pairing() == null);
    }

    /** numen.ctl peers: root, system, and the Numen APK's uid from a fake packages.list (any later install counts) */
    static void controlUids() {
        String list = "com.android.settings 1000 0 /data/data/com.android.settings\n"
                + "com.nemesis.numen 10230 0 /data/app/com.nemesis.numen-1/base.apk default:1:-1\n"
                + "com.nemesis.epp 10141 0 /data/data/com.nemesis.epp\n";
        check("packages.list: the app's uid", PackageUid.parse(list, "com.nemesis.numen") == 10230);
        check("packages.list: an unlisted package has no uid", PackageUid.parse(list, "com.nemesis.none") == -1);
        check("packages.list: an empty file has no uid", PackageUid.parse("", "com.nemesis.numen") == -1);
        check("ctl: root and system are accepted", CtlSocket.allowed(0, "") && CtlSocket.allowed(1000, ""));
        check("ctl: the Numen APK's uid is accepted", CtlSocket.allowed(10230, list));
        check("ctl: another app's uid is refused", !CtlSocket.allowed(10141, list));
        check("ctl: a uid that isn't listed is refused", !CtlSocket.allowed(10999, list));
        check("ctl: with no packages.list only root and system", !CtlSocket.allowed(10230, ""));
        String reinstalled = list.replace("10230", "10300");
        check("ctl: a reinstall with a new uid is read from the new list", CtlSocket.allowed(10300, reinstalled)
                && !CtlSocket.allowed(10230, reinstalled));
        check("packages.list: CRLF line endings", PackageUid.parse("com.nemesis.numen 10230 0\r\n", "com.nemesis.numen") == 10230);
        check("packages.list: a prefix of the name is not a match", PackageUid.parse("com.nemesis.numen.dev 10231 0\n", "com.nemesis.numen") == -1);
        check("packages.list: a non-numeric uid is refused", PackageUid.parse("com.nemesis.numen abc 0\n", "com.nemesis.numen") == -1);
        try {
            java.io.File f = java.io.File.createTempFile("packages", ".list");
            f.deleteOnExit();
            java.io.FileWriter w = new java.io.FileWriter(f);
            w.write("com.nemesis.numen 10230 0\n");
            w.close();
            check("admit: the app's uid is accepted from the file", CtlSocket.admit(10230, f.getPath()));
            check("admit: a uid not in the file is refused", !CtlSocket.admit(10999, f.getPath()));
            w = new java.io.FileWriter(f);
            w.write("com.nemesis.numen 10300 0\n");
            w.close();
            check("admit: a reinstalled app is picked up on the unknown uid", CtlSocket.admit(10300, f.getPath()));
            check("admit: the old uid is now refused", !CtlSocket.admit(10230, f.getPath()));
            check("admit: root passes without reading the file", CtlSocket.admit(0, "/nonexistent"));
        } catch (java.io.IOException e) {
            check("admit: temp packages.list written (" + e + ")", false);
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    static Map<String, Object> wbody(boolean door, boolean trunk, Boolean locked) {
        Map<String, Object> b = new java.util.LinkedHashMap<String, Object>();
        b.put("doors", Arrays.<Object>asList(Boolean.valueOf(door), Boolean.FALSE, Boolean.FALSE, Boolean.FALSE));
        b.put("trunk", Boolean.valueOf(trunk));
        b.put("hood", Boolean.FALSE);
        b.put("locked", locked);
        return b;
    }

    static boolean wtick(WalkAway w, int ready, Map<String, Object> body, Integer signal, long now) {
        WalkAway.Inputs in = new WalkAway.Inputs();
        in.ready = ready;
        in.parked = 1;
        in.body = body;
        in.signal = signal;
        in.present = signal != null ? 1 : 0;
        in.now = now;
        return w.tick(in);
    }

    static final Integer NEAR = Integer.valueOf(-45), FAR = Integer.valueOf(-75), WEAK = Integer.valueOf(-66);

    /** off, driven, switched off, a door opened and shut at shut; line -70 */
    static WalkAway walked(long shut, Integer signal) {
        WalkAway w = new WalkAway(null);
        w.setEnabled(true);
        wtick(w, 1, wbody(false, false, Boolean.FALSE), NEAR, 0);
        wtick(w, 0, wbody(true, false, Boolean.FALSE), signal, shut - 1000);
        wtick(w, 0, wbody(false, false, Boolean.FALSE), signal, shut);
        return w;
    }

    static String dogFile(String state, String id, String boot) {
        return "{\"v\":1,\"state\":\"" + state + "\",\"setTempC\":21.0,\"id\":\"" + id + "\",\"at\":1,\"boot\":\"" + boot + "\"}\n";
    }

    static void dogMode() {
        String on = dogFile("armed", "r1", "b1"), off = dogFile("off", "r1", "b1");
        DogMode d = new DogMode("b1");
        check("dog mode: nothing written, not JSON, or another version: null", !d.update("", 1, 0) && !d.update("{\"v\":1,", 1, 0)
                && !d.update("[]", 1, 0) && !d.update(on.replace("\"v\":1", "\"v\":2"), 1, 0) && d.value() == null && !d.armed());
        check("dog mode: armed without a usable id is ignored", !d.update(dogFile("armed", "", "b1"), 1, 0) && d.value() == null);
        check("dog mode: armed with its id and temperature, once", d.update(on, 1, 1000) && !d.update(on, 1, 1500) && d.armed()
                && Json.write(d.value()).equals("{\"state\":\"armed\",\"setTempC\":21.0,\"id\":\"r1\"}"));
        check("dog mode: a failed read changes nothing", !d.update("", 1, 2000) && d.armed());
        check("dog mode: cancelled: off, no id or temperature", d.update(off, 1, 3000)
                && Json.write(d.value()).equals("{\"state\":\"off\",\"setTempC\":null,\"id\":null}"));

        d = new DogMode("b1");
        d.update(on, 1, 0);
        check("dog mode: one odd Ready reading, or unknown ones, don't end it", !d.update(on, 0, 500) && !d.update(on, 1, 1000)
                && !d.update(on, 1, 5000) && !d.update(on, -1, 6000) && d.armed());
        boolean changed = false;
        for (long t = 10000; t < 700000; t += 500) changed |= d.update(on, 0, t);
        check("dog mode: stays armed while the car is off", !changed && d.armed());
        check("dog mode: back in Ready ends it, though the file still says armed", !d.update(on, 1, 700000)
                && d.update(on, 1, 701000) && !d.armed() && !d.update(on, 1, 702000) && !d.update(on, 0, 709000) && !d.armed());
        check("dog mode: a new run counts", d.update(dogFile("armed", "r2", "b1"), 1, 800000) && "r2".equals(d.value().get("id")));

        d = new DogMode("b2");
        check("dog mode: a file from before the restart is off", d.update(on, 1, 0) && !d.armed() && "off".equals(d.value().get("state")));
        d = new DogMode("");
        check("dog mode: no boot id to compare: never armed", d.update(on.replace("b1", ""), 1, 0) && !d.armed());
        d = new DogMode("b1");
        check("dog mode: an impossible temperature is null", d.update(on.replace("21.0", "210"), 1, 0) && d.armed()
                && d.value().get("setTempC") == null);

        Map<String, Object> shut = wbody(false, false, Boolean.FALSE);
        WalkAway w = walked(10000, NEAR);
        boolean locked = false;
        long t = 11000;
        for (; t < 60000; t += 1000) locked |= dogTick(w, shut, FAR, t, true);
        check("walk-away: stands down in Dog Mode", !locked && w.status().contains("state=dog_mode"));
        for (; t < 120000; t += 1000) locked |= dogTick(w, shut, FAR, t, false);
        check("walk-away: Dog Mode over with the car off: no lock until a door opens and shuts", !locked && w.status().contains("state=armed"));
        dogTick(w, wbody(true, false, Boolean.FALSE), NEAR, t, false);
        for (int i = 1; i < 5; i++) dogTick(w, shut, NEAR, t + i * 1000, false);
        for (int i = 5; i < 30; i++) locked |= dogTick(w, shut, FAR, t + i * 1000, false);
        check("walk-away: then it locks as usual", locked);
    }

    static boolean dogTick(WalkAway w, Map<String, Object> body, Integer signal, long now, boolean dog) {
        WalkAway.Inputs in = new WalkAway.Inputs();
        in.ready = 0;
        in.parked = 1;
        in.body = body;
        in.signal = signal;
        in.present = 1;
        in.now = now;
        in.dogMode = dog;
        return w.tick(in);
    }

    static void walkAway() {
        Map<String, Object> shut = wbody(false, false, Boolean.FALSE), open = wbody(true, false, Boolean.FALSE);
        WalkAway w = new WalkAway(null);
        w.setEnabled(true);
        check("walk-away: never before the car was in READY", !wtick(w, 0, shut, FAR, 0) && !wtick(w, 0, shut, FAR, 60000));
        check("walk-away: READY doesn't lock", !wtick(w, 1, shut, FAR, 70000));
        check("walk-away: switched off, phone far, no door opened yet: no lock",
                !wtick(w, 0, shut, FAR, 71000) && !wtick(w, 0, shut, FAR, 90000) && w.status().contains("state=armed"));
        check("walk-away: a door open holds it", !wtick(w, 0, open, FAR, 91000) && w.status().contains("state=door_open"));
        check("walk-away: door shut, phone near: no lock", !wtick(w, 0, shut, NEAR, 92000) && !wtick(w, 0, shut, NEAR, 99000)
                && w.status().contains("state=phone_near"));
        // walking off: the smoothed signal falls through -70 over a few readings
        boolean early = false;
        long t = 100000;
        for (int v : new int[]{-55, -62, -68, -71}) early |= wtick(w, 0, shut, Integer.valueOf(v), t += 1000);
        check("walk-away: not while the signal is still falling", !early);
        boolean locked = false;
        long at = 0;
        for (int i = 0; i < 8 && !locked; i++) {
            locked = wtick(w, 0, shut, Integer.valueOf(-72), t += 1000);
            at = t;
        }
        check("walk-away: locks once the smoothed signal sits below the line (" + w.status() + ")", locked);
        check("walk-away: once", !wtick(w, 0, shut, FAR, at + 1000));
        check("walk-away: stays quiet while locked", !wtick(w, 0, wbody(false, false, Boolean.TRUE), FAR, at + 2000)
                && w.status().contains("state=locked"));
        check("walk-away: unlocked again needs a door to open and shut again",
                !wtick(w, 0, shut, FAR, at + 20000) && !wtick(w, 0, shut, FAR, at + 30000));

        WalkAway q = walked(10000, NEAR);
        boolean ql = false;
        long qt = 10000;
        for (int i = 0; i < 4 && !ql; i++) ql = wtick(q, 0, shut, Integer.valueOf(-90), qt += 1000);
        check("walk-away: far past the line locks quickly (" + (qt - 10000) + " ms)", ql && qt - 10000 <= 4000);

        WalkAway d = walked(10000, NEAR);
        check("walk-away: strong signal then nothing (access point down): never locks",
                !wtick(d, 0, shut, null, 11000) && !wtick(d, 0, shut, null, 30000) && d.status().contains("state=phone_lost_near"));

        WalkAway g = walked(10000, NEAR);
        for (long x = 11000; x <= 16000; x += 1000) wtick(g, 0, shut, WEAK, x);
        check("walk-away: weak signal then nothing: not before 5 s", !wtick(g, 0, shut, null, 17000) && !wtick(g, 0, shut, null, 21000));
        check("walk-away: weak signal then nothing for 5 s: lock", wtick(g, 0, shut, null, 22000));

        WalkAway cab = walked(10000, NEAR);
        cab.phoneAt("192.168.0.121");
        cab.phoneAt("fe80::1%ncm0");
        check("walk-away: only Wi-Fi phones are watched", cab.phones().equals(Arrays.asList("192.168.0.121")));
        cab.cable(true);
        check("walk-away: the status says CarPlay is on the cable", cab.status().endsWith(" wired=1"));
        WalkAway.Inputs cabled = new WalkAway.Inputs();
        cabled.ready = 0; cabled.parked = 1; cabled.body = shut; cabled.present = -1;
        boolean cabLocked = false;
        for (cabled.now = 11000; cabled.now <= 60000; cabled.now += 1000) cabLocked |= cab.tick(cabled);
        check("walk-away: CarPlay on the cable: earlier Wi-Fi phones are forgotten and nothing locks",
                cab.phones().isEmpty() && !cabLocked);
        cab.cable(false);
        cab.phoneAt("192.168.0.121");
        check("walk-away: a phone back on Wi-Fi is watched again", cab.phones().size() == 1 && cab.status().endsWith(" wired=0"));

        WalkAway st = walked(10000, Integer.valueOf(-63));
        for (long x = 11000; x <= 16000; x += 1000) wtick(st, 0, shut, Integer.valueOf(-63), x);
        check("walk-away: steady signal then silence (someone in the car, Wi-Fi dropped): never locks",
                !wtick(st, 0, shut, null, 17000) && !wtick(st, 0, shut, null, 40000) && st.status().contains("state=phone_lost_near"));

        WalkAway lt = new WalkAway(null);
        lt.setEnabled(true);
        WalkAway.Inputs a = new WalkAway.Inputs();
        a.ready = 1; a.parked = 1; a.body = shut; a.signal = NEAR; a.present = 1; a.now = 0; a.doorOpens = 3;
        lt.tick(a);
        a.ready = 0; a.now = 1000;
        lt.tick(a);
        a.doorOpens = 4; a.now = 2000;   // opened and shut between two ticks: the poll never saw it open
        lt.tick(a);
        boolean latched = false;
        for (long x = 3000; x <= 12000 && !latched; x += 1000) {
            a.signal = Integer.valueOf(-90);
            a.now = x;
            latched = lt.tick(a);
        }
        check("walk-away: a quick open and shut between ticks still counts (BCM event count)", latched);

        WalkAway tg = walked(10000, FAR);
        check("walk-away: phone already far when the tailgate shuts: waits 3 s from the shut",
                !wtick(tg, 0, shut, FAR, 11000) && !wtick(tg, 0, shut, FAR, 12000));

        WalkAway u = walked(10000, NEAR);
        check("walk-away: unknown lock state never locks", !wtick(u, 0, wbody(false, false, null), FAR, 11000)
                && !wtick(u, 0, wbody(false, false, null), FAR, 30000));
        WalkAway np = walked(10000, NEAR);
        WalkAway.Inputs none = new WalkAway.Inputs();
        none.ready = 0;
        none.parked = 1;
        none.body = shut;
        none.present = -1;
        none.now = 40000;
        check("walk-away: no phone address known never locks", !np.tick(none) && np.status().contains("state=no_phone"));

        // HMG-API turns the hotspot off while the signal was already falling: a real leaving locks here, this must not
        for (int hmg = 0; hmg < 2; hmg++) {
            WalkAway ho = walked(10000, Integer.valueOf(-50));
            ho.goneMs = WalkAway.GONE_HMG_MS;
            for (int i = 1; i <= 6; i++) wtick(ho, 0, shut, Integer.valueOf(-63), 10000 + i * 1000);
            boolean l = false;
            for (int i = 7; i <= 14; i++) l |= wtick(ho, 0, shut, null, 10000 + i * 1000);   // still reads as the hotspot
            check("walk-away: under HMG-API a silent phone isn't gone within 8 s", !l);
            WalkAway.Inputs no = new WalkAway.Inputs();
            no.ready = 0;
            no.parked = 1;
            no.body = shut;
            no.present = hmg == 0 ? -1 : 0;
            for (int i = 15; i <= 60; i++) {
                no.now = 10000 + i * 1000;
                l |= ho.tick(no);
            }
            check(hmg == 0 ? "walk-away: the hotspot turned off never locks" : "walk-away: a phone that left still locks after 15 s", l == (hmg == 1));
        }

        WalkAway off = new WalkAway(null);
        wtick(off, 1, shut, NEAR, 0);
        wtick(off, 0, open, FAR, 1000);
        check("walk-away: off by default never locks", !wtick(off, 0, shut, FAR, 2000) && !wtick(off, 0, shut, FAR, 20000)
                && off.status().startsWith("WALKAWAY on=0"));
        WalkAway ln = new WalkAway(null);
        ln.setLine(-200);
        check("walk-away: line kept in range", ln.line() == WalkAway.LINE_MIN);
        check("walk-away: strongest of the rssi lines", Integer.valueOf(-48).equals(WalkAway.strongest("aa -60\nbb -48\nbad\ncc 0\n"))
                && WalkAway.strongest("") == null);
        WalkAway ph = new WalkAway(null);
        ph.phoneAt("192.168.0.121");
        ph.phoneAt("192.168.0.121");
        ph.phoneAt("test-peer");
        check("walk-away: watches each phone address once, IPv4 only", ph.phones().equals(Arrays.asList("192.168.0.121")));
    }
}
