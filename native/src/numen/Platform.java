package numen;

/**
 * What runs this daemon: NEMESIS (numen.link) or HMG-API (the numen-link mod). HMG-API's service environment tells them
 * apart; each has its own data folder, hotspot interface and way to warm the battery.
 */
final class Platform {
    /** the mod's id under HMG-API, or null under NEMESIS */
    static final String MOD = env("HMGAPI_MOD");
    static final boolean HMG = MOD != null && env("HMGAPI_DATA") != null;
    /** the pairings, the walk-away setting and the log */
    static final String DIR = HMG ? env("HMGAPI_DATA") : "/data/nemesis/numen";

    static final String WLAN = "wlan0", NONE = "none", AP2 = "/data/hmgapi/public/ap2.json", BOOT_ID = "/proc/sys/kernel/random/boot_id";

    private static volatile String logged = "";

    private Platform() {}

    private static String env(String k) {
        String v = System.getenv(k);
        return v == null || v.length() == 0 ? null : v;
    }

    /**
     * The interface the phone's hotspot is on now. HMG-API can run it beside the car's own Wi-Fi client (ap2 mode): then
     * wlan0 is the owner's home network and the phone is on the interface HMG-API publishes. Without ap2 mode its home
     * Wi-Fi turns the hotspot off while parked and makes wlan0 the client: NONE then, so the home network is never searched
     * and its router's signal never taken for a phone's (walk-away lock).
     */
    static String hotspot() {
        if (!HMG) return WLAN;
        String dev = unlessClient(hotspot(Discovery.read(AP2), Discovery.read(BOOT_ID).trim()),
                Daemon.prop("init.svc.wpa_supplicant") + " " + Daemon.prop("init.svc.p2p_supplicant"));
        if (!dev.equals(logged)) Log.i("wifi", "the phones' hotspot: " + dev);
        logged = dev;
        return dev;
    }

    /** wlan0 is a client, not the hotspot, while a supplicant runs (HMG-API's own test, HomeWifi's stock_client) */
    static String unlessClient(String dev, String supplicants) {
        return dev.equals(WLAN) && supplicants.contains("running") ? NONE : dev;
    }

    /** ap2.json's "iface" when its "mode" is on for this boot, else wlan0 */
    static String hotspot(String json, String boot) {
        if (boot.length() == 0 || !"on".equals(field(json, "mode")) || !boot.equals(field(json, "boot"))) return WLAN;
        String i = field(json, "iface");
        return i != null && i.matches("[a-z0-9]{1,15}") ? i : "tether";
    }

    /** a string field of ap2.json's one flat object, or null */
    private static String field(String json, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }
}
