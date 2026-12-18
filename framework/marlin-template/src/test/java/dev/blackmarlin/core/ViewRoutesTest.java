package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.View;
import dev.blackmarlin.core.spi.ViewGlobals;
import dev.blackmarlin.template.Templates;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A provided Templates renders the views routes answer with, with the provided globals. */
class ViewRoutesTest {

    @TempDir
    Path dir;

    @Test
    void routesAnswerWithRenderedPages() throws Exception {
        Files.writeString(dir.resolve("greeting.jte"), "@param String name\n@param String csrfToken\n<p>Hello ${name}</p><i>${csrfToken}</i>");
        Config config = Config.load(Path.of("build/no-config"), new String[] {"--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.template.reload=true", "--marlin.template.source-dir=" + dir, "--marlin.template.class-dir=" + dir.resolve("classes")},
            Map.of(), getClass().getClassLoader());
        MarlinApp app = new MarlinApp(config);
        app.container().register(Templates.class, Templates.fromConfig(config));
        app.container().register(ViewGlobals.class, ctx -> Map.of("csrfToken", "t0k"));
        app.route(HttpMethod.GET, "/hello/{name}", List.of(), ctx -> ctx.render(View.of("greeting").with("name", ctx.pathParam("name"))),
            "test");
        RunningApp running = app.listen();
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> page = http.send(HttpRequest.newBuilder(URI.create(running.url() + "/hello/%3Cb%3EAda")).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, page.statusCode());
            assertEquals("text/html; charset=utf-8", page.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("<p>Hello &lt;b&gt;Ada</p><i>t0k</i>", page.body().strip());
        } finally {
            running.stop();
        }
    }
}
