package dev.blackmarlin.scheduler;

/**
 * Common intervals for {@link Every}, named. They're plain strings, so they combine with
 * {@code on}, {@code at} and {@code zone}:
 *
 * <pre>{@code
 * @Every(value = Repeat.MONTHLY, on = "last", at = "18:00")
 * @Every(value = Repeat.QUARTERLY, on = "first MON", at = "10:00", zone = "Africa/Lagos")
 * }</pre>
 */
public final class Repeat {

    /** At the start of every minute. */
    public static final String EVERY_MINUTE = "1m";
    /** At the start of every hour. */
    public static final String HOURLY = "1h";
    /** Every day, at 00:00 or {@code at}. */
    public static final String DAILY = "1d";
    /** Every week, on Monday or {@code on}. */
    public static final String WEEKLY = "1w";
    /** Every other week, on Monday or {@code on}. */
    public static final String FORTNIGHTLY = "2w";
    /** Every month, on the 1st or {@code on}. */
    public static final String MONTHLY = "1mo";
    /** In January, April, July and October, on the 1st or {@code on}. */
    public static final String QUARTERLY = "3mo";
    /** In January and July, on the 1st or {@code on}. */
    public static final String TWICE_A_YEAR = "6mo";
    /** Every year, on 1 January or {@code on}. */
    public static final String YEARLY = "1y";

    private Repeat() {
    }
}
