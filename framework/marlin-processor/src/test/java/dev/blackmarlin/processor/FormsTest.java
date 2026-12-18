package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.Marlin;
import dev.blackmarlin.core.RunningApp;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** @Form records: the reader generated for them, uploads end to end, and the mistakes they catch. */
class FormsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.core.http.Upload;
        import dev.blackmarlin.validation.*;
        import java.util.List;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A controller with one route taking {@code parameter}, plus the given records. */
    private static Compilation route(String parameter, String... records) {
        String[] all = new String[records.length + 4];
        System.arraycopy(records, 0, all, 0, records.length);
        all[records.length] = "Posts";
        all[records.length + 1] = """
            @Controller("/posts")
            @Public
            public class Posts {
                @Post public String create(%s) { return "ok"; }
            }
            """.formatted(parameter);
        all[records.length + 2] = "AppModule";
        all[records.length + 3] = "@Module(controllers = Posts.class) public final class AppModule {}";
        return compile(all);
    }

    private static final String NEW_POST = """
        public record NewPost(
            @NotBlank @Size(max = 80) String title,
            int priority,
            boolean pinned,
            List<String> tags,
            Kind kind,
            @NotNull @MaxSize("5MB") @ContentType({"image/png", "image/jpeg"}) Upload cover,
            @Size(max = 3) @MaxSize("1MB") List<Upload> attachments) {
            public enum Kind { NEWS, NOTE }
        }
        """;

    @Nested
    class Generated {

        private final Compilation compilation = route("@Form NewPost post", "NewPost", NEW_POST);

        @Test
        void theReaderBuildsTheRecordFromTheFormAndDeclaresItsFiles() {
            compilation.assertSucceeded();
            String reader = compilation.generatedSource("shop.NewPost_Form");
            assertTrue(reader.contains("""
                    public static final FormSpec SPEC = FormSpec.of()
                        .file("cover", 5242880L)
                        .files("attachments", 1048576L, 3);
                """), reader);
            assertTrue(reader.contains("""
                        return new shop.NewPost(
                            form.field("title", java.lang.String.class),
                            form.field("priority", int.class),
                            form.field("pinned", boolean.class),
                            form.fields("tags", java.lang.String.class),
                            form.field("kind", shop.NewPost.Kind.class),
                            form.file("cover"),
                            form.files("attachments"));
                """), reader);
        }

        @Test
        void theRouteReadsAndValidatesTheForm() {
            String wiring = compilation.generatedSource("shop.AppModule_Wiring");
            assertTrue(wiring.contains("shop.NewPost_Validator.checked(shop.NewPost_Form.read(ctx))"), wiring);
            String validator = compilation.generatedSource("shop.NewPost_Validator");
            assertTrue(validator.contains("Check.maxSize(out, Violations.at(path, \"cover\"), value.cover(), 5242880L, \"5MB\", \"\");"), validator);
            assertTrue(validator.contains("Check.contentType(out, Violations.at(path, \"cover\"), value.cover(), new String[] {\"image/png\", \"image/jpeg\"}, \"\");"),
                validator);
        }

        @Test
        void metadataTellsOpenApiTheFormIsMultipart() {
            String metadata = compilation.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"body\":\"shop.NewPost\",\"bodyMedia\":\"multipart/form-data\""), metadata);
        }

        @Test
        void aFormWithoutFilesIsUrlEncoded() {
            Compilation plain = route("@Form SignIn form", "SignIn", "public record SignIn(@NotBlank String email, boolean remember) {}");
            plain.assertSucceeded();
            String metadata = plain.resource("META-INF/marlin/marlin-metadata.json");
            assertTrue(metadata.contains("\"bodyMedia\":\"application/x-www-form-urlencoded\""), metadata);
        }
    }

    @Nested
    class EndToEnd {

        private static final String BOUNDARY = "marlinFormBoundary42";
        private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13};

        private static byte[] body(String title, String filename, byte[] content) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            String head = "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\n" + title + "\r\n"
                + "--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"cover\"; filename=\"" + filename
                + "\"\r\nContent-Type: image/png\r\n\r\n";
            out.writeBytes(head.getBytes(StandardCharsets.UTF_8));
            out.writeBytes(content);
            out.writeBytes(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        }

        @Test
        void uploadsAreReadCheckedAndRefused() throws Exception {
            Compilation compilation = compile(
                "Cover", "public record Cover(@NotBlank String title, @NotNull @MaxSize(\"1KB\") @ContentType(\"image/*\") Upload cover) {}",
                "Covers", """
                    @Controller("/covers")
                    @Public
                    public class Covers {
                        @Post @Status(201) public String upload(@Form Cover form) {
                            return form.title() + ":" + form.cover().filename() + ":" + form.cover().contentType() + ":" + form.cover().size();
                        }
                    }
                    """,
                "AppModule", "@Module(controllers = Covers.class) public final class AppModule {}");
            Class<?> module = compilation.load("shop.AppModule");
            RunningApp app = Marlin.create(module, "--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
                "--marlin.server.engine=jdk").listen();
            try {
                HttpClient http = HttpClient.newHttpClient();
                java.util.function.Function<byte[], HttpResponse<String>> post = bytes -> {
                    try {
                        return http.send(HttpRequest.newBuilder(URI.create(app.url() + "/covers"))
                            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString());
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                };

                HttpResponse<String> ok = post.apply(body("Spring", "cover.png", PNG));
                assertEquals(201, ok.statusCode(), ok.body());
                assertEquals("\"Spring:cover.png:image/png:" + PNG.length + "\"", ok.body());

                HttpResponse<String> html = post.apply(body("Spring", "cover.png", "<html><script>x</script>".getBytes(StandardCharsets.UTF_8)));
                assertEquals(400, html.statusCode(), html.body());
                assertTrue(html.body().contains("must be image/*, but 'cover.png' is text/html"), html.body());

                HttpResponse<String> blank = post.apply(body("", "cover.png", PNG));
                assertEquals(400, blank.statusCode(), blank.body());
                assertTrue(blank.body().contains("title"), blank.body());

                HttpResponse<String> big = post.apply(body("Spring", "cover.png", new byte[2048]));
                assertEquals(413, big.statusCode(), big.body());
                assertTrue(big.body().contains("larger than 1KB. Send a smaller file, or raise its @MaxSize."), big.body());

                HttpResponse<String> json = http.send(HttpRequest.newBuilder(URI.create(app.url() + "/covers"))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(415, json.statusCode(), json.body());
            } finally {
                app.stop();
            }
        }
    }

    @Nested
    class Mistakes {

        @Test
        void formGoesOnARecord() {
            route("@Form String text").assertError("@Form goes on a record whose components are the form's fields",
                "`record Text(String title, Upload file)`");
        }

        @Test
        void nestedObjectsInAFormNeedJson() {
            route("@Form Order order", "Order", "public record Order(String customer, Address address) {}",
                "Address", "public record Address(String city) {}")
                .assertError("Form field 'address' of Order can't be shop.Address.", "Nested objects need a JSON @Body instead.");
        }

        @Test
        void aJsonBodyCantCarryFiles() {
            route("@Body Avatar avatar", "Avatar", "public record Avatar(String name, Upload image) {}")
                .assertError("@Body Avatar has an Upload component, 'image', but a JSON body can't carry files. Use @Form instead of @Body");
        }

        @Test
        void maxSizeGoesOnUploads() {
            route("@Form Note note", "Note", "public record Note(@MaxSize(\"1MB\") String text) {}")
                .assertError("@MaxSize goes on an Upload or a List<Upload> in a @Form record, but Note.text is String.",
                    "For text length use @Size.");
        }

        @Test
        void maxSizeMustBeASize() {
            route("@Form Doc doc", "Doc", "public record Doc(@MaxSize(\"5 megs\") Upload file) {}")
                .assertError("@MaxSize(\"5 megs\") on Doc.file isn't a size. Write it like 512KB, 5MB or 2GB.");
        }

        @Test
        void contentTypesMustBeTypes() {
            route("@Form Doc doc", "Doc", "public record Doc(@ContentType(\"png\") Upload file) {}")
                .assertError("@ContentType(\"png\") on Doc.file isn't a content type. Write it like image/png or image/*.");
            route("@Form Doc doc", "Doc", "public record Doc(@ContentType({}) Upload file) {}")
                .assertError("@ContentType on Doc.file accepts nothing. List the types");
        }

        @Test
        void aRouteHasOneBody() {
            route("@Form Doc doc, @Body Doc again", "Doc", "public record Doc(String title) {}")
                .assertError("create takes a request body twice. A route has one @Body or @Form parameter");
        }

        @Test
        void constraintsGoOnTheRecord() {
            route("@Form @NotNull Doc doc", "Doc", "public record Doc(String title) {}")
                .assertError("Put constraints on the fields of Doc, not on the @Form parameter.");
        }
    }
}
