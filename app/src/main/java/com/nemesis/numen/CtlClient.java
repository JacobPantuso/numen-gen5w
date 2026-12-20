package com.nemesis.numen;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The only way this screen talks to the Numen daemon: one command per connection on the abstract socket numen.ctl, the
 * reply read to the end of the connection (one line, or the log's lines).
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
            for (int n; (n = in.read(buf)) >= 0;) bytes.write(buf, 0, n);
            return new String(bytes.toByteArray(), "UTF-8").trim();
        } finally {
            s.close();
        }
    }
}
