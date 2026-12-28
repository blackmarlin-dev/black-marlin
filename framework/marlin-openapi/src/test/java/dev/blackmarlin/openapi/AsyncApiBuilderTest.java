package dev.blackmarlin.openapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.json.Json;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AsyncApiBuilderTest {

    /** The metadata the processor writes for an OrderPlaced topic with one consumer, and a sealed topic without. */
    private static final String METADATA = """
        {"events": [
          {"topic":"orders.placed","type":"shop.OrderPlaced","records":["shop.OrderPlaced"],"keys":["shop.OrderPlaced.orderId"],
           "consumers":[{"source":"shop.Billing#on","group":null,"concurrency":2,"attempts":3},
                        {"source":"shop.Audit#on","group":"audit","concurrency":1,"attempts":5}]},
          {"topic":"shipments","type":"shop.Shipment","records":["shop.Shipment.Sent","shop.Shipment.Delivered"],"keys":[],"consumers":[]}
         ],
         "schemas": {"shop.OrderPlaced":[{"name":"orderId","type":"java.util.UUID","required":true}],
                     "shop.Shipment.Sent":[{"name":"parcel","type":"java.lang.String","required":true}],
                     "shop.Shipment.Delivered":[{"name":"parcel","type":"java.lang.String","required":true}]},
         "unions": {"shop.Shipment":["shop.Shipment.Sent","shop.Shipment.Delivered"]}}
        """;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> doc() {
        Map<String, Object> metadata = (Map<String, Object>) Json.parse(METADATA);
        assertTrue(AsyncApiBuilder.hasEvents(List.of(metadata)));
        return (Map<String, Object>) Json.parse(AsyncApiBuilder.build(List.of(metadata),
            new AsyncApiBuilder.App("shop", "1.2.0", "b1:9092, b2:9092", "shop", false)));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachTopicIsAChannelWithItsMessage() {
        Map<String, Object> doc = doc();
        assertEquals("3.0.0", doc.get("asyncapi"));
        assertEquals(Map.of("title", "shop", "version", "1.2.0"), doc.get("info"));
        Map<String, Object> servers = (Map<String, Object>) doc.get("servers");
        assertEquals(Map.of("host", "b2:9092", "protocol", "kafka"), servers.get("kafka-2"));

        Map<String, Object> channels = (Map<String, Object>) doc.get("channels");
        Map<String, Object> placed = (Map<String, Object>) channels.get("orders_placed");
        assertEquals("orders.placed", placed.get("address"), "the topic is the address; the id has no dots");
        assertEquals(Map.of("OrderPlaced", Map.of("$ref", "#/components/messages/OrderPlaced")), placed.get("messages"));
        assertEquals("orders.placed.dlt", ((Map<String, Object>) channels.get("orders_placed_dlt")).get("address"),
            "a consumed topic has its dead-letter channel");
        assertFalse(channels.containsKey("shipments_dlt"), "nothing consumes shipments here");

        Map<String, Object> messages = (Map<String, Object>) ((Map<String, Object>) doc.get("components")).get("messages");
        Map<String, Object> message = (Map<String, Object>) messages.get("OrderPlaced");
        assertEquals(Map.of("$ref", "#/components/schemas/OrderPlaced"), message.get("payload"));
        assertTrue(((Map<String, Object>) message.get("bindings")).containsKey("kafka"), "a keyed event documents its key");
        Map<String, Object> shipment = (Map<String, Object>) messages.get("Shipment");
        Map<String, Object> headers = (Map<String, Object>) ((Map<String, Object>) shipment.get("headers")).get("properties");
        assertEquals(List.of("Sent", "Delivered"), ((Map<String, Object>) headers.get("marlin-type")).get("enum"));
        Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) doc.get("components")).get("schemas");
        assertTrue(schemas.get("Shipment").toString().contains("oneOf"), schemas.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void consumersAreReceiveOperationsWithTheirGroup() {
        Map<String, Object> operations = (Map<String, Object>) doc().get("operations");
        assertEquals("send", ((Map<String, Object>) operations.get("sendOrderPlaced")).get("action"));
        Map<String, Object> billing = (Map<String, Object>) operations.get("receiveOrderPlaced_Billing_on");
        assertEquals("receive", billing.get("action"));
        assertEquals(Map.of("$ref", "#/channels/orders_placed"), billing.get("channel"));
        assertEquals(Map.of("kafka", Map.of("groupId", Map.of("type", "string", "enum", List.of("shop")))), billing.get("bindings"),
            "no group of its own: the app's");
        Map<String, Object> audit = (Map<String, Object>) operations.get("receiveOrderPlaced_Audit_on");
        assertTrue(audit.get("bindings").toString().contains("audit"));
        assertTrue(((String) audit.get("description")).contains("5 attempts, then orders.placed.dlt"), audit.toString());
    }

    @Test
    void anAppWithoutEventsHasNoDocument() {
        assertFalse(AsyncApiBuilder.hasEvents(List.of(Map.of("routes", List.of()))));
    }
}
