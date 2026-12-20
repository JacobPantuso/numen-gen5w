package numen;

import java.io.IOException;

/** The control commands the UI sends on numen.ctl (one line each). The socket itself is CtlSocket. */
final class Ctl {
    private Ctl() {}

    static String command(Hub hub, String line) {
        String[] f = line.trim().split(" ");
        try {
            if (f[0].equals("PAIR_OPEN") && f.length == 1) return hub.openPairing();
            if (f[0].equals("PAIR_CANCEL") && f.length == 1) {
                hub.cancelPairing();
                return "OK";
            }
            if (f[0].equals("PHONES") && f.length == 1) return hub.phonesJson();
            if (f[0].equals("REMOVE") && f.length == 2) return hub.remove(f[1]);
            if (f[0].equals("STATE") && f.length == 1) {
                return "STATE pairing=" + (hub.pairing() == null ? "closed" : "open") + " phones=" + hub.store.phones().size()
                        + " ready=" + hub.car.ready() + " paused=" + (hub.paused() ? 1 : 0);
            }
        } catch (IOException e) {
            return "ERR store";
        }
        return "ERR unknown_command";
    }
}
