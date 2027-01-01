package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Frequency;
import dev.blackmarlin.notifications.GeneratedNotification;
import dev.blackmarlin.notifications.NotificationType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Notification types (ADR 0101): the generated _Notification classes, and the mistakes the build catches. */
class NotificationTypesTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.notifications.*;
        import java.net.URI;
        import java.util.Locale;
        """;

    private static final String SHIPPED = """
        @Notification(type = "order.shipped", description = "When an order leaves the warehouse",
                      channels = {Channel.PUSH, Channel.EMAIL}, emailTemplate = "notifications/order-shipped")
        public record OrderShipped(String orderNumber, String carrier) implements Notifiable {
            @Override
            public Content content(Locale locale) {
                return Content.of("Your order " + orderNumber + " is on its way");
            }
        }
        """;

    private static final String APP = "@Module\npublic final class AppModule {}";

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    private static String notification(String annotation, String name) {
        return annotation + "\npublic record " + name + "(String id) implements Notifiable {\n"
            + "    public Content content(Locale locale) { return Content.of(\"Hello\"); }\n}";
    }

    @Test
    void aNotificationGetsATypeTheBatteryFinds() throws Exception {
        Compilation c = compile("OrderShipped", SHIPPED, "AppModule", APP);
        c.assertSucceeded();
        assertTrue(c.resource("META-INF/services/dev.blackmarlin.notifications.GeneratedNotification")
            .contains("shop.OrderShipped_Notification"));
        NotificationType type = ((GeneratedNotification) c.load("shop.OrderShipped_Notification").getConstructor().newInstance()).type();
        assertEquals("order.shipped", type.type());
        assertEquals("When an order leaves the warehouse", type.description());
        assertEquals(List.of(Channel.PUSH, Channel.EMAIL), type.channels());
        assertEquals(List.of(Frequency.INSTANT, Frequency.DAILY), type.frequencies(), "the default choices");
        assertEquals("notifications/order-shipped", type.emailTemplate());
        assertEquals(c.load("shop.OrderShipped"), type.javaType());

        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"notifications\": [{\"type\":\"order.shipped\",\"record\":\"shop.OrderShipped\","
            + "\"description\":\"When an order leaves the warehouse\",\"channels\":[\"PUSH\",\"EMAIL\"],"
            + "\"frequencies\":[\"INSTANT\",\"DAILY\"],\"required\":false,"
            + "\"urgent\":false}]"), metadata);
        assertTrue(metadata.contains("\"shop.OrderShipped\":"), "the record's schema, for the TypeScript client: " + metadata);
    }

    @Test
    void aTypeOffersTheFrequenciesItNamesAndAnUrgentOneGoesAtOnce() throws Exception {
        Compilation c = compile("Comment", notification("@Notification(type = \"comment.new\", channels = Channel.EMAIL,"
                + " frequency = {Frequency.DAILY, Frequency.WEEKLY, Frequency.DAILY})", "Comment"),
            "Alert", notification("@Notification(type = \"security.alert\", urgent = true)", "Alert"), "AppModule", APP);
        c.assertSucceeded();
        NotificationType comment = ((GeneratedNotification) c.load("shop.Comment_Notification").getConstructor().newInstance()).type();
        assertEquals(List.of(Frequency.DAILY, Frequency.WEEKLY), comment.frequencies());
        assertEquals(Frequency.DAILY, comment.defaultFrequency());
        NotificationType alert = ((GeneratedNotification) c.load("shop.Alert_Notification").getConstructor().newInstance()).type();
        assertEquals(List.of(Frequency.INSTANT), alert.frequencies());
    }

    @Test
    void aTypeOffersAFrequency() {
        compile("Comment", notification("@Notification(type = \"comment.new\", frequency = {})", "Comment"), "AppModule", APP)
            .assertError("@Notification on Comment offers no frequency. Give one or more, the default first");
    }

    @Test
    void anUrgentTypeIsntGathered() {
        compile("Alert", notification("@Notification(type = \"security.alert\", urgent = true,"
                + " frequency = {Frequency.INSTANT, Frequency.DAILY})", "Alert"), "AppModule", APP)
            .assertError("@Notification on Alert is urgent, so it goes out at once, but its frequency offers DAILY. Give"
                + " frequency = Frequency.INSTANT, or remove urgent = true.");
    }

    @Test
    void aNotificationIsARecord() {
        compile("Shipped", "@Notification(type = \"order.shipped\")\npublic final class Shipped implements Notifiable {\n"
                + "    public Content content(Locale locale) { return Content.of(\"Hello\"); }\n}", "AppModule", APP)
            .assertError("@Notification goes on a record, whose fields are the notification's data. Make Shipped a record");
    }

    @Test
    void aNotificationSaysWhatItShows() {
        compile("Shipped", "@Notification(type = \"order.shipped\")\npublic record Shipped(String id) {}", "AppModule", APP)
            .assertError("@Notification record Shipped doesn't say what it shows. Add implements Notifiable");
    }

    @Test
    void aTypeIsLowercaseWords() {
        compile("Shipped", notification("@Notification(type = \"Order Shipped\")", "Shipped"), "AppModule", APP)
            .assertError("\"Order Shipped\" isn't a notification type. Use lowercase words joined by '.', '-' or '_'");
    }

    @Test
    void twoRecordsCantShareAType() {
        compile("Shipped", notification("@Notification(type = \"order.shipped\")", "Shipped"),
                "Dispatched", notification("@Notification(type = \"order.shipped\")", "Dispatched"), "AppModule", APP)
            .assertError("Two notification records have type order.shipped: shop.", "give one of them another @Notification(type = ...)");
    }

    @Test
    void anEmailTemplateNeedsTheEmailChannel() {
        compile("Shipped", notification("@Notification(type = \"order.shipped\", channels = Channel.PUSH,"
                + " emailTemplate = \"notifications/shipped\")", "Shipped"), "AppModule", APP)
            .assertError("has emailTemplate \"notifications/shipped\" but isn't sent by email. Add Channel.EMAIL");
    }
}
