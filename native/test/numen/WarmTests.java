package numen;

import java.util.ArrayList;
import java.util.List;

/** Warm against a fake car: start, keep-alive, leases, another source, the car ending it, close. */
final class WarmTests {
    static final class Hw implements Warm.Hw {
        int ready = 1, setting = 2, indicator = 0;
        long now = 1000;
        final List<String> calls = new ArrayList<String>();

        public int ready() { return ready; }
        public int setting() { return setting; }
        public int indicator() { return indicator; }
        public void route(int km) { calls.add("route " + km); }
        public void time(int min) { calls.add("time " + min); }
        public void station(int a, int b) { calls.add("station " + a + "," + b); }
        public long now() { return now; }
        public void pause(long ms) { }
    }

    static int count(List<String> l, String s) {
        int n = 0;
        for (String x : l) if (x.equals(s)) n++;
        return n;
    }

    static void run() {
        Hw h = new Hw();
        Warm w = new Warm(h);
        Tests.check("warm: bad requests refused", w.request("a b", false, 1, 1, 10).startsWith("ERR") && w.request("x", false, -1, 1, 10).startsWith("ERR")
                && w.request("x", false, 1, 1, 0).startsWith("ERR") && w.request("x", false, 1, 1, 1801).startsWith("ERR") && h.calls.isEmpty());
        Tests.check("warm: a request starts the car", w.request("p.a", false, 12, 20, 60).equals("OK")
                && h.calls.equals(java.util.Arrays.asList("route 12", "time 20", "station 2,3")));
        Tests.check("warm: STATE names numen with the lease: " + w.state(), w.state().equals("STATE waiting numen 60"));
        h.calls.clear();
        h.indicator = 1;
        h.now += 5000;
        w.tick();
        Tests.check("warm: indicator on -> active, keep-alive has no station event: " + h.calls,
                w.state().startsWith("STATE active numen") && h.calls.equals(java.util.Arrays.asList("route 12", "time 20")));
        h.calls.clear();
        w.request("p.a", false, 9, 15, 60);
        Tests.check("warm: renewal sends no second start", count(h.calls, "station 2,3") == 0);
        w.request("p.b", false, 5, 8, 60);
        w.release("p.b");
        Tests.check("warm: releasing one of two keeps the car on", count(h.calls, "station 0,0") == 0);
        w.release("p.a");
        Tests.check("warm: the last release stops the car: " + h.calls, count(h.calls, "station 0,0") == 1 && h.calls.contains("route 2047"));
        Tests.check("warm: STATE off after release", w.state().equals("STATE off - -1"));

        // another source is warming: wait, never touch; start when it ends while the lease stands
        h = new Hw();
        h.indicator = 1;
        w = new Warm(h);
        w.request("p.c", false, 10, 10, 60);
        Tests.check("warm: another source warming -> no car call: " + h.calls, h.calls.isEmpty());
        Tests.check("warm: another source shows active with no source: " + w.state(), w.state().equals("STATE active - -1"));
        w.release("p.c");
        Tests.check("warm: releasing while another source warms sends no stop", h.calls.isEmpty());
        w.request("p.d", false, 10, 10, 60);
        h.indicator = 0;
        h.now += 3000;
        w.tick();
        Tests.check("warm: the other source ends -> this starts", count(h.calls, "station 2,3") == 1);

        // the lease runs out
        h = new Hw();
        w = new Warm(h);
        w.request("p.e", false, 10, 10, 5);
        h.now += 5000;
        w.tick();
        Tests.check("warm: lease end stops the car", count(h.calls, "station 0,0") == 1 && w.state().equals("STATE off - -1"));

        // the car ends it: that id never restarts, a new id does
        h = new Hw();
        w = new Warm(h);
        w.request("p.f", false, 10, 10, 600);
        h.indicator = 1;
        h.now += 3000;
        w.tick();
        h.indicator = 0;
        h.now += 3000;
        w.tick();
        Tests.check("warm: indicator off once -> starts once more, no stop: " + h.calls, count(h.calls, "station 2,3") == 2 && count(h.calls, "station 0,0") == 0);
        h.indicator = 1;
        h.now += 3000;
        w.tick();
        Tests.check("warm: back on after the restart -> active", w.state().startsWith("STATE active numen"));
        h.indicator = 0;
        h.now += 3000;
        w.tick();
        Tests.check("warm: off again -> the car ended it: " + w.state(), count(h.calls, "station 0,0") == 1 && w.state().startsWith("STATE ended"));
        h.calls.clear();
        w.request("p.f", false, 10, 10, 600);
        h.now += 3000;
        w.tick();
        Tests.check("warm: the ended id doesn't restart", h.calls.isEmpty());
        w.request("p.g", false, 10, 10, 600);
        Tests.check("warm: a new id starts again", count(h.calls, "station 2,3") == 1);

        // a slow car (EV6: up to 5 min) is left to start; no activation in 7 min: timed_out
        h = new Hw();
        w = new Warm(h);
        w.request("p.h", false, 10, 10, 600);
        h.now += 5 * 60000;
        w.tick();
        Tests.check("warm: no indicator after 5 min -> still waiting, no stop", w.state().startsWith("STATE waiting numen") && count(h.calls, "station 0,0") == 0);
        h.now += Warm.ACTIVATION_MS - 5 * 60000;
        w.tick();
        Tests.check("warm: no indicator in 7 min -> timed_out and stopped", w.state().startsWith("STATE timed_out") && count(h.calls, "station 0,0") == 1);

        // not ready / setting off: no car call, waiting
        h = new Hw();
        h.ready = 0;
        w = new Warm(h);
        w.request("p.i", false, 10, 10, 60);
        Tests.check("warm: not READY -> no car call", h.calls.isEmpty() && w.state().startsWith("STATE waiting"));
        h.ready = 1;
        h.setting = 1;
        w.tick();
        Tests.check("warm: setting off -> no car call", h.calls.isEmpty());

        // close stops only what this started
        h = new Hw();
        w = new Warm(h);
        w.close();
        Tests.check("warm: close with nothing started sends nothing", h.calls.isEmpty());
        h = new Hw();
        w = new Warm(h);
        w.request("p.j", false, 10, 10, 60);
        w.close();
        Tests.check("warm: close stops what this started", count(h.calls, "station 0,0") == 1);
        Tests.check("warm: no request after close", w.request("p.k", false, 10, 10, 60).equals("ERR closing") && count(h.calls, "station 2,3") == 1);
    }
}
