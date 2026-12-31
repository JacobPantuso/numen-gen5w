package numen;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Walk-away lock, the head unit's take on the WiCAN's (wicant-numen-fd main/autolock.c): the head unit stays on for a few
 * minutes after the driver walks off, reads the phone's Wi-Fi signal at its access point, and locks the car itself
 * (BCMManager.lockDoor) when the phone walks away.
 *
 * Arming: the car was seen in READY, then leaves it. A daemon that starts with the car already off does not arm.
 * Locking, all of these at once:
 *  - a door or the tailgate was opened and shut again since arming (someone got out),
 *  - every door and the tailgate read closed, the hood isn't open, and the car reads unlocked,
 *  - not in READY, and not out of Park (Park unknown is allowed: the gear may not read with the car off),
 *  - the phone walked away, counted from the last door shutting at the earliest:
 *    - signal: the strongest watched phone's smoothed signal (median of 3, then a 0.6 moving average, as the WiCAN and
 *      the app smooth theirs) at or below the line for AWAY_MS, or QUICK_DB past it for QUICK_MS; or
 *    - gone: no phone answers and none has a signal for GONE_MS, but only when the last smoothed signal was already
 *      within NEAR_DB of the line and had fallen at least FALL_DB from its strongest since the door shut (the phone was
 *      moving off). A phone that vanishes while strong, or while steady (someone still in the car, its Wi-Fi gone when
 *      CarPlay ended), means the access point or the phone's Wi-Fi went, not that the owner walked off: no lock.
 * Timing runs on the monotonic clock (SystemClock.elapsedRealtime): the wall clock jumps when the unit sets its time.
 * After a lock (ours, or the owner's own with the fob or handle), the car unlocking again re-arms it, and a door has to
 * open and shut again before the next lock. READY disarms, and so does ccNC's Dog Mode, which has its own lock. Off by default; the setting (on/off and the line) is a file in
 * the daemon's folder.
 */
final class WalkAway {
    static final long AWAY_MS = 3000, QUICK_MS = 1000, GONE_MS = 5000, VERIFY_MS = 4000, TICK_MS = 1000;
    static final int LINE_DEFAULT = -70, LINE_MIN = -95, LINE_MAX = -40, QUICK_DB = 6, NEAR_DB = 10, FALL_DB = 8;
    static final float SMOOTHING = 0.6f;

    /** HMG-API can turn the hotspot off itself (home Wi-Fi); longer than that takes to show, so it isn't the phone leaving */
    static final long GONE_HMG_MS = 15000;
    long goneMs = Platform.HMG ? GONE_HMG_MS : GONE_MS;

    /** what tick() reads: the car, the phones, and the time */
    static final class Inputs {
        int ready;          // 1, 0, -1 unknown
        int parked;         // 1 Park, 0 not, -1 unknown
        Map<String, Object> body;   // Managers.body(): doors, trunk, hood, locked; null unread
        int present;        // 1 a phone answered or has a signal, 0 none, -1 no phone address known
        Integer signal;     // the strongest watched phone's signal in dBm, null when none could be read
        int doorOpens;      // Managers.doorOpens: the BCM's door-open events so far
        boolean dogMode;    // ccNC's Dog Mode is on: ccNC or the owner locks the car
        long now;           // monotonic ms
        long wall;          // the wall clock, for lastLock only (0: use now)
    }

    private final File setting;
    private volatile boolean enabled;
    private volatile int line = LINE_DEFAULT;
    private boolean sawReady, armed, doorOpened, doorCycled, waitUnlock;
    private long goneSince, belowSince, quickSince, shutAt, lockSentAt, lastLockAt;
    private int opensSeen;
    /** the strongest smoothed signal since the door shut (Float.NaN before one) */
    private float peak = Float.NaN;
    private final int[] window = new int[3];
    private int windowLen;
    private float smoothed;
    private boolean smoothedValid;
    private String state = "off", lastLogged = "";
    private final Set<String> phones = new LinkedHashSet<String>();

    WalkAway(File setting) {
        this.setting = setting;
        if (setting != null) {
            String[] f = Discovery.read(setting.getPath()).trim().split("\\s+");
            enabled = f.length > 0 && f[0].equals("1");
            if (f.length > 1) {
                try {
                    line = clampLine(Integer.parseInt(f[1]));
                } catch (NumberFormatException e) {
                    line = LINE_DEFAULT;
                }
            }
            Managers.walkAwayOn = enabled;
        }
    }

    boolean enabled() {
        return enabled;
    }

    int line() {
        return line;
    }

    static int clampLine(int v) {
        return Math.max(LINE_MIN, Math.min(LINE_MAX, v));
    }

    /** turns it on or off and keeps the choice; false when it couldn't be saved */
    synchronized boolean setEnabled(boolean on) {
        boolean was = enabled;
        enabled = on;
        if (setting != null && !save()) {
            enabled = was;   // not kept: the screen shows what is in force
            return false;
        }
        Log.i("walkaway", on ? "turned on" : "turned off");
        if (setting != null) {
            Managers.walkAwayOn = on;
            Managers.bodyChanged();   // the phones hear the new setting at once
        }
        return true;
    }

    /** the signal line in dBm (kept within LINE_MIN..LINE_MAX); false when it couldn't be saved */
    synchronized boolean setLine(int dbm) {
        line = clampLine(dbm);
        Log.i("walkaway", "line " + line + " dBm");
        return setting == null || save();
    }

    private boolean save() {
        try {
            FileOutputStream o = new FileOutputStream(setting);
            try {
                o.write(((enabled ? "1" : "0") + " " + line + "\n").getBytes("UTF-8"));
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

    /** CarPlay runs over the cable now (status, for the screen) */
    private boolean wired;

    /**
     * Whether CarPlay is on the cable. When it is: forget the phones seen on Wi-Fi, so an earlier one (a passenger's) walking off can't lock
     * the car around a driver whose phone is cabled. Nothing locks until a phone links over Wi-Fi again.
     */
    synchronized void cable(boolean on) {
        wired = on;
        if (!on || phones.isEmpty()) return;
        phones.clear();
        goneSince = belowSince = quickSince = 0;
        resetSignal();
        Log.i("walkaway", "CarPlay is on the cable: no phone watched until one links over Wi-Fi");
    }

    synchronized List<String> phones() {
        return new ArrayList<String>(phones);
    }

    /** the ctl reply: WALKAWAY on=0|1 state=<word> lastLock=<ms> line=<dBm> signal=<dBm>|- wired=0|1 */
    synchronized String status() {
        return "WALKAWAY on=" + (enabled ? 1 : 0) + " state=" + state + " lastLock=" + lastLockAt + " line=" + line
                + " signal=" + (smoothedValid ? String.valueOf(Math.round(smoothed)) : "-")
                + " wired=" + (wired ? 1 : 0);
    }

    /** one step; true when the car should be locked now */
    synchronized boolean tick(Inputs in) {
        if (in.ready == 1) {
            if (!sawReady) log("car in READY: arms when it is switched off");
            sawReady = true;
            armed = doorOpened = doorCycled = waitUnlock = false;
            goneSince = belowSince = quickSince = shutAt = lockSentAt = 0;
            resetSignal();
            state(enabled ? "driving" : "off");
            return false;
        }
        if (in.dogMode) {
            // never a second locker; if it is cancelled with the car off, a door has to open and shut again first
            armed = doorOpened = doorCycled = waitUnlock = false;
            goneSince = belowSince = quickSince = shutAt = lockSentAt = 0;
            resetSignal();
            state(enabled ? "dog_mode" : "off");
            return false;
        }
        Map<String, Object> b = in.body;
        Boolean locked = b == null ? null : (Boolean) b.get("locked");
        if (in.ready == 0 && sawReady && !armed && !waitUnlock) {
            armed = true;
            doorOpened = doorCycled = false;
            shutAt = 0;
            opensSeen = in.doorOpens;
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
        signal(in);
        if (waitUnlock) {
            if (Boolean.FALSE.equals(locked)) {
                waitUnlock = false;
                armed = true;
                doorOpened = doorCycled = false;
                shutAt = 0;
                opensSeen = in.doorOpens;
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
        boolean openedSince = in.doorOpens != opensSeen;   // an open the poll may have missed (open and shut in a tick)
        opensSeen = in.doorOpens;
        if (anyOpen(b) || openedSince) {
            doorOpened = true;
            shutAt = 0;
        }
        if (doorOpened && allClosed(b) && shutAt == 0) {
            doorCycled = true;
            shutAt = in.now;
            peak = smoothedValid ? smoothed : Float.NaN;
        }
        if (!enabled) {
            state("off");
            return false;
        }
        if (!allClosed(b)) {
            state("door_open");
            return false;
        }
        if (!Boolean.FALSE.equals(locked)) {
            state("lock_unknown");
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
        String why = away(in.now);
        if (why == null) return false;
        armed = false;
        waitUnlock = true;
        lockSentAt = in.now;
        lastLockAt = in.wall > 0 ? in.wall : in.now;
        state("locking");
        log(why + ", doors shut " + (in.now - shutAt) / 1000 + " s: locking");
        return true;
    }

    /** the phone's signal and presence this tick: the smoothed signal and the clocks away() reads */
    private void signal(Inputs in) {
        if (in.signal != null) {
            int raw = in.signal;
            if (windowLen < 3) window[windowLen++] = raw;
            else {
                window[0] = window[1];
                window[1] = window[2];
                window[2] = raw;
            }
            int[] w = Arrays.copyOf(window, windowLen);
            Arrays.sort(w);
            int median = w[w.length / 2];
            smoothed = smoothedValid ? SMOOTHING * median + (1 - SMOOTHING) * smoothed : median;
            smoothedValid = true;
            if (shutAt > 0 && (Float.isNaN(peak) || smoothed > peak)) peak = smoothed;
            goneSince = 0;
            if (smoothed <= line) {
                if (belowSince == 0) belowSince = in.now;
            } else {
                belowSince = 0;
            }
            if (smoothed <= line - QUICK_DB) {
                if (quickSince == 0) quickSince = in.now;
            } else {
                quickSince = 0;
            }
        } else {
            // no signal: away() decides by the last smoothed value whether going quiet counts
            belowSince = quickSince = 0;
            if (in.present != 0) goneSince = 0;   // -1: no phone or no hotspot to look on, which says nothing about leaving
            else if (goneSince == 0) goneSince = in.now;
        }
    }

    /** why the phone counts as walked away (a log line), or null; every clock starts at the door shutting at the earliest */
    private String away(long now) {
        if (belowSince > 0 && now - Math.max(belowSince, shutAt) >= AWAY_MS) {
            return "signal " + Math.round(smoothed) + " dBm at or below " + line + " for " + (now - belowSince) / 1000 + " s";
        }
        if (quickSince > 0 && now - Math.max(quickSince, shutAt) >= QUICK_MS) {
            return "signal " + Math.round(smoothed) + " dBm, " + QUICK_DB + " dB past the line";
        }
        if (goneSince > 0) {
            if (!smoothedValid || smoothed > line + NEAR_DB || Float.isNaN(peak) || peak - smoothed < FALL_DB) {
                state("phone_lost_near");
                return null;
            }
            if (now - Math.max(goneSince, shutAt) >= goneMs) {
                return "phone gone " + (now - goneSince) / 1000 + " s after a weak " + Math.round(smoothed) + " dBm";
            }
        }
        state("phone_near");
        return null;
    }

    private void resetSignal() {
        windowLen = 0;
        smoothedValid = false;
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

    // ---- reading the phones on the unit ----

    /** the rssi tool's path (svc/numen.sh exports NUMEN_RSSI), or null */
    static final String RSSI = System.getenv("NUMEN_RSSI");

    static boolean ping(String ip) {
        return run(new String[]{"/system/bin/ping", "-c", "1", "-W", "1", ip}, null) == 0;
    }

    /** runs a command; its exit code, -1 when it couldn't run; its output into out when given */
    static int run(String[] cmd, StringBuilder out) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            try {
                InputStream is = p.getInputStream();
                byte[] buf = new byte[512];
                for (int n; (n = is.read(buf)) >= 0;) if (out != null) out.append(new String(buf, 0, n, "UTF-8"));
                return p.waitFor();
            } finally {
                p.destroy();
            }
        } catch (Exception e) {
            return -1;
        }
    }

    /** the hardware address of ip on the hotspot's interface from the ARP table, or null */
    static String mac(String ip, String dev) {
        for (String l : Discovery.read(Discovery.ARP).split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length >= 6 && f[0].equals(ip) && f[5].equals(dev) && !f[3].equals("00:00:00:00:00:00")) return f[3];
        }
        return null;
    }

    /** the strongest signal among the MACs from the rssi tool's "<mac> <dBm>" lines; null when none */
    static Integer strongest(String text) {
        Integer best = null;
        for (String l : text.split("\n")) {
            String[] f = l.trim().split("\\s+");
            if (f.length != 2) continue;
            try {
                int v = Integer.parseInt(f[1]);
                if (v < 0 && v > -127 && (best == null || v > best)) best = v;
            } catch (NumberFormatException ignored) {
                // not a reading
            }
        }
        return best;
    }

    /** the daemon's thread: reads the car and the phones every second and locks when tick() says so */
    void start(final Hub hub) {
        Thread t = new Thread("numen-walkaway") {
            public void run() {
                if (RSSI == null || !new File(RSSI).canExecute()) {
                    Log.w("walkaway", "no signal tool (" + RSSI + "): walk-away can't see the phone leave and won't lock");
                }
                int lastPresent = -2;
                long lastSignalLog = 0;
                while (true) {
                    try {
                        Inputs in = new Inputs();
                        in.ready = hub.car.ready();
                        in.parked = hub.car.parked();
                        in.body = Managers.body();
                        in.present = -1;
                        // the phones are read only while it can matter: on and the car off
                        if (enabled && in.ready == 0) {
                            List<String> ips = phones();
                            String dev = Platform.hotspot();
                            List<String> macs = new ArrayList<String>();
                            if (dev.equals(Platform.NONE)) ips.clear();   // HMG-API turned the hotspot off: present stays unknown
                            if (!ips.isEmpty()) in.present = 0;
                            for (String ip : ips) {
                                // the ping makes the phone send, so the access point's signal for it is fresh
                                if (ping(ip)) in.present = 1;
                                String m = mac(ip, dev);
                                if (m != null) macs.add(m);
                            }
                            if (RSSI != null && !macs.isEmpty()) {
                                List<String> cmd = new ArrayList<String>();
                                cmd.add(RSSI);
                                if (!dev.equals(Platform.WLAN)) cmd.add("-i" + dev);
                                cmd.addAll(macs);
                                StringBuilder out = new StringBuilder();
                                if (WalkAway.run(cmd.toArray(new String[0]), out) == 0) in.signal = strongest(out.toString());
                                if (in.signal != null) in.present = 1;
                            }
                        }
                        in.doorOpens = Managers.doorOpens;
                        in.dogMode = hub.dog.armed();
                        in.now = android.os.SystemClock.elapsedRealtime();
                        in.wall = hub.clock.now();
                        if (enabled && in.ready == 0 && in.present != lastPresent) {
                            Log.i("walkaway", in.present == 1 ? "phone answering" : in.present == 0 ? "phone not answering"
                                    : "no phone address yet");
                            lastPresent = in.present;
                        }
                        boolean lock = tick(in);
                        if (enabled && in.ready == 0 && in.signal != null && in.now - lastSignalLog >= 2000) {
                            Log.i("walkaway", "signal " + in.signal + " dBm, " + status().replace("WALKAWAY ", ""));
                            lastSignalLog = in.now;
                        }
                        if (lock) {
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
