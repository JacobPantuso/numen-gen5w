package numen;

import java.io.IOException;
import java.io.InputStream;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Battery warming under HMG-API: its shared "conditioning" command instead of Warm's own car calls, so Numen and other
 * mods never start and stop the car against each other. HMG-API keeps the route values going, watches the car's
 * indicator (5 min on an EV6, 2 min on others) and stops when the mod is turned off. It takes the command only once the
 * owner has allowed it for this mod.
 *
 * Kept from Warm: requests by id with a lease, on while any stands; an id the car ended never starts it again; while
 * another source is warming, a request waits. A charger request is an "auto-start", which HMG-API refuses after a stop by
 * hand or a start that timed out, until the next "start" (Numen's Precondition Now, or another mod's).
 *
 * A start this lost sight of (no answer in time, or the daemon was restarted) is looked for and ended: HMG-API keeps a
 * request until it is told to stop.
 */
final class HmgCond implements Cond {
    /** hmgapid vehicle-do conditioning <args>: its answer; a fake in the test */
    interface Cmd {
        String run(String... args) throws IOException;

        long now();
    }

    static final long TICK_MS = 3000, RETRY_MS = 15000, TIMEOUT_MS = 6000, ADOPT_MS = 60000;
    static final int LOOKS = 40;

    private static final class Request {
        final boolean auto;
        final int km, min;
        final long endsAt;

        Request(boolean auto, int km, int min, long endsAt) {
            this.auto = auto;
            this.km = km;
            this.min = min;
            this.endsAt = endsAt;
        }
    }

    /** what state() answers, without waiting for a command in progress */
    private static final class Shown {
        final String state;
        final long endsAt;   // of the request that holds it; 0: none

        Shown(String state, long endsAt) {
            this.state = state;
            this.endsAt = endsAt;
        }
    }

    private final Cmd cmd;
    private final String mod;
    private final Map<String, Request> requests = new LinkedHashMap<String, Request>();
    private final Set<String> ended = new LinkedHashSet<String>();
    private boolean mine;          // HMG-API holds a start of ours
    private boolean other;         // another source was warming at the last try
    private int sentKm, sentMin;
    private long nextTry;
    private boolean closed;
    private int looks;             // tries left to find out whether HMG-API holds a start of ours
    private long nextLook, keepFor, adoptUntil;   // a found one is kept this long for the phone to ask again
    private String state = "off", said = "";
    private volatile Shown shown = new Shown("off", 0);
    private Thread timer;

    HmgCond(Cmd cmd, String mod) {
        this.cmd = cmd;
        this.mod = mod;
    }

    /** at the daemon's start: a request it held before is still on. Kept a minute for the phone to ask again, then stopped */
    synchronized void resume() {
        look(cmd.now(), ADOPT_MS);
        ensureTimer();
    }

    /** hmgapid may take 10 s where this waits TIMEOUT_MS, so after a start without an answer the look comes later */
    private void look(long at, long keep) {
        looks = LOOKS;
        nextLook = at;
        keepFor = keep;
    }

    private void findOurs(long now) {
        if (mine || looks == 0 || now < nextLook) return;
        looks--;
        nextLook = now + RETRY_MS;
        try {
            String a = cmd.run("status");
            if (!a.startsWith("ok ") && !a.startsWith("refused:")) return;
            looks = 0;
            if (!a.endsWith(" (" + mod + ")")) {
                // refused: the owner hasn't allowed it, which hides who holds it. A stop needs no OK, but may be another mod's
                return;
            }
            mine = true;
            adoptUntil = now + keepFor;
            sentKm = sentMin = -1;
            state = a.substring(3, a.indexOf(" ("));
            Log.i("warm", "found our own request still on: " + state);
        } catch (IOException e) {
            say("HMG-API didn't answer: " + Log.describe(e));
        }
    }

