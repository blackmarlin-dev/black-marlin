package dev.blackmarlin.network;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Where sightings are kept: {@link DatabaseSightingStore}, or {@link InMemorySightingStore} for tests. */
public interface SightingStore {

    /**
     * Records a request: adds one to the count of the row for the sighting's account, device and
     * IP, and refreshes what was looked up, or adds the row.
     *
     * @param sighting what was seen; its id, first-seen time and count are used for a new row
     */
    void seen(Sighting sighting);

    /** When the account was first seen on the address from any device, or empty. */
    Optional<Instant> firstSeen(String accountId, String ip);

    /** Whether the account has been seen anywhere at all. */
    boolean any(String accountId);

    /** The account's sightings, most recent first. */
    List<Sighting> forAccount(String accountId);

    /** The most recent sightings of every account, for the Dev UI. */
    List<Sighting> recent(int limit);

    /** Deletes the account's sightings. */
    int forget(String accountId);

    /** Deletes sightings not seen since {@code cutoff}. */
    int deleteNotSeenSince(Instant cutoff);
}
