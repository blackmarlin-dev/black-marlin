package dev.blackmarlin.core.spi;

import dev.blackmarlin.core.http.Context;
import java.util.Map;

/**
 * Values every rendered {@link dev.blackmarlin.core.http.View} gets besides its own model, such
 * as the CSRF token of the request's session. The app finds these among its providers; a view's
 * own values win over them.
 */
@FunctionalInterface
public interface ViewGlobals {

    /**
     * The values for a view rendered in {@code ctx}'s request.
     *
     * @param ctx the request
     * @return values by name; empty when there are none
     */
    Map<String, ?> globals(Context ctx);
}
