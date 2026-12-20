package numen;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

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

    /** PAIR_OPEN: the QR payload, or an error reason (not_park, full, paused) */
    synchronized String openPairing() {
        long now = clock.now();
        if (paused(now)) return "ERR paused";
        if (store.full()) return "ERR full";
        if (car.gear() != null && !car.gear().equals("P")) return "ERR not_park";
        pairing = new Pairing(Crypto.random(8), Crypto.random(32), now + PAIR_MS);
        return payload(pairing);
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
        pairing = null;
    }

    /** the pairing still open and not paused; null otherwise */
    synchronized Pairing pairing() {
        if (pairing == null) return null;
        if (clock.now() >= pairing.until || paused(clock.now())) {
            pairing = null;
            return null;
        }
        return pairing;
    }

    /** the pairing is single use: it ends when its phone is stored */
    synchronized void endPairing(Pairing p) {
        if (pairing == p) pairing = null;
    }

    /** an auth failed: five in ten minutes pause pairing for ten minutes */
    synchronized void authFailed() {
        long now = clock.now();
        List<Long> recent = new ArrayList<Long>();
        for (Long t : fails) if (now - t < WINDOW_MS) recent.add(t);
        recent.add(now);
        fails.clear();
        fails.addAll(recent);
        if (fails.size() >= MAX_FAILS) {
            pausedUntil = now + PAUSE_MS;
            fails.clear();
            pairing = null;
        }
    }

    synchronized boolean paused(long now) {
        return now < pausedUntil;
    }

    synchronized boolean paused() {
        return paused(clock.now());
    }

    /** whether the daemon should try phones now: a pairing is open, or the car is not known to be off */
    boolean wantsLink() {
        if (pairing() != null) return true;
        return !store.phones().isEmpty() && car.ready() != 0;
    }

    /** the name of the car in hello and the QR */
    static String carName() {
        return "IONIQ 6";
    }

    /** the phone's lastSeen etc. are set by the link; this is only the status the control socket prints */
    String phonesJson() {
        StringBuilder sb = new StringBuilder("{\"phones\":[");
        boolean first = true;
        for (Store.Phone p : store.phones()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"id\":").append(Json.write(p.id)).append(",\"name\":").append(Json.write(p.name))
                    .append(",\"lastSeen\":").append(p.lastSeen).append('}');
        }
        return sb.append("]}").toString();
    }

    /** REMOVE: forgets the phone; a link to it ends on its next check */
    String remove(String id) throws IOException {
        return store.remove(id) ? "OK" : "ERR not_found";
    }
}
