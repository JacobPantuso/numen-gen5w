package com.nemesis.numen;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The only way this screen talks to the Numen daemon: one command per connection on the abstract socket numen.ctl. The
 * reply is one line, read up to its newline, except LOG's, read to the end of the connection (the daemon shuts its side
 * after the reply; an older daemon didn't, so a LOG reply that times out after some lines is kept).
 */
final class CtlClient {
    static final String NAME = "numen.ctl";

    private CtlClient() {}

    static String ask(String line) throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(NAME, LocalSocketAddress.Namespace.ABSTRACT));
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write((line + "\n").getBytes("UTF-8"));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            boolean oneLine = !line.startsWith("LOG");
            try {
                for (int n; (n = in.read(buf)) >= 0;) {
                    bytes.write(buf, 0, n);
                    if (oneLine && n > 0 && buf[n - 1] == '\n') break;
                }
            } catch (IOException e) {
                if (oneLine || bytes.size() == 0) throw e;
            }
            return new String(bytes.toByteArray(), "UTF-8").trim();
        } finally {
            s.close();
        }
    }
}
