package numen;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.lang.reflect.Method;

/**
 * The car's managers that need an Android Context, made on their own thread, which runs the process's main Looper
 * (their answers come back on it): the gear (com.hkmc.pgs.PgsManager) and the cluster's battery info
 * (com.hkmc.cluster.NavigationCluster.requestBatteryInfoReq -> NavigationClusterListener.onHandleBatteryInfoResp, asked
 * every 10 s). The Context is the system one from ActivityThread.systemMain(), as a root app_process can make it.
 * Battery info, as read on this unit: [0] the battery level in 0.5 % steps, [1] the pack's lowest cell temperature in
 * whole degrees C (one signed byte), [6] the range. Doors, lock and windows from com.hkmc.bcm.BCMManager's
 * BCMDoorListener and BCMWindowListener, which send the whole state when added and then each change. Their values are
 * the framework's BCMConstants: DoorLocationType 1 front left .. 4 rear right, 5 trunk, 6 hood; DoorOpenedState 0 closed,
 * 1 open; DoorUnlockState 0 locked, 1 unlocked; WindowOpenStatus 0 closed, 1 open (driver, passenger, rear left, rear
 * right). The one car write here is lockDoor, for walk-away lock (WalkAway); everything else only reads.
 */
final class Managers {
    static final long ASK_MS = 10000, FRESH_MS = 60000;

    private static volatile Object pgs;
    private static volatile Method gearP, gearN;
    private static volatile int[] battery;
    private static volatile long batteryAt;
    private static volatile boolean cluster, body;
    /** BCM door states by DoorLocationType (index 1..6), -1 unknown */
    private static final int[] doors = {-1, -1, -1, -1, -1, -1, -1};
    /** BCM window open states: driver, passenger, rear left, rear right; -1 unknown */
    private static final int[] windows = {-1, -1, -1, -1};
    private static volatile int lock = -1;
    private static volatile Object bcm;
    /** the BCM manager and which of its listeners are in: a retry adds only what is missing, never a second listener */
    private static Object bcmMgr;
    private static boolean doorAdded, windowAdded;
    /** counts the BCM's door-open events (a door, the tailgate or the hood), so a quick open and shut is never missed */
    static volatile int doorOpens;
    /** told on every door, lock or window change (Hub.bodyChanged), so the phones hear it at once */
    static volatile Runnable onBody;
    /** the head unit's walk-away lock setting, sent read-only in body so Numen can stand its own down */
    static volatile boolean walkAwayOn;

    static void bodyChanged() {
        Runnable r = onBody;
        if (r == null) return;
        try {
            r.run();
        } catch (Throwable e) {
            Log.w("car", "body change not passed on: " + Log.describe(e));
        }
    }

    private Managers() {}

    /**
     * Starts the thread and waits up to 3 s for the managers, so the setup report and the first hello see them. A
     * manager that can't be made is logged and stays unknown.
     */
    static void start() {
        final java.util.concurrent.CountDownLatch made = new java.util.concurrent.CountDownLatch(1);
        Thread t = new Thread("numen-managers") {
            public void run() {
                try {
                    Looper.prepareMainLooper();
                    Class<?> at = Class.forName("android.app.ActivityThread");
                    Object thread = at.getMethod("systemMain").invoke(null);
                    Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
                    gear(ctx);
                    battery(ctx);
                    body(ctx);
                    made.countDown();
                    retry(ctx, new android.os.Handler(Looper.myLooper()), 0);
                    Looper.loop();
                } catch (Throwable e) {
                    Log.w("car", "managers not started: " + Log.describe(e));
                } finally {
                    made.countDown();
                }
            }
        };
        t.setDaemon(true);
        t.start();
        try {
            made.await(3, java.util.concurrent.TimeUnit.SECONDS);
            Thread.sleep(1500);   // the first battery info answer, for the setup report
        } catch (InterruptedException ignored) {
            // go on
        }
    }

    /** a failed first try is logged once, not on every retry */
    private static boolean warnedGear, warnedCluster, warnedBody;
    static final long RETRY_MS = 5000, RETRY_FOR_MS = 10 * 60 * 1000;

