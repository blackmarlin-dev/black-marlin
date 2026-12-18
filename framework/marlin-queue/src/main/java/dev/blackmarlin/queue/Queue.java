package dev.blackmarlin.queue;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * A queue to add jobs to, typed by its payload. Get one from {@link Queues#of}, usually in a
 * constructor:
 *
 * <pre>{@code
 * public SignupService(Queues queues) {
 *     this.emails = queues.of("emails", WelcomeEmail.class);
 * }
 *
 * emails.add(new WelcomeEmail(user.email()));
 * emails.job(new WelcomeEmail(user.email())).delay(Duration.ofMinutes(10)).id("welcome:" + user.id()).add();
 * }</pre>
 *
 * <p>Payloads are stored as JSON, so use records and other types {@code Json} reads back.
 *
 * @param <T> the payload type
 */
public final class Queue<T> {

    private final Queues queues;
    private final String name;
    private final Class<T> type;

    Queue(Queues queues, String name, Class<T> type) {
        this.queues = queues;
        this.name = name;
        this.type = type;
    }

    public String name() {
        return name;
    }

    public Class<T> type() {
        return type;
    }

    /**
     * Adds a job with the queue's defaults.
     *
     * @return the job's id
     */
    public String add(T payload) {
        return job(payload).add();
    }

    /** Starts a job with options; finish with {@link Add#add()}. */
    public Add<T> job(T payload) {
        return new Add<>(this, payload);
    }

    /** How many jobs are in each state. */
    public Map<QueueStore.State, Long> counts() {
        return queues.counts(name);
    }

    Queues queues() {
        return queues;
    }

    /** A job being added: its options, then {@link #add()}. */
    public static final class Add<T> {
        final Queue<T> queue;
        final T payload;
        String id;
        Instant runAt;
        Duration delay;
        int priority;
        int attempts;
        String backoff;

        private Add(Queue<T> queue, T payload) {
            if (payload == null) {
                throw new IllegalArgumentException("A job of queue " + queue.name + " needs a payload, not null.");
            }
            this.queue = queue;
            this.payload = payload;
        }

        /**
         * The job's id. While the queue has a job with this id, in any state, adding another does
         * nothing, so the same work isn't queued twice. Without it, a random id.
         */
        public Add<T> id(String id) {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("A job id can't be empty; leave id(...) out for a random one.");
            }
            this.id = id;
            return this;
        }

        /** Runs the job no sooner than {@code delay} from now. */
        public Add<T> delay(Duration delay) {
            if (delay.isNegative()) {
                throw new IllegalArgumentException("A job's delay can't be negative: " + delay + ".");
            }
            this.delay = delay;
            this.runAt = null;
            return this;
        }

        /** Runs the job no sooner than {@code at}. */
        public Add<T> at(Instant at) {
            this.runAt = at;
            this.delay = null;
            return this;
        }

        /** From -100 to 100, default 0: due jobs with a higher priority run first. */
        public Add<T> priority(int priority) {
            if (priority < -100 || priority > 100) {
                throw new IllegalArgumentException("A job's priority is from -100 to 100, not " + priority + ".");
            }
            this.priority = priority;
            return this;
        }

        /** How many times the job runs before it fails for good; default {@code marlin.queues.<name>.attempts}, else 3. */
        public Add<T> attempts(int attempts) {
            if (attempts < 1) {
                throw new IllegalArgumentException("A job needs at least 1 attempt, not " + attempts + ".");
            }
            this.attempts = attempts;
            return this;
        }

        /** The wait between attempts: {@code exponential 1s}, {@code fixed 30s} or {@code none}. */
        public Add<T> backoff(String backoff) {
            if (Backoff.parse(backoff) == null) {
                throw new IllegalArgumentException("\"" + backoff + "\" isn't a backoff. Use exponential 1s, fixed 30s or none.");
            }
            this.backoff = backoff.strip();
            return this;
        }

        /**
         * Adds the job. In a database transaction, it's added when the transaction commits, and
         * not at all if it rolls back.
         *
         * @return the job's id
         */
        public String add() {
            return queue.queues.add(this);
        }
    }
}
