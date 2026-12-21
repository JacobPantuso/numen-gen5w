package numen;

import java.io.PrintStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What this car reads: ready, the owner's conditioning setting, the conditioning indicator, Park, and the status groups
 * soc, range, charging, packTemp and body. Occupancy has no known call yet: null, and out of caps.
 */
interface Car {
    /** 1 READY, 0 not, -1 unreadable */
    int ready();

    /** the owner's Battery Conditioning setting: 2 on, 1 off, -1 unreadable */
    int setting();

    /** the conditioning indicator: 1 conditioning, 0 not, -1 unreadable */
    int indicator();

    /** the selector: "P", "N", or null (R and D aren't told apart, or unknown) */
    String gear();

    /** 1 in Park, 0 not, -1 unknown */
    int parked();

    /** body now (doors, lock, windows; Managers keeps it current from the BCM's events), null when unread */
    Map<String, Object> body();

    /** the status groups this car can read now, for hello's caps (condition is the link's) */
    List<String> caps();

    /** the status values by protocol key (soc, rangeKm, packTempMinC, packTempMaxC, charging, body), null where unread */
    Map<String, Object> values();

    /** the setup report: one line per car read, with its raw value or the exception, and "not found" for the unknown ones */
    List<String> probe();

    /** the car's services through ServiceManager and the com.hkmc stubs, by reflection (as EV Routing's Precondition) */
    final class Reflect implements Car {
        static final String FLAGS = "com.hkmc.hev.HEVManager$HEVFlag";
        /** the flags by name as EV Routing looks them up; the numbers are what this unit's build had */
        static final String READY_FLAG = "EV_RDY", SETTING_FLAG = "EV_BATTERYCONDITIONING";
        static final int READY_FALLBACK = 44, SETTING_FALLBACK = 94;
        private Object hev, bcm;

        public int ready() {
            int v = hevStatus(flag(READY_FLAG, READY_FALLBACK));
            return v == -1 ? -1 : v == 1 ? 1 : 0;
        }

        public int setting() {
            int v = hevStatus(flag(SETTING_FLAG, SETTING_FALLBACK));
            return v == 2 || v == 1 ? v : -1;
        }

        public int indicator() {
            try {
                Object b = bcm();
                if (b == null) return -1;
                Object v = b.getClass().getMethod("getBattCondIndSta").invoke(b);
                int i = v instanceof Number ? ((Number) v).intValue() : -1;
                return i == 0 || i == 1 ? i : -1;
            } catch (Throwable e) {
                return -1;
            }
        }

        public String gear() {
            return Managers.gear();
        }

        public int parked() {
            return Managers.parked();
        }

        // HEVManager$HEVFlag ids, as the stock EV app reads them (by name, these numbers as fallbacks)
        static final int DISPLAY_SOC = 0x19, ELECTRIC_DTE = 0x9, TOTAL_DTE = 0xb, TRIP_UNIT = 0xc,
                CHARGING_REM_TIME = 0x15, STD_CHA = 0x1c, FAST_CHARGING = 0x28, TARGET_SOC_SLOW = 0x22,
                TARGET_SOC_QUICK = 0x23;
        // energy: ODOMETER (0.1 of the car's distance unit; 395928 = 39,592.8 km on Jacob's km car), ENERGYMAP_1000MS
        // (remaining pack energy, 2 Wh a step like BMS_EVENERGYCAPA; to be confirmed on a drive)
        static final int ODOMETER = 0x1f, ENERGYMAP = 0x31, EVENERGYCAPA = 0x35;
        // trip: the stock EV app's per-trip sums on CAN DB generation 2+ (ccNC EV EvData.energy())
        static final int MOT1_WH = 0x47, MOT2_WH = 0x48, CLIMATE_WH = 0x42, LDC_LOAD = 0x49, BATHEAT_SUM = 0x44,
                DATC_BAT_WH = 0x34, GEN1_WH = 0x59, GEN2_WH = 0x5a;

        public List<String> caps() {
            List<String> c = new ArrayList<String>();
            if (hevStatus(DISPLAY_SOC) >= 0) {
                c.add("soc");
                c.add("range");
                c.add("charging");
            }
            if (Managers.hasCluster()) c.add("packTemp");
            if (Managers.hasBody()) c.add("body");
            if (hevStatus(ODOMETER) >= 0) c.add("energy");
            if (hevStatus(MOT1_WH) >= 0) c.add("trip");
            return c;
        }

        public Map<String, Object> body() {
            return Managers.body();
        }

