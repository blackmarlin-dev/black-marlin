package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Forms: multipart parsing, spooling, limits, sniffing and URL-encoded fields. */
class FormTest {

    private static final String BOUNDARY = "----MarlinBoundary7MA4YWxkTrZu0gW";
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R'};

    /** Builds a multipart body the way a browser does. */
    static final class Body {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        Body field(String name, String value) {
            write("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n");
            return this;
        }

        Body file(String name, String filename, String type, byte[] content) {
            write("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename
                + "\"\r\nContent-Type: " + type + "\r\n\r\n");
            out.writeBytes(content);
            write("\r\n");
            return this;
        }

        Body raw(String text) {
            write(text);
            return this;
        }

        byte[] end() {
            write("--" + BOUNDARY + "--\r\n");
            return out.toByteArray();
        }

        private void write(String s) {
            out.writeBytes(s.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static FakeExchange post(Handler handler, String contentType, byte[] body, String... args) {
        Router router = new Router();
        router.add(new Route(HttpMethod.POST, "/form", List.of(), handler, "test", false));
        Config config = Config.load(Path.of("build/no-config-here"), args, Map.of(), FormTest.class.getClassLoader());
        HttpPipeline pipeline = new HttpPipeline(router, List.of(), null, config, false);
        FakeExchange exchange = new FakeExchange("POST", "/form", Map.of("Content-Type", contentType), body);
        pipeline.dispatch(exchange);
        return exchange;
    }

    private static FakeExchange multipart(Handler handler, byte[] body, String... args) {
        return post(handler, "multipart/form-data; boundary=" + BOUNDARY, body, args);
    }

    @Test
    void fieldsAndFilesArriveWithTheirDetectedType() {
        AtomicReference<FormData> seen = new AtomicReference<>();
        byte[] body = new Body().field("caption", "Héllo wörld").field("tag", "a").field("tag", "b")
            .file("avatar", "me.png", "image/png", PNG).end();
        FakeExchange response = multipart(ctx -> {
            seen.set(ctx.form());
            ctx.text("ok");
        }, body);

        assertEquals(200, response.status, response.bodyText());
        FormData form = seen.get();
        assertEquals("Héllo wörld", form.text("caption").orElseThrow());
        assertEquals(List.of("a", "b"), form.texts("tag"));
        Upload avatar = form.file("avatar");
        assertEquals("me.png", avatar.filename());
        assertEquals("image/png", avatar.contentType());
        assertEquals("image/png", avatar.claimedContentType());
        assertEquals(PNG.length, avatar.size());
        assertArrayEquals(PNG, avatar.bytes());
        assertEquals("png", avatar.extension());
    }

    @Test
    void aFileThatLiesAboutItsTypeGetsItsRealOne() {
        AtomicReference<Upload> seen = new AtomicReference<>();
        byte[] body = new Body().file("avatar", "cat.png", "image/png",
            "<!DOCTYPE html><script>alert(1)</script>".getBytes(StandardCharsets.UTF_8)).end();
        multipart(ctx -> seen.set(ctx.form().file("avatar")), body);

        assertEquals("text/html; charset=utf-8", seen.get().contentType());
        assertEquals("image/png", seen.get().claimedContentType());
    }

    @Test
    void largeFilesGoToATemporaryFileThatIsDeletedAfterTheResponse() throws Exception {
        byte[] content = new byte[300_000];
        new Random(3).nextBytes(content);
        // Bytes that look like the start of a boundary must not end the part.
        byte[] almost = ("\r\n--" + BOUNDARY.substring(0, 20)).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(almost, 0, content, 65_530, almost.length);
        AtomicReference<Path> temp = new AtomicReference<>();
        AtomicReference<byte[]> read = new AtomicReference<>();
        byte[] body = new Body().file("data", "big.bin", "application/octet-stream", content).end();

        FakeExchange response = multipart(ctx -> {
            Upload upload = ctx.form().file("data");
            read.set(upload.bytes());
            try (var files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
                temp.set(files.filter(p -> p.getFileName().toString().startsWith("marlin-upload-"))
                    .filter(p -> {
                        try {
                            return Files.size(p) == content.length;
                        } catch (java.io.IOException e) {
                            return false;
                        }
                    }).findFirst().orElse(null));
            }
        }, body, "--marlin.uploads.memory-threshold=1KB");

        assertTrue(response.status < 300, response.bodyText());
        assertArrayEquals(content, read.get());
        assertNotNull(temp.get(), "the file was spooled to disk");
        assertFalse(Files.exists(temp.get()), "and deleted once the response was sent");
    }

    @Test
    void transferToKeepsTheFile() throws Exception {
        Path target = Files.createTempFile("kept", ".bin");
        try {
            byte[] content = new byte[5000];
            new Random(4).nextBytes(content);
            multipart(ctx -> ctx.form().file("data").transferTo(target),
                new Body().file("data", "a.bin", "application/octet-stream", content).end(), "--marlin.uploads.memory-threshold=1KB");
            assertArrayEquals(content, Files.readAllBytes(target));
        } finally {
            Files.deleteIfExists(target);
        }
    }

    @Test
    void filesOverTheLimitAre413NamingWhatToRaise() {
        byte[] body = new Body().file("data", "big.bin", "application/octet-stream", new byte[2048]).end();

        FakeExchange config = multipart(ctx -> ctx.form(), body, "--marlin.uploads.max-file-size=1KB");
        assertEquals(413, config.status);
        assertTrue(config.bodyText().contains("File 'big.bin' in field 'data' is larger than 1KB. Send a smaller file, or raise"
            + " marlin.uploads.max-file-size."), config.bodyText());

        FakeExchange declared = multipart(ctx -> ctx.form(FormSpec.of().file("data", 1000)), body);
        assertEquals(413, declared.status);
        assertTrue(declared.bodyText().contains("raise its @MaxSize"), declared.bodyText());

        FakeExchange raised = multipart(ctx -> ctx.text(String.valueOf(ctx.form(FormSpec.of().file("data", 4096)).file("data").size())),
            body, "--marlin.uploads.max-file-size=1KB");
        assertEquals("2048", raised.bodyText(), "@MaxSize replaces the configured limit for its field");

        byte[] large = new Body().file("data", "big.bin", "application/octet-stream", new byte[200 * 1024]).end();
        FakeExchange request = multipart(ctx -> ctx.form(), large, "--marlin.uploads.max-request-size=100KB",
            "--marlin.uploads.max-file-size=1MB");
        assertEquals(413, request.status);
        assertTrue(request.bodyText().contains("raise marlin.uploads.max-request-size"), request.bodyText());
    }

    @Test
    void fieldsAndPartsHaveLimitsToo() {
        FakeExchange field = multipart(ctx -> ctx.form(), new Body().field("bio", "x".repeat(2000)).end(),
            "--marlin.uploads.max-field-size=1KB");
        assertEquals(413, field.status);
        assertTrue(field.bodyText().contains("Form field 'bio' is larger than 1KB"), field.bodyText());

        Body many = new Body();
        for (int i = 0; i < 5; i++) {
            many.field("f" + i, "v");
        }
        FakeExchange parts = multipart(ctx -> ctx.form(), many.end(), "--marlin.uploads.max-parts=4");
        assertEquals(413, parts.status);
        assertTrue(parts.bodyText().contains("raise marlin.uploads.max-parts"), parts.bodyText());
    }

    @Test
    void filesInFieldsTheSpecDoesntNameAreSkipped() {
        AtomicReference<FormData> seen = new AtomicReference<>();
        multipart(ctx -> seen.set(ctx.form(FormSpec.of().file("avatar", -1))),
            new Body().file("avatar", "a.png", "image/png", PNG).file("extra", "b.png", "image/png", PNG).field("note", "hi").end());

        assertNotNull(seen.get().file("avatar"));
        assertNull(seen.get().file("extra"));
        assertEquals("hi", seen.get().text("note").orElseThrow());

        FakeExchange tooMany = multipart(ctx -> ctx.form(FormSpec.of().file("avatar", -1)),
            new Body().file("avatar", "a.png", "image/png", PNG).file("avatar", "b.png", "image/png", PNG).end());
        assertEquals(400, tooMany.status);
        assertTrue(tooMany.bodyText().contains("Field 'avatar' takes at most 1 file."), tooMany.bodyText());
    }

    @Test
    void fileNamesAreMadeSafeAndEmptyFileInputsAreIgnored() {
        AtomicReference<FormData> seen = new AtomicReference<>();
        byte[] body = new Body()
            .file("a", "../../etc/passwd", "text/plain", "x".getBytes(StandardCharsets.UTF_8))
            .file("b", "C:\\Users\\ada\\photo.png", "image/png", PNG)
            .file("c", ".htaccess", "text/plain", "x".getBytes(StandardCharsets.UTF_8))
            .file("empty", "", "application/octet-stream", new byte[0])
            .raw("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"d\"; filename*=UTF-8''na%C3%AFve%20r%C3%A9sum%C3%A9.txt\r\n\r\nhi\r\n")
            .end();
        multipart(ctx -> seen.set(ctx.form()), body);

        assertEquals("passwd", seen.get().file("a").filename());
        assertEquals("photo.png", seen.get().file("b").filename());
        assertEquals("htaccess", seen.get().file("c").filename());
        assertNull(seen.get().file("empty"));
        assertEquals("naïve résumé.txt", seen.get().file("d").filename());
    }

    @Test
    void brokenBodiesAre400() {
        FakeExchange noBoundary = post(ctx -> ctx.form(), "multipart/form-data", new Body().field("a", "b").end());
        assertEquals(400, noBoundary.status);
        assertTrue(noBoundary.bodyText().contains("needs a boundary"), noBoundary.bodyText());

        byte[] whole = new Body().field("a", "b").end();
        byte[] cut = java.util.Arrays.copyOf(whole, whole.length - 10);
        FakeExchange truncated = multipart(ctx -> ctx.form(), cut);
        assertEquals(400, truncated.status);
        assertTrue(truncated.bodyText().contains("ended before the closing boundary"), truncated.bodyText());
    }

    @Test
    void urlEncodedFormsConvertTheWayHtmlSendsThem() {
        AtomicReference<FormData> seen = new AtomicReference<>();
        FakeExchange response = post(ctx -> seen.set(ctx.form()), "application/x-www-form-urlencoded",
            "name=Ada+Lovelace&city=S%C3%A3o%20Paulo&tags=a&tags=b&age=&agree=on&count=3&day=2026-12-31"
                .getBytes(StandardCharsets.UTF_8));

        assertTrue(response.status < 300, response.bodyText());
        FormData form = seen.get();
        assertEquals("Ada Lovelace", form.field("name", String.class));
        assertEquals("São Paulo", form.text("city").orElseThrow());
        assertEquals(List.of("a", "b"), form.fields("tags", String.class));
        assertNull(form.field("age", Integer.class), "an empty input is no value");
        assertEquals(true, form.field("agree", boolean.class));
        assertEquals(false, form.field("newsletter", boolean.class), "an unticked checkbox isn't sent");
        assertEquals(3, form.field("count", int.class));
        assertEquals(java.time.LocalDate.of(2026, 12, 31), form.field("day", java.time.LocalDate.class));

        FakeExchange missing = post(ctx -> seen.get().field("age", int.class), "application/x-www-form-urlencoded", new byte[0]);
        assertEquals(400, missing.status);
    }

    @Test
    void otherContentTypesAre415() {
        FakeExchange json = post(ctx -> ctx.form(), "application/json", "{}".getBytes(StandardCharsets.UTF_8));
        assertEquals(415, json.status);
        assertTrue(json.bodyText().contains("Send the form as multipart/form-data (with files) or application/x-www-form-urlencoded"),
            json.bodyText());
    }

    @Test
    void typesAreDetectedFromBytesThenNames() {
        assertEquals("image/png", MediaTypes.detect(PNG, "x.jpg"));
        assertEquals("application/pdf", MediaTypes.detect("%PDF-1.7".getBytes(StandardCharsets.US_ASCII), "a.pdf"));
        assertEquals("text/csv; charset=utf-8", MediaTypes.detect("a,b\n1,2\n".getBytes(StandardCharsets.US_ASCII), "data.csv"));
        assertEquals("text/plain; charset=utf-8", MediaTypes.detect("hello".getBytes(StandardCharsets.US_ASCII), "data.png"));
        assertEquals("image/svg+xml", MediaTypes.detect("<?xml version=\"1.0\"?><svg/>".getBytes(StandardCharsets.US_ASCII), "a.png"));
        byte[] zip = {'P', 'K', 3, 4, 0, 0};
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document", MediaTypes.detect(zip, "cv.docx"));
        assertEquals("application/zip", MediaTypes.detect(zip, "photo.png"));
        assertEquals("application/octet-stream", MediaTypes.detect(new byte[] {0, 1, 2}, "a.txt"));
        assertTrue(MediaTypes.matches("image/png", "image/*"));
        assertFalse(MediaTypes.matches("text/html; charset=utf-8", "image/*"));
        assertTrue(MediaTypes.matches("TEXT/CSV; charset=utf-8", "text/csv"));
    }
}
