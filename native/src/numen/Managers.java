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
 * whole degrees C (one signed byte), [6] the range. Read-only: nothing here writes to the car.
 */
final class Managers {
    static final long ASK_MS = 10000, FRESH_MS = 60000;

    private static volatile Object pgs;
    private static volatile Method gearP, gearN;
    private static volatile int[] battery;
    private static volatile long batteryAt;
    private static volatile boolean cluster;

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
                    made.countDown();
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

    private static void gear(Context ctx) {
        try {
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
            Log.w("car", "gear unavailable: " + Log.describe(e));
        }
    }

    private static void battery(Context ctx) {
        try {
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
                        batteryAt = System.currentTimeMillis();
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
            Log.w("car", "cluster battery info unavailable: " + Log.describe(e));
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
        if (b == null || b.length < 2 || System.currentTimeMillis() - batteryAt > FRESH_MS) return null;
        return decodeTemp(b[1]);
    }

    /** one signed byte, sign-extended or raw (251 and -5 are both -5 C); outside -40..90 isn't a reading */
    static Integer decodeTemp(int raw) {
        if (raw < -128 || raw > 255) return null;
        int c = raw > 127 ? raw - 256 : raw;
        return c < -40 || c > 90 ? null : Integer.valueOf(c);
    }
}