        public Map<String, Object> values() {
            Map<String, Object> v = new LinkedHashMap<String, Object>();
            v.put("soc", soc(hevStatus(DISPLAY_SOC)));
            v.put("rangeKm", rangeKm(hevStatus(ELECTRIC_DTE), hevStatus(TOTAL_DTE), hevStatus(TRIP_UNIT)));
            v.put("packTempMinC", Managers.packTempMinC());
            v.put("packTempMaxC", null);   // the car's battery info carries the lowest cell only
            v.put("charging", charging(hevStatus(FAST_CHARGING), hevStatus(STD_CHA), hevStatus(CHARGING_REM_TIME),
                    hevStatus(TARGET_SOC_SLOW), hevStatus(TARGET_SOC_QUICK)));
            v.put("body", Managers.body());
            v.put("energy", energy(hevStatus(ODOMETER), hevStatus(TRIP_UNIT), hevStatus(ENERGYMAP), hevStatus(EVENERGYCAPA)));
            v.put("trip", trip(hevStatus(MOT1_WH), hevStatus(MOT2_WH), hevStatus(CLIMATE_WH), hevStatus(LDC_LOAD),
                    hevStatus(BATHEAT_SUM), hevStatus(DATC_BAT_WH), hevStatus(GEN1_WH), hevStatus(GEN2_WH)));
            return v;
        }

        /** {odometerKm, packEnergyWh, capacityWh}, each null when unread or out of range; null when none is read */
        static Map<String, Object> energy(int odo, int unit, int energyMap, int capa) {
            Map<String, Object> e = new LinkedHashMap<String, Object>();
            Double km = null;
            if (odo >= 0 && odo < 50000000 && unit >= 0) km = Math.round((unit == 2 ? odo * 1.609344 : odo) * 10) / 100.0;   // 0.1 a step
            e.put("odometerKm", km);
            e.put("packEnergyWh", energyMap > 0 && energyMap <= 100000 ? Integer.valueOf(energyMap * 2) : null);
            e.put("capacityWh", capa >= 500 && capa <= 100000 ? Integer.valueOf(capa * 2) : null);
            for (Object o : e.values()) if (o != null) return e;
            return null;
        }

        /** the stock EV app's (and ccNC EV's) per-trip energy in Wh; each null when unread; null when none is read */
        static Map<String, Object> trip(int m1, int m2, int climate, int ldc, int heat, int datc, int g1, int g2) {
            Map<String, Object> t = new LinkedHashMap<String, Object>();
            Integer s1 = signed16(m1), s2 = signed16(m2);
            t.put("driveWh", s1 != null && s2 != null ? Integer.valueOf(s1 + s2) : null);
            t.put("climateWh", u16(climate));
            t.put("electronicsWh", u16(ldc) == null || ldc == 0xff ? null : Integer.valueOf(ldc * 10));
            t.put("batteryCareWh", u16(heat) == null && u16(datc) == null ? null
                    : Integer.valueOf(Math.max(0, u16(heat) == null ? 0 : heat) * 100 + (u16(datc) == null ? 0 : datc)));
            t.put("regenWh", u16(g1) == null && u16(g2) == null ? null
                    : Integer.valueOf((u16(g1) == null ? 0 : g1) + (u16(g2) == null ? 0 : g2)));
            for (Object o : t.values()) if (o != null) return t;
            return null;
        }

        /** 0..0xfffe; 0xffff is the car's "no value" */
        static Integer u16(int v) {
            return v < 0 || v >= 0xffff ? null : Integer.valueOf(v);
        }

        static Integer signed16(int v) {
            Integer u = u16(v);
            if (u == null) return null;
            return u >= 0x8000 ? u - 0x10000 : u;
        }

        /** the battery level in %: the car sends 0.5 % steps, 0..200; else null */
        static Double soc(int raw) {
            // 0 is what the car answers before its CAN data arrives at boot, not an empty pack: null
            return raw > 0 && raw <= 200 ? Double.valueOf(raw / 2.0) : null;
        }

        /** the range in km: ELECTRIC_DTE, else TOTAL_DTE (0xffff and up, or negative: none); miles (unit 2) to km */
        static Integer rangeKm(int electric, int total, int unit) {
            int r = electric >= 0 && electric < 0xffff ? electric : total >= 0 && total < 0xffff ? total : -1;
            if (r < 0 || unit < 0) return null;   // an unread unit could be miles: no number rather than a wrong one
            return unit == 2 ? Integer.valueOf((int) Math.round(r * 1.609344)) : Integer.valueOf(r);
        }

