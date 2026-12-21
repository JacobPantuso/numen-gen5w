package numen;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Walk-away lock, the head unit's take on the WiCAN's disconnect lock (wicant-numen-fd main/autolock.c): the head unit
 * stays on for a few minutes after the driver walks off, so it can see the phone go and lock the car itself
 * (BCMManager.lockDoor).
 *
 * Arming: the car was seen in READY, then leaves it. A daemon that starts with the car already off does not arm.
 * Locking, all of these at once:
 *  - a door or the tailgate was opened and shut again since arming (someone got out),
 *  - every door and the tailgate read closed, the hood isn't open, and the car reads unlocked,
 *  - not in READY, and not out of Park (Park unknown is allowed: the gear may not read with the car off),
 *  - every phone that had a Numen link this power cycle has stopped answering pings on the head unit's Wi-Fi for
 *    ABSENT_MS, counted from the last door shutting at the earliest (a phone that left long before still gives the
 *    person at the door ABSENT_MS).
 * After a lock (ours, or the owner's own with the fob or handle), the car unlocking again re-arms it, and a door has to
 * open and shut again before the next lock. READY disarms. Off by default; the setting is a file in the daemon's folder.
 */
final class WalkAway {
    static final long ABSENT_MS = 5000, VERIFY_MS = 4000, TICK_MS = 1000;

    /** what tick() reads: the car, the phones' presence, and the time */
    static final class Inputs {
        int ready;          // 1, 0, -1 unknown
        int parked;         // 1 Park, 0 not, -1 unknown
        Map<String, Object> body;   // Managers.body(): doors, trunk, hood, locked; null unread
        int present;        // 1 a phone answered, 0 none did, -1 no phone address known
        long now;
    }

    private final File setting;
    private volatile boolean enabled;
    private boolean sawReady, armed, doorOpened, doorCycled, waitUnlock;
    private long absentSince, shutAt, lockSentAt, lastLockAt;
    private String state = "off", lastLogged = "";
    private final Set<String> phones = new LinkedHashSet<String>();

    WalkAway(File setting) {
        this.setting = setting;
        enabled = setting != null && "1".equals(Discovery.read(setting.getPath()).trim());
        if (setting != null) Managers.walkAwayOn = enabled;
    }

    boolean enabled() {
        return enabled;
    }

    /** turns it on or off and keeps the choice; false when it couldn't be saved */
    synchronized boolean setEnabled(boolean on) {
        enabled = on;
        Log.i("walkaway", on ? "turned on" : "turned off");
        if (setting == null) return true;
        Managers.walkAwayOn = on;
        Managers.bodyChanged();   // the phones hear the new setting at once
        try {
            FileOutputStream o = new FileOutputStream(setting);
            try {
                o.write((on ? "1\n" : "0\n").getBytes("UTF-8"));
            } finally {
                o.close();
            }
            return true;
        } catch (IOException e) {
            Log.w("walkaway", "setting not saved: " + Log.describe(e));
            return false;
        }
    }

    /** a phone's Wi-Fi address from its Numen link: the phones whose leaving counts */
    synchronized void phoneAt(String ip) {
        if (ip != null && ip.matches("\\d{1,3}(\\.\\d{1,3}){3}") && phones.add(ip)) {
            Log.i("walkaway", "watching a phone at " + ip);
        }
    }

    synchronized List<String> phones() {
        return new ArrayList<String>(phones);
    }

    /** the ctl reply: WALKAWAY on=0|1 state=<word> lastLock=<ms> */
    synchronized String status() {
        return "WALKAWAY on=" + (enabled ? 1 : 0) + " state=" + state + " lastLock=" + lastLockAt;
    }

    /** one step; true when the car should be locked now */
    synchronized boolean tick(Inputs in) {
        if (in.ready == 1) {
            if (!sawReady) log("car in READY: arms when it is switched off");
            sawReady = true;
            armed = doorOpened = doorCycled = waitUnlock = false;
            absentSince = shutAt = lockSentAt = 0;
            state(enabled ? "driving" : "off");
            return false;
        }
        Map<String, Object> b = in.body;
        Boolean locked = b == null ? null : (Boolean) b.get("locked");
        if (in.ready == 0 && sawReady && !armed && !waitUnlock) {
            armed = true;
            doorOpened = doorCycled = false;
            shutAt = 0;
            log("car switched off: armed");
        }
        if (lockSentAt > 0) {
            if (Boolean.TRUE.equals(locked)) {
                log("locked");
                lockSentAt = 0;
            } else if (in.now - lockSentAt >= VERIFY_MS) {
                log("lock sent, but the car still reads unlocked");
                lockSentAt = 0;
            }
        }
        if (waitUnlock) {
            if (Boolean.FALSE.equals(locked)) {
                waitUnlock = false;
                armed = true;
                doorOpened = doorCycled = false;
                shutAt = 0;
                log("unlocked again: armed");
            } else {
                state(enabled ? "locked" : "off");
                return false;
            }
        }
        if (!armed) {
            state(enabled ? "waiting" : "off");
            return false;
        }
        if (Boolean.TRUE.equals(locked)) {
            // the owner locked it (fob, handle), or our lock landed: nothing to do until it unlocks
            armed = false;
            waitUnlock = true;
            state(enabled ? "locked" : "off");
            return false;
        }
        if (anyOpen(b)) {
            doorOpened = true;
            shutAt = 0;
        } else if (doorOpened && allClosed(b) && shutAt == 0) {
            doorCycled = true;
            shutAt = in.now;
        }
        if (in.present == 1 || in.present == -1) absentSince = 0;
        else if (absentSince == 0) absentSince = in.now;
        if (!enabled) {
            state("off");
            return false;
        }
        if (!allClosed(b) || !Boolean.FALSE.equals(locked)) {
            state("door_open");
            return false;
        }
        if (!doorCycled) {
            state("armed");
            return false;
        }
        if (in.parked == 0 || in.ready != 0) {
            state("armed");
            return false;
        }
        if (in.present == -1) {
            state("no_phone");
            return false;
        }
        long since = Math.max(absentSince, shutAt);
        if (absentSince == 0 || in.now - since < ABSENT_MS) {
            state("phone_near");
            return false;
        }
        armed = false;
        waitUnlock = true;
        lockSentAt = in.now;
        lastLockAt = in.now;
        state("locking");
        log("phone gone for " + (in.now - absentSince) / 1000 + " s, doors shut for " + (in.now - shutAt) / 1000 + " s: locking");
        return true;
    }

    /** a door, the tailgate or the hood reads open */
    static boolean anyOpen(Map<String, Object> b) {
        if (b == null) return false;
        Object d = b.get("doors");
        if (d instanceof List) for (Object o : (List<?>) d) if (Boolean.TRUE.equals(o)) return true;
        return Boolean.TRUE.equals(b.get("trunk")) || Boolean.TRUE.equals(b.get("hood"));
    }

    /** every door and the tailgate read closed (not unknown), and the hood isn't open */
    static boolean allClosed(Map<String, Object> b) {
        if (b == null) return false;
        Object d = b.get("doors");
        if (!(d instanceof List) || ((List<?>) d).size() != 4) return false;
        for (Object o : (List<?>) d) if (!Boolean.FALSE.equals(o)) return false;
        return Boolean.FALSE.equals(b.get("trunk")) && !Boolean.TRUE.equals(b.get("hood"));
    }

    private void state(String s) {
        if (!s.equals(state)) {
            state = s;
            Log.i("walkaway", "state " + s);
        }
    }

    private void log(String s) {
        if (!s.equals(lastLogged)) Log.i("walkaway", s);
        lastLogged = s;
    }

    /** 1 when any watched phone answers a ping, 0 when none does, -1 with no address known */
    static int present(List<String> ips) {
        if (ips.isEmpty()) return -1;
        for (String ip : ips) if (ping(ip)) return 1;
        return 0;
    }

    static boolean ping(String ip) {
        try {
            Process p = new ProcessBuilder("/system/bin/ping", "-c", "1", "-W", "1", ip).redirectErrorStream(true).start();
            try {
                byte[] sink = new byte[512];
                while (p.getInputStream().read(sink) >= 0) {
                    // drained so the child never blocks on a full pipe
                }
                return p.waitFor() == 0;
            } finally {
                p.destroy();
            }
        } catch (Exception e) {
            return false;
        }
    }

    /** the daemon's thread: reads the car and the phones every second and locks when tick() says so */
    void start(final Hub hub) {
        Thread t = new Thread("numen-walkaway") {
            public void run() {
                int lastPresent = -2;
                while (true) {
                    try {
                        Inputs in = new Inputs();
                        in.ready = hub.car.ready();
                        in.parked = hub.car.parked();
                        in.body = Managers.body();
                        // pings only while it can matter: on, armed or waiting for the unlock, car off
                        in.present = enabled && in.ready == 0 ? present(phones()) : -1;
                        in.now = hub.clock.now();
                        if (enabled && in.ready == 0 && in.present != lastPresent) {
                            Log.i("walkaway", in.present == 1 ? "phone answering" : in.present == 0 ? "phone not answering"
                                    : "no phone address yet");
                            lastPresent = in.present;
                        }
                        if (tick(in)) {
                            String r = Managers.lockDoor(true);
                            if (r != null) Log.w("walkaway", "lock failed: " + r);
                        }
                    } catch (Throwable e) {
                        Log.e("walkaway", Log.describe(e));
                    }
                    Daemon.sleep(TICK_MS);
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }
}
