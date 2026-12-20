package numen;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The daemon's log. One line per event, to logcat (tag "Numen") and to numen.log in the data folder, rotated to
 * numen.log.1 at 512 KB. Line shape: "HH:mm:ss.SSS L area: message". Never log keys, secrets, MACs, nonces or the QR.
 */
final class Log {
    static final long MAX_BYTES = 512L * 1024;
    static final String LOGCAT_TAG = "Numen", FILE = "numen.log", OLD = "numen.log.1";
    static final int MAX_LINE = 400;

    private static final Object LOCK = new Object();
    private static File dir = new File(Daemon.DIR);
    private static volatile boolean quiet;
    private static Method[] logcat;
    private static boolean noLogcat;

    private Log() {}

    /** the folder numen.log lives in (the tests use a temporary one) */
    static void setDir(File d) {
        synchronized (LOCK) {
            dir = d;
        }
    }

    /** true: no copy to standard output (the desktop tests) */
    static void setQuiet(boolean q) {
        quiet = q;
    }

    static void i(String area, String msg) {
        write('I', area, msg);
    }

    static void w(String area, String msg) {
        write('W', area, msg);
    }

    static void e(String area, String msg) {
        write('E', area, msg);
    }

    /** "ExceptionClass: message", without a stack trace */
    static String describe(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null || m.length() == 0 ? "" : ": " + m);
    }

    private static void write(char level, String area, String msg) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + level + " " + area + ": "
                + clean(msg);
        toLogcat(level, area + ": " + clean(msg));
        if (!quiet) System.out.println(line);
        synchronized (LOCK) {
            try {
                append(line);
            } catch (IOException e) {
                // no folder yet or not writable: logcat and stdout still have it
            }
        }
    }

    /** one line: no control characters, at most MAX_LINE characters */
    static String clean(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < MAX_LINE; i++) {
            char c = s.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        return sb.toString();
    }

    private static void toLogcat(char level, String text) {
        if (noLogcat) return;
        try {
            if (logcat == null) {
                Class<?> c = Class.forName("android.util.Log");
                logcat = new Method[]{c.getMethod("i", String.class, String.class), c.getMethod("w", String.class, String.class),
                        c.getMethod("e", String.class, String.class)};
            }
            Method m = logcat[level == 'E' ? 2 : level == 'W' ? 1 : 0];
            m.invoke(null, LOGCAT_TAG, text);
        } catch (Throwable t) {
            noLogcat = true;   // not on the desktop JVM: standard output only
        }
    }

    private static void append(String line) throws IOException {
        byte[] bytes = (line + "\n").getBytes("UTF-8");
        File f = new File(dir, FILE);
        if (f.length() + bytes.length > MAX_BYTES) {
            File old = new File(dir, OLD);
            if (old.exists()) old.delete();
            f.renameTo(old);
        }
        FileOutputStream out = new FileOutputStream(f, true);
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    /** the last n lines of numen.log (and numen.log.1 before it), oldest first, joined by newlines */
    static String tail(int n) {
        synchronized (LOCK) {
            List<String> lines = new ArrayList<String>();
            readInto(new File(dir, OLD), lines);
            readInto(new File(dir, FILE), lines);
            int from = Math.max(0, lines.size() - n);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
            return sb.toString();
        }
    }

    private static void readInto(File f, List<String> lines) {
        if (!f.isFile()) return;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            try {
                for (String l; (l = r.readLine()) != null;) lines.add(l);
            } finally {
                r.close();
            }
        } catch (IOException e) {
            lines.add("log unreadable: " + describe(e));
        }
    }
}
