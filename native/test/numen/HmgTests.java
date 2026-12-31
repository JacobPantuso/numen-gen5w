package numen;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Under HMG-API: the hotspot's interface, and warming through its conditioning command. */
final class HmgTests {
    static final class Fake implements HmgCond.Cmd {
        final List<String> calls = new ArrayList<String>();
        long now = 1000;
        String start = "ok conditioning started", status = "ok waiting (numen-link)";
        boolean down;

        public String run(String... args) throws IOException {
            if (down) throw new IOException("no answer");
            StringBuilder sb = new StringBuilder();
            for (String a : args) sb.append(sb.length() == 0 ? "" : " ").append(a);
            calls.add(sb.toString());
            if (args[0].equals("status")) return status;
            return args[0].endsWith("start") ? start : args[0].equals("stop") ? "ok conditioning stopped" : "ok conditioning route";
        }

        public long now() {
            return now;
        }
    }

    static void run() {
        String on = "{\"mode\": \"on\", \"boot\": \"b1\", \"state\": 13, \"iface\": \"tether\", \"channel\": 36}";
        Tests.check("hotspot: ap2 mode's interface", Platform.hotspot(on, "b1").equals("tether")
                && Platform.hotspot(on.replace("tether", "wlan1"), "b1").equals("wlan1"));
        Tests.check("hotspot: wlan0 without ap2 mode, on its fallback, or from another boot", Platform.hotspot("", "b1").equals("wlan0")
                && Platform.hotspot(on.replace("\"on\"", "\"fallback\""), "b1").equals("wlan0") && Platform.hotspot(on, "b2").equals("wlan0")
                && Platform.hotspot(on, "").equals("wlan0"));
        String arp = "192.168.77.20 0x1 0x2 aa:bb:cc:00:00:01 * tether\n192.168.1.1 0x1 0x2 aa:bb:cc:00:00:02 * wlan0\n";
        Tests.check("ARP: in ap2 mode the phone, never the home network's addresses",
                Discovery.parseArp(arp, "tether").equals(Arrays.asList("192.168.77.20")));
        Tests.check("not HMG-API without its environment", !Platform.HMG && Platform.DIR.equals("/data/nemesis/numen"));

        Fake f = new Fake();
        HmgCond c = new HmgCond(f, "numen-link");
        Tests.check("hmg: bad request refused, nothing sent", c.request("a b", false, 1, 1, 10).startsWith("ERR") && f.calls.isEmpty());
        Tests.check("hmg: now is a start", c.request("p.a", false, 12, 20, 60).equals("OK") && f.calls.equals(Arrays.asList("start 12 20")));
        Tests.check("hmg: STATE names numen with the lease: " + c.state(), c.state().equals("STATE waiting numen 60"));
        f.calls.clear();
        c.request("p.a", false, 12, 20, 60);
        Tests.check("hmg: a renewal with the same route sends nothing: " + f.calls, f.calls.isEmpty());
        c.request("p.a", false, 11, 18, 60);
        Tests.check("hmg: a new route is a route: " + f.calls, f.calls.equals(Arrays.asList("route 11 18")));
        f.status = "ok active (numen-link)";
        c.tick();
        Tests.check("hmg: active from its status", c.state().startsWith("STATE active numen"));
        f.calls.clear();
        c.release("p.a");
        Tests.check("hmg: release checks it's ours, then stops: " + f.calls, f.calls.equals(Arrays.asList("status", "stop"))
                && c.state().equals("STATE off - -1"));

        f = new Fake();
        c = new HmgCond(f, "numen-link");
        c.request("p.b", true, 30, 40, 60);
        Tests.check("hmg: a charger is an auto-start", f.calls.equals(Arrays.asList("auto-start 30 40")));
        f.now += 61000;
        c.tick();
        Tests.check("hmg: the lease ending stops it", f.calls.contains("stop") && c.state().equals("STATE off - -1"));

        f = new Fake();
        c = new HmgCond(f, "numen-link");
        c.request("p.c", false, 5, 5, 600);
        f.status = "ok timed_out";
        c.tick();
        f.calls.clear();
        f.now += 60000;
        c.request("p.c", false, 4, 4, 600);
        c.tick();
        Tests.check("hmg: timed out: shown, the same id never starts again: " + f.calls + " " + c.state(),
                f.calls.isEmpty() && c.state().equals("STATE timed_out - -1"));
        Tests.check("hmg: a new id starts", c.request("p.d", false, 4, 4, 600).equals("OK") && f.calls.contains("start 4 4"));
        f.status = "ok active (other-mod)";
        f.calls.clear();
        c.release("p.d");
        Tests.check("hmg: another mod's warming is never stopped: " + f.calls, !f.calls.contains("stop"));

        f = new Fake();
        f.start = "ok already conditioning (other-mod)";
        c = new HmgCond(f, "numen-link");
        Tests.check("hmg: another source warming: waits, shown active", c.request("p.e", false, 5, 5, 60).equals("OK")
                && c.state().equals("STATE active - -1"));
        f.start = "ok conditioning started";
        c.tick();
        Tests.check("hmg: not retried at once", f.calls.size() == 1);
        f.now += HmgCond.RETRY_MS;
        c.tick();
        Tests.check("hmg: starts once that ends", f.calls.size() == 2 && c.state().startsWith("STATE waiting numen"));

        f = new Fake();
        f.start = "refused: the owner hasn't allowed conditioning for numen-link yet (HMG-API app: Mods, numen-link)";
        c = new HmgCond(f, "numen-link");
        Tests.check("hmg: not allowed by the owner is an error", c.request("p.f", true, 5, 5, 60).startsWith("ERR"));
        f.now += 60000;
        c.tick();
        Tests.check("hmg: and isn't retried: " + f.calls, f.calls.size() == 1 && c.state().equals("STATE off - -1"));

        f.start = "ok conditioning started";
        Tests.check("hmg: the same id starts once the owner allows it", c.request("p.f", true, 5, 5, 60).equals("OK")
                && c.state().startsWith("STATE waiting numen"));

        f = new Fake();
        f.start = "ok already conditioning (numen-link)";
        c = new HmgCond(f, "numen-link");
        c.request("p.g", false, 5, 5, 60);
        Tests.check("hmg: takes its own request back after a restart", c.state().startsWith("STATE waiting numen"));
        c.close();
        Tests.check("hmg: close stops it", f.calls.contains("stop") && c.request("p.h", false, 1, 1, 10).startsWith("ERR"));

        f = new Fake();
        f.down = true;
        c = new HmgCond(f, "numen-link");
        Tests.check("hmg: no answer is an error", c.request("p.i", false, 5, 5, 60).startsWith("ERR"));

        // as hmgapid answers a caller it takes for the owner: never counted as ours, so it must never be asked as root
        f = new Fake();
        c = new HmgCond(f, "numen-link");
        c.request("p.j", true, 40, 40, 60);
        f.status = "ok waiting (-)";
        c.tick();
        Tests.check("hmg: the owner's own request isn't taken as ours", c.state().startsWith("STATE ended"));
        Tests.check("hmg: hmgapid is run as the system user, never as root", Arrays.asList(HmgCond.Hmgapid.command("/d/numen-rssi", "auto-start", "4", "5"))
                .equals(Arrays.asList("/d/numen-rssi", "--as-system", "/system/bin/hmgapid", "vehicle-do", "conditioning", "auto-start", "4", "5")));

        f = new Fake();
        c = new HmgCond(f, "numen-link");
        c.request("p.k", false, 5, 5, 600);
        f.status = "refused: the owner didn't allow conditioning for numen-link (HMG-API app: Mods, numen-link)";
        f.calls.clear();
        c.tick();
        c.tick();
        Tests.check("hmg: permission taken back: stopped, once: " + f.calls, f.calls.equals(Arrays.asList("status", "stop")) && c.state().equals("STATE off - -1"));

        f = new Fake();
        f.status = "ok active (numen-link)";
        c = new HmgCond(f, "numen-link");
        c.resume();
        c.tick();
        Tests.check("hmg: after a restart its own request is found and kept for the phone: " + f.calls, !f.calls.contains("stop") && c.state().startsWith("STATE active"));
        f.now += HmgCond.ADOPT_MS;
        c.tick();
        Tests.check("hmg: and stopped when no phone asks", f.calls.contains("stop") && c.state().equals("STATE off - -1"));
        c.close();

        f = new Fake();
        f.status = "ok active (numen-link)";
        c = new HmgCond(f, "numen-link");
        c.resume();
        c.tick();
        c.request("p.l", false, 7, 8, 600);
        Tests.check("hmg: a phone that asks again takes it over, with its route: " + f.calls, f.calls.contains("route 7 8") && !f.calls.contains("start 7 8"));
        c.release("p.l");
        Tests.check("hmg: and its release stops it at once", f.calls.contains("stop"));
        c.close();

        f = new Fake();
        f.status = "ok active (other-mod)";
        c = new HmgCond(f, "numen-link");
        c.resume();
        c.tick();
        f.now += HmgCond.ADOPT_MS * 2;
        c.tick();
        Tests.check("hmg: after a restart another mod's is left alone: " + f.calls, f.calls.equals(Arrays.asList("status")));
        c.close();

        f = new Fake();
        f.down = true;
        c = new HmgCond(f, "numen-link");
        c.request("p.m", true, 5, 5, 60);
        f.down = false;
        c.tick();
        Tests.check("hmg: a start without an answer: not looked for before it can have landed", f.calls.isEmpty());
        f.now += HmgCond.RETRY_MS;
        c.tick();
        Tests.check("hmg: one that landed late is found and stopped: " + f.calls, f.calls.contains("stop") && c.state().equals("STATE off - -1"));
        c.close();

        Tests.check("hotspot: wlan0 as a client is not the hotspot", Platform.unlessClient("wlan0", "stopped running").equals("none")
                && Platform.unlessClient("wlan0", "stopped ").equals("wlan0") && Platform.unlessClient("tether", "running ").equals("tether"));

        f = new Fake();
        f.start = "ok already conditioning (other-mod)";
        c = new HmgCond(f, "numen-link");
        c.request("p.n", false, 5, 5, 60);
        c.release("p.n");
        Tests.check("hmg: released while another mod warms: off, not waiting: " + c.state(), c.state().equals("STATE off - -1") && !f.calls.contains("stop"));
    }
}
