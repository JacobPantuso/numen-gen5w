package numen;

import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Battery warming, done by this daemon itself: no other package is patched or needed. The calls are the ones the car's
 * own navigation makes (and EV Routing's Precondition): the HEV service takes the route distance (km) and the remaining
 * time (min), then the station event "2, 3" once; distance and time repeat every 5 s while it runs; stop is 2047 km,
 * 1023 min, station 0, 0.
 *
 * Requests: Numen's, by id, each with a lease. Warming stays on while any request stands and stops when the last one ends.
 * Other sources (the car's navigation, EV Routing for Apple Maps or Google Maps) make the same calls. This class only
 * starts when the car's indicator is off and only stops what it started: while another source is warming, a request
 * waits ("active", no source) and starts if that ends while its lease stands.
 * Gap, both ways (EV Routing 1.3.2 also starts only while the indicator is off): a source that started in the last 7 min
 * whose indicator is not on yet looks idle, so both may start, and the one that stops first stops the car for both.
 * EV Routing starts again on its next check; this class, seeing the indicator go off, starts once more before it takes
 * that as the car ending it.
 */
final class Warm implements Cond {
    /** what the car lets this read and write; Reflect on the head unit, a fake in the test */
    interface Hw {
        int ready();

        int setting();

        int indicator();

        void route(int km);

        void time(int min);

        void station(int a, int b);

        long now();

        void pause(long ms);
    }

    static final int KM_MAX = 2046, MIN_MAX = 1022, KM_OFF = 2047, MIN_OFF = 1023;
    static final int READY = 1, SETTING_ON = 2, MAX_LEASE_SEC = 1800;
    // an EV6 can take 5 min to turn its indicator on; stopping sooner cancels a start that was still coming
    static final long KEEP_MS = 5000, ACTIVATION_MS = 7 * 60000, TICK_MS = 3000;
    static final String SOURCE = "numen";

    static final class Request {
        final int km, min;
        final long endsAt;

        Request(int km, int min, long endsAt) {
            this.km = km;
            this.min = min;
            this.endsAt = endsAt;
        }
    }

    private final Hw car;
    private final Map<String, Request> requests = new LinkedHashMap<String, Request>();
    // ids the car ended or timed out: never start the car again (a new id does)
    private final Set<String> ended = new LinkedHashSet<String>();
    private boolean active;        // this class started the car and hasn't stopped it
    private boolean other;         // another source was warming when a start was due
    private long startedAt, keptAt;
    private boolean lit;
    private boolean retried;       // the indicator went off once since the last start from idle: started once more
    private boolean closed;        // the daemon is ending: no new request
    private String refused = "";
    private String state = "off";
    private Thread timer;

    Warm(Hw car) {
        this.car = car;
    }

    public String request(String id, boolean auto, int km, int min, int leaseSec) {
        if (id == null || !validName(id) || km < 0 || min < 0 || leaseSec < 1 || leaseSec > MAX_LEASE_SEC) {
            return "ERR bad_request";
        }
        synchronized (this) {
            if (closed) return "ERR closing";
            long now = car.now();
            boolean fresh = !requests.containsKey(id);
            requests.remove(id);
            requests.put(id, new Request(clamp(km, KM_MAX), clamp(min, MIN_MAX), now + leaseSec * 1000L));
            if (fresh) Log.i("warm", "request " + id + ": " + clamp(km, KM_MAX) + " km, " + clamp(min, MIN_MAX) + " min, lease " + leaseSec + " s");
            reconcile();
        }
        ensureTimer();
        return "OK";
    }

    public synchronized String release(String id) {
        if (id == null || !validName(id)) return "ERR bad_request";
        if (requests.remove(id) == null) {
            Log.i("warm", "released " + id + ": not standing");
            return "OK";
        }
        Log.i("warm", "released " + id);
        reconcile();
        return "OK";
    }

    /** "STATE <state> <numen|-> <seconds left of the holder's lease, or -1>"; another source's warming is "active -" */
    public synchronized String state() {
        long now = car.now();
        expire(now);
        Request r = holder();
        if (other && !active && r != null) return "STATE active - -1";
        return r == null ? "STATE " + state + " - -1" : "STATE " + state + " " + SOURCE + " " + Math.max(0, (r.endsAt - now + 999) / 1000);
    }

    /** the daemon is ending: stop what this started */
    public synchronized void close() {
        closed = true;
        requests.clear();
        if (timer != null) timer.interrupt();
        if (active) {
            Log.i("warm", "daemon ending");
            stopNow();
        }
    }

    private synchronized void ensureTimer() {
        {
            if (timer != null) return;
            timer = new Thread(new Runnable() {
                public void run() {
                    while (true) {
                        try {
                            Thread.sleep(TICK_MS);
                        } catch (InterruptedException e) {
                            synchronized (Warm.this) {
                                if (closed) return;
                            }
                            continue;   // only close() ends the timer
                        }
                        try {
                            tick();
                        } catch (Throwable t) {
                            Log.w("warm", "tick failed: " + Log.describe(t));
                        }
                    }
                }
            }, "numen-warm");
            timer.setDaemon(true);
            timer.start();
        }
    }

    /** every few seconds: leases, the keep-alive, the activation watch, another source ending */
    synchronized void tick() {
        reconcile();
    }

    private void reconcile() {
        try {
            long now = car.now();
            expire(now);
            Request r = holder();
            if (r == null) {
                other = false;
                refused = "";
                if (active) stopNow();
                return;
            }
            if (!active) {
                startNow(now, r);
                return;
            }
            watch(now);
            if (active && now - keptAt >= KEEP_MS) {   // the route values only, never the station event again
                car.route(r.km);
                car.time(r.min);
                keptAt = now;
            }
        } catch (RuntimeException e) {
            Log.w("warm", "car call failed: " + Log.describe(e));
        }
    }

    /** the newest request the car hasn't ended, or null */
    private Request holder() {
        Request pick = null;
        for (Map.Entry<String, Request> e : requests.entrySet()) {
            if (!ended.contains(e.getKey())) pick = e.getValue();
        }
        return pick;
    }

    private void expire(long now) {
        for (Iterator<Map.Entry<String, Request>> it = requests.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, Request> e = it.next();
            if (e.getValue().endsAt <= now) {
                Log.i("warm", "lease ended: " + e.getKey());
                it.remove();
            }
        }
    }

    private void startNow(long now, Request r) {
        int ready = car.ready(), setting = car.setting(), ind = car.indicator();
        String why = ready >= 0 && ready != READY ? "the car is not READY"
                : setting >= 0 && setting != SETTING_ON ? "Battery Conditioning is off in the car's EV settings"
                : ind == 1 ? "another source is already warming the battery (left alone)" : null;
        other = ind == 1 && why != null && why.startsWith("another");
        if (why != null) {
            if (!why.equals(refused)) Log.i("warm", "not started: " + why);
            refused = why;
            state = "waiting";
            return;
        }
        if (refused.startsWith("another")) Log.i("warm", "the other source stopped");
        refused = "";
        car.route(r.km);
        car.time(r.min);
        car.pause(10);
        car.station(2, 3);
        car.pause(130);
        active = true;
        lit = false;
        retried = false;
        startedAt = keptAt = now;
        state = ind < 0 ? "requested" : "waiting";
        Log.i("warm", "started: " + r.km + " km, " + r.min + " min");
    }

    private void stopNow() {
        car.route(KM_OFF);
        car.time(MIN_OFF);
        car.station(0, 0);
        car.pause(130);
        active = false;
        if (!state.equals("timed_out") && !state.equals("ended")) state = "off";
        refused = "";
        Log.i("warm", "stopped");
    }

    /** the indicator after a start: on in time, or not (a timeout); going off once on is the car ending it */
    private void watch(long now) {
        int ind = car.indicator();
        if (ind < 0) return;
        if (ind == 1 && !lit) {
            lit = true;
            state = "active";
            Log.i("warm", "the car's indicator is on, " + (now - startedAt) / 1000 + " s after the start");
        } else if (ind == 0 && lit && !retried) {
            // the car ending it, or another source's stop (station 0, 0) ending ours: start once more to tell them apart
            Log.i("warm", "indicator off: the car or another source ended it; starting once more");
            Request r = holder();
            car.route(r.km);
            car.time(r.min);
            car.pause(10);
            car.station(2, 3);
            car.pause(130);
            retried = true;
            lit = false;
            startedAt = keptAt = now;
            state = "waiting";
        } else if (ind == 0 && lit) {
            Log.i("warm", "the car ended it (indicator off)");
            giveUp();
            stopNow();
            state = "ended";
        } else if (ind == 0 && now - startedAt >= ACTIVATION_MS) {
            Log.i("warm", "the car's indicator didn't come on within " + ACTIVATION_MS / 60000 + " min");
            giveUp();
            stopNow();
            state = "timed_out";
        }
    }

    /** every standing id is ended: none of them starts the car again */
    private void giveUp() {
        ended.addAll(requests.keySet());
        // ids are per request: past 256, forget the oldest ones that no longer stand
        for (Iterator<String> it = ended.iterator(); it.hasNext() && ended.size() > 256;) {
            if (!requests.containsKey(it.next())) it.remove();
        }
    }

    static int clamp(int v, int max) {
        return v < 0 ? 0 : v > max ? max : v;
    }

    /** 1-64 characters of letters, digits, '.', '_' and '-' */
    static boolean validName(String s) {
        if (s.length() < 1 || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                    || ch == '.' || ch == '_' || ch == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** the car's services through Car.Reflect's lookup */
    static final class Reflect implements Hw {
        private final Car.Reflect reads;

        Reflect(Car.Reflect reads) {
            this.reads = reads;
        }

        public int ready() {
            return reads.ready();
        }

        public int setting() {
            return reads.setting();
        }

        public int indicator() {
            return reads.indicator();
        }

        public void route(int km) {
            hev("setBattCondRouteDis", new Class<?>[]{int.class}, km);
        }

        public void time(int min) {
            hev("setBattCondRemainTime", new Class<?>[]{int.class}, min);
        }

        public void station(int a, int b) {
            hev("setBattCondEvStation", new Class<?>[]{int.class, int.class}, a, b);
        }

        public long now() {
            return android.os.SystemClock.elapsedRealtime();
        }

        public void pause(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private String lastError = "";

        /** a write on the HEV service; a failure is logged once per kind, not thrown */
        private void hev(String method, Class<?>[] types, Object... args) {
            try {
                Object h = reads.hevService();
                if (h == null) throw new IllegalStateException("HEV service not found");
                Method m = h.getClass().getMethod(method, types);
                m.invoke(h, args);
            } catch (Throwable t) {
                String e = method + ": " + Log.describe(t);
                if (!e.equals(lastError)) Log.w("warm", "car write failed " + e);
                lastError = e;
            }
        }
    }
}
