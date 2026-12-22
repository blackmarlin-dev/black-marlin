package dev.blackmarlin.kafka;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Where {@link Kafka} keeps events published inside a transaction until they're sent. With one,
 * {@code events.publish} in a transaction writes the event in that transaction, and a relay sends
 * it after the commit; a rollback discards it. {@link DatabaseOutbox} keeps them in Postgres and
 * {@link MongoOutbox} in MongoDB, beside the app's data.
 *
 * <p>Kafka calls the methods that take a transaction or a batch; apps use {@link #stats},
 * {@link #parked}, {@link #retry} and {@link #remove} to see and fix events Kafka wouldn't take.
 */
public interface Outbox {

    /** Whether a transaction the outbox can write in is open on this thread. */
    boolean inTransaction();

    /**
     * Writes an event in the current transaction.
     *
     * @param event what to send
     */
    void add(NewEvent event);

    /**
     * Runs {@code action} once the current transaction commits; never if it rolls back.
     *
     * @param action what to run
     */
    void afterCommit(Runnable action);

    /**
     * Relays one batch, if no other instance is relaying: hands up to {@code limit} unparked
     * events, in the order they were written, to {@code send}, then applies its result.
     *
     * @param limit the most events in the batch
     * @param send  sends them, and says which Kafka took, which to park and which to retry
     * @return the events in the batch; zero when there were none, or another instance holds the relay
     */
    int relay(int limit, Function<List<Entry>, Delivery> send);

    /**
     * How many events wait, how old the oldest is and how many are parked.
     *
     * @return the counts
     */
    Stats stats();

    /**
     * The events Kafka wouldn't take, oldest first.
     *
     * @param limit the most to return
     * @return the parked events
     */
    List<Entry> parked(int limit);

    /**
     * Unparks an event so the relay sends it again, such as after raising the topic's size limit.
     *
     * @param id the event's id
     * @return false when there's no such parked event
     */
    boolean retry(long id);

    /**
     * Deletes a parked event without sending it.
     *
     * @param id the event's id
     * @return false when there's no such parked event
     */
    boolean remove(long id);

    /** An event to write: its topic, key, headers and JSON payload. */
    record NewEvent(String topic, String key, Map<String, String> headers, byte[] payload, Instant addedAt) {
    }

    /** A written event. {@code error} is the last failure, if any; {@code parkedAt} is set on parked events. */
    record Entry(long id, String topic, String key, Map<String, String> headers, byte[] payload, Instant addedAt,
                 int attempts, String error, Instant parkedAt) {
    }

    /**
     * What happened to a batch: the ids Kafka took (deleted), those it won't take (parked with
     * the error), and those to try again (kept, with the error).
     */
    record Delivery(Set<Long> sent, Map<Long, String> parked, Map<Long, String> failed) {
        public Delivery {
            sent = Set.copyOf(sent);
            parked = Map.copyOf(parked);
            failed = Map.copyOf(failed);
        }
    }

    /** The waiting events, the age of the oldest of them, and the parked ones. */
    record Stats(long waiting, Optional<Duration> oldest, long parked) {
    }
}
