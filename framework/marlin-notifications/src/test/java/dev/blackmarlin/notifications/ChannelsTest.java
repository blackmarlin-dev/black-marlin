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
import dev.blackmarlin.notifications.app.NewComment;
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
            d -> d.size() == 3 && d.stream().allMatch(s -> s.status() == DeliveryState.SENT));
        assertEquals(List.of("IN_APP SENT", "PUSH SENT", "EMAIL SENT"), NotificationsTest.states(notifications, id));

        PushMessage pushed = FIREBASE.pushedTo("token-ada-phone").getLast();
        assertEquals("Your order 1042 is on its way", pushed.title());
        assertEquals("Sent with DHL.", pushed.body());
        assertEquals("order:1042", pushed.collapseKey());
        assertEquals(Map.of("notificationId", id.toString(), "type", "order.shipped", "link", "/orders/1042", "key", "order:1042",
            "badge", "1"), pushed.data());
        assertEquals(Map.of("aps", Map.of("badge", 1L)), pushed.apns().get("payload"));

        MailMessage mail = MAIL.to(ada + "@example.com").getLast();
        assertEquals("Your order 1042 is on its way", mail.subject());
        assertEquals("Sent with DHL.\n\n/orders/1042", mail.text());
    }

    @Test
    void anAccountWithoutADeviceIsSkippedWithWhy() throws Exception {
        String grace = "grace-" + UUID.randomUUID();
        UUID id = notifications.notify(grace, new OrderShipped("1045", "DHL"));
        await(() -> notifications.deliveries(id), d -> d.stream().anyMatch(s -> s.channel() == Channel.PUSH));
        assertTrue(NotificationsTest.states(notifications, id).contains("PUSH SKIPPED no device: the account has no push token"),
            NotificationsTest.states(notifications, id).toString());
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
    void withdrawingClearsThePushFromTheAccountsDevices() throws Exception {
        String barbara = "barbara-" + UUID.randomUUID();
        TOKENS.register(barbara, "token-barbara", "android", Instant.now());
        UUID id = notifications.notify(barbara, new NewComment("Launch notes", "Grace"), Delivery.key("post:launch-notes"));
        await(() -> NotificationsTest.states(notifications, id), s -> s.contains("PUSH SENT"));

        assertEquals(1, notifications.withdraw(barbara, "post:launch-notes"));
        PushMessage clear = await(() -> FIREBASE.pushedTo("token-barbara").getLast(), p -> p.data().containsKey("withdraw"));
        assertEquals(Map.of("withdraw", "post:launch-notes", "badge", "0"), clear.data());
        assertEquals(null, clear.title(), "a silent push");
        assertEquals(Map.of("content-available", 1, "badge", 0L), ((Map<?, ?>) clear.apns().get("payload")).get("aps"));
    }

    @Test
    void anAddressThatBouncesStopsItsChannelUntilCleared() throws Exception {
        String ken = "ken-" + UUID.randomUUID();
        Notifications bouncing = Notifications.builder(db).types(List.of(OrderShipped_Notification.TYPE))
            .channel(Channel.EMAIL, message -> {
                throw new NotificationChannel.Bounced("550 5.1.1 <" + message.account() + "@example.com>: no such user", null);
            }).build();
        UUID first = bouncing.notify(ken, new OrderShipped("1047", "DHL"));
        await(() -> NotificationsTest.states(bouncing, first), s -> s.stream().anyMatch(d -> d.startsWith("EMAIL ")));
        assertEquals("EMAIL BOUNCED 550 5.1.1 <" + ken + "@example.com>: no such user", NotificationsTest.states(bouncing, first).get(2));

        UUID second = bouncing.notify(ken, new OrderShipped("1048", "DHL"));
        List<String> states = await(() -> NotificationsTest.states(bouncing, second), s -> s.stream().anyMatch(d -> d.startsWith("EMAIL ")));
        assertTrue(states.get(2).startsWith("EMAIL SKIPPED the account's EMAIL address bounced at "), states.toString());
        assertTrue(states.get(2).endsWith(". Fix it, then call notifications.clearBounce(account, Channel.EMAIL)."), states.toString());
        assertTrue(bouncing.clearBounce(ken, Channel.EMAIL));
    }

    @Test
    void anSmtpServerThatHasNoSuchMailboxIsABounceAndOtherRefusalsAreFailures() throws Exception {
        Mailer refusing = Mailer.builder().from("Shop <hello@shop.example>").transport(message -> {
            String reply = message.to().getFirst().email().startsWith("gone") ? "550 5.1.1 <gone@example.com>: Recipient address rejected:"
                + " User unknown in virtual mailbox table" : "552 5.3.4 Message size exceeds fixed limit";
            throw new dev.blackmarlin.mail.MailException("Couldn't send \"Your order\": the SMTP server answered " + reply
                + " It won't be retried.", true);
        }).build();
        Notifications mail = Notifications.builder(db).types(List.of(OrderShipped_Notification.TYPE)).mailer(refusing)
            .emails(account -> Optional.of(account.substring(0, account.indexOf('-')) + "@example.com")).build();
        UUID gone = mail.notify("gone-" + UUID.randomUUID(), new OrderShipped("1049", "DHL"));
        UUID big = mail.notify("big-" + UUID.randomUUID(), new OrderShipped("1050", "DHL"));
        List<String> goneStates = await(() -> NotificationsTest.states(mail, gone), s -> s.size() == 3);
        List<String> bigStates = await(() -> NotificationsTest.states(mail, big), s -> s.size() == 3);
        assertTrue(goneStates.get(2).startsWith("EMAIL BOUNCED Couldn't send \"Your order\": the SMTP server answered 550 5.1.1"),
            goneStates.toString());
        assertTrue(bigStates.get(2).startsWith("EMAIL FAILED Couldn't send \"Your order\": the SMTP server answered 552"),
            bigStates.toString());
    }

    @Test
    void aProviderThatSaysWhenToRetryIsRetriedThen() throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        Queues own = Queues.builder().build();
        own.attach(List.of(), db);
        Notifications retrying = Notifications.builder(db).types(List.of(NewComment_Notification.TYPE)).queues(own)
            .queue("notifications-retry").channel(Channel.PUSH, message -> {
                if (calls.incrementAndGet() == 1) {
                    throw new NotificationChannel.Failed("FCM answered 429 QUOTA_EXCEEDED", true, java.time.Duration.ofSeconds(1), null);
                }
                return "projects/demo-shop/messages/2";
            }).build();
        own.onStart();
        try {
            UUID id = retrying.notify("linus-" + UUID.randomUUID(), new NewComment("Launch notes", "Grace"));
            List<String> states = await(() -> NotificationsTest.states(retrying, id), s -> s.contains("PUSH SENT"));
            assertEquals(List.of("IN_APP SENT", "PUSH SENT"), states);
            assertEquals(2, calls.get());
        } finally {
            own.onStop();
        }
    }

    @Test
    void recordingIsOnlyForTests() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> notifications.recorded());
        assertEquals("These notifications send for real, so nothing is recorded. Set marlin.notifications.record-only: true in"
            + " application-test.yml to record them instead.", e.getMessage());
    }
}
