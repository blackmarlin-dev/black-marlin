package dev.blackmarlin.core.http;

import dev.blackmarlin.core.spi.ViewGlobals;
import dev.blackmarlin.core.spi.ViewRenderer;
import java.util.List;

/** The app's template engine, or {@code null}, and the globals every view gets. */
record Views(ViewRenderer renderer, List<ViewGlobals> globals) {

    static final Views NONE = new Views(null, List.of());
}
