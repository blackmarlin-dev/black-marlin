package dev.blackmarlin.ops;

import dev.blackmarlin.core.http.HttpStatusException;

/**
 * Whether JDK Flight Recorder can be used here. A runtime built without the jdk.jfr module, or a
 * native image built without JFR, can't, and the ops view says so instead of failing.
 */
final class Jfr {

    static final String MISSING = "JDK Flight Recorder isn't available in this runtime. A jlink image needs the jdk.jfr"
        + " module; a native image needs --enable-monitoring=jfr.";

    private static final boolean AVAILABLE = check();

    private Jfr() {
    }

    static boolean available() {
        return AVAILABLE;
    }

    static void require() {
        if (!AVAILABLE) {
            throw new HttpStatusException(501, MISSING);
        }
    }

    private static boolean check() {
        try {
            return jdk.jfr.FlightRecorder.isAvailable();
        } catch (LinkageError e) {
            return false;
        }
    }
}
