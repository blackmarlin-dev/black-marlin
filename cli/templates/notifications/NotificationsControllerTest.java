package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import {{basePkg}}.notifications.Announcement;
import dev.blackmarlin.notifications.Inbox;
import dev.blackmarlin.notifications.Notifications;
import dev.blackmarlin.notifications.Unread;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class NotificationsControllerTest {

    private static final TestUser ADA = TestUser.of("ada");

    @Test
    void aNotificationIsInTheInboxUntilRead(TestClient client, Notifications notifications) {
        var id = notifications.notify(ADA.subject(), new Announcement("Dark mode is here", "Turn it on in Settings.", null));

        var inbox = client.as(ADA).get("/notifications").json(Inbox.class);
        assertEquals("Dark mode is here", inbox.items().getFirst().title());
        assertEquals(1, inbox.unread());

        assertEquals(204, client.as(ADA).post("/notifications/" + id + "/read", Map.of()).status());
        assertEquals(new Unread(0), client.as(ADA).get("/notifications/unread").json(Unread.class));
        assertEquals(404, client.as(TestUser.of("eve")).post("/notifications/" + id + "/read", Map.of()).status());
    }
}
