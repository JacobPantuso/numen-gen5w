package numen;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * /data/nemesis/numen: car.json (the carId, made once) and phones.json (mode 0600: each phone's id, name, L and
 * last-seen time; at most MAX_PHONES, a phone with the same id replaces its entry). A file that can't be read is moved
 * aside (car.json.bad, phones.json.bad) and logged; the daemon goes on. whileoff: the ids of the phones whose Numen keeps
 * its link while the car isn't in READY (protocol.md, whileOff), one a line; without the file no phone does.
 */
final class Store {
    static final int MAX_PHONES = 4;
    /** put() results: refused (full), added, replaced */
    static final int FULL = 0, ADDED = 1, REPLACED = 2;
    private static final long SAVE_TOUCH_MS = 60000;

    private final File dir;
    private final byte[] carId;
    private List<Phone> phones = new ArrayList<Phone>();
    private long lastTouchSave;
    private final Set<String> whileOff = new LinkedHashSet<String>();
    private boolean whileOffSaved = true;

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
        carId = loadCarId(new File(dir, "car.json"));
        File phoneFile = new File(dir, "phones.json");
        if (carIdNew && phoneFile.exists()) {
            // paired phones hold keys made with the old car id: they can't authenticate, so they are moved aside too
            aside(phoneFile, "phones.json", new IOException("the car id was made again"));
        } else if (phoneFile.exists()) {
            try {
                load(Json.object(read(phoneFile)));
            } catch (Throwable t) {
                phones = new ArrayList<Phone>();
                aside(phoneFile, "phones.json", t);
            }
        }
        for (String l : Discovery.read(new File(dir, "whileoff").getPath()).split("\n")) if (phone(l.trim()) != null) whileOff.add(l.trim());
    }

    /** whether the phone's Numen said, the last time it subscribed, that it keeps its link while the car isn't in READY */
    synchronized boolean whileOff(String id) {
        return whileOff.contains(id);
    }

    synchronized boolean anyWhileOff() {
        return !whileOff.isEmpty();
    }

    /** kept on disk: the daemon has to know before it connects, also after the head unit starts with the car off */
    synchronized void setWhileOff(String id, boolean on) {
        boolean changed = on ? phone(id) != null && whileOff.add(id) : whileOff.remove(id);
        if (!changed && whileOffSaved) return;
        StringBuilder sb = new StringBuilder();
        for (String p : whileOff) sb.append(p).append('\n');
        try {
            writeAtomic(new File(dir, "whileoff"), sb.toString(), true);
            whileOffSaved = true;
        } catch (IOException e) {
            whileOffSaved = false;   // tried again at the next subscribe
            Log.w("store", "whileoff not saved: " + Log.describe(e));
        }
    }

    /** true when this start made a new car id (car.json was missing or unreadable) */
    private boolean carIdNew;

    private byte[] loadCarId(File carFile) throws IOException {
        if (!carFile.exists()) {
            carIdNew = true;
            byte[] id = Crypto.random(16);
            writeAtomic(carFile, Json.write(mapOf("carId", Base64.encode(id))), false);
            Log.i("store", "car id made (first start)");
            return id;
        }
        try {
            byte[] id = Base64.decode((String) Json.object(read(carFile)).get("carId"));
            if (id.length != 16) throw new IOException("carId is " + id.length + " bytes");
            return id;
        } catch (Throwable t) {
            aside(carFile, "car.json", t);
            carIdNew = true;
            Log.e("store", "a new car id is made: phones paired before must pair again");
            byte[] id = Crypto.random(16);
            writeAtomic(carFile, Json.write(mapOf("carId", Base64.encode(id))), false);
            return id;
        }
    }

    private static void aside(File f, String name, Throwable t) {
        File bad = new File(f.getParentFile(), name + ".bad");
        if (bad.exists()) bad.delete();
        boolean moved = f.renameTo(bad);
        Log.e("store", name + " unreadable (" + Log.describe(t) + "): moved to " + name + ".bad"
                + (moved ? "" : " (move failed)"));
    }

    private static Map<String, Object> mapOf(String k, Object v) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put(k, v);
        return m;
    }

    /** all entries or none: a bad entry makes the whole file unreadable (it is moved aside) */
    private void load(Map<String, Object> root) {
        Object list = root.get("phones");
        if (!(list instanceof List)) throw new IllegalArgumentException("no phones list");
        List<Phone> loaded = new ArrayList<Phone>();
        for (Object o : (List<?>) list) {
            Map<?, ?> p = (Map<?, ?>) o;
            byte[] id = Base64.decode((String) p.get("id"));
            byte[] key = Base64.decode((String) p.get("L"));
            if (id.length != 16 || key.length != 32) throw new IllegalArgumentException("phone entry sizes");
            Object last = p.get("lastSeen");
            loaded.add(new Phone((String) p.get("id"), String.valueOf(p.get("name")), key,
                    last instanceof Number ? ((Number) last).longValue() : 0));
        }
        phones = loaded;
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

    /**
     * Adds the phone, or replaces the one with its id. The file is written first; the list changes only once it is on
     * disk, so a failed write leaves the store as it was (IOException).
     */
    synchronized int put(Phone ph) throws IOException {
        Phone old = phone(ph.id);
        if (old == null && phones.size() >= MAX_PHONES) return FULL;
        List<Phone> next = new ArrayList<Phone>(phones);
        if (old != null) next.remove(old);
        next.add(ph);
        save(next);
        phones = next;
        return old == null ? ADDED : REPLACED;
    }

    synchronized boolean remove(String id) throws IOException {
        Phone old = phone(id);
        if (old == null) return false;
        List<Phone> next = new ArrayList<Phone>(phones);
        next.remove(old);
        save(next);
        phones = next;
        setWhileOff(id, false);
        return true;
    }

    /** a connection from the phone: its last-seen time, written at most once a minute */
    synchronized void touch(Phone ph, long now) throws IOException {
        if (now - lastTouchSave >= SAVE_TOUCH_MS) {
            save(phones);   // the file first: memory changes only once it is written
            lastTouchSave = now;
        }
        ph.lastSeen = now;
    }

    private void save(List<Phone> list) throws IOException {
        List<Object> out = new ArrayList<Object>();
        for (Phone p : list) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", p.id);
            m.put("name", p.name);
            m.put("L", Base64.encode(p.key));
            m.put("lastSeen", p.lastSeen);
            out.add(m);
        }
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("phones", out);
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
        if (!tmp.renameTo(f)) {
            tmp.delete();
            throw new IOException("cannot write " + f);
        }
    }
}
