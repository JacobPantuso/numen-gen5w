package numen;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * /data/nemesis/numen: car.json (the carId, made once) and phones.json (mode 0600: each phone's id, name, L and
 * last-seen time; at most MAX_PHONES, a phone with the same id replaces its entry).
 */
final class Store {
    static final int MAX_PHONES = 4;
    private static final long SAVE_TOUCH_MS = 60000;

    private final File dir;
    private final byte[] carId;
    private final List<Phone> phones = new ArrayList<Phone>();
    private long lastTouchSave;

    /** one paired phone: id (base64, 16 bytes), name, the long-term key L, and when it last connected (ms) */
    static final class Phone {
        final String id;
        final String name;
        final byte[] key;
        long lastSeen;

        Phone(String id, String name, byte[] key, long lastSeen) {
            this.id = id;
            this.name = name;
            this.key = key;
            this.lastSeen = lastSeen;
        }
    }

    Store(File dir) throws IOException {
        this.dir = dir;
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File carFile = new File(dir, "car.json");
        if (carFile.exists()) {
            carId = Base64.decode((String) Json.object(read(carFile)).get("carId"));
        } else {
            carId = Crypto.random(16);
            writeAtomic(carFile, Json.write(mapOf("carId", Base64.encode(carId))), false);
        }
        if (carId.length != 16) throw new IOException("car.json carId");
        File phoneFile = new File(dir, "phones.json");
        if (phoneFile.exists()) load(Json.object(read(phoneFile)));
    }

    private static Map<String, Object> mapOf(String k, Object v) {
        Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put(k, v);
        return m;
    }

    private void load(Map<String, Object> root) {
        Object list = root.get("phones");
        if (!(list instanceof List)) return;
        for (Object o : (List<?>) list) {
            Map<?, ?> p = (Map<?, ?>) o;
            Object last = p.get("lastSeen");
            phones.add(new Phone((String) p.get("id"), (String) p.get("name"),
                    Base64.decode((String) p.get("L")), last instanceof Number ? ((Number) last).longValue() : 0));
        }
    }

    byte[] carId() {
        return carId;
    }

    synchronized List<Phone> phones() {
        return new ArrayList<Phone>(phones);
    }

    synchronized Phone phone(String id) {
        for (Phone p : phones) if (p.id.equals(id)) return p;
        return null;
    }

    synchronized boolean full() {
        return phones.size() >= MAX_PHONES;
    }

    /** adds the phone, or replaces the one with its id; false when full and the id is new */
    synchronized boolean put(Phone ph) throws IOException {
        Phone old = phone(ph.id);
        if (old == null && full()) return false;
        if (old != null) phones.remove(old);
        phones.add(ph);
        save();
        return true;
    }

    synchronized boolean remove(String id) throws IOException {
        Phone old = phone(id);
        if (old == null) return false;
        phones.remove(old);
        save();
        return true;
    }

    /** a connection from the phone: its last-seen time, written at most once a minute */
    synchronized void touch(Phone ph, long now) throws IOException {
        ph.lastSeen = now;
        if (now - lastTouchSave >= SAVE_TOUCH_MS) {
            lastTouchSave = now;
            save();
        }
    }

    private void save() throws IOException {
        List<Object> list = new ArrayList<Object>();
        for (Phone p : phones) {
            Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
            m.put("id", p.id);
            m.put("name", p.name);
            m.put("L", Base64.encode(p.key));
            m.put("lastSeen", p.lastSeen);
            list.add(m);
        }
        Map<String, Object> root = new java.util.LinkedHashMap<String, Object>();
        root.put("phones", list);
        writeAtomic(new File(dir, "phones.json"), Json.write(root), true);
    }

    private static String read(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            return new String(Wire.readFully(in, (int) f.length()), "UTF-8");
        } finally {
            in.close();
        }
    }

    /** the file is written under a temporary name with the mode set before any content, then renamed over the old one */
    private static void writeAtomic(File f, String text, boolean secret) throws IOException {
        File tmp = new File(f.getParentFile(), "." + f.getName() + ".tmp");
        if (tmp.exists() && !tmp.delete()) throw new IOException("cannot replace " + tmp);
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            if (secret) {
                tmp.setReadable(false, false);
                tmp.setWritable(false, false);
                tmp.setReadable(true, true);
                tmp.setWritable(true, true);
            }
            out.write(text.getBytes("UTF-8"));
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) throw new IOException("cannot write " + f);
    }

}
