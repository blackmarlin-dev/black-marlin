package dev.blackmarlin.core.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Mask: masked in what goes out, untouched in what the app keeps. */
class MaskTest {

    record Customer(String name,
                    @Mask(keepLast = 4) String card,
                    @Mask(style = Mask.Style.EMAIL) String email,
                    @Mask(style = Mask.Style.PHONE) String phone,
                    @Mask String note,
                    @Mask(keepFirst = 2, keepLast = 2) String code,
                    @Mask Long balance) {
    }

    private static final Customer ADA = new Customer("Ada", "4242424242424242", "ada@example.com", "+44 20 7946 0189",
        "VIP", "AB", 1200L);

    @Test
    void outgoingJsonIsMasked() {
        assertEquals("{\"name\":\"Ada\",\"card\":\"******4242\",\"email\":\"a******@example.com\",\"phone\":\"+44******89\","
            + "\"note\":\"******\",\"code\":\"******\",\"balance\":\"******\"}", Json.writeOutgoing(ADA));
    }

    @Test
    void responseBodiesAreTheSameJsonAsUtf8Bytes() {
        record Note(String text, Customer customer) {
        }
        for (Object value : List.of(ADA, "Hello, World!", new Note("Ünïcödé, 日本語 and 🐟", ADA), Map.of("n", 1.5), List.of())) {
            assertArrayEquals(Json.writeOutgoing(value).getBytes(StandardCharsets.UTF_8), Json.writeOutgoingBytes(value), value.toString());
        }
    }

    @Test
    void storedAndQueuedJsonKeepsTheValues() {
        String kept = Json.write(ADA);
        assertEquals("{\"name\":\"Ada\",\"card\":\"4242424242424242\",\"email\":\"ada@example.com\",\"phone\":\"+44 20 7946 0189\","
            + "\"note\":\"VIP\",\"code\":\"AB\",\"balance\":1200}", kept);
        assertEquals(ADA, Json.read(kept, Customer.class), "a round trip loses nothing");
    }

    @Test
    void nestedValuesAndNullsToo() {
        Customer none = new Customer("Bob", null, "not-an-email", "12", null, null, null);
        assertEquals("{\"people\":[{\"name\":\"Bob\",\"card\":null,\"email\":\"******\",\"phone\":\"******\",\"note\":null,"
            + "\"code\":null,\"balance\":null}]}", Json.writeOutgoing(Map.of("people", List.of(none))));
    }
}
