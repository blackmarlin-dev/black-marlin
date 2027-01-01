package dev.blackmarlin.notifications;

import static dev.blackmarlin.notifications.NotificationsTest.states;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.notifications.TestNotifications.Sent;
import dev.blackmarlin.notifications.app.AppModule;
import dev.blackmarlin.notifications.app.NewComment;
import dev.blackmarlin.notifications.app.NewComment_Notification;
import dev.blackmarlin.notifications.app.NewMessage;
import dev.blackmarlin.notifications.app.NewMessage_Notification;
import dev.blackmarlin.notifications.app.OrderShipped;
import dev.blackmarlin.notifications.app.OrderShipped_Notification;
import dev.blackmarlin.notifications.app.SecurityAlert;
import dev.blackmarlin.notifications.app.SecurityAlert_Notification;
import dev.blackmarlin.testing.TestApp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * Collapse, withdraw, delays, digests, caps and limits (ADR 0101, phase 2), recorded, on a clock
 * the tests move: {@code sendDue()} sends what's due, as the queue would on time.
 */
class GatheringTest {

    /** A clock the tests move. */
    static final class TestClock extends Clock {
        volatile Instant now;

        TestClock(Instant now) {
            this.now = now;
        }

        void set(String instant) {
            now = Instant.parse(instant);
        }

