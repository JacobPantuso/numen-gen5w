package numen;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;

/**
 * The head unit's Numen daemon, started by svc/numen.sh as: app_process /system/bin numen.Daemon run.
 *   run       connect out to phones on the car's Wi-Fi and serve the control socket (the default)
 *   methods   print every method on the IHEVService and IBCMService stubs (to find the car's calls)
 */
public final class Daemon {
    static final int PORT = 47620;
    static final long RETRY_MS = 3000;
    static final String DIR = "/data/nemesis/numen";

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

    static void run() throws IOException, InterruptedException {
        Hub hub = new Hub(new Store(new File(DIR)), new Car.Reflect(), new Cond.Socket(), new Hub.Clock() {
            public long now() {
                return System.currentTimeMillis();
            }
        });
        try {
            CtlSocket.start(hub);
        } catch (IOException e) {
            log("control socket not started: " + e);
        }
        log("started, car " + Base64.encode(hub.store.carId()));
        int attempt = 0;
        while (true) {
            try {
                if (hub.wantsLink()) {
                    List<String> ips = Discovery.neighbours();
                    for (String ip : ips) {
                        if (!hub.wantsLink()) break;
                        attempt++;
                        connect(hub, ip, pick(hub.store.phones(), attempt));
                    }
                }
            } catch (RuntimeException e) {
                log("link: " + e);
            }
            Thread.sleep(RETRY_MS);
        }
    }

    /** the stored phone the hello names this time: the phones in turn (null while only pairing) */
    static Store.Phone pick(List<Store.Phone> phones, int attempt) {
        if (phones.isEmpty()) return null;
        return phones.get(attempt % phones.size());
    }

    /** a connection that has not finished its handshake within this is closed (a peer that accepts and says nothing) */
    static final long HANDSHAKE_MS = 10000;

    private static void connect(Hub hub, String ip, Store.Phone tryPhone) {
        final Socket s = new Socket();
        final Link link = new Link(hub);
        try {
            s.connect(new InetSocketAddress(ip, PORT), 2000);
            Thread dog = new Thread("numen-handshake") {
                public void run() {
                    try {
                        Thread.sleep(HANDSHAKE_MS);
                        if (!link.authenticated()) s.close();
                    } catch (Exception ignored) {
                        // the link ended first
                    }
                }
            };
            dog.setDaemon(true);
            dog.start();
            link.run(s.getInputStream(), s.getOutputStream(), tryPhone);
        } catch (IOException e) {
        } catch (RuntimeException e) {
            log("link error: " + e);
            // no phone at this address, or the link ended: the next address or the next round
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    static void log(String s) {
        System.out.println(System.currentTimeMillis() / 1000 + " numen " + s);
    }
}