    public String request(String id, boolean auto, int km, int min, int leaseSec) {
        if (id == null || !Warm.validName(id) || km < 0 || min < 0 || leaseSec < 1 || leaseSec > Warm.MAX_LEASE_SEC) {
            return "ERR bad_request";
        }
        String err;
        synchronized (this) {
            if (closed) return "ERR closing";
            boolean fresh = !requests.containsKey(id);
            requests.remove(id);
            requests.put(id, new Request(auto, Warm.clamp(km, Warm.KM_MAX), Warm.clamp(min, Warm.MIN_MAX), cmd.now() + leaseSec * 1000L));
            if (fresh) nextTry = 0;
            err = reconcile(false);
            if (err != null) {   // answered: forgotten, so the phone may ask again once the owner allows it
                requests.remove(id);
                ended.remove(id);
            }
            show();
        }
        if (err != null) return "ERR " + err;
        ensureTimer();
        return "OK";
    }

    public synchronized String release(String id) {
        if (id == null || !Warm.validName(id)) return "ERR bad_request";
        if (requests.remove(id) != null) reconcile(false);
        show();
        return "OK";
    }

    /** as Warm's: "STATE <state> <numen|-> <seconds left of the holder's lease, or -1>" */
    public String state() {
        Shown s = shown;
        return s.endsAt == 0 ? "STATE " + s.state + " - -1"
                : "STATE " + s.state + " " + Warm.SOURCE + " " + Math.max(0, (s.endsAt - cmd.now() + 999) / 1000);
    }

    /** the daemon is ending: stop what this started */
    public synchronized void close() {
        closed = true;
        requests.clear();
        if (timer != null) timer.interrupt();
        reconcile(false);
        show();
    }

    /** every few seconds: leases, how HMG-API's request is doing, another source ending */
    synchronized void tick() {
        reconcile(true);
        show();
    }

    /** null, or why the newest request can't be taken */
    private String reconcile(boolean check) {
        long now = cmd.now();
        for (Iterator<Map.Entry<String, Request>> it = requests.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, Request> e = it.next();
            if (e.getValue().endsAt > now) continue;
            Log.i("warm", "lease ended: " + e.getKey());
            it.remove();
        }
        if (check) findOurs(now);
        Request r = holder();
        try {
            if (mine && (check || r == null)) watch();
            r = holder();
            if (r == null) {
                other = false;
                nextTry = 0;
                if (mine && (closed || now >= adoptUntil)) {
                    String a = cmd.run("stop");
                    if (!a.startsWith("ok")) throw new IOException(a);
                    mine = false;
                    state = "off";
                    Log.i("warm", "stopped");
                } else if (!mine && state.equals("waiting")) {
                    state = "off";   // it only ever waited for another source, or for READY
                }
                return null;
            }
            adoptUntil = 0;
            if (!mine) return now < nextTry ? null : start(r, now);
            if (r.km != sentKm || r.min != sentMin) {
                String a = cmd.run("route", "" + r.km, "" + r.min);
                if (a.startsWith("ok")) {
                    sentKm = r.km;
                    sentMin = r.min;
                }
            }
            return null;
        } catch (IOException e) {
            nextTry = now + RETRY_MS;
            if (!mine) look(cmd.now() + RETRY_MS, 0);
            say("HMG-API didn't answer: " + Log.describe(e));
            return mine ? null : "hmgapi";
        }
    }

    private String start(Request r, long now) throws IOException {
        String a = cmd.run(r.auto ? "auto-start" : "start", "" + r.km, "" + r.min);
        other = false;
        // ours already: this daemon was restarted while HMG-API kept the request
        if (a.startsWith("ok conditioning started") || a.equals("ok already conditioning (" + mod + ")")) {
            boolean kept = a.startsWith("ok already");
            mine = true;
            looks = 0;
            sentKm = kept ? -1 : r.km;   // kept: with the route it had, so ours is sent at the next tick
            sentMin = kept ? -1 : r.min;
            state = "waiting";
            said = "";
            Log.i("warm", "started through HMG-API" + (r.auto ? " (charger)" : "") + ": " + r.km + " km, " + r.min + " min");
            return null;
        }
        nextTry = now + RETRY_MS;
        say("not started: " + a);
        other = a.startsWith("ok already conditioning") || a.startsWith("refused: the car is already conditioning");
        if (other || a.startsWith("refused: the car isn't READY") || a.startsWith("refused: Battery Conditioning is off")) {
            state = "waiting";   // these pass: tried again while the lease stands
            return null;
        }
        if (!a.startsWith("refused:") && !a.startsWith("not declared")) throw new IOException(a);
        // the owner hasn't allowed it, the pack is warm, or automatic starts wait for a manual one: not by itself
        giveUp();
        state = "off";
        return "refused";
    }

