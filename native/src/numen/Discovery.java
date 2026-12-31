package numen;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The phone's address. Wired CarPlay first: the head unit is then a USB network adapter to the phone (ncm0), with IPv6
 * link-local addresses only, and the phone is ncm0's one neighbour. Else Wi-Fi: /proc/net/arp entries on the
 * hotspot's interface (Platform.hotspot; complete, not all-zero), else dnsmasq's lease file. A wired phone may be on the car's Wi-Fi too; one link to it is enough.
 */
final class Discovery {
    static final String ARP = "/proc/net/arp", WIRED = "ncm0";
    /** the dnsmasq lease file: its path on the head unit is not yet confirmed (see the report) */
    static final String LEASES = "/data/misc/dhcp/dnsmasq.leases";

    private Discovery() {}

    /** the wired phone as last read: kept when a read fails, so a failed exec doesn't end a live link */
    private static List<String> wired = new ArrayList<String>();
    private static boolean warned;

    /** the cabled phone alone, else the Wi-Fi ones; both while pairing, so another phone can pair with one on the cable */
    static List<String> neighbours(boolean pairing) {
        List<String> cable = wired();
        if (!cable.isEmpty() && !pairing) return cable;
        String dev = Platform.hotspot();
        List<String> ips = parseArp(read(ARP), dev);
        // the lease file is the car's own hotspot's
        if (ips.isEmpty() && dev.equals(Platform.WLAN)) ips = parseLeases(read(LEASES));
        List<String> all = new ArrayList<String>(cable);
        all.addAll(ips);
        return all;
    }

    /** whether a link's address is the wired one */
    static boolean isWired(String ip) {
        return ip != null && ip.endsWith("%" + WIRED);
    }

    /** ncm0 is there only while CarPlay runs over the cable */
    private static List<String> wired() {
        if (!new File("/sys/class/net/" + WIRED).exists()) {
            wired = new ArrayList<String>();
            return wired;
        }
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/ip", "-6", "neigh", "show", "dev", WIRED).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            BufferedReader r = new BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            for (String l; (l = r.readLine()) != null;) sb.append(l).append('\n');
            if (p.waitFor() == 0) wired = parseNeigh(sb.toString());
        } catch (IOException e) {
            if (!warned) Log.w("discovery", "wired neighbours not read: " + Log.describe(e));
            warned = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (p != null) {
                // closed here, not by the collector: this runs every few seconds for as long as the car is on
                try {
                    p.getInputStream().close();
                    p.getOutputStream().close();
                    p.getErrorStream().close();
                } catch (IOException ignored) {
                    // closed already
                }
                p.destroy();
            }
        }
        return wired;
    }

    /** "ip -6 neigh show dev ncm0" lines: address lladdr MAC [router] STATE; keeps link-local ones that resolved */
    static List<String> parseNeigh(String text) {
        List<String> ips = new ArrayList<String>();
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (!f[0].matches("(?i)fe80:[0-9a-f:]+") || !line.contains(" lladdr ")) continue;
            String state = f[f.length - 1];
            if (state.equals("FAILED") || state.equals("INCOMPLETE")) continue;
            if (!ips.contains(f[0] + "%" + WIRED)) ips.add(f[0] + "%" + WIRED);
        }
        return ips;
    }

    /** the setup report's view of the table: the hotspot's addresses and their flags (hardware addresses are not logged) */
    static List<String> wlanReport() {
        List<String> out = new ArrayList<String>();
        String dev = Platform.hotspot();
        for (String line : read(ARP).split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 6 || !f[5].equals(dev) || f[0].equals("IP")) continue;
            out.add(f[0] + " flags " + f[2] + (f[2].equals("0x0") || f[3].equals("00:00:00:00:00:00") ? " (incomplete)" : ""));
        }
        return out;
    }

    /** lines: IP HW-type Flags HW-address Mask Device; keeps dev's entries with flags set and a real address */
    static List<String> parseArp(String text, String dev) {
        List<String> ips = new ArrayList<String>();
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 6 || !f[5].equals(dev)) continue;
            if (f[2].equals("0x0") || f[3].equals("00:00:00:00:00:00")) continue;
            if (!f[0].equals("IP") && !ips.contains(f[0])) ips.add(f[0]);
        }
        return ips;
    }

    /** lines: expiry MAC IP hostname client-id */
    static List<String> parseLeases(String text) {
        List<String> ips = new ArrayList<String>();
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length >= 3 && !ips.contains(f[2])) ips.add(f[2]);
        }
        return ips;
    }

    /** a file's text, or "" when it can't be read */
    static String read(String path) {
        File f = new File(path);
        if (!f.canRead()) return "";
        StringBuilder sb = new StringBuilder();
        try {
            BufferedReader r = new BufferedReader(new FileReader(f));
            try {
                for (String l; (l = r.readLine()) != null;) sb.append(l).append('\n');
            } finally {
                r.close();
            }
        } catch (IOException e) {
            return "";
        }
        return sb.toString();
    }
}
