package numen;

import java.io.IOException;

/** Battery warming requests: Warm on the head unit, a fake in the test. Replies are "OK" or "ERR <reason>". */
interface Cond {
    /** "OK", or "ERR <reason>" */
    String request(String id, int km, int min, int leaseSec) throws IOException;

    String release(String id) throws IOException;

    /** "STATE <state> <source|-> <leaseEndsSec|-1>" */
    String state() throws IOException;

}
