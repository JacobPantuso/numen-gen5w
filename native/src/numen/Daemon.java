package numen;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The head unit's Numen daemon, started by svc/numen.sh as: app_process /system/bin numen.Daemon run.
 *   run       connect out to phones on the car's Wi-Fi and serve the control socket (the default)
 *   methods   print every method on the IHEVService and IBCMService stubs (to find the car's calls)
 * One link thread per phone address seen in the ARP table (at most four): a phone that is connected doesn't keep another
 * from pairing.
 */
public final class Daemon {
    static final int PORT = 47620, MAX_PEERS = 4;
    static final long RETRY_MS = 3000, CONNECT_MS = 2000;
    static final String DIR = Platform.DIR;

    /** the link threads by address; guarded by itself */
    private static final Map<String, Peer> peers = new HashMap<String, Peer>();

    private Daemon() {}

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "run";
        if (cmd.equals("methods")) {
            Car.Reflect.dump(System.out);
            return;
        }
        if (!cmd.equals("run")) {
            System.out.println("usage: numen.Daemon run|methods");
            return;
        }
        run();
    }

    private static Cond hmgCond() {
        HmgCond c = new HmgCond(new HmgCond.Hmgapid(), Platform.MOD);
        c.resume();
        return c;
    }

    static void run() throws IOException {
        Managers.start();
        Car.Reflect car = new Car.Reflect();
        final Cond warm = Platform.HMG ? hmgCond() : new Warm(new Warm.Reflect(car));
        final Hub hub = new Hub(new Store(new File(DIR)), car, warm, new Hub.Clock() {
            public long now() {
                return System.currentTimeMillis();
            }
        });
        hub.dog = new DogMode(Discovery.read("/proc/sys/kernel/random/boot_id").trim());
        hub.dog.start(hub);
        hub.walkAway = new WalkAway(new File(DIR, "walkaway"));
        hub.walkAway.start(hub);
        watchCaps(hub);
        Managers.onBody = new Runnable() {
            public void run() {
                hub.bodyChanged();
            }
        };
        Log.i("daemon", "started" + (Platform.HMG ? " under HMG-API" : ""));
        setup(hub);
        try {
            CtlSocket.start(hub);
        } catch (Throwable t) {
            Log.e("ctl", "control socket not started: " + Log.describe(t));
        }
        Runtime.getRuntime().addShutdownHook(new Thread("numen-shutdown") {
            public void run() {
                hub.shutdown("head_unit_off");
                warm.close();
                Log.i("daemon", "shutdown: head_unit_off");
            }
        });
        Set<String> seen = new TreeSet<String>();
        while (true) {
            try {
                List<String> ips = Discovery.neighbours(hub.pairing() != null);
                hub.walkAway.cable(!ips.isEmpty() && Discovery.isWired(ips.get(0)));
                Set<String> now = new TreeSet<String>(ips);
                if (!now.equals(seen)) {
                    for (String ip : now) if (!seen.contains(ip)) Log.i("discovery", "address found: " + ip);
                    for (String ip : seen) if (!now.contains(ip)) Log.i("discovery", "address lost: " + ip);
                    seen = now;
                }
                synchronized (peers) {
                    for (String ip : ips) {
                        if (peers.containsKey(ip)) continue;
                        if (peers.size() >= MAX_PEERS) {
                            Log.w("discovery", "more than " + MAX_PEERS + " phone addresses: " + ip + " not followed");
                            continue;
                        }
                        Peer p = new Peer(hub, ip);
                        peers.put(ip, p);
                        Thread t = new Thread(p, "numen-peer");
                        t.setDaemon(true);
                        t.start();
                    }
                    for (Map.Entry<String, Peer> e : peers.entrySet()) {
                        if (!now.contains(e.getKey())) e.getValue().stop();
                    }
                }
            } catch (Throwable t) {
                Log.e("discovery", Log.describe(t));
            }
            sleep(RETRY_MS);
        }
    }

    /**
     * After a cold boot the car's services come up after the daemon, so the first hello's caps can miss groups (HEV,
     * cluster, BCM). For 10 minutes, every 5 s: when the car can read a group it couldn't before, the open phone links
     * reconnect for the new caps. Only growth counts, so a reading that comes and goes can't make it reconnect over and over.
     */
    static void watchCaps(final Hub hub) {
        Thread t = new Thread("numen-caps") {
            public void run() {
                java.util.Set<String> seen = new java.util.HashSet<String>(hub.car.caps());
                for (long waited = 0; waited < 10 * 60 * 1000L; waited += 5000) {
                    Daemon.sleep(5000);
                    try {
                        List<String> now = hub.car.caps();
                        if (!seen.containsAll(now)) {
                            List<String> added = new ArrayList<String>(now);
                            added.removeAll(seen);
                            seen.addAll(now);
                            Log.i("car", "can read " + added + " now: phones reconnect for the new caps");
                            hub.capsChanged();
                        }
                    } catch (Throwable e) {
                        Log.w("car", "caps watch: " + Log.describe(e));
                    }
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** one phone address: connects while the address is on the ARP table and the car wants a link */
    static final class Peer implements Runnable {
        private final Hub hub;
        private final String ip;
        private volatile boolean stopped;
        private volatile Socket current;

        Peer(Hub hub, String ip) {
            this.hub = hub;
            this.ip = ip;
        }

        public void run() {
            try {
                while (!stopped) {
                    if (hub.wantsLink(ip)) connectOnce();
                    for (long slept = 0; slept < RETRY_MS && !stopped; slept += 250) sleep(250);
                }
            } catch (Throwable t) {
                Log.e("link", "peer " + ip + ": " + Log.describe(t));
            } finally {
                synchronized (peers) {
                    if (peers.get(ip) == this) peers.remove(ip);
                }
            }
        }

        /** the address is gone from the ARP table: its link ends now, not when the phone's silence runs out */
        void stop() {
            stopped = true;
            Socket s = current;
            if (s != null) {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // closed already
                }
            }
        }

        /** the ways this address has failed since it last connected: each is logged once, not every 3 s */
        private final Set<String> failures = new TreeSet<String>();

        private void failed(String why) {
            if (failures.add(why)) Log.i("link", "connect " + ip + ": " + why + " (trying again every 3 s)");
        }

        private void connectOnce() {
            Socket s = new Socket();
            current = s;
            try {
                try {
                    s.connect(new InetSocketAddress(ip, PORT), (int) CONNECT_MS);
                } catch (ConnectException e) {
                    failed("refused");
                    return;
                } catch (SocketTimeoutException e) {
                    failed("timeout");
                    return;
                } catch (IOException e) {
                    failed(Log.describe(e));
                    return;
                }
                if (stopped) return;
                Log.i("link", "connect " + ip + ": ok");
                failures.clear();
                s.setSoTimeout((int) Link.HANDSHAKE_MS);
                try {
                    new Link(hub).run(s.getInputStream(), s.getOutputStream(), ip, s);
                } catch (Throwable t) {
                    Log.w("link", "link " + ip + " ended: " + Log.describe(t));
                }
            } catch (Throwable t) {
                Log.e("link", "connect " + ip + ": " + Log.describe(t));
            } finally {
                current = null;
                try {
                    s.close();
                } catch (IOException ignored) {
                    // already closed
                }
            }
        }
    }

    /**
     * The setup report, first thing after the start: what the car and the unit say, every car read with its raw value or
     * its exception, and the warming state. Each item is on its own line; none of it is a secret.
     */
    static void setup(Hub hub) {
        Log.i("setup", "package " + Link.PKG + ", model " + Link.MODEL + ", can " + Link.CAN + ", car " + Hub.carName()
                + ", powertrain " + Hub.powertrain());
        Log.i("setup", "uid " + uid());
        for (String p : new String[]{"ro.build.product", "ro.build.product2", "ro.build.product3"}) {
            Log.i("setup", "prop " + p + " = " + prop(p));
        }
        Log.i("setup", Platform.hotspot() + " " + (new File("/sys/class/net/" + Platform.hotspot()).exists() ? "present" : "absent"));
        List<String> arp = Discovery.wlanReport();
        if (arp.isEmpty()) Log.i("setup", "arp " + Platform.hotspot() + ": no complete entries");
        for (String line : arp) Log.i("setup", "arp " + Platform.hotspot() + " " + line);
        String warming = hub.condState();   // through the hub, so FEATURES dates the state from here
        if (warming.startsWith("ERR ")) Log.w("setup", "warming state: " + warming.substring(4));
        else Log.i("setup", "warming " + warming);
        for (String line : hub.car.probe()) Log.i("setup", line);
        Log.i("setup", "phones stored " + hub.store.phones().size() + " of " + Store.MAX_PHONES);
        Log.i("setup", hub.walkAway.status() + ", driver on the " + (Managers.rightHandDrive() ? "right" : "left"));
    }

    private static String uid() {
        try {
            return String.valueOf(Class.forName("android.os.Process").getMethod("myUid").invoke(null));
        } catch (Throwable t) {
            return "unknown (" + Log.describe(t) + ")";
        }
    }

    /** a system property as ev-routing reads it (android.os.SystemProperties), or a note why it isn't there */
    static String prop(String name) {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, name);
            return String.valueOf(v);
        } catch (Throwable t) {
            return "not readable (" + Log.describe(t) + ")";
        }
    }
}
