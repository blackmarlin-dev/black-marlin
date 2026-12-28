package dev.blackmarlin.money;

/**
 * Thrown when amounts of two currencies meet: added, subtracted, compared, or converted with a
 * rate for other currencies. Convert one with an {@link ExchangeRate} first.
 */
public final class CurrencyMismatch extends IllegalArgumentException {

    /**
     * @param message what met what, and the fix
     */
    public CurrencyMismatch(String message) {
        super(message);
    }
}
