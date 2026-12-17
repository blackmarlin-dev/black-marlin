package dev.blackmarlin.data;

/** A database error, with the SQL that caused it in the message. */
public class DataException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DataException(String message, Throwable cause) {
        super(message, cause);
    }
}
