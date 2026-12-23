package com.hkmc.pgs;

import android.content.Context;
import android.os.ServiceManager;

/** as the car's: the service is looked up once, when made, and without one the car is "not in P" */
public class PgsManager {
    public static boolean inP = true;
    private final Object service = ServiceManager.getService("pgs");

    public PgsManager(Context c) {}

    public boolean getGearPStatus() {
        return service != null && inP;
    }

    public boolean isGearNState() {
        return false;
    }
}
