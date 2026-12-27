package dev.blackmarlin.core.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class CheckTest {

    private static List<String> run(java.util.function.Consumer<Violations> checks) {
        Violations out = new Violations();
        checks.accept(out);
        return out.list().stream().map(Violation::toString).toList();
    }

    @Test
    void requiredChecks() {
        assertEquals(List.of("a is required", "b must not be blank", "c must not be empty", "d is required"), run(out -> {
            Check.notNull(out, "a", null, "");
            Check.notBlank(out, "b", "  ", "");
            Check.notEmpty(out, "c", List.of(), "");
            Check.notBlank(out, "d", Optional.empty(), "");
        }));
    }

    @Test
    void aFileOfAnotherTypeListsTheAcceptedOnes() {
        var html = dev.blackmarlin.core.http.Upload.of("cat.png", "text/html", "<html><script></script>".getBytes());
        assertEquals(List.of("image must be image/png, image/jpeg or image/webp, but 'cat.png' is text/html"), run(out ->
            Check.contentType(out, "image", html, new String[]{"image/png", "image/jpeg", "image/webp"}, "")));
    }

    @Test
    void nullPassesTheOtherChecks() {
        assertEquals(List.of(), run(out -> {
            Check.size(out, "a", null, 1, 3, "");
            Check.min(out, "b", null, 1, "");
            Check.email(out, "c", null, "");
            Check.pattern(out, "d", null, Pattern.compile("x"), "");
        }));
    }

    @Test
    void sizeWording() {
        assertEquals(List.of(
            "a must have at least 3 characters",
            "b must have at most 1 items",
            "c must have between 2 and 4 characters"), run(out -> {
                Check.size(out, "a", "ab", 3, Integer.MAX_VALUE, "");
                Check.size(out, "b", List.of(1, 2), 0, 1, "");
                Check.size(out, "c", "a", 2, 4, "");
            }));
    }

    @Test
    void numbers() {
        assertEquals(List.of("a must be at least 1", "b must be at most 10", "c must be greater than 0",
            "d must be 0 or more", "e must be at most 10"), run(out -> {
                Check.min(out, "a", 0, 1, "");
                Check.max(out, "b", new BigDecimal("10.01"), 10, "");
                Check.positive(out, "c", 0L, "");
                Check.positiveOrZero(out, "d", -0.5, "");
                Check.max(out, "e", Double.NaN, 10, "");
                Check.min(out, "ok", Long.MAX_VALUE, 1, "");
            }));
    }

    @Test
    void emailAndPattern() {
        assertEquals(List.of("a must be a valid email address", "b must match [0-9]{5}"), run(out -> {
            Check.email(out, "a", "ada@example", "");
            Check.email(out, "ok", "ada@example.com", "");
            Check.pattern(out, "b", "1234", Pattern.compile("[0-9]{5}"), "");
        }));
    }

    @Test
    void customMessages() {
        assertEquals(List.of("zip use five digits"), run(out -> Check.pattern(out, "zip", "x", Pattern.compile("[0-9]{5}"), "use five digits")));
    }

    @Test
    void exceptionSummary() {
        Violations one = new Violations();
        one.add("email", "is required");
        assertEquals("email is required", assertThrows(ValidationException.class, one::throwIfAny).getMessage());
        Violations two = new Violations();
        two.add("name", "must not be blank");
        two.add("lines[0].sku", "is required");
        ValidationException error = assertThrows(ValidationException.class, two::throwIfAny);
        assertEquals("2 fields are invalid: name, lines[0].sku", error.getMessage());
        assertEquals(400, error.status());
        assertTrue(new Violations().isEmpty());
    }

    @Test
    void paths() {
        assertEquals("lines[2].sku", Violations.at(Violations.at("lines", 2), "sku"));
        assertEquals("email", Violations.at("", "email"));
    }
}
