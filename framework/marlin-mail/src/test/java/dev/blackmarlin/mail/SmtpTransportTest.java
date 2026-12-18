package dev.blackmarlin.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.json.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** Sends real emails to Mailpit, an SMTP server for testing, and reads them back through its API. */
class SmtpTransportTest {

    static GenericContainer<?> mailpit;
    static final HttpClient HTTP = HttpClient.newHttpClient();

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        mailpit = new GenericContainer<>(DockerImageName.parse("axllent/mailpit:v1.35.1"))
            .withEnv("MP_SMTP_AUTH", "marlin:secret-password rotated:new-password")
            .withEnv("MP_SMTP_AUTH_ALLOW_INSECURE", "true")
            .withEnv("MP_ENABLE_CHAOS", "true")
            .withExposedPorts(1025, 8025)
            .waitingFor(Wait.forHttp("/livez").forPort(8025));
        mailpit.start();
    }

    @AfterAll
    static void stop() {
        if (mailpit != null) {
            mailpit.stop();
        }
    }

    @BeforeEach
    void empty() throws Exception {
        api("DELETE", "/api/v1/messages", null);
    }

    private static SmtpTransport transport(String password) {
        return new SmtpTransport(new SmtpTransport.Settings(mailpit.getHost(), mailpit.getMappedPort(1025), "marlin", password,
            SmtpTransport.Security.NONE, Duration.ofSeconds(5)));
    }

    private static Mailer mailer(String password) {
        return Mailer.builder().from("Acme Billing <billing@acme.example>").transport(transport(password)).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> api(String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025) + path));
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(response.statusCode() < 300, response.statusCode() + " " + response.body());
        String text = response.body().strip();
        return text.startsWith("{") ? Json.read(text, Map.class) : Map.of();
    }

    private static String rawText(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + mailpit.getHost() + ":" + mailpit.getMappedPort(8025) + path)).build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString()).body();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> onlyMessage() throws Exception {
        List<Map<String, Object>> messages = (List<Map<String, Object>>) api("GET", "/api/v1/messages", null).get("messages");
        assertEquals(1, messages.size(), messages.toString());
        return api("GET", "/api/v1/message/" + messages.getFirst().get("ID"), null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFullEmailArrivesWithEveryPart() throws Exception {
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10, 0, 0, 0, 0};
        byte[] pdf = "%PDF-1.7 invoice".getBytes(StandardCharsets.US_ASCII);
        Mailer mailer = mailer("secret-password");

        String id = mailer.send(Email.to("Ada Lovelace <ada@example.com>").cc("Grace Hopper <grace@example.com>")
            .bcc("audit@acme.example").replyTo("support@acme.example")
            .subject("Facture n° 1042 — reçue ✓")
            .html("<p>Bonjour Ada,</p><p><img src=\"cid:logo\" alt=\"Acme\"> Votre facture est jointe.</p>")
            .inline("logo", "logo.png", png, "image/png")
            .attach("facture-1042 été.pdf", pdf, "application/pdf")
            .header("List-Unsubscribe", "<https://acme.example/unsubscribe?u=1>"));

        Map<String, Object> m = onlyMessage();
        assertEquals(id, m.get("MessageID"));
        assertEquals("Facture n° 1042 — reçue ✓", m.get("Subject"));
        assertEquals(Map.of("Name", "Acme Billing", "Address", "billing@acme.example"), m.get("From"));
        assertEquals(List.of(Map.of("Name", "Ada Lovelace", "Address", "ada@example.com")), m.get("To"));
        assertEquals(List.of(Map.of("Name", "Grace Hopper", "Address", "grace@example.com")), m.get("Cc"));
        assertEquals(List.of(Map.of("Name", "", "Address", "audit@acme.example")), m.get("Bcc"));
        assertEquals(List.of(Map.of("Name", "", "Address", "support@acme.example")), m.get("ReplyTo"));
        assertTrue(((String) m.get("HTML")).contains("<img src=\"cid:logo\" alt=\"Acme\"> Votre facture est jointe."), (String) m.get("HTML"));
        assertEquals("Bonjour Ada,\n\nAcme Votre facture est jointe.", ((String) m.get("Text")).replace("\r\n", "\n").strip());

        List<Map<String, Object>> inline = (List<Map<String, Object>>) m.get("Inline");
        assertEquals(1, inline.size(), inline.toString());
        assertEquals("logo", inline.getFirst().get("ContentID"));
        assertEquals("image/png", inline.getFirst().get("ContentType"));
        List<Map<String, Object>> attachments = (List<Map<String, Object>>) m.get("Attachments");
        assertEquals(1, attachments.size(), attachments.toString());
        assertEquals("facture-1042 été.pdf", attachments.getFirst().get("FileName"));
        assertEquals("application/pdf", attachments.getFirst().get("ContentType"));

        Map<String, Object> headers = api("GET", "/api/v1/message/" + m.get("ID") + "/headers", null);
        assertEquals(List.of("<https://acme.example/unsubscribe?u=1>"), headers.get("List-Unsubscribe"));
        // Mailpit lists Bcc recipients by adding a Bcc header above its Received line; the headers this
        // client wrote, from Date down, must not have one.
        String raw = rawText("/api/v1/message/" + m.get("ID") + "/raw");
        String written = raw.substring(raw.indexOf("\nDate:"), raw.indexOf("\r\n\r\n"));
        assertFalse(written.contains("\nBcc:"), written);
        assertTrue(written.contains("\nTo: \"Ada Lovelace\" <ada@example.com>") || written.contains("\nTo: Ada Lovelace <ada@example.com>"), written);
    }

    @Test
    void aTextOnlyEmailIsOnePlainPart() throws Exception {
        mailer("secret-password").send(Email.to("ada@example.com").subject("Your code").text("Your sign-in code is 482913."));

        Map<String, Object> m = onlyMessage();
        assertEquals("Your sign-in code is 482913.", ((String) m.get("Text")).strip());
        assertEquals("", m.get("HTML"));
        Map<String, Object> headers = api("GET", "/api/v1/message/" + m.get("ID") + "/headers", null);
        assertTrue(headers.get("Content-Type").toString().startsWith("[text/plain"), headers.get("Content-Type").toString());
    }

    @Test
    void aWrongPasswordCanBeRetriedOnceItIsFixed() {
        var e = assertThrows(MailException.class, () -> mailer("wrong").send(Email.to("ada@example.com").subject("Hi").text("x")));
        assertFalse(e.permanent());
        assertTrue(e.getMessage().contains("refused the username and password"), e.getMessage());
        assertTrue(e.getMessage().contains("marlin.mail.smtp.username"), e.getMessage());
    }

    @Test
    void aRefusedRecipientIsPermanent() throws Exception {
        api("PUT", "/api/v1/chaos", "{\"Recipient\":{\"ErrorCode\":550,\"Probability\":100}}");
        try {
            var e = assertThrows(MailException.class, () -> mailer("secret-password").send(Email.to("ada@example.com").subject("Hi").text("x")));
            assertTrue(e.permanent(), e.getMessage());
            assertTrue(e.getMessage().contains("refused recipient ada@example.com"), e.getMessage());
            assertTrue(e.getMessage().contains("550"), e.getMessage());
        } finally {
            api("PUT", "/api/v1/chaos", "{\"Recipient\":{\"ErrorCode\":451,\"Probability\":0}}");
        }
    }

    @Test
    void aBusyServerCanBeRetried() throws Exception {
        api("PUT", "/api/v1/chaos", "{\"Sender\":{\"ErrorCode\":451,\"Probability\":100}}");
        try {
            var e = assertThrows(MailException.class, () -> mailer("secret-password").send(Email.to("ada@example.com").subject("Hi").text("x")));
            assertFalse(e.permanent(), e.getMessage());
            assertTrue(e.getMessage().contains("451"), e.getMessage());
        } finally {
            api("PUT", "/api/v1/chaos", "{\"Sender\":{\"ErrorCode\":451,\"Probability\":0}}");
        }
    }

    @Test
    void startTlsIsRequiredUnlessTurnedOff() {
        SmtpTransport plain = new SmtpTransport(new SmtpTransport.Settings(mailpit.getHost(), mailpit.getMappedPort(1025), null, null,
            SmtpTransport.Security.STARTTLS, Duration.ofSeconds(5)));
        Mailer mailer = Mailer.builder().from("hello@acme.example").transport(plain).build();
        var e = assertThrows(MailException.class, () -> mailer.send(Email.to("ada@example.com").subject("Hi").text("x")));
        assertTrue(e.getMessage().contains("doesn't offer STARTTLS"), e.getMessage());
    }

    @Test
    void anUnreachableServerNamesTheSettings() {
        SmtpTransport nowhere = new SmtpTransport(new SmtpTransport.Settings("127.0.0.1", 1, null, null, SmtpTransport.Security.NONE,
            Duration.ofSeconds(2)));
        Mailer mailer = Mailer.builder().from("hello@acme.example").transport(nowhere).build();
        var e = assertThrows(MailException.class, () -> mailer.send(Email.to("ada@example.com").subject("Hi").text("x")));
        assertFalse(e.permanent());
        assertTrue(e.getMessage().contains("couldn't connect to the SMTP server at 127.0.0.1:1"), e.getMessage());
        assertTrue(e.getMessage().contains("marlin.mail.smtp.host"), e.getMessage());
    }

    @Test
    void rotatedCredentialsAreTriedBeforeEmailsUseThem(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.createDirectories(dir.resolve("config"));
        java.nio.file.Path yml = dir.resolve("config/application.yml");
        String base = "marlin:\n  mail:\n    smtp:\n      host: " + mailpit.getHost() + "\n      port: " + mailpit.getMappedPort(1025)
            + "\n      security: none\n";
        java.nio.file.Files.writeString(yml, base + "      username: marlin\n      password: secret-password\n");
        var config = dev.blackmarlin.core.config.Config.load(dir, new String[0], Map.of(), SmtpTransportTest.class.getClassLoader());
        var reloader = new dev.blackmarlin.core.config.ConfigReloader(config, new dev.blackmarlin.core.inject.Container());
        SmtpTransport transport = SmtpTransport.fromConfig(config);
        Mailer mailer = Mailer.builder().from("billing@acme.example").transport(transport).build();
        mailer.send(Email.to("ada@example.com").subject("Before").text("x"));

        java.nio.file.Files.writeString(yml, base + "      username: rotated\n      password: wrong-password\n");
        var refused = reloader.reload();
        assertTrue(refused.error().startsWith("The new marlin.mail.smtp.username, marlin.mail.smtp.password didn't work: the SMTP"
            + " server at " + mailpit.getHost() + ":" + mailpit.getMappedPort(1025) + " refused them."), refused.error());
        assertEquals("marlin", transport.settings().username());

        java.nio.file.Files.writeString(yml, base + "      username: rotated\n      password: new-password\n");
        var rotated = reloader.reload();
        assertTrue(rotated.applied(), rotated.error());
        assertEquals(java.util.List.of(), rotated.restartRequired());
        assertEquals("rotated", transport.settings().username());
        mailer.send(Email.to("ada@example.com").subject("After").text("x"));
        assertEquals(2, ((Number) api("GET", "/api/v1/messages", null).get("total")).intValue());
    }
}
