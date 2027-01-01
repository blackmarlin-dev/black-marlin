package dev.blackmarlin.notifications;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.notifications.TestNotifications.Sent;
import dev.blackmarlin.notifications.app.AppModule;
import dev.blackmarlin.notifications.app.NewComment;
import dev.blackmarlin.notifications.app.OrderShipped;
import dev.blackmarlin.notifications.app.SecurityAlert;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestEvents;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestUser;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The notifications `marlin add notifications` writes, on Postgres in Docker, recording instead of sending. */
class NotificationsTest {

    private static TestApp app;
    private static Notifications notifications;

    @BeforeAll
    static void start() {
        app = TestApp.start(AppModule.class);
        notifications = app.get(Notifications.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    /** An account of its own for each test, so tests don't see each other's notifications. */
    private static TestUser user() {
        return TestUser.of("ada-" + UUID.randomUUID().toString().substring(0, 8));
    }

    private static List<Channel> channels(List<Sent> sent) {
        return sent.stream().map(Sent::channel).toList();
    }

    private static List<String> notSent(String account) {
        return notifications.recorded().notSent().stream().filter(n -> n.account().equals(account))
            .map(n -> n.channel() + ": " + n.reason()).toList();
    }

    /** Each delivery as "CHANNEL STATUS" or "CHANNEL STATUS reason". */
    static List<String> states(Notifications notifications, UUID id) {
        return notifications.deliveries(id).stream()
            .map(d -> d.channel() + " " + d.status() + (d.reason() == null ? "" : " " + d.reason())).toList();
    }

    private static DeliveryState state(UUID id, Channel channel) {
        return notifications.deliveries(id).stream().filter(d -> d.channel() == channel).findFirst().orElseThrow().status();
    }

    private static Preferences put(TestUser user, String path, Object body) {
        TestResponse response = app.client().as(user).put(path, body);
        assertEquals(200, response.status(), response.body());
        return response.json(Preferences.class);
    }

    @Test
    void aNotificationIsInTheInboxAndSentOnItsChannels() {
        TestUser ada = user();
        UUID id = notifications.notify(ada.subject(), new OrderShipped("1042", "DHL"));

        List<Sent> sent = notifications.recorded().sentTo(ada.subject());
        assertEquals(List.of(Channel.IN_APP, Channel.PUSH, Channel.EMAIL), channels(sent));
        assertEquals("Your order 1042 is on its way", sent.get(1).content().title());
        assertEquals(new OrderShipped("1042", "DHL"), sent.get(2).notification());

        Inbox inbox = app.client().as(ada).get("/notifications").json(Inbox.class);
        assertEquals(1, inbox.unread());
        InboxItem item = inbox.items().getFirst();
        assertEquals(id, item.id());
        assertEquals("order.shipped", item.type());
        assertEquals("Sent with DHL.", item.body());
        assertEquals("/orders/1042", item.link());
        assertEquals(Map.of("orderNumber", "1042", "carrier", "DHL"), item.data());
        assertNull(item.readAt());
        assertEquals(1, item.count());
        assertEquals(List.of("IN_APP SENT", "PUSH SENT", "EMAIL SENT"), states(notifications, id));
        assertEquals(Optional.of(DeliveryState.SENT), notifications.status(id));
    }

    @Test
    void aRolledBackNotificationIsNeitherKeptNorSent() {
        TestUser ada = user();
        assertThrows(IllegalStateException.class, () -> app.get(Db.class).inTransaction(() -> {
            notifications.notify(ada.subject(), new OrderShipped("1043", "DHL"));
            throw new IllegalStateException("the order couldn't be saved");
        }));
        assertEquals(List.of(), notifications.recorded().sentTo(ada.subject()));
        assertEquals(0, app.client().as(ada).get("/notifications").json(Inbox.class).items().size());
    }

    @Test
    void readingClearsTheCountAndOnlyTheOwnerCanRead() {
        TestUser ada = user();
        UUID first = notifications.notify(ada.subject(), new NewComment("Launch notes", "Grace"));
        notifications.notify(ada.subject(), new NewComment("Launch notes", "Linus"));

        TestResponse other = app.client().as(user()).post("/notifications/" + first + "/read", Map.of());
        assertEquals(404, other.status(), other.body());
        assertTrue(other.body().contains("No notification " + first + " in this account's inbox."), other.body());

        assertEquals(204, app.client().as(ada).post("/notifications/" + first + "/read", Map.of()).status());
        assertEquals(new Unread(1), app.client().as(ada).get("/notifications/unread").json(Unread.class));
        assertEquals(new Unread(0), app.client().as(ada).post("/notifications/read-all", Map.of()).json(Unread.class));
        assertEquals(0, notifications.unread(ada.subject()));
    }

    @Test
    void theInboxPagesNewestFirst() {
        TestUser ada = user();
        for (String author : List.of("Grace", "Linus", "Barbara")) {
            notifications.notify(ada.subject(), new NewComment("Launch notes", author));
        }
        Inbox first = app.client().as(ada).get("/notifications?limit=2").json(Inbox.class);
        assertEquals(List.of("Barbara commented on Launch notes", "Linus commented on Launch notes"),
            first.items().stream().map(InboxItem::title).toList());
        Inbox second = app.client().as(ada).get("/notifications?limit=2&before=" + first.next()).json(Inbox.class);
        assertEquals(List.of("Grace commented on Launch notes"), second.items().stream().map(InboxItem::title).toList());
        assertNull(second.next());

        TestResponse bad = app.client().as(ada).get("/notifications?before=nonsense");
        assertEquals(400, bad.status(), bad.body());
        assertTrue(bad.body().contains("The inbox cursor \\\"nonsense\\\" isn't one this app gave."), bad.body());
    }

    @Test
    void theAccountTurnsChannelsOffButNotForRequiredTypes() {
        TestUser ada = user();
        Preferences before = app.client().as(ada).get("/notifications/preferences").json(Preferences.class);
        assertEquals(List.of("comment.new", "message.new", "order.shipped", "security.sign-in"),
            before.types().stream().map(TypeSetting::type).toList());
        TypeSetting shipped = before.types().get(2);
        assertEquals("When an order leaves the warehouse", shipped.description());
        assertEquals(List.of(Frequency.INSTANT, Frequency.DAILY), shipped.frequencies());
        assertEquals(List.of(new ChannelSetting(Channel.PUSH, true, Frequency.INSTANT),
            new ChannelSetting(Channel.EMAIL, true, Frequency.INSTANT)), shipped.channels());

        Preferences after = put(ada, "/notifications/preferences",
            Map.of("channels", List.of(Map.of("type", "order.shipped", "channel", "PUSH", "on", false))));
        assertEquals(List.of(new ChannelSetting(Channel.PUSH, false, Frequency.INSTANT),
            new ChannelSetting(Channel.EMAIL, true, Frequency.INSTANT)), after.types().get(2).channels());
        notifications.notify(ada.subject(), new OrderShipped("1044", "UPS"));
        assertEquals(List.of(Channel.IN_APP, Channel.EMAIL), channels(notifications.recorded().sentTo(ada.subject())));
        assertEquals(List.of("PUSH: turned off for order.shipped"), notSent(ada.subject()));

        TestResponse required = app.client().as(ada).put("/notifications/preferences",
            Map.of("channels", List.of(Map.of("type", "security.sign-in", "channel", "PUSH", "on", false))));
        assertEquals(400, required.status(), required.body());
        assertTrue(required.body().contains("security.sign-in can't be turned off: the app needs every account to get it."),
            required.body());
        TestResponse unknown = app.client().as(ada).put("/notifications/preferences",
            Map.of("channels", List.of(Map.of("type", "order.lost", "channel", "PUSH", "on", false))));
        assertTrue(unknown.body().contains("There's no notification type order.lost. The app's types are: "), unknown.body());
    }

    @Test
    void aMutedKeySkipsEveryChannelButTheInbox() {
        TestUser ada = user();
        Preferences muted = put(ada, "/notifications/mutes", Map.of("key", "post:launch-notes"));
        assertEquals(List.of(new Mute("post:launch-notes", null)), muted.mutes());

        notifications.notify(ada.subject(), new NewComment("Launch notes", "Grace"), Delivery.key("post:launch-notes"));
        notifications.notify(ada.subject(), new SecurityAlert("Pixel 9"), Delivery.key("post:launch-notes"));
        assertEquals(List.of(Channel.IN_APP, Channel.IN_APP, Channel.PUSH), channels(notifications.recorded().sentTo(ada.subject())));
        assertEquals(List.of("PUSH: muted: post:launch-notes"), notSent(ada.subject()));
        assertEquals(1, notifications.unread(ada.subject()), "the alert replaced the comment with the same key");

        TestResponse unmuted = app.client().as(ada).delete("/notifications/mutes/post:launch-notes");
        assertEquals(List.of(), unmuted.json(Preferences.class).mutes());
    }

    @Test
    void quietHoursAndSnoozesHoldAllButUrgentTypes() {
        TestUser ada = user();
        LocalTime now = LocalTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MINUTES);
        put(ada, "/notifications/preferences", Map.of("timeZone", "UTC", "quietHours",
            List.of(Map.of("channel", "PUSH", "from", now.minusHours(1).toString(), "to", now.plusHours(1).toString()))));

        UUID held = notifications.notify(ada.subject(), new NewComment("Launch notes", "Grace"));
        notifications.notify(ada.subject(), new SecurityAlert("Pixel 9"));
        assertEquals(List.of(Channel.IN_APP, Channel.IN_APP, Channel.PUSH), channels(notifications.recorded().sentTo(ada.subject())));
        assertEquals(List.of("PUSH: held: quiet hours until " + now.plusHours(1)), notSent(ada.subject()));
        assertEquals(DeliveryState.QUEUED, state(held, Channel.PUSH));

        TestUser grace = user();
        Preferences snoozed = put(grace, "/notifications/snooze", Map.of("until", Instant.now().plusSeconds(3600).toString()));
        assertTrue(snoozed.snoozedUntil() != null);
        notifications.notify(grace.subject(), new NewComment("Launch notes", "Ada"));
        assertTrue(notSent(grace.subject()).getFirst().startsWith("PUSH: held: snoozed until "), notSent(grace.subject()).toString());
        assertNull(app.client().as(grace).delete("/notifications/snooze").json(Preferences.class).snoozedUntil());

        TestResponse same = app.client().as(ada).put("/notifications/preferences", Map.of("quietHours",
            List.of(Map.of("channel", "PUSH", "from", "22:00", "to", "22:00"))));
        assertTrue(same.body().contains("Quiet hours for PUSH start and end at 22:00."), same.body());
        TestResponse zone = app.client().as(ada).put("/notifications/preferences", Map.of("timeZone", "Lagos"));
        assertTrue(zone.body().contains("\\\"Lagos\\\" isn't a time zone. Use a name such as Africa/Lagos"), zone.body());
    }

    @Test
    void aPushOpenedOnTheDeviceIsReadEverywhere() {
        TestUser ada = user();
        UUID id = notifications.notify(ada.subject(), new NewComment("Launch notes", "Grace"));
        assertEquals(204, app.client().as(ada).post("/notifications/" + id + "/events", Map.of("receipt", "DELIVERED")).status());
        assertEquals(DeliveryState.DELIVERED, state(id, Channel.PUSH));
        assertEquals(204, app.client().as(ada).post("/notifications/" + id + "/events", Map.of("receipt", "OPENED")).status());
        assertEquals(DeliveryState.READ, state(id, Channel.PUSH));
        assertEquals(DeliveryState.READ, state(id, Channel.IN_APP));
        assertEquals(Optional.of(DeliveryState.READ), notifications.status(id));
        assertEquals(0, notifications.unread(ada.subject()));
        assertEquals(List.of(new Withdrawal(ada.subject(), null, List.of(id), 0)),
            notifications.recorded().withdrawn().stream().filter(w -> w.account().equals(ada.subject())).toList(),
            "the push is cleared from the account's other devices");

        UUID live = notifications.notify(ada.subject(), new NewComment("Launch notes", "Linus"));
        assertEquals(204, app.client().as(ada).post("/notifications/" + live + "/events",
            Map.of("receipt", "DELIVERED", "channel", "IN_APP")).status());
        assertEquals(DeliveryState.DELIVERED, state(live, Channel.IN_APP));
    }

    @Test
    void openAppsHearOfNewAndReadNotifications() throws Exception {
        TestUser ada = user();
        try (TestEvents live = app.client().as(ada).events("/notifications/live")) {
            assertEquals(new Unread(0), live.next("notification.unread").data(Unread.class));
            UUID id = notifications.notify(ada.subject(), new NewComment("Launch notes", "Grace"));
            @SuppressWarnings("unchecked")
            Map<String, Object> added = (Map<String, Object>) live.next("notification.new").json();
            assertEquals(1, ((Number) added.get("unread")).intValue());
            assertEquals("Grace commented on Launch notes", ((Map<?, ?>) added.get("item")).get("title"));
            notifications.read(ada.subject(), id);
            Map<?, ?> read = (Map<?, ?>) live.next("notification.read").json();
            assertEquals(id.toString(), read.get("id"));
            assertEquals(0, ((Number) read.get("unread")).intValue());
        }
    }

    @Test
    void aRecordThatIsntATypeNamesTheFix() {
        record Stray(String text) implements Notifiable {
            @Override
            public Content content(java.util.Locale locale) {
                return Content.of(text);
            }
        }
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> notifications.notify("ada", new Stray("hi")));
        assertTrue(e.getMessage().endsWith("isn't a notification type. Annotate it with @Notification(type = \"...\") and build with"
            + " marlin-processor, which registers it."), e.getMessage());
    }
}
