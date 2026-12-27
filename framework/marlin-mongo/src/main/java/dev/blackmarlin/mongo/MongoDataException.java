package dev.blackmarlin.mongo;

import com.mongodb.MongoException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;
import dev.blackmarlin.core.errors.DatabaseException;
import java.util.Set;

/**
 * A MongoDB error from a repository or a transaction (ADR 0082). The driver's exception is the
 * cause. It's a {@link DatabaseException}, so a catch or mapper for that covers SQL databases too.
 * A duplicate key isn't one of these: it answers 409 with the fields in words.
 */
public final class MongoDataException extends DatabaseException {

    private static final long serialVersionUID = 1L;

    /** Server codes for a node that's shutting down, stepping down or not primary any more. */
    private static final Set<Integer> UNAVAILABLE_CODES = Set.of(
        91,    // ShutdownInProgress
        189,   // PrimarySteppedDown
        10107, // NotWritablePrimary
        11600, // InterruptedAtShutdown
        11602, // InterruptedDueToReplStateChange
        13435, // NotPrimaryNoSecondaryOk
        13436  // NotPrimaryOrSecondary
    );

    MongoDataException(String message, MongoException cause) {
        super(message, cause);
    }

    /** Wraps what the driver threw while doing {@code what}, such as "saving an Order". */
    static MongoDataException of(String what, MongoException cause) {
        return new MongoDataException("MongoDB failed " + what + ": " + cause.getMessage(), cause);
    }

    @Override
    public String store() {
        return "mongodb";
    }

    /** The server's error code, such as 11000 for a duplicate key, or -1 when it sent none. */
    public int code() {
        return ((MongoException) getCause()).getCode();
    }

    /**
     * True when no server could be chosen in time, the connection failed, or the node is shutting
     * down, stepping down or not primary.
     */
    @Override
    public boolean unavailable() {
        Throwable cause = getCause();
        return cause instanceof MongoTimeoutException || cause instanceof MongoSocketException
            || cause instanceof MongoNotPrimaryException || cause instanceof MongoNodeIsRecoveringException
            || UNAVAILABLE_CODES.contains(code());
    }
}
