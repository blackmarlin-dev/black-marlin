package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CookiesTest {

    private static HttpPipeline pipeline(Handler handler) {
        Router router = new Router();
        router.add(new Route(HttpMethod.POST, "/x", List.of(), handler, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), new String[0], Map.of(), CookiesTest.class.getClassLoader());
        return new HttpPipeline(router, List.of(), null, config, false);
    }

    private static FakeExchange post(HttpPipeline pipeline, Map<String, String> headers, String body) {
        FakeExchange exchange = new FakeExchange("POST", "/x", headers, body);
        pipeline.dispatch(exchange);
        return exchange;
    }

    @Test
    void readsRequestCookies() {
        HttpPipeline pipeline = pipeline(ctx -> ctx.text(ctx.cookie("sid").orElse("-") + " " + ctx.cookie("theme").orElse("-")
            + " " + ctx.cookie("missing").orElse("-")));
        assertEquals("abc dark -", post(pipeline, Map.of("Cookie", "theme=\"dark\"; sid=abc"), "").bodyText());
        assertEquals("- - -", post(pipeline, Map.of(), "").bodyText());
    }

    @Test
    void setsSeveralCookiesWithSafeDefaults() {
        HttpPipeline pipeline = pipeline(ctx -> {
            ctx.cookie(Cookie.of("session", "s1"));
            ctx.cookie(Cookie.of("theme", "dark").httpOnly(false).maxAge(Duration.ofDays(1)));
            ctx.cookie(Cookie.of("session", "s2"));          // replaces the first
            ctx.cookie(Cookie.expired("old"));
            ctx.noContent();
        });
        List<String> cookies = post(pipeline, Map.of(), "").allHeaders.get("Set-Cookie");
        assertEquals(List.of(
            "theme=dark; Path=/; Max-Age=86400; Secure; SameSite=Lax",
            "session=s2; Path=/; Secure; HttpOnly; SameSite=Lax",
            "old=; Path=/; Max-Age=0; Secure; HttpOnly; SameSite=Lax"), cookies);
    }

    @Test
    void refusesCookiesBrowsersWouldDrop() {
        assertThrows(IllegalArgumentException.class, () -> Cookie.of("a b", "x"));
        IllegalArgumentException value = assertThrows(IllegalArgumentException.class, () -> Cookie.of("a", "x;y"));
        assertTrue(value.getMessage().contains("Base64"), value.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Cookie.of("a", "x").secure(false).sameSite(Cookie.SameSite.NONE));
        assertThrows(IllegalArgumentException.class, () -> Cookie.of("__Host-a", "x").domain("example.com"));
        assertThrows(IllegalArgumentException.class, () -> Cookie.of("__Host-a", "x").secure(false));
        assertTrue(!Cookie.of("sid", "secret").toString().contains("secret"));
    }

    @Test
    void setCookieGoesThroughCookie() {
        HttpPipeline pipeline = pipeline(ctx -> ctx.header("Set-Cookie", "a=b"));
        FakeExchange response = post(pipeline, Map.of(), "");
        assertEquals(500, response.status);
    }

    record Order(String item) {
    }

    @Test
    void jsonBodiesNeedAJsonContentType() {
        HttpPipeline pipeline = pipeline(ctx -> ctx.json(ctx.body(Order.class)));
        assertEquals(200, post(pipeline, Map.of("Content-Type", "application/json; charset=utf-8"), "{\"item\":\"a\"}").status);
        assertEquals(200, post(pipeline, Map.of("Content-Type", "application/merge-patch+json"), "{\"item\":\"a\"}").status);
        assertEquals(200, post(pipeline, Map.of(), "{\"item\":\"a\"}").status);
        FakeExchange form = post(pipeline, Map.of("Content-Type", "text/plain"), "{\"item\":\"a\"}");
        assertEquals(415, form.status);
        assertTrue(form.bodyText().contains("Content-Type: application/json, not text/plain"), form.bodyText());
    }
}
