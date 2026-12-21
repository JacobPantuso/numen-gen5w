package numen;

import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;

/**
 * The local socket "numen.ctl". One command per connection, one reply (Ctl.command). Accepted peers: root (0), system
 * (1000), and the Numen APK's own uid, read from /data/system/packages.list (re-read when an unknown uid connects, so
 * the APK can be installed after the daemon starts).
 */
final class CtlSocket {
    static final String NAME = "numen.ctl", APP = "com.nemesis.numen", PACKAGES = "/data/system/packages.list";
    /** the uid last logged as accepted, so each change is logged once */
    private static int loggedUid = -2;

    private CtlSocket() {}

    /** whether a peer uid may use the control socket; packages is the text of packages.list */
    static boolean allowed(int uid, String packages) {
        if (uid == 0 || uid == 1000) return true;
        return uid >= 0 && uid == PackageUid.parse(packages, APP);
    }

    /**
     * The check for one connection, run on the connection's thread. Root and system pass with no file read. Any other
     * uid is looked up in packages.list on every connection (the app may be installed or reinstalled after the daemon
     * started, so nothing is cached). Logs each accepted uid once and every refusal.
     */
    static synchronized boolean admit(int uid, String listPath) {
        boolean ok = uid == 0 || uid == 1000 || (uid >= 0 && uid == PackageUid.parse(Discovery.read(listPath), APP));
        if (ok) {
            if (uid != loggedUid) {
                loggedUid = uid;
                Log.i("ctl", "accepted uid " + uid);
            }
        } else {
            Log.w("ctl", "refused uid " + uid + " (not root, system, or " + APP + ")");
        }
        return ok;
    }

    static void start(final Hub hub) throws java.io.IOException {
        final LocalServerSocket server = new LocalServerSocket(NAME);
        Thread accept = new Thread("numen-ctl") {
            public void run() {
                while (true) {
                    try {
                        final LocalSocket c = server.accept();
                        new Thread("numen-ctl-conn") {
                            public void run() {
                                serve(hub, c);
                            }
                        }.start();
                    } catch (Throwable t) {
                        // an accept error is logged and the loop goes on: the control socket stays up
                        Log.e("ctl", "control socket accept: " + Log.describe(t));
                        try {
                            Thread.sleep(200);
                        } catch (InterruptedException ignored) {
                            return;
                        }
                    }
                }
            }
        };
        accept.setDaemon(true);
        accept.start();
    }

    private static void serve(Hub hub, LocalSocket c) {
        try {
            c.setSoTimeout(5000);
            int uid = c.getPeerCredentials().getUid();
            String reply;
            if (!admit(uid, PACKAGES)) {
                reply = "ERR forbidden";
            } else {
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                String line = r.readLine();
                reply = line == null || line.length() > 200 ? "ERR bad_request" : Ctl.command(hub, line);
            }
            OutputStream o = c.getOutputStream();
            o.write((reply + "\n").getBytes("UTF-8"));
            o.flush();
            c.shutdownOutput();   // the end of the reply, whatever close() does
        } catch (Throwable t) {
            Log.w("ctl", "control socket: " + Log.describe(t));
        } finally {
            close(c);
        }
    }

    /**
     * Closes an accepted connection for good. On KitKat, LocalSocket.close() leaves an accepted socket's descriptor open
     * (its impl only closes descriptors it made itself): every request leaked one, the screen never saw the end of the
     * reply, and after a while accept() failed with "Too many open files". So the descriptor is closed here as well.
     */
    static void close(LocalSocket c) {
        java.io.FileDescriptor fd = null;
        try {
            fd = c.getFileDescriptor();
        } catch (Throwable ignored) {
            // none
        }
        // ours first, then the descriptor marked closed (-1), so close() below can't close a number reused meanwhile
        if (fd != null && fd.valid()) {
            try {
                Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
                os.getClass().getMethod("close", java.io.FileDescriptor.class).invoke(os, fd);
                java.io.FileDescriptor.class.getMethod("setInt$", int.class).invoke(fd, -1);
            } catch (Throwable e) {
                Log.w("ctl", "control socket descriptor not closed: " + Log.describe(e));
            }
        }
        try {
            c.close();
        } catch (Throwable ignored) {
            // already closed
        }
    }

}
