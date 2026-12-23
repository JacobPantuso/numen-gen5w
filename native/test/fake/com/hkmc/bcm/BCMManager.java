package com.hkmc.bcm;

import android.content.Context;
import android.os.ServiceManager;

/** as the car's: the first add marks itself registered before it calls the service, so after a failure later adds do nothing */
public class BCMManager {
    public static boolean failNext;
    public static int registered;
    private final Object service = ServiceManager.getService("bcm");
    private boolean transport, live;

    public BCMManager(Context c) {}

    private void ensure() {
        if (transport) return;
        transport = true;
        if (service == null || failNext) {
            failNext = false;
            throw new NullPointerException("no service");
        }
        live = true;
        registered++;
    }

    public void addDoorListener(BCMDoorListener l) {
        ensure();
        if (!live) return;
        for (int d = 1; d <= 6; d++) l.onDoorStateChanged(d, 0);
        l.onDoorLockStateChanged(1);
    }

    public void addWindowListener(BCMWindowListener l) {
        ensure();
        if (live) l.onWindowOpenStateChanged(0, 0, 0, 0);
    }

    public int getSunRoofOpnSta() {
        return 0;
    }
}