    /**
     * On a cold boot the daemon starts before the car's BCM, cluster and PGS services, and the first try fails: try the
     * missing ones again every RETRY_MS for RETRY_FOR_MS. Daemon's caps watch reconnects the phones when the caps grow.
     */
    private static void retry(final Context ctx, final android.os.Handler h, final long waited) {
        if (pgs != null && cluster && body) return;
        if (waited >= RETRY_FOR_MS) {
            Log.w("car", "gave up on " + (pgs == null ? "gear " : "") + (cluster ? "" : "cluster ") + (body ? "" : "doors"));
            return;
        }
        h.postDelayed(new Runnable() {
            public void run() {
                if (pgs == null) {
                    gear(ctx);
                    if (pgs != null) {
                        Log.i("car", "gear up after " + (waited + RETRY_MS) / 1000 + " s: "
                                + (parked() == -1 ? "unknown" : parked() == 1 ? "P" : "not P"));
                    }
                }
                if (!cluster) {
                    battery(ctx);
                    if (cluster) {
                        Log.i("car", "cluster battery info up after " + (waited + RETRY_MS) / 1000 + " s");
                    }
                }
                if (!body) {
                    body(ctx);
                    if (body) {
                        Log.i("car", "doors and windows up after " + (waited + RETRY_MS) / 1000 + " s");
                    }
                }
                retry(ctx, h, waited + RETRY_MS);
            }
        }, RETRY_MS);
    }

    /**
     * Throws unless the car service com.hkmc.Service.<field> is up. The managers look their service up once, when made,
     * and don't say when it is missing: a PgsManager made too early answers "not P" for good, and a BCMManager whose
     * first listener failed takes every later one without registering it. So none is made before its service.
     */
    private static void needService(String field) throws Exception {
        String name = (String) Class.forName("com.hkmc.Service").getField(field).get(null);
        Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
        if (binder == null) throw new IllegalStateException(field + " not up yet");
    }

    static void gear(Context ctx) {
        try {
            needService("PGS_SERVICE");
            Class<?> k = Class.forName("com.hkmc.pgs.PgsManager");
            Object p = k.getConstructor(Context.class).newInstance(ctx);
            gearP = k.getMethod("getGearPStatus");
            try {
                gearN = k.getMethod("isGearNState");
            } catch (Throwable ignored) {
                gearN = null;
            }
            pgs = p;
        } catch (Throwable e) {
            if (!warnedGear) Log.w("car", "gear unavailable: " + Log.describe(e) + " (trying again every 5 s)");
            warnedGear = true;
        }
    }

    private static void battery(Context ctx) {
        try {
            needService("CLUSTER_SERVICE");
            final com.hkmc.cluster.NavigationCluster n = new com.hkmc.cluster.NavigationCluster(ctx);
            n.addListener(new com.hkmc.cluster.NavigationClusterListener() {
                @Override
                public void onHandleBatteryInfoResp(int[] data) {
                    try {
                        super.onHandleBatteryInfoResp(data);
                    } catch (Throwable ignored) {
                        // the car's own handling, if any; ours goes on
                    }
                    if (data != null) {
                        battery = data.clone();
                        batteryAt = android.os.SystemClock.elapsedRealtime();
                    }
                }
            });
            final Handler h = new Handler(Looper.myLooper());
            h.post(new Runnable() {
                public void run() {
                    try {
                        n.requestBatteryInfoReq();
                    } catch (Throwable e) {
                        Log.w("car", "battery info request: " + Log.describe(e));
                    }
                    h.postDelayed(this, ASK_MS);
                }
            });
            cluster = true;
        } catch (Throwable e) {
            if (!warnedCluster) Log.w("car", "cluster battery info unavailable: " + Log.describe(e) + " (trying again every 5 s)");
            warnedCluster = true;
        }
    }

    static void body(Context ctx) {
        try {
            needService("BCM_SERVICE");
            Class<?> k = Class.forName("com.hkmc.bcm.BCMManager");
            if (bcmMgr == null) bcmMgr = k.getConstructor(Context.class).newInstance(ctx);
            Object m = bcmMgr;
            if (!doorAdded) k.getMethod("addDoorListener", com.hkmc.bcm.BCMDoorListener.class).invoke(m, new com.hkmc.bcm.BCMDoorListener() {
                @Override
                public void onDoorStateChanged(int door, int state) {
                    if (door >= 1 && door <= 6) {
                        synchronized (doors) {
                            doors[door] = state == 0 || state == 1 ? state : -1;
                        }
                        if (state == 1) doorOpens++;
                        bodyChanged();
                    }
                }

                @Override
                public void onDoorLockStateChanged(int state) {
                    lock = state == 0 || state == 1 ? state : -1;
                    bodyChanged();
                }
            });
            doorAdded = true;
            if (!windowAdded) k.getMethod("addWindowListener", com.hkmc.bcm.BCMWindowListener.class).invoke(m, new com.hkmc.bcm.BCMWindowListener() {
                @Override
                public void onWindowOpenStateChanged(int drv, int ast, int rl, int rr) {
                    synchronized (windows) {
                        int[] v = {drv, ast, rl, rr};
                        for (int i = 0; i < 4; i++) windows[i] = v[i] == 0 || v[i] == 1 ? v[i] : -1;
                    }
                    bodyChanged();
                }
            });
            windowAdded = true;
            bcm = m;
            body = true;
        } catch (Throwable e) {
            if (!doorAdded) bcmMgr = null;   // its listener never registered and never will: the next try makes a new one
            if (!warnedBody) Log.w("car", "doors and windows unavailable: " + Log.describe(e) + " (trying again every 5 s)");
            warnedBody = true;
        }
    }

