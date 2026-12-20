package numen;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One connection to a phone (docs/protocol.md): the handshake (hello, auth, auth_ok, and pairing when a QR is open),
 * then the session: status diffs with a heartbeat, subscribe, condition, condition_stop, unpair and ping.
 */
final class Link {
    static final int VERSION = 1;
    static final String PKG = "1.0.0", MODEL = "CEEV", CAN = "250818";
    static final long HEARTBEAT_MS = 5000, CHECK_MS = 250, STATE_MS = 2000, RESEND_MS = 5000;
    static final String[] GROUPS = {"soc", "packTemp", "range", "charging", "body", "occupancy", "condition"};

    private final Hub hub;
    private final Hub.Clock clock;
    private volatile boolean authed;

    /** true once auth_ok has been sent: the daemon drops a connection that has not got this far in time */
    boolean authenticated() {
        return authed;
    }
    private static final Object CLOSED = new Object();

    Link(Hub hub) {
        this.hub = hub;
        this.clock = hub.clock;
    }

    /** one connection. tryPhone is the stored phone the hello names (null while pairing). Returns when the link ends. */
    void run(InputStream in, OutputStream out, Store.Phone tryPhone) throws IOException {
        Hub.Pairing pairing = hub.pairing();
        byte[] carId = hub.store.carId();
        byte[] nc = Crypto.random(16);
        Map<String, Object> hello = new LinkedHashMap<String, Object>();
        hello.put("t", "hello");
        hello.put("v", VERSION);
        hello.put("car", Base64.encode(carId));
        hello.put("phone", pairing == null && tryPhone != null ? tryPhone.id : null);
        hello.put("pair", pairing == null ? null : Base64.encode(pairing.id));
        hello.put("nc", Base64.encode(nc));
        hello.put("pkg", PKG);
        hello.put("model", MODEL);
        hello.put("can", CAN);
        hello.put("name", Hub.carName());
        hello.put("caps", caps());
        Wire.write(out, Crypto.bytes(Json.write(hello)));

        Map<String, Object> auth = Json.object(text(Wire.read(in)));
        if (!"auth".equals(auth.get("t"))) throw new IOException("expected auth");
        byte[] np = Base64.decode(str(auth, "np"));
        byte[] phoneId = Base64.decode(str(auth, "phone"));
        byte[] mac = Base64.decode(str(auth, "mac"));
        if (np.length != 16 || phoneId.length != 16) throw new IOException("auth sizes");
        String id = Base64.encode(phoneId);
        String name = str(auth, "name") == null ? "iPhone" : str(auth, "name").replaceAll("\\p{Cntrl}", "?");
        if (name.length() > 64) name = name.substring(0, 64);

        byte[] k;
        Store.Phone stored = null;
        if (pairing != null) {
            if (hub.store.full() && hub.store.phone(id) == null) {
                error(out, "full", null);
                return;
            }
            k = pairing.s;
        } else {
            stored = hub.store.phone(id);
            if (stored == null) {
                error(out, "unknown_phone", null);
                return;
            }
            k = stored.key;
        }
        if (pairing != null && hub.pairing() == null && hub.paused()) {
            error(out, "pair_paused", null);
            return;
        }
        if (pairing != null && hub.pairing() == null) {
            error(out, "pair_expired", null);
            return;
        }
        if (!Crypto.same(Crypto.phoneAuthMac(k, nc, np), mac)) {
            hub.authFailed();
            Daemon.log("auth failed");
            return;
        }
        Map<String, Object> ok = new LinkedHashMap<String, Object>();
        ok.put("t", "auth_ok");
        ok.put("mac", Base64.encode(Crypto.carAuthMac(k, nc, np)));
        Wire.write(out, Crypto.bytes(Json.write(ok)));
        authed = true;

        Wire.Session ses = new Wire.Session(Crypto.sessionKey(k, nc, np), Wire.DIR_CAR, Wire.DIR_PHONE);
        long now = clock.now();
        if (pairing != null) {
            Store.Phone ph = new Store.Phone(id, name, Crypto.linkKey(pairing.s, nc, np, carId, phoneId), now);
            if (!hub.store.put(ph)) {
                error(out, "full", null);
                return;
            }
            hub.endPairing(pairing);
            stored = ph;
            Map<String, Object> paired = new LinkedHashMap<String, Object>();
            paired.put("t", "paired");
            paired.put("car", Base64.encode(carId));
            paired.put("name", Hub.carName());
            Wire.write(out, ses.seal(Json.write(paired)));
            Daemon.log("paired " + name);
        } else {
            hub.store.touch(stored, now);
            Daemon.log("connected to " + stored.name);
        }
        new Session(hub, ses, stored, out).run(in);
    }