        void plus(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static TestApp app;
    private static final TestClock CLOCK = new TestClock(Instant.parse("2027-01-04T10:00:00Z"));
    private static Notifications notifications;

    @BeforeAll
    static void start() {
        app = TestApp.start(AppModule.class);
        notifications = Notifications.builder(app.get(Db.class)).recordOnly(true).clock(CLOCK).ratePerHour(5)
            .types(List.of(NewMessage_Notification.TYPE, NewComment_Notification.TYPE, OrderShipped_Notification.TYPE,
                SecurityAlert_Notification.TYPE))
            .build();
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    @BeforeEach
    void monday() {
        CLOCK.set("2027-01-04T10:00:00Z");
    }

    private static String account() {
        return "ada-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static List<Sent> sent(String account, Channel channel) {
        return notifications.recorded().sentTo(account).stream().filter(s -> s.channel() == channel).toList();
    }

    private static String error(Executable call) {
        try {
            call.execute();
        } catch (HttpStatusException e) {
            return e.getMessage();
        } catch (Throwable e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("no error");
    }

    @Test
    void aNewerNotificationWithTheSameKeyReplacesTheUnreadOne() {
        String ada = account();
        Delivery conversation = Delivery.key("conversation:7");
        UUID first = notifications.notify(ada, new NewMessage("Grace", "Lunch?"), conversation);
        notifications.notify(ada, new NewMessage("Grace", "At 1?"), conversation);
        UUID third = notifications.notify(ada, new NewMessage("Grace", "I'll book"), conversation);

        Inbox inbox = notifications.inbox(ada);
        assertEquals(1, inbox.items().size());
        assertEquals(1, inbox.unread(), "a key counts once for the badge");
        InboxItem item = inbox.items().getFirst();
        assertEquals(third, item.id());
        assertEquals(3, item.count());
        assertEquals("Grace: 3 new messages", item.title());

        List<Sent> pushes = sent(ada, Channel.PUSH);
        assertEquals(List.of(1, 2, 3), pushes.stream().map(Sent::count).toList());
        assertEquals(List.of(1L, 1L, 1L), pushes.stream().map(Sent::unread).toList(), "each push carries the badge");

        notifications.read(ada, third);
        assertEquals(0, notifications.unread(ada));
        notifications.notify(ada, new NewMessage("Grace", "Booked"), conversation);
        assertEquals(1, notifications.inbox(ada).items().getFirst().count(), "a read one isn't replaced");
        assertEquals(List.of("IN_APP READ", "PUSH SENT", "EMAIL SENT"), states(notifications, first));
    }

    @Test
    void aWithdrawnNotificationIsReadAndWhatsWaitingIsntSent() {
        String ada = account();
        UUID waiting = notifications.notify(ada, new NewMessage("Grace", "Lunch?"),
            Delivery.key("conversation:8").withDelay(Duration.ofSeconds(3)));
        assertEquals(1, notifications.unread(ada), "the inbox has it at once");
        assertEquals(List.of("IN_APP SENT", "PUSH QUEUED delayed until 2027-01-04T10:00:03Z",
            "EMAIL QUEUED delayed until 2027-01-04T10:00:03Z"), states(notifications, waiting));

        assertEquals(1, notifications.withdraw(ada, "conversation:8"));
        assertEquals(0, notifications.unread(ada));
        CLOCK.plus(Duration.ofSeconds(5));
        notifications.sendDue();
        assertEquals(List.of("IN_APP READ", "PUSH SKIPPED withdrawn", "EMAIL SKIPPED withdrawn"), states(notifications, waiting));
        assertEquals(List.of(), sent(ada, Channel.PUSH));
        assertEquals(List.of(), withdrawals(ada), "no push reached a device, so there's nothing to clear");

        notifications.notify(ada, new NewMessage("Grace", "Still on?"), Delivery.key("conversation:8"));
        notifications.withdraw(ada, "conversation:8");
        assertEquals(List.of(new Withdrawal(ada, "conversation:8", List.of(), 0)), withdrawals(ada));
    }

    @Test
    void aDelayedNotificationGoesWhenItsDelayIsOver() {
        String ada = account();
        UUID id = notifications.notify(ada, new OrderShipped("1042", "DHL"), Delivery.after(Duration.ofSeconds(3)));
        notifications.sendDue();
        assertEquals(List.of(), sent(ada, Channel.PUSH), "not yet");
        CLOCK.plus(Duration.ofSeconds(3));
        notifications.sendDue();
        assertEquals(1, sent(ada, Channel.PUSH).size());
        assertEquals(List.of("IN_APP SENT", "PUSH SENT", "EMAIL SENT"), states(notifications, id));
    }

    @Test
    void aDailyDigestGathersWhatsStillUnread() {
        String ada = account();
        notifications.update(ada, new PreferenceChanges(List.of(new ChannelChange("message.new", Channel.EMAIL, null,
            Frequency.DAILY)), null, "Africa/Lagos", null, LocalTime.of(18, 0), null));

        UUID lunch = notifications.notify(ada, new NewMessage("Grace", "Lunch?"));
        UUID read = notifications.notify(ada, new NewMessage("Linus", "Patch?"));
        UUID review = notifications.notify(ada, new NewMessage("Barbara", "Review?"));
        assertEquals(3, sent(ada, Channel.PUSH).size(), "push is still instant");
        assertEquals(List.of("IN_APP SENT", "PUSH SENT", "EMAIL QUEUED in the daily digest"), states(notifications, lunch));
        notifications.read(ada, read);

        CLOCK.set("2027-01-04T16:59:00Z");
        notifications.sendDue();
        assertEquals(List.of(), notifications.recorded().digests().stream().filter(d -> d.account().equals(ada)).toList());
        CLOCK.set("2027-01-04T17:00:00Z");
        notifications.sendDue();

        List<Sent> digests = notifications.recorded().digests().stream().filter(d -> d.account().equals(ada)).toList();
        assertEquals(1, digests.size());
        Sent digest = digests.getFirst();
        assertEquals(Channel.EMAIL, digest.channel());
        assertEquals("2 new notifications", digest.content().title());
        assertEquals("- Grace\n- Barbara", digest.content().body());
        assertEquals(List.of(lunch, review), digest.items().stream().map(InboxItem::id).toList());
        assertEquals("EMAIL SENT in a digest of 2", states(notifications, lunch).get(2));
        assertEquals("EMAIL SKIPPED read already", states(notifications, read).get(2));

        assertEquals(Frequency.DAILY, notifications.preferences(ada).types().stream().filter(t -> t.type().equals("message.new"))
            .findFirst().orElseThrow().channels().get(1).frequency());
        assertEquals("order.shipped can be sent INSTANT or DAILY, not HOURLY.", error(() -> notifications.update(ada,
            PreferenceChanges.channels(new ChannelChange("order.shipped", Channel.EMAIL, null, Frequency.HOURLY)))));
        assertEquals("security.sign-in can be sent INSTANT, not DAILY.", error(() -> notifications.update(ada,
            PreferenceChanges.channels(new ChannelChange("security.sign-in", Channel.PUSH, null, Frequency.DAILY)))));
    }

    @Test
    void weeklyAndHourlyDigestsGoAtTheirTimes() {
        String ada = account();
        notifications.update(ada, new PreferenceChanges(List.of(
            new ChannelChange("message.new", Channel.EMAIL, null, Frequency.WEEKLY),
            new ChannelChange("message.new", Channel.PUSH, null, Frequency.HOURLY)), null, null, null, null,
            java.time.DayOfWeek.FRIDAY));
        UUID id = notifications.notify(ada, new NewMessage("Grace", "Lunch?"));
        assertEquals(List.of("IN_APP SENT", "PUSH QUEUED in the hourly digest", "EMAIL QUEUED in the weekly digest"),
            states(notifications, id));

        CLOCK.set("2027-01-04T11:00:00Z");
        notifications.sendDue();
        assertEquals(1, sent(ada, Channel.PUSH).size(), "one notification goes as itself");
        assertEquals(List.of(), sent(ada, Channel.EMAIL));
        CLOCK.set("2027-01-08T08:00:00Z");
        notifications.sendDue();
        assertEquals(1, sent(ada, Channel.EMAIL).size(), "Friday at 08:00");
    }

    @Test
    void overTheCapTheRestOfTheDayGoesInTomorrowsDigest() {
        String ada = account();
        notifications.update(ada, new PreferenceChanges(null, null, null, List.of(new Cap(Channel.PUSH, 2)), null, null));
        for (String author : List.of("Grace", "Linus", "Barbara", "Ken")) {
            notifications.notify(ada, new NewComment("Launch notes", author));
        }
        UUID alert = notifications.notify(ada, new SecurityAlert("Pixel 9"));
        assertEquals(List.of("Grace commented on Launch notes", "Linus commented on Launch notes", "New sign-in on Pixel 9"),
            sent(ada, Channel.PUSH).stream().map(s -> s.content().title()).toList(), "urgent types go over the cap");
        assertEquals("PUSH SENT", states(notifications, alert).get(1));

        CLOCK.set("2027-01-05T07:59:00Z");
        notifications.sendDue();
        assertEquals(3, sent(ada, Channel.PUSH).size());
        CLOCK.set("2027-01-05T08:00:00Z");
        notifications.sendDue();
        Sent digest = sent(ada, Channel.PUSH).getLast();
        assertEquals("2 new notifications", digest.content().title());
        assertEquals(List.of(new Cap(Channel.PUSH, 2)), notifications.preferences(ada).caps());
        assertEquals("The inbox has no cap: it keeps every notification. Cap PUSH or EMAIL.", error(() ->
            notifications.update(ada, new PreferenceChanges(null, null, null, List.of(new Cap(Channel.IN_APP, 1)), null, null))));
    }

    @Test
    void whatQuietHoursHeldGoesTogetherWhenTheyEnd() {
        String ada = account();
        CLOCK.set("2027-01-04T23:00:00Z");
        notifications.update(ada, new PreferenceChanges(null, List.of(new QuietHours(Channel.PUSH, LocalTime.of(22, 0),
            LocalTime.of(7, 0))), "UTC", null, null, null));
        notifications.notify(ada, new NewComment("Launch notes", "Grace"));
        notifications.notify(ada, new NewComment("Launch notes", "Linus"));
        UUID stale = notifications.notify(ada, new NewComment("Launch notes", "Ken"), Delivery.defaults()
            .withTtl(Duration.ofHours(2)));
        assertEquals(List.of(), sent(ada, Channel.PUSH));

        CLOCK.set("2027-01-05T07:00:00Z");
        notifications.sendDue();
        Sent digest = sent(ada, Channel.PUSH).getFirst();
        assertEquals("2 new notifications", digest.content().title());
        assertEquals("- Grace commented on Launch notes\n- Linus commented on Launch notes", digest.content().body());
        assertEquals("PUSH EXPIRED its time to live ended at 2027-01-05T01:00:00Z", states(notifications, stale).get(1));
    }

    @Test
    void aBugCantSendAThousandPushes() {
        String ada = account();
        for (int i = 1; i <= 6; i++) {
            notifications.notify(ada, new OrderShipped(String.valueOf(1000 + i), "DHL"));
        }
        assertEquals(5, sent(ada, Channel.PUSH).size());
        assertEquals(6, notifications.inbox(ada).items().size(), "the inbox keeps them all");
        assertTrue(notifications.recorded().notSent().stream().anyMatch(n -> n.account().equals(ada) && n.channel() == Channel.PUSH
            && n.reason().equals("over the rate limit of 5 an hour for order.shipped on PUSH (marlin.notifications.rate.per-hour)")),
            notifications.recorded().notSent().toString());
    }

    private static List<Withdrawal> withdrawals(String account) {
        return notifications.recorded().withdrawn().stream().filter(w -> w.account().equals(account)).toList();
    }
}
