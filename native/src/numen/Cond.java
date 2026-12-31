package numen;

import java.io.IOException;

/** Battery warming requests: Warm (NEMESIS) or HmgCond (HMG-API) on the head unit, a fake in the test. Replies are "OK" or "ERR <reason>". */
interface Cond {
    /** auto: the phone asked for a charger ahead, not the driver for now. "OK", or "ERR <reason>" */
    String request(String id, boolean auto, int km, int min, int leaseSec) throws IOException;

    String release(String id) throws IOException;

    /** "STATE <state> <source|-> <leaseEndsSec|-1>" */
    String state() throws IOException;

    /** the daemon is ending: stop what this started */
    void close();
}