    /** what became of our start: still ours, or ended (by the car, another mod or the owner) or timed out */
    private void watch() throws IOException {
        String a = cmd.run("status");
        if (a.startsWith("refused:")) {   // the owner took the permission back: a stop is still taken
            String b = cmd.run("stop");
            if (!b.startsWith("ok")) throw new IOException(b);
            mine = false;
            state = "off";
            Log.i("warm", "stopped: " + a);
            giveUp();
            return;
        }
        if (!a.startsWith("ok ")) throw new IOException(a);
        int by = a.indexOf(" (");
        String s = by < 0 ? a.substring(3) : a.substring(3, by);
        if (by >= 0 && a.substring(by + 1).equals("(" + mod + ")")) {
            if (!s.equals(state)) Log.i("warm", "HMG-API: " + s);
            state = s;
            return;
        }
        mine = false;
        state = s.equals("timed_out") ? s : "ended";
        Log.i("warm", state.equals("timed_out") ? "the car's indicator didn't come on in time" : "the car or another source ended it (" + a.substring(3) + ")");
        giveUp();
    }

    private Request holder() {
        Request pick = null;
        for (Map.Entry<String, Request> e : requests.entrySet()) if (!ended.contains(e.getKey())) pick = e.getValue();
        return pick;
    }

    private void giveUp() {
        ended.addAll(requests.keySet());
        for (Iterator<String> it = ended.iterator(); it.hasNext() && ended.size() > 256;) {
            if (!requests.containsKey(it.next())) it.remove();
        }
    }

    private void show() {
        Request r = holder();
        shown = other && r != null ? new Shown("active", 0) : new Shown(state, r == null ? 0 : r.endsAt);
    }

    /** a line that repeats on every retry is logged once */
    private void say(String line) {
        if (!line.equals(said)) Log.i("warm", line);
        said = line;
    }

    private synchronized void ensureTimer() {
        if (timer != null || closed) return;
        timer = new Thread("numen-warm") {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(TICK_MS);
                    } catch (InterruptedException e) {
                        synchronized (HmgCond.this) {
                            if (closed) return;
                        }
                        continue;
                    }
                    try {
                        synchronized (HmgCond.this) {
                            if (closed) return;
                            if (mine || looks > 0 || !requests.isEmpty()) tick();
                        }
                    } catch (Throwable t) {
                        Log.w("warm", "tick failed: " + Log.describe(t));
                    }
                }
            }
        };
        timer.setDaemon(true);
        timer.start();
    }

    /**
     * hmgapid takes any root caller as the owner ("-"): no permission asked, and the start isn't this mod's. A caller that
     * isn't root is known by its service's session, so it is run as the system user (numen-rssi --as-system), never as root.
     */
    static final class Hmgapid implements Cmd {
        public long now() {
            return android.os.SystemClock.elapsedRealtime();
        }

        static String[] command(String tool, String... args) {
            String[] c = new String[args.length + 5];
            c[0] = tool;
            c[1] = "--as-system";
            c[2] = "/system/bin/hmgapid";
            c[3] = "vehicle-do";
            c[4] = "conditioning";
            System.arraycopy(args, 0, c, 5, args.length);
            return c;
        }

        public String run(String... args) throws IOException {
            if (WalkAway.RSSI == null) throw new IOException("no NUMEN_RSSI");
            String[] c = command(WalkAway.RSSI, args);
            final Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
            Thread guard = new Thread("numen-hmgapid") {
                public void run() {
                    try {
                        Thread.sleep(TIMEOUT_MS);
                        p.destroy();
                    } catch (InterruptedException e) {
                        // answered in time
                    }
                }
            };
            guard.setDaemon(true);
            guard.start();
            try {
                InputStream in = p.getInputStream();
                StringBuilder sb = new StringBuilder();
                byte[] b = new byte[512];
                for (int n; (n = in.read(b)) >= 0;) sb.append(new String(b, 0, n, "UTF-8"));
                String a = sb.toString().trim();
                if (a.length() == 0) throw new IOException("no answer");
                return a;
            } finally {
                guard.interrupt();
                p.destroy();
            }
        }
    }
}
