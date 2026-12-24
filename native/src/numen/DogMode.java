package numen;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Dog Mode as ccNC runs it: read-only here. ccNC writes FILE the moment the owner taps Start, with the car still on:
 *   {"v":1,"state":"off"|"armed","setTempC":21.0,"id":"<new per run>","at":<elapsedRealtime ms>,"boot":"<boot_id>"}
 * Numen hears of it at once, because the link may close when the car leaves Ready (a Numen without whileOff) and does when
 * the phone walks off with its owner; from there it follows the climate through Bluelink. "armed" says that Dog Mode was started, never that the climate runs.
 *
 * It is over when the file says off, when the file is from an earlier boot, or when the car was switched off and is back
 * in Ready, whatever the file still says. Ready stays 0 while the climate runs with the car off (checked on an IONIQ 6).
 * A file that can't be read changes nothing: a passing read error must not end it.
 */
final class DogMode {
    static final String FILE = "/data/ccnc/dogmode.json";
    static final long POLL_MS = 500;
    /** how long the car has to read not Ready, or Ready again, to count: one odd reading must not end Dog Mode */
    static final long OFF_MS = 3000, ON_MS = 1000;

    private final String boot;
    private String id;
    private Object temp;
    private boolean known, armed, wasOff;
    private long offSince = -1, onSince = -1;
    /** the run that ended by the car being back in Ready: its file may still say armed */
    private String overId;

    DogMode(String boot) {
        this.boot = boot;
    }

    synchronized boolean armed() {
        return armed;
    }

    /** the status field: null while ccNC has written nothing, else state, setTempC and id (both null when off) */
    synchronized Map<String, Object> value() {
        if (!known) return null;
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("state", armed ? "armed" : "off");
        m.put("setTempC", armed ? temp : null);
        m.put("id", armed ? id : null);
        return m;
    }

    /** one look at the file and at Ready (1, 0, -1 unknown), now in monotonic ms; true when the status field changed */
    synchronized boolean update(String text, int ready, long now) {
        Map<String, Object> before = value();
        file(text);
        if (armed) back(ready, now);
        Map<String, Object> after = value();
        return before == null ? after != null : !before.equals(after);
    }

    private void file(String text) {
        Map<String, Object> f;
        try {
            f = Json.object(text);
        } catch (RuntimeException e) {
            return;
        }
        Object v = f.get("v"), state = f.get("state"), run = f.get("id"), t = f.get("setTempC");
        if (!(v instanceof Number) || ((Number) v).intValue() != 1) return;
        if ("off".equals(state)) {
            known = true;
            end("ccNC says off");
        } else if ("armed".equals(state) && run instanceof String && ((String) run).matches("[A-Za-z0-9._-]{1,64}")) {
            known = true;
            if (boot.isEmpty() || !boot.equals(f.get("boot"))) {
                end("the file is from before the head unit restarted");
                return;
            }
            if (run.equals(overId)) return;
            if (!armed || !run.equals(id)) {
                armed = true;
                id = (String) run;
                wasOff = false;
                offSince = onSince = -1;
                Log.i("dogmode", "started in ccNC, set to " + t + " C: walk-away lock stands down");
            }
            double c = t instanceof Number ? ((Number) t).doubleValue() : Double.NaN;
            temp = c >= 10 && c <= 40 ? t : null;
        }
    }

    /** the owner is back once the car, off since the start, is in Ready again */
    private void back(int ready, long now) {
        if (ready == 0) {
            onSince = -1;
            if (offSince < 0) offSince = now;
            if (now - offSince >= OFF_MS) wasOff = true;
        } else if (ready == 1) {
            offSince = -1;
            if (onSince < 0) onSince = now;
            if (wasOff && now - onSince >= ON_MS) {
                overId = id;
                end("the car is back in Ready");
            }
        }
    }

    private void end(String why) {
        if (armed) Log.i("dogmode", "over: " + why);
        armed = false;
        id = null;
        temp = null;
    }

    /** the daemon's thread: looks every POLL_MS, and a change goes to the connected phones at once */
    void start(final Hub hub) {
        Thread t = new Thread("numen-dogmode") {
            public void run() {
                boolean failed = false;
                while (true) {
                    try {
                        int ready = armed() ? hub.car.ready() : -1;
                        if (update(Discovery.read(FILE), ready, android.os.SystemClock.elapsedRealtime())) hub.bodyChanged();
                        failed = false;
                    } catch (Throwable e) {
                        if (!failed) Log.w("dogmode", "not read: " + Log.describe(e));
                        failed = true;
                    }
                    Daemon.sleep(POLL_MS);
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }
}
