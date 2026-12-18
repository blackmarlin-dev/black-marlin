package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.json.Json;
import dev.blackmarlin.mail.Email;
import dev.blackmarlin.mail.Mailer;
import dev.blackmarlin.mail.MemoryTransport;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The Dev UI's Mail section reads kept emails through MailFeature, found with ServiceLoader. */
class MailFeatureTest {

    private final List<RunningApp> started = new ArrayList<>();
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void stop() {
        started.forEach(RunningApp::stop);
        http.close();
    }

    private RunningApp start(Mailer mailer, String... profile) {
        List<String> args = new ArrayList<>(List.of("--marlin.server.port=0", "--marlin.server.host=127.0.0.1"));
        args.addAll(List.of(profile));
        Config config = Config.load(Path.of("build/no-config"), args.toArray(String[]::new), Map.of(), getClass().getClassLoader());
        MarlinApp app = new MarlinApp(config);
        app.container().register(Mailer.class, mailer);
        RunningApp running = app.listen();
        started.add(running);
        return running;
    }

    private HttpResponse<byte[]> call(RunningApp app, String method, String path, boolean devHeader) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .method(method, HttpRequest.BodyPublishers.noBody());
        if (devHeader) {
            request.header("X-Marlin-Dev", "1");
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(RunningApp app, String path) throws Exception {
        HttpResponse<byte[]> r = call(app, "GET", path, false);
        assertEquals(200, r.statusCode(), new String(r.body(), StandardCharsets.UTF_8));
        return Json.read(new String(r.body(), StandardCharsets.UTF_8), Map.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void devModeShowsKeptEmailsWithASandboxedPreview() throws Exception {
        Mailer mailer = Mailer.builder().from("Acme <hello@acme.example>").transport(new MemoryTransport()).build();
        RunningApp app = start(mailer, "--profile=dev");
        mailer.send(Email.to("ada@example.com").subject("First").text("one"));
        String id = mailer.send(Email.to("Grace <grace@example.com>").subject("Invoice 1042")
            .html("<p><img src=\"cid:logo\"> <a href=\"https://acme.example/pay\">Pay now</a></p><script>alert(1)</script>")
            .inline("logo", "logo.png", new byte[] {1, 2, 3}, "image/png")
            .attach("invoice 1042.pdf", "%PDF".getBytes(StandardCharsets.US_ASCII), "application/pdf"));

        Map<String, Object> list = json(app, "/_marlin/api/mail");
        assertEquals(true, list.get("kept"));
        assertEquals("memory", list.get("transport"));
        List<Map<String, Object>> messages = (List<Map<String, Object>>) list.get("messages");
        assertEquals(List.of("Invoice 1042", "First"), messages.stream().map(m -> m.get("subject")).toList());
        assertEquals(List.of("Grace <grace@example.com>"), messages.getFirst().get("to"));
        assertEquals(2, ((List<?>) messages.getFirst().get("attachments")).size());

        String q = "?id=" + URLEncoder.encode(id, StandardCharsets.UTF_8);
        Map<String, Object> message = json(app, "/_marlin/api/mail/message" + q);
        assertEquals("Pay now (https://acme.example/pay)", message.get("text"));
        assertEquals(List.of("https://acme.example/pay"), message.get("links"));

        HttpResponse<byte[]> html = call(app, "GET", "/_marlin/api/mail/html" + q, false);
        String page = new String(html.body(), StandardCharsets.UTF_8);
        assertTrue(page.contains("<img src=\"/_marlin/api/mail/file?id=" + URLEncoder.encode(id, StandardCharsets.UTF_8) + "&cid=logo\">"), page);
        String policy = html.headers().firstValue("Content-Security-Policy").orElseThrow();
        assertTrue(policy.startsWith("sandbox;") && policy.contains("frame-ancestors 'self'") && !policy.contains("script-src"), policy);
        assertEquals("SAMEORIGIN", html.headers().firstValue("X-Frame-Options").orElseThrow());

        HttpResponse<byte[]> logo = call(app, "GET", "/_marlin/api/mail/file" + q + "&cid=logo", false);
        assertEquals("image/png", logo.headers().firstValue("Content-Type").orElseThrow());
        assertTrue(logo.headers().firstValue("Content-Disposition").orElseThrow().startsWith("inline;"));
        HttpResponse<byte[]> pdf = call(app, "GET", "/_marlin/api/mail/file" + q + "&index=1", false);
        assertEquals("%PDF", new String(pdf.body(), StandardCharsets.US_ASCII));
        assertEquals("attachment; filename=\"invoice 1042.pdf\"; filename*=UTF-8''invoice%201042.pdf",
            pdf.headers().firstValue("Content-Disposition").orElseThrow());
        assertEquals(404, call(app, "GET", "/_marlin/api/mail/file" + q + "&index=9", false).statusCode());
        assertEquals(404, call(app, "GET", "/_marlin/api/mail/message?id=gone", false).statusCode());

        assertEquals(403, call(app, "POST", "/_marlin/api/mail/clear", false).statusCode());
        assertEquals(204, call(app, "POST", "/_marlin/api/mail/clear", true).statusCode());
        assertEquals(List.of(), json(app, "/_marlin/api/mail").get("messages"));
    }

    @Test
    void outsideDevModeThereAreNoMailRoutes() throws Exception {
        Mailer mailer = Mailer.builder().from("hello@acme.example").transport(new MemoryTransport()).build();
        RunningApp app = start(mailer);
        assertEquals(404, call(app, "GET", "/_marlin/api/mail", false).statusCode());
    }
}
