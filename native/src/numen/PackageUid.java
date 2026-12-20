package numen;

/** The uid of an installed package, from the lines of /data/system/packages.list: "<package> <uid> ...". */
final class PackageUid {
    private PackageUid() {}

    /** the uid of pkg in the text, or -1 when the package is not listed */
    static int parse(String text, String pkg) {
        for (String line : text.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 2 || !f[0].equals(pkg)) continue;
            try {
                return Integer.parseInt(f[1]);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }
}
