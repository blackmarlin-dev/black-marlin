package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.config.Config;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InterceptorTest {

    private final List<String> calls = new ArrayList<>();

    private Interceptor named(String name) {
        return invocation -> {
            calls.add(name + " before");
            Object result = invocation.proceed();
            calls.add(name + " after");
            return result;
        };
    }

    private static Config config() {
        return Config.load(Path.of("build/no-config-here"), new String[0], Map.of(), InterceptorTest.class.getClassLoader());
    }

    private static FakeExchange send(HttpPipeline pipeline, String method, String path) {
        FakeExchange exchange = new FakeExchange(method, path, Map.of(), "");
        pipeline.dispatch(exchange);
        return exchange;
    }

    private static HttpPipeline pipeline(List<Interceptor> global, Route... routes) {
        Router router = new Router();
        for (Route route : routes) {
            router.add(route);
        }
        return new HttpPipeline(router, List.of(), global, null, config(), false);
    }

    private static Route route(String path, List<Middleware> guards, List<Interceptor> interceptors, Handler handler) {
        return new Route(HttpMethod.GET, path, guards, interceptors, handler, "test#" + path, false);
    }

    @Test
    void interceptorsRunAfterGuardsGlobalFirstAndWrapTheHandler() {
        Middleware guard = (ctx, next) -> {
            calls.add("guard");
            next.run();
        };
        HttpPipeline pipeline = pipeline(List.of(named("global")),
            route("/x", List.of(guard), List.of(named("route")), ctx -> {
                calls.add("handler");
                ctx.json(Map.of("ok", true));
            }));

        FakeExchange response = send(pipeline, "GET", "/x");

        assertEquals(200, response.status);
        assertEquals(List.of("guard", "global before", "route before", "handler", "route after", "global after"), calls);
    }

    @Test
    void anInterceptorSeesAndCanReplaceTheResult() {
        Interceptor envelope = invocation -> Map.of("data", invocation.proceed());
        HttpPipeline pipeline = pipeline(List.of(),
            route("/x", List.of(), List.of(envelope), ctx -> ctx.status(201).json(List.of(1, 2))));

        FakeExchange response = send(pipeline, "GET", "/x");

        assertEquals(201, response.status, "the handler's status is kept");
        assertEquals("{\"data\":[1,2]}", response.bodyText());
    }

    @Test
    void returningTheResultUnchangedLeavesTheResponseAlone() {
        Interceptor passThrough = Invocation::proceed;
        HttpPipeline pipeline = pipeline(List.of(),
            route("/x", List.of(), List.of(passThrough), ctx -> ctx.text("plain")));

        FakeExchange response = send(pipeline, "GET", "/x");

        assertEquals("plain", response.bodyText());
        assertEquals("text/plain; charset=utf-8", response.headers.get("Content-Type"));
    }

    @Test
    void anInterceptorCanAnswerWithoutRunningTheHandler() {
        Interceptor cache = invocation -> Map.of("cached", true);
        HttpPipeline pipeline = pipeline(List.of(), route("/x", List.of(), List.of(cache), ctx -> {
            throw new AssertionError("the handler must not run");
        }));

        assertEquals("{\"cached\":true}", send(pipeline, "GET", "/x").bodyText());
    }

    @Test
    void anInterceptorCanTranslateErrors() {
        Interceptor translate = invocation -> {
            try {
                return invocation.proceed();
            } catch (IllegalStateException e) {
                throw new HttpStatusException(409, "Conflict: " + e.getMessage());
            }
        };
        HttpPipeline pipeline = pipeline(List.of(), route("/x", List.of(), List.of(translate), ctx -> {
            throw new IllegalStateException("already shipped");
        }));

        FakeExchange response = send(pipeline, "GET", "/x");

        assertEquals(409, response.status);
        assertEquals(true, response.bodyText().contains("Conflict: already shipped"), response.bodyText());
    }

    @Test
    void frameworkRoutesSkipGlobalInterceptors() {
        Router router = new Router();
        router.add(new Route(HttpMethod.GET, "/health", List.of(), ctx -> ctx.json(Map.of("status", "UP")), "core", true));
        HttpPipeline pipeline = new HttpPipeline(router, List.of(), List.of(invocation -> Map.of("data", invocation.proceed())),
            null, config(), false);

        assertEquals("{\"status\":\"UP\"}", send(pipeline, "GET", "/health").bodyText());
    }

    @Test
    void theInvocationNamesTheHandler() {
        List<String> seen = new ArrayList<>();
        Interceptor spy = invocation -> {
            seen.add(invocation.handler() + " " + invocation.route().path() + " " + invocation.context().path());
            return invocation.proceed();
        };
        HttpPipeline pipeline = pipeline(List.of(), new Route(HttpMethod.GET, "/orders/{id}", List.of(), List.of(spy),
            ctx -> ctx.noContent(), "shop.OrdersController#get", false));

        assertEquals(204, send(pipeline, "GET", "/orders/7").status);
        assertEquals(List.of("shop.OrdersController#get /orders/{id} /orders/7"), seen);
    }
}
