package android.os;

/** getService gives null until up, as at a cold boot */
public class ServiceManager {
    public static boolean up;

    public static Object getService(String name) {
        return up ? new Object() : null;
    }
}
