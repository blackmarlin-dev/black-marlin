package dev.blackmarlin.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.json.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EmailTest {

    @Test
    void addressesReadWithOrWithoutAName() {
        assertEquals(new Address("ada@example.com", null), Address.parse("ada@example.com"));
        assertEquals(new Address("ada@example.com", "Ada Lovelace"), Address.parse("Ada Lovelace <ada@example.com>"));
        assertEquals(new Address("ada@example.com", "Lovelace, Ada"), Address.parse("\"Lovelace, Ada\" <ada@example.com>"));
        assertEquals(new Address("o'brien+tag@mail.example.co.uk", null), Address.parse(" o'brien+tag@mail.example.co.uk "));
        assertEquals("\"Ada \\\"AL\\\" Lovelace\" <ada@example.com>", Address.of("ada@example.com", "Ada \"AL\" Lovelace").toString());
        assertEquals("example.com", Address.of("ada@example.com").domain());
    }

    @Test
    void badAddressesAreRefused() {
        for (String bad : List.of("", "ada", "ada@", "@example.com", "ada@@example.com", "a da@example.com", "ada@example..com",
            "ada@.example.com", "ada@example.com\r\nBcc: eve@example.com", "ada@example.com, eve@example.com", "<ada@example.com")) {
            var e = assertThrows(IllegalArgumentException.class, () -> Address.parse(bad), bad);
            assertTrue(e.getMessage().contains("isn't an email address"), e.getMessage());
        }
        var named = assertThrows(IllegalArgumentException.class, () -> Address.of("ada@example.com", "Ada\nBcc: eve"));
        assertTrue(named.getMessage().contains("line break"), named.getMessage());
    }

    @Test
    void headerInjectionIsRefused() {
        var subject = assertThrows(IllegalArgumentException.class, () -> Email.to("ada@example.com").subject("Hi\r\nBcc: eve@example.com"));
        assertTrue(subject.getMessage().contains("one line"), subject.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Email.to("ada@example.com").header("X-Tag", "a\nb"));
        assertThrows(IllegalArgumentException.class, () -> Email.to("ada@example.com").header("X Tag", "a"));
        var reserved = assertThrows(IllegalArgumentException.class, () -> Email.to("ada@example.com").header("Bcc", "eve@example.com"));
        assertTrue(reserved.getMessage().contains("email's own method"), reserved.getMessage());
    }

    @Test
    void attachmentsAreChecked(@TempDir Path dir) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new Attachment("../etc/passwd", "text/plain", new byte[0], null));
        assertThrows(IllegalArgumentException.class, () -> new Attachment("a.txt", "text", new byte[0], null));
        assertThrows(IllegalArgumentException.class, () -> new Attachment("a.txt", "text/plain\r\nX: y", new byte[0], null));
        assertThrows(IllegalArgumentException.class, () -> new Attachment("logo.png", "image/png", new byte[0], "lo go"));

        Path pdf = dir.resolve("invoice-1042.pdf");
        Files.write(pdf, new byte[] {'%', 'P', 'D', 'F'});
        Email email = Email.to("ada@example.com").attach(pdf);
        Attachment a = email.attachments.getFirst();
        assertEquals("invoice-1042.pdf", a.filename());
        assertEquals("application/pdf", a.contentType());
        assertEquals(4, a.size());
        assertNull(a.contentId());
    }

    @Test
    void aRenderedMessageSurvivesTheQueuesJson() {
        MailMessage m = new MailMessage("id-1@example.com", Address.of("hello@example.com", "Acme"),
            List.of(Address.parse("Ada <ada@example.com>")), List.of(), List.of(Address.of("audit@example.com")), List.of(),
            "Invoice ✓", "<p>Hi</p>", "Hi", List.of(new Attachment("a.bin", "application/octet-stream", new byte[] {0, 1, (byte) 255}, null)),
            Map.of("List-Unsubscribe", "<https://example.com/u>"), Instant.parse("2026-12-18T10:00:00Z"));

        MailMessage back = Json.read(Json.write(m), MailMessage.class);

        assertEquals(m.subject(), back.subject());
        assertEquals(m.to(), back.to());
        assertEquals(m.bcc(), back.bcc());
        assertEquals(m.createdAt(), back.createdAt());
        assertEquals(m.headers(), back.headers());
        assertTrue(java.util.Arrays.equals(new byte[] {0, 1, (byte) 255}, back.attachments().getFirst().content()));
    }

    @Test
    void linksAreReadFromTheHtml() {
        MailMessage m = new MailMessage("x@example.com", Address.of("a@example.com"), List.of(Address.of("b@example.com")), List.of(),
            List.of(), List.of(), "Verify", "<a class=b href=\"https://acme.example/verify?token=t1&amp;u=2\">Verify</a>"
                + " <a href='https://acme.example/help'>Help</a>", null, List.of(), Map.of(), Instant.now());
        assertEquals(List.of("https://acme.example/verify?token=t1&u=2", "https://acme.example/help"), m.links());
        assertEquals("https://acme.example/help", m.link("/help").orElseThrow());
    }
}
