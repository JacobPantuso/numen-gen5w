package numen;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.Map;

/** What the link and the control socket share: the store, the car, the conditioning socket, pairing and the auth guard. */
final class Hub {
    /** the clock: System.currentTimeMillis on the car, a fake in the tests */
    interface Clock {
        long now();
    }

    static final long PAIR_MS = 120000, PAUSE_MS = 10 * 60000, WINDOW_MS = 10 * 60000;
    static final int MAX_FAILS = 5;

    final Store store;
    final Car car;
    final Cond cond;
    final Clock clock;

    private Pairing pairing;
    private final List<Long> fails = new ArrayList<Long>();
    private long pausedUntil;
    private final Map<String, Integer> connected = new HashMap<String, Integer>();
    private final List<Link.Session> sessions = new ArrayList<Link.Session>();
    /** walk-away lock; the daemon swaps in one that keeps its setting on disk */
    volatile WalkAway walkAway = new WalkAway(null);
    /** ccNC's Dog Mode; the daemon swaps in one that knows this boot and follows ccNC's file */
    volatile DogMode dog = new DogMode("");
    private int opened, closed, expired, failed;
    private boolean closing;
    /** when each phone's recent condition messages came in (the rate limit) */
    private final Map<String, List<Long>> conditionTimes = new HashMap<String, List<Long>>();
    static final int RATE_MAX = 6;
    static final long RATE_MS = 60000;
    /** the status groups the Numen screen lists under Features, besides conditioning */
    static final String[] FEATURES = {"soc", "charging", "body"};
    // for FEATURES: when each group last went to a phone and whether the car had a value; when the warming state
    // last changed. Their own lock: Link.Session.status holds the session's lock when it reports here.
    private final Object featureLock = new Object();
    private final Map<String, long[]> featureSent = new HashMap<String, long[]>();
    private String condSeen;
    private long condAt;
    /** System.nanoTime() when condAt was taken: re-dates a condAt taken before the unit's clock was set */
    private long condNanos;
    /** before this (2020-01-01) the wall clock is the unit's unset boot clock (2015), not the time */
    static final long CLOCK_SET_MS = 1577836800000L;

    /** an open pairing: the id (8 bytes, in the QR), the secret s (in the QR) and when the QR stops being valid */
    static final class Pairing {
        final byte[] id, s;
        final long until;

        Pairing(byte[] id, byte[] s, long until) {
            this.id = id;
            this.s = s;
            this.until = until;
        }
    }

    Hub(Store store, Car car, Cond cond, Clock clock) {
        this.store = store;
        this.car = car;
        this.cond = cond;
        this.clock = clock;
    }

    /** PAIR_OPEN: the QR payload, or an error reason (paused, full). In any gear: scanning the screen is the check. */
    synchronized String openPairing() {
        long now = clock.now();
        if (paused(now)) return refuse("ERR paused", "pairing paused for 10 minutes");
        if (store.full()) return refuse("ERR full", "4 phones stored: remove one first");
        if (pairing != null) Log.i("pair", "pairing reopened: the earlier QR is void");
        pairing = new Pairing(Crypto.random(8), Crypto.random(32), now + PAIR_MS);
        opened++;
        Log.i("pair", "pairing opened: QR valid 120 s, single use");
        return payload(pairing);
    }

    private String refuse(String reply, String why) {
        failed++;
        Log.w("pair", "pairing refused: " + why);
        return reply;
    }

