package dev.blackmarlin.locks;

/**
 * Who holds a lock, as its store sees it.
 *
 * @param owner       the acquisition: the instance's id, then a part unique to the acquisition
 * @param token       the holder's fencing token
 * @param leaseLeftMs how long until the lease runs out unless it's renewed
 */
public record LockHolder(String owner, long token, long leaseLeftMs) {

    /** The instance that holds it, as {@link Locks#instance()} names instances. */
    public String instance() {
        int last = owner.lastIndexOf('-');
        return last < 0 ? owner : owner.substring(0, last);
    }
}
