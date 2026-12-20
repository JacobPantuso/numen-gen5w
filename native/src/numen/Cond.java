package numen;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;

/**
 * EV Routing's conditioning socket "epp.precondition": the only way this package asks the car for conditioning. One
 * command per connection, one reply line. Every call fails with an IOException when the socket isn't there.
 */
interface Cond {
    /** "OK", or "ERR <reason>" */
    String request(String id, int km, int min, int leaseSec) throws IOException;

    String release(String id) throws IOException;

    /** the STATE line of EV Routing: "STATE <state> <source|-> <leaseEndsSec|-1>" */
    String state() throws IOException;

    /** the abstract-namespace socket on the head unit */
    final class Socket implements Cond {
        static final String NAME = "epp.precondition";

        public String request(String id, int km, int min, int leaseSec) throws IOException {
            return ask("REQ " + id + " numen " + km + " " + min + " " + leaseSec);
        }

        public String release(String id) throws IOException {
            return ask("REL " + id);
        }

        public String state() throws IOException {
            return ask("STATE");
        }

        private static String ask(String line) throws IOException {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(NAME, LocalSocketAddress.Namespace.ABSTRACT));
                s.setSoTimeout(3000);
                OutputStream out = s.getOutputStream();
                out.write((line + "\n").getBytes("UTF-8"));
                out.flush();
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
                String reply = r.readLine();
                if (reply == null) throw new IOException("no reply");
                return reply;
            } finally {
                s.close();
            }
        }
    }
}
