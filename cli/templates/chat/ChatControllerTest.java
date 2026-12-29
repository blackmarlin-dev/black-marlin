package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.chat.ChatMessage;
import dev.blackmarlin.chat.Conversation;
import dev.blackmarlin.chat.MessageSent;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestSocket;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class ChatControllerTest {

    private static final TestUser ADA = TestUser.of("ada");
    private static final TestUser BOB = TestUser.of("bob");

    @Test
    void aMessageReachesTheOtherMemberOnceAndIsInTheHistory(TestClient client) {
        var direct = client.as(ADA).post("/chat/conversations/direct", Map.of("with", BOB.subject()));
        assertEquals(200, direct.status(), direct.body());
        var id = direct.json(Conversation.class).id();

        try (TestSocket ada = client.as(ADA).socket("/chat"); TestSocket bob = client.as(BOB).socket("/chat")) {
            ada.send("send", Map.of("conversationId", id, "clientId", "c-1", "text", "see you at 6"));
            var sent = ada.waitFor("message.sent").data(MessageSent.class);
            assertEquals(1, sent.message().seq());
            assertEquals("see you at 6", bob.waitFor("message.new").data(ChatMessage.class).text());
        }

        var history = client.as(BOB).get("/chat/conversations/" + id + "/messages");
        assertEquals(1, history.json(ChatMessage[].class).length, history.body());
        assertEquals(404, client.as(TestUser.of("eve")).get("/chat/conversations/" + id + "/messages").status());
    }
}
