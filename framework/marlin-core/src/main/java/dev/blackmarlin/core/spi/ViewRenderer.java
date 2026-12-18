package dev.blackmarlin.core.spi;

import java.util.Map;

/**
 * Renders the {@link dev.blackmarlin.core.http.View}s routes return. Provide one to use
 * templates: marlin-template's {@code Templates} is one. The app finds it among its providers.
 */
@FunctionalInterface
public interface ViewRenderer {

    /**
     * Renders a template to HTML.
     *
     * @param template the template's path without its extension, such as {@code orders/list}
     * @param model    the values it reads, by name
     * @return the HTML
     */
    String render(String template, Map<String, ?> model);
}
