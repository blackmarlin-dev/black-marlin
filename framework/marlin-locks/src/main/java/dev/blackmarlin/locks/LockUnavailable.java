package dev.blackmarlin.locks;

import dev.blackmarlin.core.http.HttpStatusException;
import java.time.Duration;

/**
 * {@link Locks#acquire} waited as long as it was allowed and another instance still held the
 * lock. Over HTTP it answers 409.
 */
public final class LockUnavailable extends HttpStatusException {

    private static final long serialVersionUID = 1L;

    private final String name;

    public LockUnavailable(String name, Duration waited) {
        super(409, "Lock " + name + " is held elsewhere, and it wasn't free after " + waited.toMillis() + " ms. Try again,"
            + " or wait longer with locks.acquire(name, lease, wait).");
        this.name = name;
    }

    /** The lock's name. */
    public String name() {
        return name;
    }
}
