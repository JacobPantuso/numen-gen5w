package numen;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** The phone's address: /proc/net/arp entries on wlan0 (complete, not all-zero), else dnsmasq's lease file. */
final class Discovery {
    static final String ARP = "/proc/net/arp", DEV = "wlan0";
    /** the dnsmasq lease file: its path on the head unit is not yet confirmed (see the report) */
    static final String LEASES = "/data/misc/dhcp/dnsmasq.leases";

    private Discovery() {}

    static List<String> neighbours() {
        List<String> ips = parseArp(read(ARP));
        if (ips.isEmpty()) ips = parseLeases(read(LEASES));
        return ips;
    }

    /** the setup report's view of the table: the wlan0 addresses and their flags (hardware addresses are not logged) */
    static List<String> wlanReport() {
        List<String> out = new ArrayList<String>();
        for (String line : read(ARP).split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 6 || !f[5].equals(DEV) || f[0].equals("IP")) continue;
            out.add(f[0] + " flags " + f[2] + (f[2].equals("0x0") || f[3].equals("00:00:00:00:00:00") ? " (incomplete)" : ""));
        }
        return out;
    }

    /** lines: IP HW-type Flags HW-address Mask Device; keeps wlan0 entries with flags set and a real address */
    static List<String> parseArp(String text) {
        List<String> ips = new ArrayList<String>();
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 6 || !f[5].equals(DEV)) continue;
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