        /**
         * charging as the protocol has it. Charging is FAST_CHARGING (DC) or STD_CHA (AC) above 0. plugged and plug are
         * only known while it charges (null otherwise: a plugged car that isn't charging can't be told yet); powerKw
         * has no known reading. minToFull while charging; the limits in %.
         */
        static Map<String, Object> charging(int fast, int std, int remMin, int limitAc, int limitDc) {
            if (fast < 0 && std < 0) return null;
            boolean active = fast > 0 || std > 0;
            Map<String, Object> c = new LinkedHashMap<String, Object>();
            c.put("plugged", active ? Boolean.TRUE : null);
            c.put("plug", fast > 0 ? "dc" : std > 0 ? "ac" : null);
            c.put("active", Boolean.valueOf(active));
            c.put("powerKw", null);
            c.put("minToFull", active && remMin >= 0 && remMin < 0xffff ? Integer.valueOf(remMin) : null);
            c.put("limitAc", limitAc >= 0 && limitAc <= 200 ? Integer.valueOf(limitAc / 2) : null);
            c.put("limitDc", limitDc >= 0 && limitDc <= 200 ? Integer.valueOf(limitDc / 2) : null);
            return c;
        }

        public List<String> probe() {
            List<String> out = new ArrayList<String>();
            final int rf = flag(READY_FLAG, READY_FALLBACK), sf = flag(SETTING_FLAG, SETTING_FALLBACK);
            out.add("car ready " + READY_FLAG + "=" + rf + (found(READY_FLAG) ? "" : " (fallback)") + ": "
                    + raw(new Callable() {
                        public Object call() throws Throwable {
                            return hevRaw(rf);
                        }
                    }));
            out.add("car setting " + SETTING_FLAG + "=" + sf + (found(SETTING_FLAG) ? "" : " (fallback)") + ": "
                    + raw(new Callable() {
                        public Object call() throws Throwable {
                            return hevRaw(sf);
                        }
                    }));
            out.add("car indicator getBattCondIndSta: " + raw(new Callable() {
                public Object call() throws Throwable {
                    Object b = bcm();
                    if (b == null) return "service not found";
                    return b.getClass().getMethod("getBattCondIndSta").invoke(b);
                }
            }));
            out.add("car park PgsManager.getGearPStatus: " + (parked() == -1 ? "unknown" : parked() == 1 ? "P" : "not P"));
            out.add("car soc DISPLAY_SOC: raw " + hevStatus(DISPLAY_SOC));
            out.add("car range ELECTRIC_DTE / TOTAL_DTE / TRIP_UNIT: raw " + hevStatus(ELECTRIC_DTE) + " / "
                    + hevStatus(TOTAL_DTE) + " / " + hevStatus(TRIP_UNIT));
            out.add("car charging FAST / STD / REM_TIME: raw " + hevStatus(FAST_CHARGING) + " / " + hevStatus(STD_CHA)
                    + " / " + hevStatus(CHARGING_REM_TIME));
            out.add("car packTemp: cluster battery info " + (Managers.hasCluster() ? "listening, lowest cell "
                    + Managers.packTempMinC() + " C" : "unavailable"));
            out.add("car body: " + (Managers.hasBody() ? Json.write(Managers.body()) : "unavailable"));
            out.add("car occupancy: not found (no call known yet)");
            out.add("car energy ODOMETER / ENERGYMAP / EVENERGYCAPA: raw " + hevStatus(ODOMETER) + " / " + hevStatus(ENERGYMAP)
                    + " / " + hevStatus(EVENERGYCAPA));
            out.add("car trip 47/48/42/49/44/34/59/5a: raw " + hevStatus(MOT1_WH) + " " + hevStatus(MOT2_WH) + " "
                    + hevStatus(CLIMATE_WH) + " " + hevStatus(LDC_LOAD) + " " + hevStatus(BATHEAT_SUM) + " "
                    + hevStatus(DATC_BAT_WH) + " " + hevStatus(GEN1_WH) + " " + hevStatus(GEN2_WH));
            return out;
        }

        private interface Callable {
            Object call() throws Throwable;
        }

        /** the value a call gave, or what it threw */
        private static String raw(Callable c) {
            try {
                return "raw " + c.call();
            } catch (Throwable t) {
                return "exception " + Log.describe(t);
            }
        }

        private Object hevRaw(int flag) throws Throwable {
            Object h = hev();
            if (h == null) return "service not found";
            return h.getClass().getMethod("getHEVStatus", int.class).invoke(h, flag);
        }

        /** the flag's number by name, else the fallback */
        static int flag(String name, int fallback) {
            try {
                return Class.forName(FLAGS).getField(name).getInt(null);
            } catch (Throwable t) {
                return fallback;
            }
        }

        static boolean found(String name) {
            try {
                Class.forName(FLAGS).getField(name);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        private int hevStatus(int flag) {
            try {
                Object h = hev();
                if (h == null) return -1;
                Object v = h.getClass().getMethod("getHEVStatus", int.class).invoke(h, flag);
                return v instanceof Number ? ((Number) v).intValue() : -1;
            } catch (Throwable e) {
                return -1;
            }
        }

        /** the HEV service for Warm's writes, or null */
        Object hevService() throws Exception {
            return hev();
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
