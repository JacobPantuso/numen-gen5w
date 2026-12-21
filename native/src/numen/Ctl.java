package numen;

import java.io.IOException;

/**
 * The control commands the Numen screen sends on numen.ctl (one line each; the reply is text up to the end of the
 * connection, one line for all but LOG). The socket itself is CtlSocket.
 *   PAIR_OPEN, PAIR_CANCEL, PHONES, REMOVE <id>, STATE, COND, FEATURES, WALKAWAY [on|off|line <dBm>], CAR, LOG [n]
 */
final class Ctl {
    static final int LOG_DEFAULT = 200, LOG_MAX = 500;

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
                        + " ready=" + hub.car.ready() + " paused=" + (hub.paused() ? 1 : 0) + " " + hub.counts();
            }
            if (f[0].equals("COND") && f.length == 1) return hub.condState();
            if (f[0].equals("CAR") && f.length == 1) return "CAR " + Hub.carName();
            if (f[0].equals("FEATURES") && f.length == 1) return hub.featuresJson();
            if (f[0].equals("WALKAWAY") && f.length == 1) return hub.walkAway.status();
            if (f[0].equals("WALKAWAY") && f.length == 2 && (f[1].equals("on") || f[1].equals("off"))) {
                return hub.walkAway.setEnabled(f[1].equals("on")) ? hub.walkAway.status() : "ERR store";
            }
            if (f[0].equals("WALKAWAY") && f.length == 3 && f[1].equals("line")) {
                int v;
                try {
                    v = Integer.parseInt(f[2]);
                } catch (NumberFormatException e) {
                    return "ERR bad_request";
                }
                return hub.walkAway.setLine(v) ? hub.walkAway.status() : "ERR store";
            }
            if (f[0].equals("LOG") && (f.length == 1 || f.length == 2)) {
                int n = LOG_DEFAULT;
                if (f.length == 2) {
                    n = number(f[1]);
                    if (n < 1) return "ERR bad_request";
                    n = Math.min(n, LOG_MAX);
                }
                return Log.tail(n);
            }
        } catch (IOException e) {
            return "ERR store";
        }
        return "ERR unknown_command";
    }

    private static int number(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
