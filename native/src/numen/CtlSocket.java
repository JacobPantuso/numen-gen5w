package numen;

import android.net.LocalServerSocket;
import android.net.LocalSocket;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;

/** The local socket "numen.ctl": root and system only. One command per connection, one reply line (Ctl.command). */
final class CtlSocket {
    static final String NAME = "numen.ctl";

    private CtlSocket() {}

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
            if (uid != 0 && uid != 1000) {
                reply = "ERR forbidden";
            } else {
                BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                String line = r.readLine();
                reply = line == null || line.length() > 200 ? "ERR bad_request" : Ctl.command(hub, line);
            }
            OutputStream o = c.getOutputStream();
            o.write((reply + "\n").getBytes("UTF-8"));
            o.flush();
        } catch (Throwable t) {
            Log.w("ctl", "control socket: " + Log.describe(t));
        } finally {
            try {
                c.close();
            } catch (Throwable ignored) {
                // already closed
            }
        }
    }
}
