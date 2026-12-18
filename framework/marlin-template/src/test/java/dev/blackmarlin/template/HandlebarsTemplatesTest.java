package dev.blackmarlin.template;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.jknack.handlebars.Helper;
import dev.blackmarlin.core.config.Config;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Handlebars templates from the classpath, and from a folder as in the dev profile. */
class HandlebarsTemplatesTest {

    @TempDir
    Path dir;

    static Config config(String... args) {
        String[] all = java.util.stream.Stream.concat(java.util.stream.Stream.of("--marlin.template.engine=handlebars"),
            java.util.Arrays.stream(args)).toArray(String[]::new);
        return Config.load(Path.of("build/no-config"), all, Map.of(), HandlebarsTemplatesTest.class.getClassLoader());
    }

    private final Templates classpath = Templates.fromConfig(config());

    @Test
    void readsRecordsMapsAndPartialsFromTheClasspath() {
        String html = classpath.render("orders/show", Map.of("order", new Order("A-1", 250, List.of("tea", "cake")),
            "user", Map.of("name", "Ada")));
        assertEquals("handlebars", classpath.engine());
        assertEquals("<header>Hi Ada</header>\n<h1>A-1</h1>\n<ul><li>tea</li><li>cake</li></ul>\n<b>big</b>\n", html);
    }

    @Test
    void escapesUnlessToldNotTo() {
        String html = classpath.render("orders/show", Map.of("order", new Order("<i>x</i>", 1, List.of()),
            "user", Map.of("name", "Tom & \"Jerry\"")));
        assertTrue(html.contains("<h1>&lt;i&gt;x&lt;/i&gt;</h1>"), html);
        assertTrue(html.contains("Hi Tom &amp; &quot;Jerry&quot;"), html);
        assertFalse(html.contains("<b>big</b>"));
    }

    @Test
    void aMissingTemplateSaysWhereToCreateIt() {
        TemplateException e = assertThrows(TemplateException.class, () -> classpath.render("nope/missing", Map.of()));
        assertEquals("No template 'nope/missing': create src/main/resources/templates/nope/missing.hbs, or fix the name.",
            e.getMessage());
        assertTrue(classpath.exists("orders/show"));
        assertFalse(classpath.exists("nope/missing"));
    }

    @Test
    void reloadReadsTheSourceFolderOnEachRender() throws IOException {
        Files.writeString(dir.resolve("hello.hbs"), "Hello {{name}}");
        Templates reloading = Templates.fromConfig(config("--marlin.template.reload=true", "--marlin.template.source-dir=" + dir));
        assertEquals("Hello Ada", reloading.render("hello", Map.of("name", "Ada")));
        Files.writeString(dir.resolve("hello.hbs"), "Hi {{name}}!");
        assertEquals("Hi Ada!", reloading.render("hello", Map.of("name", "Ada")));
    }

    @Test
    void theSamplesMarlinAddWritesRenderInTheirLayout() throws IOException {
        Path samples = Path.of("../../cli/templates/template");
        for (String file : new String[] {"layout.hbs", "welcome.hbs"}) {
            Files.copy(samples.resolve(file), dir.resolve(file));
        }
        Templates reloading = Templates.fromConfig(config("--marlin.template.reload=true", "--marlin.template.source-dir=" + dir));
        String html = reloading.render("welcome", Map.of("name", "<Ada>"));
        assertTrue(html.contains("<title>Welcome</title>"), html);
        assertTrue(html.contains("<h1>Hello, &lt;Ada&gt;!</h1>"), html);
        assertTrue(html.indexOf("<main>") < html.indexOf("<h1>"), html);
    }

    @Test
    void appsAddTheirOwnHelpers() throws IOException {
        Files.writeString(dir.resolve("price.hbs"), "{{money total}}");
        Templates custom = HandlebarsTemplates.fromConfig(config("--marlin.template.reload=true", "--marlin.template.source-dir=" + dir),
            h -> h.registerHelper("money", (Helper<Integer>) (cents, options) -> String.format("$%d.%02d", cents / 100, cents % 100)));
        assertEquals("$12.50", custom.render("price", Map.of("total", 1250)));
    }
}
