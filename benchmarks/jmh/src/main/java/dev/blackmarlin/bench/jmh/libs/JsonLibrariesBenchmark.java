package dev.blackmarlin.bench.jmh.libs;

import com.dslplatform.json.DslJson;
import com.dslplatform.json.JsonWriter;
import dev.blackmarlin.core.json.Json;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The same records written and read by four JSON implementations, to decide whether replacing
 * Jackson is worth it:
 *
 * <ul>
 *   <li>{@code marlin}: Marlin's {@link Json}, Jackson 3 data binding with Marlin's settings;
 *   <li>{@code jackson}: Jackson 3 data binding with its default settings;
 *   <li>{@code streaming}: Jackson 3's streaming API with a hand-written codec, standing in for
 *       one the annotation processor could generate;
 *   <li>{@code dsljson}: DSL-JSON, whose annotation processor writes the converters at build time.
 * </ul>
 *
 * <p>Writes go to a {@code byte[]}, as a response body does. Before measuring, every write is
 * checked to produce the same bytes and every read the same records, so each contender does the
 * same work.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class JsonLibrariesBenchmark {

    @Param({"marlin", "jackson", "streaming", "dsljson"})
    public String library;

    private static final JsonMapper JACKSON = JsonMapper.builder().build();
    private static final JsonFactory FACTORY = new JsonFactory();
    private static final TypeReference<List<Order>> ORDER_LIST = new TypeReference<>() {
    };

    private final DslJson<Object> dsl = new DslJson<>(new DslJson.Settings<>().includeServiceLoader());
    private final JsonWriter dslWriter = dsl.newWriter();

    private final Order one = new Order(UUID.fromString("7f8c3a52-1b2e-4c4d-9a6e-2f1d0b9c8e01"), "acme", 3);
    private final List<Order> twenty = orders(20);
    private final List<Order> fiveHundred = orders(500);
    private final byte[] createOrder =
        "{\"customer\":\"acme\",\"lines\":[{\"sku\":\"A-1\",\"quantity\":2},{\"sku\":\"B-7\",\"quantity\":1}]}"
            .getBytes(StandardCharsets.UTF_8);
    private byte[] fiveHundredJson;

    private static List<Order> orders(int count) {
        return IntStream.range(0, count).mapToObj(i -> new Order(new UUID(0, i), "customer-" + i, i)).toList();
    }

    @Setup
    public void check() {
        fiveHundredJson = Json.writeBytes(fiveHundred);
        for (Object value : List.of(one, twenty, fiveHundred)) {
            byte[] expected = Json.writeBytes(value);
            byte[] actual = write(value);
            if (!Arrays.equals(expected, actual)) {
                throw new IllegalStateException(library + " writes " + new String(actual, StandardCharsets.UTF_8)
                    + ", not " + new String(expected, StandardCharsets.UTF_8));
            }
        }
        CreateOrder body = Json.read(createOrder, CreateOrder.class);
        if (!body.equals(readBody()) || !fiveHundred.equals(readFiveHundred())) {
            throw new IllegalStateException(library + " reads different records");
        }
    }

    @Benchmark
    public byte[] writeOne() {
        return write(one);
    }

    @Benchmark
    public byte[] writeTwenty() {
        return write(twenty);
    }

    @Benchmark
    public byte[] writeFiveHundred() {
        return write(fiveHundred);
    }

    @Benchmark
    public CreateOrder readBody() {
        return switch (library) {
            case "marlin" -> Json.read(createOrder, CreateOrder.class);
            case "jackson" -> JACKSON.readValue(createOrder, CreateOrder.class);
            case "streaming" -> Streaming.readCreateOrder(createOrder);
            case "dsljson" -> dslRead(CreateOrder.class, createOrder);
            default -> throw new IllegalArgumentException(library);
        };
    }

    @Benchmark
    public List<Order> readFiveHundred() {
        return switch (library) {
            case "marlin" -> Json.read(fiveHundredJson, ORDER_LIST);
            case "jackson" -> JACKSON.readValue(fiveHundredJson, ORDER_LIST);
            case "streaming" -> Streaming.readOrders(fiveHundredJson);
            case "dsljson" -> dslReadList(fiveHundredJson);
            default -> throw new IllegalArgumentException(library);
        };
    }

    private byte[] write(Object value) {
        return switch (library) {
            case "marlin" -> Json.writeBytes(value);
            case "jackson" -> JACKSON.writeValueAsBytes(value);
            case "streaming" -> Streaming.write(value);
            case "dsljson" -> dslWrite(value);
            default -> throw new IllegalArgumentException(library);
        };
    }

    // DSL-JSON's usual pattern: one writer per thread, reset for each value. JMH runs one thread.
    private byte[] dslWrite(Object value) {
        try {
            dslWriter.reset();
            dsl.serialize(dslWriter, value);
            return dslWriter.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private <T> T dslRead(Class<T> type, byte[] json) {
        try {
            return dsl.deserialize(type, json, json.length);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<Order> dslReadList(byte[] json) {
        try {
            return dsl.deserializeList(Order.class, json, json.length);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What a generated codec over Jackson's streaming API could look like, written by hand. */
    static final class Streaming {

        private Streaming() {
        }

        @SuppressWarnings("unchecked")
        static byte[] write(Object value) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            try (JsonGenerator g = FACTORY.createGenerator(ObjectWriteContext.empty(), out)) {
                if (value instanceof Order order) {
                    writeOrder(g, order);
                } else {
                    g.writeStartArray();
                    for (Order order : (List<Order>) value) {
                        writeOrder(g, order);
                    }
                    g.writeEndArray();
                }
            }
            return out.toByteArray();
        }

        private static void writeOrder(JsonGenerator g, Order order) {
            g.writeStartObject();
            g.writeName("id");
            g.writeString(order.id().toString());
            g.writeName("customer");
            g.writeString(order.customer());
            g.writeName("items");
            g.writeNumber(order.items());
            g.writeEndObject();
        }

        static CreateOrder readCreateOrder(byte[] json) {
            try (JsonParser p = FACTORY.createParser(ObjectReadContext.empty(), json)) {
                p.nextToken();
                String customer = null;
                List<OrderLine> lines = null;
                while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                    String name = p.currentName();
                    p.nextToken();
                    switch (name) {
                        case "customer" -> customer = p.getString();
                        case "lines" -> {
                            lines = new ArrayList<>();
                            while (p.nextToken() == JsonToken.START_OBJECT) {
                                lines.add(readLine(p));
                            }
                        }
                        default -> p.skipChildren();
                    }
                }
                return new CreateOrder(customer, lines);
            }
        }

        private static OrderLine readLine(JsonParser p) {
            String sku = null;
            int quantity = 0;
            while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                String name = p.currentName();
                p.nextToken();
                switch (name) {
                    case "sku" -> sku = p.getString();
                    case "quantity" -> quantity = p.getIntValue();
                    default -> p.skipChildren();
                }
            }
            return new OrderLine(sku, quantity);
        }

        static List<Order> readOrders(byte[] json) {
            try (JsonParser p = FACTORY.createParser(ObjectReadContext.empty(), json)) {
                p.nextToken();
                List<Order> orders = new ArrayList<>();
                while (p.nextToken() == JsonToken.START_OBJECT) {
                    UUID id = null;
                    String customer = null;
                    int items = 0;
                    while (p.nextToken() == JsonToken.PROPERTY_NAME) {
                        String name = p.currentName();
                        p.nextToken();
                        switch (name) {
                            case "id" -> id = UUID.fromString(p.getString());
                            case "customer" -> customer = p.getString();
                            case "items" -> items = p.getIntValue();
                            default -> p.skipChildren();
                        }
                    }
                    orders.add(new Order(id, customer, items));
                }
                return orders;
            }
        }
    }
}
