package dev.blackmarlin.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TestClientTest {

    @Test
    void postsFormsWithFilesAsMultipart() {
        try (StubServer stub = StubServer.start()) {
            stub.on("POST", "/avatars").reply(201, Map.of("ok", true));
            TestClient client = new TestClient(stub.url(), null);
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("caption", "Ünïcode \"me\"");
            fields.put("tags", List.of("a", "b"));
            fields.put("image", TestClient.file("me.png", "image/png", new byte[] {(byte) 0x89, 'P', 'N', 'G'}));

            assertEquals(201, client.postForm("/avatars", fields).status());

            StubServer.Request sent = stub.lastRequest();
            String type = sent.headers().entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("Content-Type"))
                .findFirst().orElseThrow().getValue().getFirst();
            assertTrue(type.startsWith("multipart/form-data; boundary=marlin-test-"), type);
            String boundary = type.substring(type.indexOf("boundary=") + "boundary=".length());
            String body = new String(sent.body(), StandardCharsets.ISO_8859_1);
            String utf8 = new String("Ünïcode".getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
            assertEquals("--" + boundary + "\r\nContent-Disposition: form-data; name=\"caption\"\r\n\r\n" + utf8 + " \"me\"\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"tags\"\r\n\r\na\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"tags\"\r\n\r\nb\r\n"
                + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"image\"; filename=\"me.png\"\r\nContent-Type: image/png\r\n\r\n"
                + "\u0089PNG\r\n--" + boundary + "--\r\n", body);
        }
    }
}