    /** the QR: numen://pair?v=1&car=&p=&s=&name= (base64url for the ids and s, percent-encoded name) */
    String payload(Pairing p) {
        String name;
        try {
            name = java.net.URLEncoder.encode(carName(), "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
        return "numen://pair?v=1&car=" + Base64.urlEncode(store.carId()) + "&p=" + Base64.urlEncode(p.id)
                + "&s=" + Base64.urlEncode(p.s) + "&name=" + name;
    }

    synchronized void cancelPairing() {
        if (pairing != null) {
            pairing = null;
            closed++;
            Log.i("pair", "pairing cancelled");
        }
    }

    /** the pairing still open and not paused; null otherwise (an expiry is counted and logged once) */
    synchronized Pairing pairing() {
        if (pairing == null) return null;
        long now = clock.now();
        if (now >= pairing.until) {
            pairing = null;
            expired++;
            Log.i("pair", "pairing expired: no phone scanned it in 120 s");
            return null;
        }
        if (paused(now)) {
            pairing = null;
            return null;
        }
        return pairing;
    }

    /** the pairing is single use: it ends when its phone is stored (Hub.stored logs the phone) */
    synchronized void endPairing(Pairing p, Store.Phone ph, int how) {
        if (pairing == p) pairing = null;
        closed++;
        Log.i("pair", "pairing closed (" + (how == Store.REPLACED ? "replaced" : "stored") + ")");
    }

    /** an auth failed: the reason is logged; five in ten minutes pause pairing for ten minutes */
    synchronized void authFailed(String reason) {
        long now = clock.now();
        List<Long> recent = new ArrayList<Long>();
        for (Long t : fails) if (now - t < WINDOW_MS) recent.add(t);
        recent.add(now);
        fails.clear();
        fails.addAll(recent);
        failed++;
        Log.w("link", "auth failed: " + reason + " (" + fails.size() + " of " + MAX_FAILS + " in 10 min)");
        if (fails.size() >= MAX_FAILS) {
            pausedUntil = now + PAUSE_MS;
            fails.clear();
            pairing = null;
            Log.w("pair", "pairing paused for 10 minutes after " + MAX_FAILS + " failed auths");
        }
    }

    synchronized boolean paused(long now) {
        return now < pausedUntil;
    }

    synchronized boolean paused() {
        return paused(clock.now());
    }

    /** the addresses whose Numen doesn't keep a link while the car isn't in READY: left alone until it is again */
    private final Set<String> waitReady = new HashSet<String>();

    synchronized void waitReady(String ip) {
        waitReady.add(ip);
    }

    /** the phone at ip keeps its link outside READY after all (its Numen was updated, or another phone has the address) */
    synchronized void waitOver(String ip) {
        waitReady.remove(ip);
    }

    /**
     * Whether the daemon should try the phone at ip now: a pairing is open, the car is not known to be out of READY, or a
     * phone is stored whose Numen keeps its link outside READY (whileOff). Which phone is at an address is only known once
     * it answers, so another one may be tried once; it then waits for READY.
     */
    boolean wantsLink(String ip) {
        if (closing) return false;
        if (pairing() != null) return true;
        if (store.phones().isEmpty()) return false;
        int ready = car.ready();
        synchronized (this) {
            if (ready == 1) waitReady.clear();   // not on an unread one: a phone told ignition_off stays alone
            return ready != 0 || (store.anyWhileOff() && !waitReady.contains(ip));
        }
    }

    /**
     * The name of the car in hello and the QR: the car's name from the firmware's model code (ro.build.product, e.g.
     * CEEV.CAN.0000.V014.010.250818: CEEV is the IONIQ 6). Only codes known for sure are named; any other is "Your car".
     * SG2 is the Niro from 2022 on, sold as hybrid, plug-in and EV: "EV" only when the powertrain or the code says so.
     */
    static String carName() {
        return carName(firmwareField(0), powertrain());
    }

    /**
     * "ev" or "phev" by which of the car's own apps the firmware carries (EV3 or PHEV2, as ccNC Home tells them apart);
     * null when neither or both are there: a hybrid, a petrol car, or a firmware not seen yet.
     */
    static String powertrain() {
        return powertrain(Discovery.read("/data/system/packages.list"));
    }

    static String powertrain(String packages) {
        boolean ev = PackageUid.parse(packages, "com.hkmc.daudio.app.ev3") >= 0;
        boolean phev = PackageUid.parse(packages, "com.hkmc.daudio.app.phev2") >= 0;
        return ev == phev ? null : ev ? "ev" : "phev";
    }

    static String carName(String model, String powertrain) {
        if (model.equals("CEEV")) return "IONIQ 6";
        if (model.equals("NEEV")) return "IONIQ 5";
        if (model.equals("CVEV")) return "EV6";
        if (model.equals("JWEV")) return "GV60";
        if (model.startsWith("SG2")) {
            boolean ev = powertrain != null ? powertrain.equals("ev")
                    : model.contains("EV") && !model.contains("HEV") || model.startsWith("SG2_E");
            return ev ? "Niro EV" : "Niro";
        }
        return "Your car";
    }

    /** a dot-separated field of ro.build.product (0 the model code, 5 the firmware date), "" when it isn't there */
    static String firmwareField(int i) {
        return firmwareField(Daemon.prop("ro.build.product"), i);
    }

    static String firmwareField(String product, int i) {
        String[] f = product == null ? new String[0] : product.trim().split("\\.");
        return i < f.length && f[i].matches("[A-Za-z0-9_]{1,16}") ? f[i] : "";
    }

    /** the first six characters of a phone id: what the log shows of it */
    static String shortId(String id) {
        return id.length() > 6 ? id.substring(0, 6) : id;
    }

    synchronized void connected(String id, boolean up) {
        Integer n = connected.get(id);
        int c = (n == null ? 0 : n) + (up ? 1 : -1);
        if (c <= 0) connected.remove(id);
        else connected.put(id, c);
    }

    synchronized boolean isConnected(String id) {
        return connected.containsKey(id);
    }

    synchronized void register(Link.Session s) {
        sessions.add(s);
    }

    synchronized void unregister(Link.Session s) {
        sessions.remove(s);
    }

    /** a door, lock or window (Managers) or Dog Mode changed: every open session sends it at once */
    void bodyChanged() {
        List<Link.Session> open;
        synchronized (this) {
            open = new ArrayList<Link.Session>(sessions);
        }
        for (Link.Session s : open) s.bodyChanged();
    }

    /** the car can read more than it said in hello (Managers came up late): every open session reconnects for new caps */
    void capsChanged() {
        List<Link.Session> open;
        synchronized (this) {
            open = new ArrayList<Link.Session>(sessions);
        }
        for (Link.Session s : open) s.restart("the car can read more now: reconnecting for the new caps");
    }

    /** head unit shutdown: every open session gets its final status and the shutdown with the reason */
    void shutdown(String reason) {
        List<Link.Session> open;
        synchronized (this) {
            closing = true;
            open = new ArrayList<Link.Session>(sessions);
        }
        for (Link.Session s : open) s.endWith(reason);
    }

    /** a stored phone's entry was written: logged as stored or replaced */
    synchronized void stored(Store.Phone ph, int how) {
        Log.i("store", "phone " + (how == Store.REPLACED ? "replaced " : "stored ") + ph.name + " (" + shortId(ph.id) + ")");
    }

    /** the phone's status for PHONES: id, name, lastSeen and connected now */
    String phonesJson() {
        StringBuilder sb = new StringBuilder("{\"phones\":[");
        boolean first = true;
        for (Store.Phone p : store.phones()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":").append(Json.write(p.id)).append(",\"name\":").append(Json.write(p.name))
                    .append(",\"lastSeen\":").append(p.lastSeen).append(",\"connected\":")
                    .append(isConnected(p.id) ? "true" : "false").append('}');
        }
        return sb.append("]}").toString();
    }

    /** REMOVE: forgets the phone; a link to it ends on its next check */
    String remove(String id) throws IOException {
        Store.Phone p = store.phone(id);
        if (p == null) return "ERR not_found";
        store.remove(id);
        Log.i("store", "phone removed " + p.name + " (" + shortId(id) + ")");
        return "OK";
    }

    /** the phone asked to unpair: forgotten, its link ends */
    void forget(Store.Phone ph) throws IOException {
        store.remove(ph.id);
        Log.i("store", "phone unpaired by itself " + ph.name + " (" + shortId(ph.id) + ")");
    }

    /** the warming STATE line, or an error text (for STATE and the Numen screen) */
    String condState() {
        String st;
        try {
            st = cond.state();
        } catch (IOException e) {
            return "ERR " + Log.describe(e);
        }
        // the state and the source only: the lease seconds at the end change every second
        String[] f = st.split(" ");
        String key = f.length >= 3 ? f[1] + " " + f[2] : st;
        synchronized (featureLock) {
            if (!key.equals(condSeen)) {
                condSeen = key;
                condAt = clock.now();
                condNanos = System.nanoTime();
            }
        }
        return st;
    }

    /**
     * A connected, subscribed phone's status check read the group (Link.Session.status, every check, sent or not:
     * the phone holds the last value sent, so it is current as of now). has is false when the car read nothing.
     */
    void featureSent(String group, boolean has, long now) {
        synchronized (featureLock) {
            featureSent.put(group, new long[]{now, has ? 1 : 0});
        }
    }

    /**
     * FEATURES: {"condition":{"at":ms},"soc":{"at":ms,"has":true},...}: when the warming state (and its source) last
     * changed, as far as the daemon has looked (at boot, on each phone check and on each FEATURES), and when each group
     * was last current on a phone (at 0 and has false for one never subscribed). The phones' connected state is PHONES.
     */
    String featuresJson() {
        condState();
        StringBuilder sb = new StringBuilder("{");
        synchronized (featureLock) {
            long now = clock.now();
            if (condAt > 0 && condAt < CLOCK_SET_MS && now >= CLOCK_SET_MS) {
                // the head unit booted with its clock at 2015 and set it since: the same moment on today's clock
                condAt = now - (System.nanoTime() - condNanos) / 1000000L;
            }
            sb.append("\"condition\":{\"at\":").append(condAt).append('}');
            for (String g : FEATURES) {
                long[] v = featureSent.get(g);
                sb.append(",\"").append(g).append("\":{\"at\":").append(v == null ? 0 : v[0])
                        .append(",\"has\":").append(v != null && v[1] == 1).append('}');
            }
        }
        return sb.append('}').toString();
    }

    /**
     * The rate limit: at most RATE_MAX condition / condition_stop messages per phone in RATE_MS. A message over it is
     * refused with rate_limited; the refused one is not counted.
     */
    synchronized boolean allowCondition(String phoneId, long now) {
        List<Long> times = conditionTimes.get(phoneId);
        if (times == null) {
            times = new ArrayList<Long>();
            conditionTimes.put(phoneId, times);
        }
        for (java.util.Iterator<Long> it = times.iterator(); it.hasNext();) {
            if (now - it.next() >= RATE_MS) it.remove();
        }
        if (times.size() >= RATE_MAX) return false;
        times.add(now);
        return true;
    }

    /** counts for the control socket's STATE line */
    String counts() {
        synchronized (this) {
            return "opened=" + opened + " closed=" + closed + " expired=" + expired + " failed=" + failed;
        }
    }
}
