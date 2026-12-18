package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.ViewGlobals;
import dev.blackmarlin.core.spi.ViewRenderer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** Routes answer with views rendered by the app's template engine, with its globals. */
class ViewTest {

    /** Renders the template name and the sorted model, so tests see exactly what it got. */
    static final ViewRenderer ECHO = (template, model) -> "<p>" + template + " " + new TreeMap<>(model) + "</p>";

    private static FakeExchange get(Handler handler, ViewRenderer renderer, List<ViewGlobals> globals) {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/page", List.of(), handler, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), new String[0], Map.of(), ViewTest.class.getClassLoader());
        HttpPipeline pipeline = new HttpPipeline(router, List.of(), null, config, true).views(renderer, globals);
        FakeExchange exchange = new FakeExchange("GET", "/page", Map.of(), "");
        pipeline.dispatch(exchange);
        return exchange;
    }

    private static String body(FakeExchange exchange) {
        return new String(exchange.responseBody, StandardCharsets.UTF_8);
    }

    @Test
    void rendersTheTemplateWithItsModelAsHtml() {
        FakeExchange page = get(ctx -> ctx.render(View.of("orders/list", Map.of("count", 2)).with("title", "Orders")), ECHO, List.of());

        assertEquals(200, page.status);
        assertEquals("text/html; charset=utf-8", page.headers.get("Content-Type"));
        assertEquals("<p>orders/list {count=2, title=Orders}</p>", body(page));
    }

    @Test
    void globalsAreAddedAndTheViewsOwnValuesWin() {
        ViewGlobals session = ctx -> Map.of("csrfToken", "t0k", "title", "Default");
        FakeExchange page = get(ctx -> ctx.render(View.of("home").with("title", "Home")), ECHO, List.of(session));
        assertEquals("<p>home {csrfToken=t0k, title=Home}</p>", body(page));
    }

    @Test
    void aViewCanSetTheStatus() {
        FakeExchange page = get(ctx -> ctx.render(View.of("signup").status(422)), ECHO, List.of());
        assertEquals(422, page.status);
    }

    @Test
    void withoutATemplateEngineTheErrorSaysHowToAddOne() {
        FakeExchange page = get(ctx -> ctx.render(View.of("home")), null, List.of());
        assertEquals(500, page.status);
        assertTrue(body(page).contains("the app has no template engine. Run `marlin add template`"), body(page));
    }

    @Test
    void templateNamesArePathsUnderTheTemplatesFolder() {
        for (String name : List.of("", "/etc/passwd", "../secrets", "a/../../b")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> View.of(name), name);
            assertTrue(e.getMessage().contains("such as orders/list"), e.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> View.of("x").status(42));
    }
}