    private List<Object> caps() {
        List<Object> c = new ArrayList<Object>();
        if (hub.car.indicator() >= 0) c.add("condition");
        return c;
    }

    private static void error(OutputStream out, String code, String id) throws IOException {
        Map<String, Object> e = new LinkedHashMap<String, Object>();
        e.put("t", "error");
        e.put("code", code);
        e.put("id", id);
        Wire.write(out, Crypto.bytes(Json.write(e)));
    }

    static String text(byte[] b) throws IOException {
        return new String(b, "UTF-8");
    }

    static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof String ? (String) v : null;
    }

    static boolean validId(String s) {
        if (s == null || s.length() < 1 || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    /** the session after auth_ok: one reader thread turns frames into messages; this thread sends and checks the car */
    static final class Session {
        private final Hub hub;
        private final Wire.Session ses;
        private final Store.Phone phone;
        private final OutputStream out;
        private final BlockingQueue<Object> inbox = new LinkedBlockingQueue<Object>();
        private final Map<String, String> last = new HashMap<String, String>();
        private boolean subscribed, wasReady;
        private String[] fields = GROUPS;
        private long minInterval = 1000, lastStatus, lastSent, stateAt;
        private Map<String, Object> cond = offCondition();
        private Charge charge;

        /** the condition the phone asked for: its id, mode, when it started, and the values last sent */
        private static final class Charge {
            final String id, mode;
            final long startedAt;
            final int etaSec, distanceM, leaseSec;
            long sentAt;

            Charge(String id, String mode, long startedAt, int etaSec, int distanceM, int leaseSec) {
                this.id = id;
                this.mode = mode;
                this.startedAt = startedAt;
                this.etaSec = etaSec;
                this.distanceM = distanceM;
                this.leaseSec = leaseSec;
            }
        }

        Session(Hub hub, Wire.Session ses, Store.Phone phone, OutputStream out) {
            this.hub = hub;
            this.ses = ses;
            this.phone = phone;
            this.out = out;
        }

        void run(final InputStream in) throws IOException {
            Thread reader = new Thread("numen-reader") {
                public void run() {
                    try {
                        while (true) inbox.add(Json.object(ses.open(Wire.read(in))));
                    } catch (Exception e) {
                        inbox.add(CLOSED);
                    }
                }
            };
            reader.setDaemon(true);
            reader.start();
            long now = hub.clock.now();
            lastSent = now;
            wasReady = hub.car.ready() == 1;
            try {
                loop();
            } finally {
                // the link is gone: a charge the phone asked for ends now, not when its lease runs out
                if (charge != null) release(charge.id);
                charge = null;
            }
        }

        private void loop() throws IOException {
            long now;
            while (true) {
                Object m = poll();
                now = hub.clock.now();
                if (m == CLOSED) return;
                if (m != null) {
                    if (!message((Map<?, ?>) m)) return;
                }
                if (hub.store.phone(phone.id) == null) return;   // removed by the control socket
                int ready = hub.car.ready();
                if (wasReady && ready == 0) {
                    // the final full status, then the shutdown; the car is leaving Ready
                    if (subscribed) status(now, true);
                    send(obj("t", "shutdown", "reason", "ignition_off"), now);
                    return;
                }
                if (ready == 1) wasReady = true;
                tickCharge(now);
                if (subscribed) {
                    if (now - stateAt >= STATE_MS) refreshCondition(now);
                    status(now, false);
                }
                if (now - lastSent >= HEARTBEAT_MS) {
                    send(subscribed ? obj("t", "status") : obj("t", "pong"), now);
                }
            }
        }

        private Object poll() throws IOException {
            try {
                return inbox.poll(CHECK_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
        }

        /** a message from the phone; false ends the link */
        private boolean message(Map<?, ?> m) throws IOException {
            long now = hub.clock.now();
            String t = (String) m.get("t");
            if ("subscribe".equals(t)) {
                subscribed = true;
                last.clear();
                lastStatus = 0;
                fields = fieldList(m.get("fields"));
                Object mi = m.get("minIntervalMs");
                if (mi instanceof Number) minInterval = Math.max(200, Math.min(60000, ((Number) mi).longValue()));
                refreshCondition(now);
                status(now, false);
            } else if ("condition".equals(t)) {
                condition(m, now);
            } else if ("condition_stop".equals(t)) {
                String id = (String) m.get("id");
                if (validId(id)) release(id);
                if (charge != null && charge.id.equals(id)) charge = null;
            } else if ("unpair".equals(t)) {
                hub.store.remove(phone.id);
                Daemon.log("unpaired by " + phone.name);
                return false;
            } else if ("ping".equals(t)) {
                send(obj("t", "pong"), now);
            }
            return true;
        }

        private void condition(Map<?, ?> m, long now) throws IOException {
            String id = (String) m.get("id"), mode = (String) m.get("mode");
            Object eta = m.get("etaSec"), dist = m.get("distanceM"), lease = m.get("leaseSec");
            if (!validId(id) || !("now".equals(mode) || "charger".equals(mode)) || !(eta instanceof Number)
                    || !(dist instanceof Number) || !(lease instanceof Number)) {
                error("bad_request", id);
                return;
            }
            int etaSec = clampInt(((Number) eta).longValue()), distanceM = clampInt(((Number) dist).longValue());
            int leaseSec = clampInt(((Number) lease).longValue());
            if (etaSec < 0 || distanceM < 0 || leaseSec < 1 || leaseSec > 3600) {
                error("bad_request", id);
                return;
            }
            if (hub.car.ready() == 0) {
                error("not_ready", id);
                return;
            }
            if (hub.car.setting() == 1) {
                error("setting_off", id);
                return;
            }
            if (charge != null && !charge.id.equals(id)) {
                release(charge.id);
                charge = null;
            }
            Charge c = new Charge(id, mode, now, etaSec, distanceM, leaseSec);
            String err = request(c, now);
            if (err != null) {
                error(err, id);
                return;
            }
            charge = c;
            refreshCondition(now);
        }

        /** REQ to EV Routing with the values left (km from the distance scaled by the time left); null on OK */
        private String request(Charge c, long now) {
            long remain = remaining(c, now);
            double frac = c.etaSec == 0 ? 1.0 : (double) remain / c.etaSec;
            int km = (int) Math.ceil(c.distanceM * frac / 1000.0);
            int min = (int) Math.ceil(remain / 60.0);
            try {
                String r = hub.cond.request(c.id, km, min, c.leaseSec);
                c.sentAt = now;
                return r.equals("OK") ? null : "condition_unavailable";
            } catch (IOException e) {
                return "condition_unavailable";
            }
        }

        private long remaining(Charge c, long now) {
            if (!"charger".equals(c.mode)) return c.etaSec;
            return Math.max(0, c.etaSec - (now - c.startedAt) / 1000);
        }

        /** a charger stop counts down on its own: the values are sent again every 5 s, and the request ends at zero */
        private void tickCharge(long now) {
            if (charge == null || !"charger".equals(charge.mode)) return;
            if (remaining(charge, now) <= 0) {
                release(charge.id);
                charge = null;
                return;
            }
            if (now - charge.sentAt >= RESEND_MS) request(charge, now);
        }

        private void release(String id) {
            try {
                hub.cond.release(id);
            } catch (IOException e) {
                // the socket is gone: nothing to end, the lease runs out
            }
        }

        private void refreshCondition(long now) {
            stateAt = now;
            try {
                cond = parseState(hub.cond.state());
            } catch (IOException e) {
                cond = offCondition();
            }
        }

        /** "STATE <state> <source|-> <leaseEndsSec|-1>" as the status's condition */
        static Map<String, Object> parseState(String line) {
            String[] f = line.split(" ");
            if (f.length != 4 || !f[0].equals("STATE")) return offCondition();
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("state", f[1]);
            m.put("source", source(f[2]));
            m.put("leaseEndsSec", f[3].equals("-1") ? null : Long.valueOf(f[3]));
            return m;
        }

        static String source(String s) {
            if (s.equals("carplay")) return "apple_maps";
            if (s.equals("aa")) return "android_auto";
            if (s.equals("numen")) return "numen";
            return null;
        }

        static Map<String, Object> offCondition() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("state", "off");
            m.put("source", null);
            m.put("leaseEndsSec", null);
            return m;
        }

        /** the status keys for the subscription: ready and gear always; the car reads none of the others yet */
        private Map<String, Object> statusValues() {
            Map<String, Object> s = new LinkedHashMap<String, Object>();
            int r = hub.car.ready();
            s.put("ready", r == -1 ? null : Boolean.valueOf(r == 1));
            s.put("gear", hub.car.gear());
            for (String f : fields) {
                if (f.equals("condition")) s.put("condition", cond);
                else if (f.equals("soc")) s.put("soc", null);
                else if (f.equals("packTemp")) {
                    s.put("packTempMinC", null);
                    s.put("packTempMaxC", null);
                } else if (f.equals("range")) s.put("rangeKm", null);
                else if (f.equals("charging")) s.put("charging", null);
                else if (f.equals("body")) s.put("body", null);
                else if (f.equals("occupancy")) s.put("occupancy", null);
            }
            return s;
        }

        /**
         * The keys changed since the last status (the first after a subscription is full). fin sends every key, as the
         * final status before a shutdown, and ignores the interval.
         */
        private void status(long now, boolean fin) throws IOException {
            Map<String, Object> s = statusValues();
            Map<String, Object> changed = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, Object> e : s.entrySet()) {
                if (fin || !Json.write(e.getValue()).equals(last.get(e.getKey()))) changed.put(e.getKey(), e.getValue());
            }
            if (changed.isEmpty() || (!fin && now - lastStatus < minInterval)) return;
            for (Map.Entry<String, Object> e : changed.entrySet()) last.put(e.getKey(), Json.write(e.getValue()));
            Map<String, Object> msg = new LinkedHashMap<String, Object>();
            msg.put("t", "status");
            msg.putAll(changed);
            lastStatus = now;
            send(msg, now);
        }

        private void error(String code, String id) throws IOException {
            Map<String, Object> e = new LinkedHashMap<String, Object>();
            e.put("t", "error");
            e.put("code", code);
            e.put("id", id);
            send(e, hub.clock.now());
        }

        private void send(Map<String, Object> msg, long now) throws IOException {
            Wire.write(out, ses.seal(Json.write(msg)));
            lastSent = now;
        }

        private static Map<String, Object> obj(String... kv) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
            return m;
        }

        private static String[] fieldList(Object o) {
            if (!(o instanceof List)) return GROUPS;
            List<String> out = new ArrayList<String>();
            for (Object f : (List<?>) o) if (f instanceof String) out.add((String) f);
            return out.toArray(new String[out.size()]);
        }

        private static int clampInt(long v) {
            return v < 0 ? -1 : (int) Math.min(v, Integer.MAX_VALUE);
        }
    }
}
