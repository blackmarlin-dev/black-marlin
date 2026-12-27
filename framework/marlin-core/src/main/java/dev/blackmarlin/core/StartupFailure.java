package dev.blackmarlin.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

/**
 * What an app started from {@code main} prints when it can't start. Marlin's own startup errors,
 * such as a setting that can't be read, a database that doesn't answer or a failed migration,
 * already say what failed and name the fix, so they're logged as {@code Couldn't start: <message>},
 * without Java's stack trace. Anything else, such as a {@link NullPointerException} in
 * the app's code, is a bug, and keeps its stack trace. Either way the app exits with 1, so threads
 * started before the failure don't keep it running.
 *
 * <p>{@code MARLIN_STARTUP_TRACE=true}, or {@code --marlin.startup.trace=true}, logs the stack
 * trace for Marlin's errors too.
 */
final class StartupFailure {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin");

    /** Where a failed start ends; tests replace it. */
    static IntConsumer exit = System::exit;

    /** Exceptions that mean the code is wrong, whatever threw them. */
    private static final Set<Class<? extends Throwable>> BUGS = Set.of(NullPointerException.class,
        ClassCastException.class, IndexOutOfBoundsException.class, ArithmeticException.class,
        ArrayStoreException.class, NegativeArraySizeException.class, java.util.ConcurrentModificationException.class,
        java.util.NoSuchElementException.class);

    private StartupFailure() {
    }

    /**
     * Handles an exception that leaves {@code main}, unless the thread isn't {@code main} (tests,
     * apps started elsewhere) or the app set its own handler.
     */
    static void install(String[] args) {
        Thread thread = Thread.currentThread();
        if (!thread.getName().equals("main") || thread.getUncaughtExceptionHandler() != thread.getThreadGroup()) {
            return;
        }
        boolean trace = traceRequested(args);
        thread.setUncaughtExceptionHandler((t, e) -> {
            report(e, trace);
            exit.accept(1);
        });
    }

    static boolean traceRequested(String[] args) {
        for (String arg : args) {
            if (arg.equalsIgnoreCase("--marlin.startup.trace=true")) {
                return true;
            }
        }
        return "true".equalsIgnoreCase(System.getenv("MARLIN_STARTUP_TRACE"));
    }

    static void report(Throwable e, boolean trace) {
        if (!explained(e)) {
            LOG.log(System.Logger.Level.ERROR, "Couldn't start: " + e, e);
        } else if (trace) {
            LOG.log(System.Logger.Level.ERROR, "Couldn't start: " + e.getMessage(), e);
        } else {
            // Marlin's messages already say what failed and the fix; the causes are in the trace.
            LOG.log(System.Logger.Level.ERROR, "Couldn't start: " + e.getMessage()
                + " (MARLIN_STARTUP_TRACE=true shows the stack trace.)");
        }
    }

    /**
     * Whether Marlin threw {@code e} on purpose, with a message that names the fix: its type is
     * Marlin's, or Marlin's code threw it, and nothing in its causes is a bug or an {@link Error}.
     */
    static boolean explained(Throwable e) {
        if (e.getMessage() == null || e.getMessage().isBlank()) {
            return false;
        }
        boolean marlins = e.getClass().getName().startsWith("dev.blackmarlin.")
            || e.getStackTrace().length > 0 && e.getStackTrace()[0].getClassName().startsWith("dev.blackmarlin.");
        if (!marlins) {
            return false;
        }
        List<Throwable> seen = new ArrayList<>();
        for (Throwable link = e; link != null && !seen.contains(link); link = link.getCause()) {
            seen.add(link);
            if (link instanceof Error || BUGS.contains(link.getClass())) {
                return false;
            }
        }
        return true;
    }
}
