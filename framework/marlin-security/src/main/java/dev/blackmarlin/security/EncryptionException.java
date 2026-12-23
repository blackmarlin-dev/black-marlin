package dev.blackmarlin.security;

/**
 * A value {@link Encryptor} can't encrypt or decrypt: its key isn't configured, it was changed,
 * or it belongs to another field. The message names the fix.
 */
public class EncryptionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public EncryptionException(String message, Throwable cause) {
        super(message, cause);
    }
}
