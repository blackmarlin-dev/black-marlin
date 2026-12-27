package dev.blackmarlin.template;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** jte templates compiled from a folder, as in the dev profile. */
class JteTemplatesTest {

    @TempDir
    Path dir;

    Templates templates;

    private void write(String name, String content) throws IOException {
        Path file = dir.resolve("src").resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    @BeforeEach
    void setUp() throws IOException {
        write("layout.jte", """
            @param String title
            @param gg.jte.Content content
            <html><head><title>${title}</title></head><body>${content}</body></html>
            """);
        write("orders/show.jte", """
            @import dev.blackmarlin.template.Order
            @param Order order
            @param String note = "none"
            @template.layout(title = "Order " + order.number(), content = @`
            <h1>${order.number()}</h1><p>${note}</p>
            <ul>@for(String item : order.items())<li>${item}</li>@endfor</ul>
            @if(order.total() > 100)<b>big</b>@endif
            `)
            """);
        templates = Templates.fromConfig(config("--marlin.template.reload=true"));
    }

    private Config config(String... args) {
        String[] all = java.util.stream.Stream.concat(java.util.stream.Stream.of(
                "--marlin.template.source-dir=" + dir.resolve("src"), "--marlin.template.class-dir=" + dir.resolve("classes")),
            java.util.Arrays.stream(args)).toArray(String[]::new);
        return Config.load(Path.of("build/no-config"), all, Map.of(), getClass().getClassLoader());
    }

    @Test
    void rendersTypedParametersInALayout() {
        String html = templates.render("orders/show", Map.of("order", new Order("A-1", 250, List.of("tea", "cake"))));
        assertEquals("jte", templates.engine());
        assertTrue(html.startsWith("<html><head><title>Order A-1</title></head><body>"), html);
        assertTrue(html.contains("<h1>A-1</h1><p>none</p>"), html);
        assertTrue(html.contains("<li>tea</li><li>cake</li>"), html);
        assertTrue(html.contains("<b>big</b>"), html);
    }

    @Test
    void escapesValuesAndIgnoresValuesTheTemplateDoesntDeclare() {
        String html = templates.render("orders/show", Map.of("order", new Order("<script>alert(1)</script>", 1, List.of()),
            "note", "Tom & \"Jerry\"", "csrfToken", "unused"));
        assertTrue(html.contains("<h1>&lt;script&gt;alert(1)&lt;/script&gt;</h1>"), html);
        assertTrue(html.contains("<p>Tom &amp; \"Jerry\"</p>"), html);
        assertFalse(html.contains("<b>big</b>"));
    }

    @Test
    void escapesAttributesForTheirContext() throws IOException {
        write("link.jte", "@param String title\n<a title=\"${title}\" href=\"/x\">x</a>");
        assertEquals("<a title=\"&#34;>&lt;script>\" href=\"/x\">x</a>",
            templates.render("link", Map.of("title", "\"><script>")).strip());
    }

    @Test
    void editsShowOnTheNextRender() throws IOException {
        write("hello.jte", "@param String name\nHello ${name}");
        assertEquals("Hello Ada", templates.render("hello", Map.of("name", "Ada")).strip());
        write("hello.jte", "@param String name\nHi ${name}!");
        Files.setLastModifiedTime(dir.resolve("src/hello.jte"), java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertEquals("Hi Ada!", templates.render("hello", Map.of("name", "Ada")).strip());
    }

    @Test
    void aMissingTemplateSaysWhereToCreateIt() {
        TemplateException e = assertThrows(TemplateException.class, () -> templates.render("orders/missing", Map.of()));
        assertTrue(e.getMessage().startsWith("No template 'orders/missing': create " + dir.resolve("src") + "/orders/missing.jte"),
            e.getMessage());
        assertTrue(templates.exists("orders/show"));
        assertFalse(templates.exists("orders/missing"));
    }

    @Test
    void aBrokenTemplateNamesTheTemplate() throws IOException {
        write("broken.jte", "@param String name\n${name.noSuchMethod()}");
        TemplateException e = assertThrows(TemplateException.class, () -> templates.render("broken", Map.of("name", "x")));
        assertTrue(e.getMessage().startsWith("Cannot render 'broken': "), e.getMessage());
    }

    @Test
    void aModelValueTheTemplateCantTakeIsNamed() throws IOException {
        write("stats.jte", """
            @param long bookmarks
            <p>${bookmarks} saved</p>
            """);
        assertEquals("1 saved", templates.render("stats", Map.of("bookmarks", 1L)).strip().replaceAll("<[^>]+>", ""));
        var wrongType = assertThrows(TemplateException.class, () -> templates.render("stats", Map.of("bookmarks", "1")));
        assertEquals("Cannot render 'stats': bookmarks is a String, but stats.jte declares @param long bookmarks. Pass a long,"
            + " or change the @param.", wrongType.getMessage());
        var missing = assertThrows(TemplateException.class, () -> templates.render("stats", Map.of("count", 1L)));
        assertEquals("Cannot render 'stats': the model has no bookmarks, and stats.jte declares @param long bookmarks. Add"
            + " .with(\"bookmarks\", ...) to the View.", missing.getMessage());
    }

    @Test
    void aParamTheModelLeavesOutIsReportedOnceWithReload() throws IOException {
        write("profile.jte", """
            @param String name
            @param String bio = ""
            @param java.util.Map<String, Integer> counts
            <h1>${name}</h1><p>${bio}</p>
            """);
        JteTemplates jte = (JteTemplates) templates;
        assertEquals("<h1></h1><p></p>", jte.render("profile", Map.of()).strip());
        assertEquals(List.of(), jte.missing("profile.jte", Map.of()), "each is reported once");
        assertEquals(List.of(), jte.missing("orders/show.jte", Map.of("order", "x")), "note has a default");

        write("card.jte", """
            @param String title
            @param java.util.Map<String, Integer> counts
            <h2>${title}</h2>
            """);
        assertEquals(List.of("card.jte declares @param String title, but the model has no title, so it renders as"
            + " nothing. Add .with(\"title\", ...) to the View, or give it a default: @param String title = \"\".",
            "card.jte declares @param java.util.Map<String, Integer> counts, but the model has no counts, so it renders as"
            + " nothing. Add .with(\"counts\", ...) to the View, or give it a default: @param java.util.Map<String, Integer>"
            + " counts = null."), jte.missing("card.jte", Map.of()));
        var withNull = new java.util.HashMap<String, Object>();
        withNull.put("title", null);
        write("card2.jte", "@param String title\n<h2>${title}</h2>\n");
        assertEquals(List.of(), jte.missing("card2.jte", withNull), "a null that was given is the View's choice");
    }

    @Test
    void namesArePathsUnderTheFolder() {
        assertThrows(IllegalArgumentException.class, () -> templates.render("../etc/passwd", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> templates.render("/abs", Map.of()));
    }

    @Test
    void reloadNeedsTheSourceFolderWhenTurnedOnExplicitly() {
        Config missing = Config.load(Path.of("build/no-config"), new String[] {"--marlin.template.reload=true",
            "--marlin.template.source-dir=" + dir.resolve("nope")}, Map.of(), getClass().getClassLoader());
        ConfigException e = assertThrows(ConfigException.class, () -> Templates.fromConfig(missing));
        assertTrue(e.getMessage().contains("doesn't exist. Run the app from the project folder"), e.getMessage());
    }

    @Test
    void anUnknownEngineNamesTheChoices() {
        ConfigException e = assertThrows(ConfigException.class, () -> Templates.fromConfig(config("--marlin.template.engine=thymeleaf")));
        assertEquals("Config key 'marlin.template.engine' is 'thymeleaf'. Use jte or handlebars.", e.getMessage());
    }
}
