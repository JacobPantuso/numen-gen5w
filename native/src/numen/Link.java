package numen;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One connection to a phone (docs/protocol.md, rev 2): the handshake (hello, auth, auth_ok, and pairing when a QR is
 * open), then the session: status diffs, the heartbeat, subscribe, condition, condition_stop, unpair and ping.
 */
final class Link {
    static final int VERSION = 1;
    /** the package version (svc/numen.sh exports it from NEMESIS.data), and the unit's model and firmware date */
    static final String PKG = env("NUMEN_VERSION", "unknown"), MODEL = Hub.firmwareField(0), CAN = Hub.firmwareField(5);

    static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.trim().isEmpty() ? fallback : v.trim();
    }
    /** the phone is dropped after this long without a frame from it (its pings come every 5 s) */
    static final long SILENCE_MS = 15000, HEARTBEAT_MS = 4000, SESSION_MS = 20000, HANDSHAKE_MS = 10000;
    static final long CHECK_MS = 250, POLL_MS = 1000, STATE_MS = 2000, STATUS_MS = 1000, CHARGE_RESEND_MS = 5000;
    static final long MINUTE_MS = 60000;
    static final int MAX_LEASE_SEC = 1800, MAX_ETA_SEC = 14400, MAX_ID = 50;
    static final String[] GROUPS = {"soc", "packTemp", "range", "charging", "body", "occupancy", "condition", "energy", "trip",
            "dogMode"};

    private final Hub hub;
    private volatile boolean authed;

    Link(Hub hub) {
        this.hub = hub;
    }

    /** true once auth_ok has been sent: the daemon gives a connection that has not got this far a short time */
    boolean authenticated() {
        return authed;
    }

    /**
     * One connection. sock is the socket (null in the tests): its timeout is set for the session once auth_ok is out.
     * Returns when the link ends; throws on a broken handshake (the caller logs it).
     */
    void run(InputStream in, OutputStream out, String peer, Socket sock) throws IOException {
        Hub.Pairing pairing = hub.pairing();
        // false: made outside READY because some stored phone keeps its link there, which this one may not
        boolean usual = pairing != null || hub.car.ready() != 0;
        byte[] carId = hub.store.carId();
        byte[] nc = Crypto.random(16);
        Map<String, Object> hello = new LinkedHashMap<String, Object>();
        hello.put("t", "hello");
        hello.put("v", VERSION);
        hello.put("car", Base64.encode(carId));
        hello.put("pair", pairing == null ? null : Base64.encode(pairing.id));
        hello.put("nc", Base64.encode(nc));
        hello.put("pkg", PKG);
        hello.put("model", MODEL);
        hello.put("can", CAN);
        hello.put("name", Hub.carName());
        hello.put("powertrain", Hub.powertrain());
        hello.put("caps", caps());
        Wire.write(out, Crypto.bytes(Json.write(hello)));
        Log.i("link", "hello to " + peer + ", pairing " + (pairing == null ? "closed" : "open"));

        Map<String, Object> auth = Json.object(text(Wire.read(in)));
        if (!"auth".equals(auth.get("t"))) throw new IOException("handshake: expected auth");
        byte[] np = Base64.decode(str(auth, "np"));
        byte[] phoneId = Base64.decode(str(auth, "phone"));
        if (np.length != 16 || phoneId.length != 16) throw new IOException("handshake: auth fields have the wrong size");
        byte[] mac = Base64.decode(str(auth, "mac"));
        String id = Base64.encode(phoneId);
        String name = str(auth, "name") == null ? "iPhone" : str(auth, "name").replaceAll("\\p{Cntrl}", "?");
        if (name.length() > 64) name = name.substring(0, 64);

        // the key: a stored phone checks L (also while pairing is open) and, while pairing is open, s: a match on s
        // re-pairs (same phoneId, the entry is replaced). An unknown phone uses s while pairing is open.
        Store.Phone stored = hub.store.phone(id);
        Hub.Pairing open = hub.pairing();
        boolean newPhone = stored == null, repair = false;
        byte[] k;
        if (newPhone) {
            if (open == null) {
                String why = pairing != null ? (hub.paused() ? "pair_paused" : "pair_expired") : "unknown_phone";
                Log.w("link", "auth refused from " + peer + ": " + why + " (phone " + Hub.shortId(id) + ")");
                error(out, why, null);
                return;
            }
            if (hub.store.full()) {
                Log.w("pair", "auth refused from " + peer + ": full (4 phones)");
                error(out, "full", null);
                return;
            }
            k = open.s;
            if (!Crypto.same(Crypto.phoneAuthMac(k, nc, np), mac)) {
                hub.authFailed("pair mismatch (the phone's key is not the QR's)");
                return;
            }
        } else if (Crypto.same(Crypto.phoneAuthMac(stored.key, nc, np), mac)) {
            k = stored.key;
        } else if (open != null && Crypto.same(Crypto.phoneAuthMac(open.s, nc, np), mac)) {
            k = open.s;
            repair = true;
        } else {
            if (open == null && pairing != null) {
                // the QR was open at hello and has ended since: say so, and it is not a failed auth
                String why = hub.paused() ? "pair_paused" : "pair_expired";
                Log.w("pair", "auth from " + peer + " after the QR ended: " + why + " (phone " + Hub.shortId(id) + ")");
                error(out, why, null);
                return;
            }
            hub.authFailed("bad mac from a stored phone");
            return;
        }
        Map<String, Object> ok = new LinkedHashMap<String, Object>();
        ok.put("t", "auth_ok");
        ok.put("mac", Base64.encode(Crypto.carAuthMac(k, nc, np)));
        Wire.write(out, Crypto.bytes(Json.write(ok)));
        authed = true;
        Log.i("link", "auth ok: " + (newPhone ? "new phone, pairing" : repair ? "re-pairing " + stored.name
                : "stored phone " + stored.name) + " (" + Hub.shortId(id) + ")");

        Wire.Session ses = new Wire.Session(Crypto.sessionKey(k, nc, np), Wire.DIR_CAR, Wire.DIR_PHONE);
        long now = hub.clock.now();
        Store.Phone phone;
        if (newPhone || repair) {
            Store.Phone ph = new Store.Phone(id, name, Crypto.linkKey(open.s, nc, np, carId, phoneId), now);
            int how;
            try {
                how = hub.store.put(ph);
            } catch (IOException e) {
                how = Store.FULL;
                Log.e("store", "phone not stored: " + Log.describe(e));
            }
            if (how == Store.FULL) {
                // a failure after auth_ok is a session frame: the phone sees why the pairing did not finish
                Wire.write(out, ses.seal(Json.write(error("store_failed", null))));
                return;
            }
            hub.stored(ph, how);
            hub.endPairing(open, ph, how);
            if (repair) Log.i("pair", "re-paired " + ph.name + " (" + Hub.shortId(id) + ")");
            Map<String, Object> paired = new LinkedHashMap<String, Object>();
            paired.put("t", "paired");
            paired.put("car", Base64.encode(carId));
            paired.put("name", Hub.carName());
            Wire.write(out, ses.seal(Json.write(paired)));
            phone = ph;
        } else {
            try {
                hub.store.touch(stored, now);
            } catch (IOException e) {
                Log.w("store", "last seen not saved: " + Log.describe(e));
            }
            Log.i("link", "connected: " + stored.name + " (" + Hub.shortId(id) + ")");
            phone = stored;
        }
        if (sock != null) sock.setSoTimeout((int) SESSION_MS);
        hub.connected(id, true);
        // a phone that first links with the car off (a passenger's) isn't one whose leaving locks the car
        if (usual) hub.walkAway.phoneAt(peer);
        try {
            new Session(hub, ses, phone, out, peer, sock, usual).run(in);
        } finally {
            hub.connected(id, false);
        }
    }

    private List<Object> caps() {
        List<Object> c = new ArrayList<Object>();
        c.addAll(hub.car.caps());
        if (hub.car.indicator() >= 0) c.add("condition");
        c.add("whileOff");   // the link stays open outside READY for a phone that asks for it in subscribe
        c.add("dogMode");   // this package can report it; the field stays null until ccNC writes its file
        return c;
    }

    private static Map<String, Object> error(String code, String id) {
        Map<String, Object> e = new LinkedHashMap<String, Object>();
        e.put("t", "error");
        e.put("code", code);
        e.put("id", id);
        return e;
    }

    private static void error(OutputStream out, String code, String id) throws IOException {
        Wire.write(out, Crypto.bytes(Json.write(error(code, id))));
    }

    static String text(byte[] b) throws IOException {
        return new String(b, "UTF-8");
    }

    static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v instanceof String ? (String) v : null;
    }

    /** a condition id: 1 to MAX_ID characters of letters, digits, '.', '_' and '-' */
    static boolean validId(String s) {
        if (s == null || s.length() < 1 || s.length() > MAX_ID) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    /** the condition the phone asked for: its id, the car's id for it, mode, and when its values and lease started */
    static final class Charge {
        final String id, key, mode;
        final long etaSec, distanceM;
        long startedAt, leaseEndsAt, sentAt;

        Charge(String id, String key, String mode, long now, long etaSec, long distanceM, long leaseEndsAt) {
            this.id = id;
            this.key = key;
            this.mode = mode;
            this.startedAt = now;
            this.etaSec = etaSec;
            this.distanceM = distanceM;
            this.leaseEndsAt = leaseEndsAt;
        }
    }

    /** what the car said at the last poll: the values the status is made of */
    static final class Snap {
        static final Snap EMPTY = new Snap(-1, -1, -1, null, Session.offCondition(), new LinkedHashMap<String, Object>());
        final int ready, setting, indicator;
        final String gear;
        final Map<String, Object> cond, values;

        Snap(int ready, int setting, int indicator, String gear, Map<String, Object> cond, Map<String, Object> values) {
            this.ready = ready;
            this.setting = setting;
            this.indicator = indicator;
            this.gear = gear;
            this.cond = cond;
            this.values = values;
        }
    }

    /** a frame from the phone after the session's decryption: a parsed value, or BAD for text that isn't JSON */
    static final class Msg {
        static final Msg BAD = new Msg(null, true);
        final Object v;
        final boolean bad;

        Msg(Object v, boolean bad) {
            this.v = v;
            this.bad = bad;
        }
    }

    private static final Object CLOSED = new Object();
    /** in a session's inbox: the car reported a door, lock or window change (Hub.bodyChanged), sent at once */
    static final Object BODY = new Object();

    /**
     * The session after auth_ok: a reader thread turns frames into messages, a car thread keeps the values the status
     * shows, a heartbeat thread keeps the link alive, and the session's own thread handles the messages. Car and
     * conditioning calls may be slow, so only the session thread makes them, and the heartbeat never waits for one.
     */
    static final class Session {
        private final Hub hub;
        private final Wire.Session ses;
        private final Store.Phone phone;
        private final OutputStream out;
        private final String peer, prefix;
        private final BlockingQueue<Object> inbox = new LinkedBlockingQueue<Object>();
        private final Map<String, String> last = new LinkedHashMap<String, String>();
        private volatile boolean running = true, finishing;
        private volatile long lastHeard;
        private volatile Snap snap = Snap.EMPTY;
        private volatile String endReason = "closed";
        private boolean subscribed, wasReady;
        /** the phone keeps its link outside READY (subscribe's whileOff); until it subscribes, what it said last time */
        private boolean whileOff;
        /** connected in READY, with READY unread or while pairing was open, as without whileOff */
        private final boolean usual;
        /** the car was in READY on this link; the phone knows that it isn't any more */
        private boolean sawReady, offSent;
        private String[] fields = GROUPS;
        private long minInterval = 1000, lastStatusAt, lastSent, summaryAt;
        private int statusCount;
        private Charge charge;
        // when each request id's REQ was last logged: a charger's renewals are logged once a minute, per id (renewals
        // arrive as new Charge objects from the phone, so the state lives here)
        private final Map<String, Long> reqLoggedAt = new LinkedHashMap<String, Long>();

        private final Socket sock;

        Session(Hub hub, Wire.Session ses, Store.Phone phone, OutputStream out, String peer, Socket sock,
                boolean usual) throws IOException {
            this.hub = hub;
            this.usual = usual;
            this.whileOff = hub.store.whileOff(phone.id);
            this.sock = sock;
            this.ses = ses;
            this.phone = phone;
            this.out = out;
            this.peer = peer;
            this.prefix = prefixOf(Base64.decode(phone.id));
        }

        /**
         * The first four bytes of the phone id, base64url without padding: the start of the car's key for its
         * conditions, so two phones' ids can't collide on the car. Six characters.
         */
        static String prefixOf(byte[] phoneId) {
            return Base64.urlEncode(new byte[]{phoneId[0], phoneId[1], phoneId[2], phoneId[3]});
        }

        void run(final InputStream in) throws IOException {
            hub.register(this);
            lastHeard = hub.clock.now();
            lastSent = lastHeard;
            summaryAt = lastHeard;
            startReader(in);
            startCar();
            startHeartbeat();
            try {
                loop();
            } finally {
                running = false;
                releaseCharge("link ended");
                hub.unregister(this);
                Log.i("link", "link with " + phone.name + " (" + Hub.shortId(phone.id) + ") ended: " + endReason);
            }
        }

        private void startReader(final InputStream in) {
            Thread t = new Thread("numen-reader") {
                public void run() {
                    try {
                        while (true) {
                            byte[] body = Wire.read(in);
                            lastHeard = hub.clock.now();
                            String text = ses.open(body);   // a bad tag or counter ends the link
                            Msg m;
                            try {
                                m = new Msg(Json.parse(text), false);
                            } catch (Throwable bad) {
                                m = Msg.BAD;
                            }
                            inbox.add(m);
                        }
                    } catch (Throwable err) {
                        endReason = "connection: " + Log.describe(err);
                    } finally {
                        inbox.add(CLOSED);
                    }
                }
            };
            t.setDaemon(true);
            t.start();
        }

        private void startCar() {
            Thread t = new Thread("numen-car") {
                public void run() {
                    long nextState = 0;
                    Map<String, Object> cond = offCondition();
                    while (running) {
                        try {
                            int ready = hub.car.ready(), setting = hub.car.setting(), ind = hub.car.indicator();
                            String gear = hub.car.gear();
                            long now = hub.clock.now();
                            if (now >= nextState) {
                                cond = parseState(hub.condState());
                                nextState = now + STATE_MS;
                            }
                            snap = new Snap(ready, setting, ind, gear, cond, hub.car.values());
                        } catch (Throwable e) {
                            Log.w("car", "read failed: " + Log.describe(e));
                        }
                        try {
                            Thread.sleep(POLL_MS);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                }
            };
            t.setDaemon(true);
            t.start();
        }

        private void startHeartbeat() {
            Thread t = new Thread("numen-heartbeat") {
                public void run() {
                    while (running) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException e) {
                            return;
                        }
                        try {
                            long now = hub.clock.now();
                            if (running && now - lastHeard >= SILENCE_MS) {
                                // a write that never finishes (a phone that stopped reading) can't hold the silence rule
                                endReason = "no frame from the phone for 15 s";
                                running = false;
                                if (sock != null) sock.close();
                                return;
                            }
                            if (running && now - lastSent >= HEARTBEAT_MS) send(obj("t", "pong"), now);
                        } catch (Throwable e) {
                            endReason = "send: " + Log.describe(e);
                            running = false;
                        }
                    }
                }
            };
            t.setDaemon(true);
            t.start();
        }

        private void loop() throws IOException {
            while (true) {
                Object o = poll();
                long now = hub.clock.now();
                if (o == CLOSED) return;
                if (finishing) return;
                if (o == BODY) {
                    // body is read live in statusValues, so this is the car's latest; sent past the interval
                    status(now, false, snap, true);
                }
                if (o instanceof Msg && !message((Msg) o, now)) return;
                if (finishing) return;
                if (now - lastHeard >= SILENCE_MS) {
                    endReason = "no frame from the phone for 15 s";
                    return;
                }
                if (hub.store.phone(phone.id) == null) {
                    endReason = "phone removed";
                    return;
                }
                Snap s = snap;
                if (s.ready == 1) wasReady = sawReady = true;
                if (s.ready != 0) offSent = false;
                if (whileOff && s.ready == 0) {
                    releaseCharge("car left Ready");
                    if (wasReady) Log.i("link", "car left Ready: " + phone.name + " stays connected");
                    wasReady = false;
                    if (!offSent) status(now, true, s, true);
                    offSent = true;
                } else if (wasReady && s.ready == 0) {
                    hub.waitReady(peer);
                    releaseCharge("car left Ready");
                    Log.i("link", "car left Ready: conditioning released, shutdown ignition_off");
                    endWith("ignition_off");
                    endReason = "car left Ready";
                    return;
                } else if (subscribed && s.ready == 0 && (sawReady || !usual) && hub.pairing() == null) {
                    // tried because a phone keeps its link outside READY, but this one's Numen doesn't (or no longer)
                    hub.waitReady(peer);
                    releaseCharge("car not in Ready");
                    if (sawReady) endWith("ignition_off");
                    endReason = "the car isn't in Ready, and this Numen connects only then";
                    return;
                }
                tickCharge(now);
                status(now, false, s, false);   // ready and gear always; the other groups once subscribed
                if (now - summaryAt >= MINUTE_MS) {
                    if (subscribed) Log.i("link", "status: " + statusCount + " frames in the last minute, ready "
                            + (s.ready == -1 ? "unknown" : s.ready == 1 ? "yes" : "no") + ", gear " + s.gear);
                    statusCount = 0;
                    summaryAt = now;
                }
            }
        }

        private Object poll() {
            try {
                return inbox.poll(CHECK_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return null;
            }
        }

        /** a message from the phone; false ends the link */
        private boolean message(Msg m, long now) throws IOException {
            if (m.bad || !(m.v instanceof Map)) {
                error("bad_request", null, now);
                return true;
            }
            Map<?, ?> o = (Map<?, ?>) m.v;
            Object t = o.get("t");
            if ("subscribe".equals(t)) {
                subscribed = true;
                synchronized (this) {
                    last.clear();
                }
                lastStatusAt = 0;
                fields = fieldList(o.get("fields"));
                whileOff = Boolean.TRUE.equals(o.get("whileOff"));
                hub.store.setWhileOff(phone.id, whileOff);
                if (whileOff) hub.waitOver(peer);
                Object mi = o.get("minIntervalMs");
                if (mi instanceof Number) minInterval = Math.max(200, Math.min(60000, ((Number) mi).longValue()));
                Log.i("link", "subscribed: " + fields.length + " groups (" + join(fields) + "), every " + minInterval + " ms"
                        + (whileOff ? ", also outside Ready" : ""));
                status(now, false, snap, false);
            } else if ("condition".equals(t) || "condition_stop".equals(t)) {
                String id = o.get("id") instanceof String ? (String) o.get("id") : null;
                if (!hub.allowCondition(phone.id, now)) {
                    Log.w("cond", "rate limited: more than " + Hub.RATE_MAX + " condition messages in a minute");
                    error("rate_limited", validId(id) ? id : null, now);
                } else if ("condition".equals(t)) {
                    condition(o, now);
                } else if (!validId(id)) {
                    error("bad_request", null, now);
                } else if (charge != null && charge.id.equals(id)) {
                    releaseCharge("stopped by the phone");
                }
            } else if ("unpair".equals(t)) {
                hub.forget(phone);
                return false;
            } else if ("ping".equals(t)) {
                send(obj("t", "pong"), now);
            } else {
                error("bad_request", null, now);
            }
            return true;
        }

        private void condition(Map<?, ?> o, long now) throws IOException {
            String id = o.get("id") instanceof String ? (String) o.get("id") : null;
            String mode = o.get("mode") instanceof String ? (String) o.get("mode") : null;
            Object eta = o.get("etaSec"), dist = o.get("distanceM"), lease = o.get("leaseSec");
            if (!validId(id) || !("now".equals(mode) || "charger".equals(mode)) || !(lease instanceof Number)
                    || (eta != null && !(eta instanceof Number)) || (dist != null && !(dist instanceof Number))
                    || (eta == null && "charger".equals(mode))) {
                error("bad_request", validId(id) ? id : null, now);
                return;
            }
            long leaseSec = ((Number) lease).longValue();
            if (leaseSec < 1 || leaseSec > MAX_LEASE_SEC) {
                error("bad_request", id, now);
                return;
            }
            // etaSec and distanceM may be left out (protocol.md): now without an ETA asks for leaseSec/60 minutes (at
            // least one), and the km are the same number; without a distance the km are the ETA's minutes
            long etaSec, distanceM;
            if (eta == null) {
                long minutes = Math.max(1, (leaseSec + 59) / 60);
                etaSec = minutes * 60;
                distanceM = dist == null ? minutes * 1000 : ((Number) dist).longValue();
            } else {
                etaSec = ((Number) eta).longValue();
                distanceM = dist == null ? Math.max(1, (etaSec + 59) / 60) * 1000 : ((Number) dist).longValue();
            }
            if (etaSec < 0 || etaSec > MAX_ETA_SEC || distanceM < 0) {
                error("bad_request", id, now);
                return;
            }
            Snap s = snap;
            if (s.ready == 0) {
                error("not_ready", id, now);
                return;
            }
            if (s.setting == 1) {
                error("setting_off", id, now);
                return;
            }
            String key = prefix + "." + id;
            Charge c = new Charge(id, key, mode, now, etaSec, distanceM, now + leaseSec * 1000L);
            String err = request(c, now);
            if (err != null) {
                error(err, id, now);
                return;
            }
            // the new request is on the car before the old one is released: conditioning doesn't stop in between
            if (charge != null && !charge.id.equals(id)) releaseCharge("replaced by " + Hub.shortId(id));
            charge = c;
            Log.i("link", "condition " + mode + " " + Hub.shortId(id) + ": lease " + leaseSec + " s");
        }

        /** the warming request for the time left; the lease is what's left of the phone's, so it never outlives it */
        private String request(Charge c, long now) {
            long remain = remaining(c, now);
            double frac = c.etaSec == 0 ? 1.0 : (double) remain / c.etaSec;
            int km = (int) Math.ceil(c.distanceM * frac / 1000.0);
            int min = (int) Math.ceil(remain / 60.0);
            // floor: the request never outlives the phone's lease; at least one second while any is left
            long leftMs = c.leaseEndsAt - now;
            int lease = (int) Math.max(1, Math.min(MAX_LEASE_SEC, leftMs / 1000));
            String reply;
            try {
                reply = hub.cond.request(c.key, "charger".equals(c.mode), km, min, lease);
            } catch (IOException e) {
                reply = "ERR " + Log.describe(e);
            }
            c.sentAt = now;
            boolean ok = "OK".equals(reply);
            // a charger's renewals every few seconds are logged once a minute; the first REQ of an id is always logged
            Long at = reqLoggedAt.get(c.id);
            if (at == null || !"charger".equals(c.mode) || now - at >= MINUTE_MS) {
                reqLoggedAt.put(c.id, now);
                Log.i("cond", "REQ " + c.mode + " " + Hub.shortId(c.id) + ": " + km + " km, " + min + " min, lease " + lease
                        + " s: " + reply);
            }
            return ok ? null : "condition_unavailable";
        }

        private long remaining(Charge c, long now) {
            if (!"charger".equals(c.mode)) return c.etaSec;
            return Math.max(0, c.etaSec - (now - c.startedAt) / 1000);
        }

        /** the lease runs out, the charger's time comes, or the request is due its five-second values */
        private void tickCharge(long now) {
            if (charge == null) return;
            if (now >= charge.leaseEndsAt) {
                releaseCharge("lease ran out");
                return;
            }
            if ("charger".equals(charge.mode)) {
                if (remaining(charge, now) <= 0) {
                    releaseCharge("time to the charger reached");
                    return;
                }
                if (now - charge.sentAt >= CHARGE_RESEND_MS) request(charge, now);
            }
        }

        private void releaseCharge(String reason) {
            if (charge == null) return;
            Charge c = charge;
            charge = null;
            reqLoggedAt.remove(c.id);
            String reply;
            try {
                reply = hub.cond.release(c.key);
            } catch (IOException e) {
                reply = "ERR " + Log.describe(e);
            }
            Log.i("cond", "REL " + Hub.shortId(c.id) + " (" + reason + "): " + reply);
        }

        /** the status keys: ready and gear always; the subscribed groups (null where the car reads nothing yet) */
        private Map<String, Object> statusValues(Snap s) {
            Map<String, Object> v = new LinkedHashMap<String, Object>();
            v.put("ready", s.ready == -1 ? null : Boolean.valueOf(s.ready == 1));
            v.put("gear", s.gear);
            for (String f : subscribed ? fields : new String[0]) {
                if (f.equals("condition")) v.put("condition", s.cond);
                else if (f.equals("soc")) v.put("soc", s.values.get("soc"));
                else if (f.equals("packTemp")) {
                    v.put("packTempMinC", s.values.get("packTempMinC"));
                    v.put("packTempMaxC", s.values.get("packTempMaxC"));
                } else if (f.equals("range")) v.put("rangeKm", s.values.get("rangeKm"));
                else if (f.equals("charging")) v.put("charging", s.values.get("charging"));
                else if (f.equals("body")) {
                    Map<String, Object> b = hub.car.body();   // live: never older than a BODY push
                    // walk-away here goes by the phone's Wi-Fi signal, which a cabled phone has none of: Numen keeps its own
                    if (b != null && Discovery.isWired(peer)) b.put("walkAwayLock", Boolean.FALSE);
                    v.put("body", b);
                }
                else if (f.equals("energy")) v.put("energy", s.values.get("energy"));
                else if (f.equals("trip")) v.put("trip", s.values.get("trip"));
                else if (f.equals("occupancy")) v.put("occupancy", null);
                else if (f.equals("dogMode")) v.put("dogMode", hub.dog.value());
            }
            return v;
        }

        /**
         * The keys changed since the last status (after a subscription every key is sent). fin sends every key and
         * ignores the interval, as the final status before a shutdown.
         */
        private synchronized void status(long now, boolean fin, Snap s, boolean urgent) throws IOException {
            Map<String, Object> all = statusValues(s);
            // every check, sent or not: the phone holds the last value, so it is current as of now
            for (String g : Hub.FEATURES) {
                if (all.containsKey(g)) hub.featureSent(g, all.get(g) != null, now);
            }
            Map<String, Object> changed = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, Object> e : all.entrySet()) {
                String j = Json.write(e.getValue());
                if (fin || !j.equals(last.get(e.getKey()))) changed.put(e.getKey(), e.getValue());
            }
            if (changed.isEmpty() || (!fin && !urgent && now - lastStatusAt < minInterval)) return;
            for (Map.Entry<String, Object> e : changed.entrySet()) last.put(e.getKey(), Json.write(e.getValue()));
            Map<String, Object> msg = new LinkedHashMap<String, Object>();
            msg.put("t", "status");
            msg.putAll(changed);
            lastStatusAt = now;
            statusCount++;
            send(msg, now);
        }

        /** ends the session without a shutdown, so the daemon reconnects at once and sends a fresh hello */
        void restart(String why) {
            endReason = why;
            inbox.add(CLOSED);
        }

        /** the car reported a door, lock or window change: handled on the session's thread, at once */
        void bodyChanged() {
            if (running) inbox.add(BODY);
        }

        /** the head unit's shutdown: the final full status, then the shutdown with its reason (once) */
        synchronized void endWith(String reason) {
            if (finishing) return;
            finishing = true;
            try {
                status(hub.clock.now(), true, snap, false);
                send(obj("t", "shutdown", "reason", reason), hub.clock.now());
                Log.i("link", "shutdown " + reason + " sent to " + phone.name);
            } catch (IOException e) {
                Log.w("link", "shutdown not sent: " + Log.describe(e));
            }
        }

        private void error(String code, String id, long now) throws IOException {
            Map<String, Object> e = new LinkedHashMap<String, Object>();
            e.put("t", "error");
            e.put("code", code);
            e.put("id", id);
            send(e, now);
        }

        /** one frame to the phone; the lock keeps the counter and the frame order together across threads */
        synchronized void send(Map<String, Object> msg, long now) throws IOException {
            Wire.write(out, ses.seal(Json.write(msg)));
            lastSent = now;
        }

        static Map<String, Object> offCondition() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("state", "off");
            m.put("source", null);
            m.put("leaseEndsSec", null);
            return m;
        }

        /** "STATE <state> <source|-> <leaseEndsSec|-1>" as the status's condition; off when the reply is not one */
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

        private static Map<String, Object> obj(String... kv) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
            return m;
        }

        private static String join(String[] a) {
            StringBuilder b = new StringBuilder();
            for (String f : a) b.append(b.length() == 0 ? "" : " ").append(f);
            return b.toString();
        }

        private static String[] fieldList(Object o) {
            if (!(o instanceof List)) return GROUPS;
            List<String> out = new ArrayList<String>();
            for (Object f : (List<?>) o) if (f instanceof String) out.add((String) f);
            return out.toArray(new String[out.size()]);
        }
    }
}
