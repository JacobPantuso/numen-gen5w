package numen;

import android.content.Context;
import android.os.ServiceManager;
import com.hkmc.bcm.BCMManager;
import com.hkmc.pgs.PgsManager;

/** Managers at a cold boot: the daemon starts before the car's services */
public final class ManagersTests {
    private static int fails;

    private static void check(String what, boolean ok) {
        if (!ok) fails++;
        System.out.println((ok ? "ok   " : "FAIL ") + what);
    }

    public static void main(String[] args) {
        Log.setQuiet(true);
        Context c = new Context();
        Managers.gear(c);
        Managers.body(c);
        check("before the services: gear unknown, not \"not P\"", Managers.parked() == -1);
        check("before the services: no doors", !Managers.hasBody());
        ServiceManager.up = true;
        Managers.gear(c);
        check("the parking service comes up: P is read", Managers.parked() == 1);
        PgsManager.inP = false;
        check("out of P is read live", Managers.parked() == 0);
        BCMManager.failNext = true;
        Managers.body(c);
        check("a listener that failed to register: still no doors", !Managers.hasBody());
        Managers.body(c);
        check("the next try registers and has the doors and the lock", Managers.hasBody()
                && Boolean.FALSE.equals(Managers.body().get("locked")) && Boolean.FALSE.equals(Managers.body().get("trunk")));
        check("registered once", BCMManager.registered == 1);
        System.out.println(fails == 0 ? "managers: all passed" : "managers: " + fails + " FAILED");
        if (fails != 0) System.exit(1);
    }
}
