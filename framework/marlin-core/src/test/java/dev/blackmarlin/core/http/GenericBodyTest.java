package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

class GenericBodyTest {

    record Line(String sku, int quantity) {}

    private static final Map<String, String> JSON = Map.of("Content-Type", "application/json");

    private static FakeExchange post(Map<String, String> headers, String body) {
        Router router = new Router();
        router.add(new Route(HttpMethod.POST, "/lines", List.of(), ctx -> {
            List<Line> lines = ctx.body(new TypeReference<List<Line>>() {});
            ctx.text(lines.size() + " lines, " + lines.stream().mapToInt(Line::quantity).sum() + " items, first "
                + lines.getFirst().sku());
        }, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), new String[0], Map.of(),
            GenericBodyTest.class.getClassLoader());
        FakeExchange exchange = new FakeExchange("POST", "/lines", headers, body);
        new HttpPipeline(router, List.of(), null, config, false).dispatch(exchange);
        return exchange;
    }

    @Test
    void aListBodyKeepsItsItemType() {
        FakeExchange exchange = post(JSON, "[{\"sku\":\"A1\",\"quantity\":2},{\"sku\":\"B2\",\"quantity\":3}]");
        assertEquals(200, exchange.status, exchange.bodyText());
        assertEquals("2 lines, 5 items, first A1", exchange.bodyText());
    }

    @Test
    void aGenericBodyIsCheckedLikeAnyOther() {
        FakeExchange plain = post(Map.of("Content-Type", "text/plain"), "[]");
        assertEquals(415, plain.status, plain.bodyText());
        FakeExchange blank = post(JSON, " ");
        assertEquals(400, blank.status, blank.bodyText());
        assertTrue(blank.bodyText().contains("A JSON request body is required"), blank.bodyText());
        FakeExchange wrong = post(JSON, "{\"sku\":\"A1\"}");
        assertEquals(400, wrong.status, wrong.bodyText());
        assertTrue(wrong.bodyText().contains("Invalid request body"), wrong.bodyText());
    }
}