    static boolean hasBody() {
        return body;
    }

    /**
     * body as the protocol has it: doors [fl, fr, rl, rr], trunk, hood, locked, windows [fl, fr, rl, rr], sunroof (true
     * open), and driverSide "left" | "right". The car reports the front door and window by seat (BCM front left = the
     * driver's, as the window calls are Drv/Ast and ccNC Camera swaps its door bits): on a right-hand-drive car
     * (persist.sys.climate.rhd=1, as ccNC reads it) the two fronts swap so the arrays stay by position. null when unread.
     */
    static java.util.Map<String, Object> body() {
        if (!body) return null;
        java.util.Map<String, Object> b = new java.util.LinkedHashMap<String, Object>();
        int[] d, w;
        synchronized (doors) {
            d = doors.clone();
        }
        synchronized (windows) {
            w = windows.clone();
        }
        boolean rhd = rightHandDrive();
        Boolean drvDoor = open(d[1]), astDoor = open(d[2]), drvWin = open(w[0]), astWin = open(w[1]);
        b.put("doors", java.util.Arrays.<Object>asList(rhd ? astDoor : drvDoor, rhd ? drvDoor : astDoor, open(d[3]), open(d[4])));
        b.put("trunk", open(d[5]));
        b.put("hood", open(d[6]));
        b.put("locked", lock == -1 ? null : Boolean.valueOf(lock == 0));
        b.put("windows", java.util.Arrays.<Object>asList(rhd ? astWin : drvWin, rhd ? drvWin : astWin, open(w[2]), open(w[3])));
        b.put("sunroof", sunroof());
        b.put("driverSide", rhd ? "right" : "left");
        b.put("walkAwayLock", Boolean.valueOf(walkAwayOn));
        return b;
    }

    /** the driver sits on the right: persist.sys.climate.rhd is 1 (ccNC Camera and the climate app read the same) */
    static boolean rightHandDrive() {
        return "1".equals(Daemon.prop("persist.sys.climate.rhd").trim());
    }

    /** BCMManager.lockDoor: true locks, false unlocks; null when sent, else why not */
    static String lockDoor(boolean lock) {
        Object m = bcm;
        if (m == null) return "no BCM";
        try {
            m.getClass().getMethod("lockDoor", boolean.class).invoke(m, lock);
            return null;
        } catch (Throwable e) {
            return Log.describe(e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e);
        }
    }

    /** 1 open, 0 closed, else null */
    static Boolean open(int v) {
        return v == 1 ? Boolean.TRUE : v == 0 ? Boolean.FALSE : null;
    }

    /** BCMManager.getSunRoofOpnSta (SunroofOpenstatus 0 closed, 1 open; 2 no sunroof, 3 error: null) */
    private static Boolean sunroof() {
        Object m = bcm;
        if (m == null) return null;
        try {
            Object v = m.getClass().getMethod("getSunRoofOpnSta").invoke(m);
            return v instanceof Number ? open(((Number) v).intValue()) : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 1 in P, 0 not, -1 unknown */
    static int parked() {
        Object p = pgs;
        if (p == null) return -1;
        try {
            return Boolean.TRUE.equals(gearP.invoke(p)) ? 1 : 0;
        } catch (Throwable e) {
            return -1;
        }
    }

    /** "P", "N", or null (not P or N: R and D aren't told apart here) */
    static String gear() {
        int p = parked();
        if (p == 1) return "P";
        if (p == 0 && gearN != null) {
            try {
                if (Boolean.TRUE.equals(gearN.invoke(pgs))) return "N";
            } catch (Throwable ignored) {
                // unknown
            }
        }
        return null;
    }

    static boolean hasCluster() {
        return cluster;
    }

    /** the pack's lowest cell temperature in C from a battery info answer of the last minute, or null */
    static Integer packTempMinC() {
        int[] b = battery;
        if (b == null || b.length < 2 || android.os.SystemClock.elapsedRealtime() - batteryAt > FRESH_MS) return null;
        return decodeTemp(b[1]);
    }

    /** one signed byte, sign-extended or raw (251 and -5 are both -5 C); outside -40..90 isn't a reading */
    static Integer decodeTemp(int raw) {
        if (raw < -128 || raw > 255) return null;
        int c = raw > 127 ? raw - 256 : raw;
        return c < -40 || c > 90 ? null : Integer.valueOf(c);
    }
}
