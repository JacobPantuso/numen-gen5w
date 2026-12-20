package numen;

import java.io.PrintStream;
import java.lang.reflect.Method;

/**
 * What this car reads. Only what is known on the car is here (ready, the owner's conditioning setting, the conditioning
 * indicator); everything else in the status is null and stays out of caps until its call is found.
 */
interface Car {
    /** 1 READY, 0 not, -1 unreadable */
    int ready();

    /** the owner's Battery Conditioning setting: 2 on, 1 off, -1 unreadable */
    int setting();

    /** the conditioning indicator: 1 conditioning, 0 not, -1 unreadable */
    int indicator();

    /** the selector: "P", "R", "N", "D", or null while unknown (no call is known yet) */
    String gear();

    /** the car's services through ServiceManager and the com.hkmc stubs, by reflection (as EV Routing's Precondition) */
    final class Reflect implements Car {
        private static final int EV_RDY = 44, EV_CONDITIONING = 94;
        private Object hev, bcm;

        public int ready() {
            int v = hevStatus(EV_RDY);
            return v == -1 ? -1 : v == 1 ? 1 : 0;
        }

        public int setting() {
            int v = hevStatus(EV_CONDITIONING);
            return v == 2 || v == 1 ? v : -1;
        }

        public int indicator() {
            try {
                Object b = bcm();
                if (b == null) return -1;
                Object v = b.getClass().getMethod("getBattCondIndSta").invoke(b);
                int i = v instanceof Number ? ((Number) v).intValue() : -1;
                return i == 0 || i == 1 ? i : -1;
            } catch (Exception e) {
                return -1;
            }
        }

        public String gear() {
            return null;   // no call known yet
        }

        private int hevStatus(int flag) {
            try {
                Object h = hev();
                if (h == null) return -1;
                Object v = h.getClass().getMethod("getHEVStatus", int.class).invoke(h, flag);
                return v instanceof Number ? ((Number) v).intValue() : -1;
            } catch (Exception e) {
                return -1;
            }
        }

        private Object hev() throws Exception {
            if (hev == null) hev = service("HEV_SERVICE", "com.hkmc.hev.IHEVService$Stub");
            return hev;
        }

        private Object bcm() throws Exception {
            if (bcm == null) bcm = service("BCM_SERVICE", "com.hkmc.bcm.IBCMService$Stub");
            return bcm;
        }

        /** android.os.ServiceManager.getService(com.hkmc.Service.<NAME>), then <Stub>.asInterface */
        private static Object service(String field, String stub) throws Exception {
            String name = (String) Class.forName("com.hkmc.Service").getField(field).get(null);
            Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, name);
            if (binder == null) return null;
            return Class.forName(stub).getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
        }

        /** the debug command: every method on the two AIDL interfaces, with its signature, for the owner to find the calls */
        static void dump(PrintStream out) {
            String[] names = {"com.hkmc.hev.IHEVService", "com.hkmc.hev.IHEVService$Stub",
                    "com.hkmc.bcm.IBCMService", "com.hkmc.bcm.IBCMService$Stub"};
            for (String n : names) {
                out.println("== " + n);
                try {
                    Class<?> c = Class.forName(n);
                    Method[] ms = c.getDeclaredMethods();
                    for (Method m : ms) out.println(m.toString());
                    if (ms.length == 0) out.println("(no methods declared here)");
                } catch (Throwable t) {
                    out.println("not on this image: " + t);
                }
            }
        }
    }
}
