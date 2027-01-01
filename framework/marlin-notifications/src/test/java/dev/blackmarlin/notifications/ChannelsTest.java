package dev.blackmarlin.notifications;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.firebase.FakeFirebase;
import dev.blackmarlin.firebase.InMemoryPushTokens;
import dev.blackmarlin.firebase.Push;
import dev.blackmarlin.firebase.PushMessage;
import dev.blackmarlin.mail.MailMessage;
import dev.blackmarlin.mail.Mailer;
import dev.blackmarlin.mail.MemoryTransport;
import dev.blackmarlin.notifications.app.AppModule;
import dev.blackmarlin.notifications.app.NewComment_Notification;
import dev.blackmarlin.notifications.app.OrderShipped;
import dev.blackmarlin.notifications.app.OrderShipped_Notification;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.testing.TestApp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Push through Firebase and email through marlin-mail, on the queue: what record-only mode replaces. */
class ChannelsTest {

    private static TestApp app;
    private static Db db;
    private static final FakeFirebase FIREBASE = FakeFirebase.project("demo-shop", "1");
    private static final InMemoryPushTokens TOKENS = new InMemoryPushTokens();
    private static final MemoryTransport MAIL = new MemoryTransport();
    private static Queues queues;
    private static Notifications notifications;

    @BeforeAll
    static void start() throws Exception {
        app = TestApp.start(AppModule.class);
        db = app.get(Db.class);
        Push push = FIREBASE.push().tokens(TOKENS).build();
        Mailer mailer = Mailer.builder().transport(MAIL).from("Shop <hello@shop.example>").build();
        queues = Queues.builder().build();
        queues.attach(List.of(), db);
        notifications = Notifications.builder(db).types(List.of(OrderShipped_Notification.TYPE, NewComment_Notification.TYPE))
            .push(push).mailer(mailer).emails(account -> Optional.of(account + "@example.com")).queues(queues).build();
        queues.onStart();
    }

    @AfterAll
    static void stop() {
        queues.onStop();
        app.close();
    }

    private static <T> T await(Supplier<T> value, java.util.function.Predicate<T> done) throws InterruptedException {
        long until = System.nanoTime() + 10_000_000_000L;
        T current = value.get();
        while (!done.test(current) && System.nanoTime() < until) {
            Thread.sleep(25);
            current = value.get();
        }
        return current;
    }

    @Test
    void eachChannelSendsThroughItsProvider() throws Exception {
        String ada = "ada-" + UUID.randomUUID();
        TOKENS.register(ada, "token-ada-phone", "android", Instant.now());
        UUID id = notifications.notify(ada, new OrderShipped("1042", "DHL"), Delivery.key("order:1042"));

        List<DeliveryStatus> deliveries = await(() -> notifications.deliveries(id),
            d -> d.size() == 2 && d.stream().allMatch(s -> s.status().equals("SENT")));
        assertEquals(List.of("SENT", "SENT"), deliveries.stream().map(DeliveryStatus::status).toList(), deliveries.toString());

        PushMessage pushed = FIREBASE.pushedTo("token-ada-phone").getLast();
        assertEquals("Your order 1042 is on its way", pushed.title());
        assertEquals("Sent with DHL.", pushed.body());
        assertEquals("order:1042", pushed.collapseKey());
        assertEquals(Map.of("notificationId", id.toString(), "type", "order.shipped", "link", "/orders/1042", "key", "order:1042"),
            pushed.data());

        MailMessage mail = MAIL.to(ada + "@example.com").getLast();
        assertEquals("Your order 1042 is on its way", mail.subject());
        assertEquals("Sent with DHL.\n\n/orders/1042", mail.text());
    }

    @Test
    void anAccountWithoutADeviceIsSkippedWithWhy() throws Exception {
        String grace = "grace-" + UUID.randomUUID();
        UUID id = notifications.notify(grace, new OrderShipped("1045", "DHL"));
        List<DeliveryStatus> deliveries = await(() -> notifications.deliveries(id),
            d -> d.stream().anyMatch(s -> s.channel() == Channel.PUSH && !s.status().equals("QUEUED")));
        assertTrue(deliveries.contains(new DeliveryStatus(Channel.PUSH, "SKIPPED", "no device: the account has no push token")),
            deliveries.toString());
    }

    @Test
    void aRolledBackOrderQueuesNothing() throws Exception {
        String linus = "linus-" + UUID.randomUUID();
        TOKENS.register(linus, "token-linus", "ios", Instant.now());
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            notifications.notify(linus, new OrderShipped("1046", "DHL"));
            throw new IllegalStateException("the order couldn't be saved");
        }));
        Thread.sleep(300);
        assertEquals(List.of(), FIREBASE.pushedTo("token-linus"));
        assertEquals(List.of(), MAIL.to(linus + "@example.com"));
    }

    @Test
    void recordingIsOnlyForTests() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> notifications.recorded());
        assertEquals("These notifications send for real, so nothing is recorded. Set marlin.notifications.record-only: true in"
            + " application-test.yml to record them instead.", e.getMessage());
    }
}
