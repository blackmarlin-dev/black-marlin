package dev.blackmarlin.core.http;

import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Warns, in the dev and test profiles, when a route returning a {@link Response} answers a status
 * its {@code @Status} doesn't list (ADR 0075). Each route and status is warned about once.
 */
final class ResponseStatuses {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.http");
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private ResponseStatuses() {
    }

    /** Logs the warning when it's due, and says whether it did. */
    static boolean check(Context ctx, int status, String route, int... listed) {
        if (IntStream.of(listed).anyMatch(code -> code == status)) {
            return false;
        }
        if (!ctx.config().hasProfile("dev") && !ctx.config().hasProfile("test")) {
            return false;
        }
        if (!WARNED.add(route + " " + status)) {
            return false;
        }
        LOG.log(System.Logger.Level.WARNING, message(ctx, status, route, listed));
        return true;
    }

    static String message(Context ctx, int status, String route, int... listed) {
        int[] all = IntStream.concat(IntStream.of(listed), IntStream.of(status)).toArray();
        String fix = "@Status(" + (all.length == 1 ? String.valueOf(all[0])
            : Arrays.stream(all).mapToObj(String::valueOf).collect(Collectors.joining(", ", "{", "}"))) + ")";
        return ctx.method() + " " + ctx.path() + " answered " + status + ", which " + route + "'s @Status doesn't list"
            + (listed.length == 0 ? "" : " (it lists " + Arrays.stream(listed).mapToObj(String::valueOf)
                .collect(Collectors.joining(", ")) + ")")
            + ", so OpenAPI and the TypeScript client don't know about it. Add " + fix + " to " + route + ".";
    }
}
