package numen;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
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
        base64();
        primitives();
        json();
        framing();
        discovery();
        pairingFlow();
        reconnectFlow();
        unknownPhone();
        authLockout();
        pairingRefused();
        store();
        control();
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
    }

    static final class FakeCond implements Cond {
        final List<String> calls = new ArrayList<String>();
        boolean missing;
        String state = "STATE off - -1";

        public String request(String id, int km, int min, int leaseSec) throws IOException {
            if (missing) throw new IOException("no socket");
            calls.add("REQ " + id + " " + km + " " + min + " " + leaseSec);
            return "OK";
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
    }

    /** a byte pipe with the write end's close as end of stream */
    static final class Pipe {
        private static final int EOF = -1;
        private final LinkedBlockingQueue<Integer> q = new LinkedBlockingQueue<Integer>();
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
                int v;
                v = take(q);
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
    static Thread link(final Hub hub, final InputStream in, final OutputStream out, final Store.Phone tryPhone,
                       final Throwable[] ended) {
        Thread t = new Thread() {
            public void run() {
                try {
                    new Link(hub).run(in, out, tryPhone);
                } catch (Throwable e) {
                    ended[0] = e;
                }
            }
        };
        t.start();
        return t;
    }

    static Map<String, Object> read(InputStream in) throws IOException {
        return Json.object(new String(Wire.read(in), "UTF-8"));
    }

    static void send(OutputStream out, Map<String, Object> m) throws IOException {
        Wire.write(out, Crypto.bytes(Json.write(m)));
    }

    /** the fake clock moves in steps with a ping each, as a phone that is still there would send */
    static void advance(Wire.Session ses, Pipe toPhone, Pipe toHu, long ms) throws Exception {
        for (long done = 0; done < ms; done += 25000) {
            T += Math.min(25000, ms - done);
            sendS(ses, toHu.out, map("t", "ping"));
            settle();
            readUntil(ses, toPhone, "pong", null, null);
        }
    }

    /** lets the daemon thread handle what was just sent (it runs on its own thread) */
    static void settle() throws InterruptedException {
        Thread.sleep(300);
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

    /** the phone's half of one handshake: answers the hello with an auth using key k, returns the auth_ok (or error) */
    static Map<String, Object> phoneAuth(Pipe toPhone, Pipe toHu, byte[] k, byte[] phoneId, String name,
                                         Map<String, Object> hello) throws IOException {
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        Map<String, Object> auth = map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", name,
                "mac", b64(Crypto.phoneAuthMac(k, nc, np)));
        send(toHu.out, auth);
        return read(toPhone.in);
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
        check("decode takes both alphabets", java.util.Arrays.equals(Base64.decode("-_8"), hi)
                && java.util.Arrays.equals(Base64.decode("+/8="), hi));
    }

    static void primitives() {
        byte[] key = new byte[20];
        java.util.Arrays.fill(key, (byte) 0x0b);
        check("HMAC-SHA256 RFC 4231 case 1", hex(Crypto.hmac(key, Crypto.bytes("Hi There")))
                .equals("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7"));
        byte[] ikm = new byte[22], salt = new byte[13], info = new byte[10];
        java.util.Arrays.fill(ikm, (byte) 0x0b);
        for (int i = 0; i < 13; i++) salt[i] = (byte) i;
        for (int i = 0; i < 10; i++) info[i] = (byte) (0xf0 + i);
        check("HKDF-SHA256 RFC 5869 case 1", hex(Crypto.hkdf(ikm, salt, info, 42))
                .equals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"));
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
        check("frame header is u32 big-endian", java.util.Arrays.equals(bo.toByteArray(), new byte[]{0, 0, 0, 3, 1, 2, 3}));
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
        check("ARP: complete wlan0 entries only: " + Discovery.parseArp(arp), Discovery.parseArp(arp)
                .equals(java.util.Arrays.asList("192.168.43.1", "192.168.43.7")));
        check("leases: the address column", Discovery.parseLeases("1700000 aa:bb 192.168.43.20 iphone *\n")
                .equals(java.util.Arrays.asList("192.168.43.20")));
    }

    /** the whole pairing: QR, hello with pair and no phone, auth with s, auth_ok, the stored L and the paired frame */
    static void pairingFlow() throws Exception {
        File dir = newDir();
        FakeCar car = new FakeCar();
        FakeCond cond = new FakeCond();
        Hub hub = hub(dir, car, cond);
        String qr = hub.openPairing();
        check("PAIR_OPEN gives a QR payload: " + qr.substring(0, 24) + "...", qr.startsWith("numen://pair?v=1&car="));
        Map<String, String> q = query(qr.substring(qr.indexOf('?') + 1));
        byte[] s = Base64.decode(q.get("s"));
        byte[] pid = Base64.decode(q.get("p"));
        check("QR carries the car id, an 8-byte pairId, a 32-byte s, the name", java.util.Arrays.equals(Base64.decode(q.get("car")),
                hub.store.carId()) && pid.length == 8 && s.length == 32 && q.get("name").equals("IONIQ%206"));

        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, null, ended);
        Map<String, Object> hello = read(toPhone.in);
        check("hello: pair set, phone null, the car's id and caps", "hello".equals(hello.get("t"))
                && b64(pid).equals(hello.get("pair")) && hello.get("phone") == null
                && b64(hub.store.carId()).equals(hello.get("car")) && hello.get("caps").toString().equals("[condition]"));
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
                && "IONIQ 6".equals(paired.get("name")));
        byte[] L = Crypto.linkKey(s, nc, np, hub.store.carId(), phoneId);
        Store.Phone stored = hub.store.phone(b64(phoneId));
        check("stored: name and L = HKDF over s, nc, np and the two ids", stored != null && stored.name.equals("Test iPhone")
                && java.util.Arrays.equals(stored.key, L));
        check("the pairing is single use", hub.pairing() == null);
        toHu.out.close();
        t.join(5000);
        check("the link ends when the phone closes: " + ended[0], !t.isAlive() && ended[0] == null);
        check("phones.json written with the phone", new File(dir, "phones.json").exists());
    }

    /** a stored phone connects: hello names it, auth with L, then subscribe, status, condition, charge and shutdown */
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
        Thread t = link(hub, toHu.in, toPhone.out, hub.store.phone(b64(phoneId)), ended);
        Map<String, Object> hello = read(toPhone.in);
        check("hello names the stored phone, no pair", b64(phoneId).equals(hello.get("phone")) && hello.get("pair") == null);
        byte[] nc = unb64(hello.get("nc"));
        byte[] np = Crypto.random(16);
        send(toHu.out, map("t", "auth", "np", b64(np), "phone", b64(phoneId), "name", "Jacob's iPhone",
                "mac", b64(Crypto.phoneAuthMac(L, nc, np))));
        Map<String, Object> ok = read(toPhone.in);
        check("auth_ok with the MAC over L", "auth_ok".equals(ok.get("t")) && b64(Crypto.carAuthMac(L, nc, np)).equals(ok.get("mac")));
        Wire.Session ses = new Wire.Session(Crypto.sessionKey(L, nc, np), Wire.DIR_PHONE, Wire.DIR_CAR);

        sendS(ses, toHu.out, map("t", "subscribe", "fields", java.util.Arrays.asList("soc", "condition"), "minIntervalMs", 1000));
        settle();
        Map<String, Object> full = Json.object(ses.open(Wire.read(toPhone.in)));
        check("first status after subscribe is full: " + Json.write(full), "status".equals(full.get("t"))
                && full.containsKey("ready") && full.containsKey("gear") && full.containsKey("soc")
                && !full.containsKey("rangeKm") && full.containsKey("condition"));
        check("ready true and the unknown values null", Boolean.TRUE.equals(full.get("ready")) && full.get("soc") == null);

        sendS(ses, toHu.out, map("t", "ping"));
        settle();
        check("ping answered with pong", "pong".equals(Json.object(ses.open(Wire.read(toPhone.in))).get("t")));

        sendS(ses, toHu.out, map("t", "condition", "id", "trip-1", "mode", "now", "etaSec", 1200, "distanceM", 38000, "leaseSec", 600));
        settle();
        check("condition: REQ with km (rounded up), minutes and lease: " + cond.calls,
                cond.calls.contains("REQ trip-1 38 20 600"));
        cond.missing = true;
        sendS(ses, toHu.out, map("t", "condition", "id", "trip-2", "mode", "now", "etaSec", 60, "distanceM", 1000, "leaseSec", 60));
        settle();
        Map<String, Object> err = Json.object(ses.open(Wire.read(toPhone.in)));
        check("socket missing: condition_unavailable", "error".equals(err.get("t")) && "condition_unavailable".equals(err.get("code"))
                && "trip-2".equals(err.get("id")));
        cond.missing = false;

        T += 5000;
        Map<String, Object> hb = Json.object(ses.open(Wire.read(toPhone.in)));
        check("heartbeat in 5 s: status", "status".equals(hb.get("t")));

        sendS(ses, toHu.out, map("t", "condition", "id", "charge-1", "mode", "charger", "etaSec", 600, "distanceM", 10000, "leaseSec", 60));
        settle();
        advance(ses, toPhone, toHu, 300000);
        check("charger: the values are sent again with the time left: " + cond.calls,
                cond.calls.contains("REQ charge-1 5 5 60"));
        advance(ses, toPhone, toHu, 300000);
        check("charger: released at zero: " + cond.calls, cond.calls.contains("REL charge-1"));

        sendS(ses, toHu.out, map("t", "condition_stop", "id", "trip-1"));
        settle();
        Thread.sleep(300);
        check("condition_stop releases it", cond.calls.contains("REL trip-1"));

        car.ready = 0;
        T += 5000;
        Map<String, Object> fin = readUntil(ses, toPhone, "status", "ready", Boolean.FALSE);
        check("ready false: final full status: " + Json.write(fin), fin.containsKey("soc") && fin.containsKey("condition"));
        Map<String, Object> bye = readUntil(ses, toPhone, "shutdown", null, null);
        check("then shutdown ignition_off", "shutdown".equals(bye.get("t")) && "ignition_off".equals(bye.get("reason")));
        t.join(5000);
        check("the link ends after the shutdown: " + ended[0], !t.isAlive() && ended[0] == null);
        check("lastSeen is the connect time", hub.store.phone(b64(phoneId)).lastSeen == t0);
    }

    static void unknownPhone() throws Exception {
        File dir = newDir();
        Hub hub = hub(dir, new FakeCar(), new FakeCond());
        Pipe toPhone = new Pipe(), toHu = new Pipe();
        Throwable[] ended = new Throwable[1];
        Thread t = link(hub, toHu.in, toPhone.out, null, ended);
        Map<String, Object> hello = read(toPhone.in);
        Map<String, Object> reply = phoneAuth(toPhone, toHu, Crypto.random(32), Crypto.random(16), "x", hello);
        check("unknown phone: error unknown_phone", "error".equals(reply.get("t")) && "unknown_phone".equals(reply.get("code")));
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
            Thread t = link(hub, toHu.in, toPhone.out, null, new Throwable[1]);
            Map<String, Object> hello = read(toPhone.in);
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
        check("not in Park: PAIR_OPEN refused", h2.openPairing().equals("ERR not_park"));
        car.gear = null;
        check("gear unknown on this car: allowed", h2.openPairing().startsWith("numen://"));
    }

    static void store() throws IOException {
        File dir = newDir();
        Store s = new Store(dir);
        byte[] id = Crypto.random(16);
        s.put(new Store.Phone(b64(id), "one", Crypto.random(32), T));
        s.put(new Store.Phone(b64(id), "one again", Crypto.random(32), T));
        check("same phoneId replaces the entry", s.phones().size() == 1 && s.phones().get(0).name.equals("one again"));
        Store back = new Store(dir);
        check("phones.json reloads", back.phones().size() == 1 && back.phones().get(0).name.equals("one again")
                && java.util.Arrays.equals(back.phones().get(0).key, s.phones().get(0).key));
        check("car id is kept across restarts", java.util.Arrays.equals(back.carId(), s.carId()));
        check("phones.json is owner-only: " + permissions(new File(dir, "phones.json")),
                permissions(new File(dir, "phones.json")).equals("rw-------"));
        check("remove forgets it", s.remove(b64(id)) && s.phones().isEmpty());
    }

    /** the next frame of the type, skipping heartbeats; with a key, also the value it must have */
    static Map<String, Object> readUntil(Wire.Session ses, Pipe toPhone, String type, String key, Object value) throws IOException {
        while (true) {
            Map<String, Object> m = Json.object(ses.open(Wire.read(toPhone.in)));
            if (type.equals(m.get("t")) && (key == null || value == null ? true : value.equals(m.get(key)))) return m;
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

    static void control() throws Exception {
        Hub hub = hub(newDir(), new FakeCar(), new FakeCond());
        check("PHONES on an empty store", Ctl.command(hub, "PHONES").equals("{\"phones\":[]}"));
        check("REMOVE of an unknown id", Ctl.command(hub, "REMOVE abc").equals("ERR not_found"));
        check("PAIR_CANCEL", Ctl.command(hub, "PAIR_CANCEL").equals("OK"));
        check("STATE line: " + Ctl.command(hub, "STATE"), Ctl.command(hub, "STATE").startsWith("STATE pairing=closed phones=0"));
        check("unknown command", Ctl.command(hub, "UNPAIR").equals("ERR unknown_command"));
        check("PAIR_OPEN then CANCEL", Ctl.command(hub, "PAIR_OPEN").startsWith("numen://") && Ctl.command(hub, "PAIR_CANCEL").equals("OK")
                && hub.pairing() == null);
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}
