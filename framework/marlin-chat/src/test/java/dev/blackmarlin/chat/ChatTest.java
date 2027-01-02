package dev.blackmarlin.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.chat.Conversation.Role;
import dev.blackmarlin.chat.app.AppModule;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.storage.Storage;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestSocket;
import dev.blackmarlin.testing.TestUser;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The chat `marlin add chat` writes, on Postgres in Docker. */
class ChatTest {

    private static TestApp app;

    @BeforeAll
    static void start() {
        app = TestApp.start(AppModule.class);
    }

    @AfterAll
    static void stop() {
        app.close();
    }

    /** A user of its own for each test, so tests don't see each other's conversations. */
    private static TestUser user(String name) {
        return user(name, "t-main");
    }

    private static TestUser user(String name, String tenant) {
        return TestUser.of(name + "-" + UUID.randomUUID().toString().substring(0, 8)).claim("tenant", tenant);
    }

    private static String id(TestUser user) {
        return user.subject();
    }

    private static Conversation direct(TestUser me, TestUser them) {
        TestResponse response = app.client().as(me).post("/chat/conversations/direct", Map.of("with", id(them)));
        assertEquals(200, response.status(), response.body());
        return response.json(Conversation.class);
    }

    private static Conversation group(TestUser owner, String title, TestUser... members) {
        TestResponse response = app.client().as(owner).post("/chat/conversations",
            Map.of("title", title, "members", Arrays.stream(members).map(ChatTest::id).toList()));
        assertEquals(201, response.status(), response.body());
        return response.json(Conversation.class);
    }

    private static ChatMessage send(TestUser user, UUID conversation, String clientId, String text) {
        TestResponse response = app.client().as(user).post("/chat/conversations/" + conversation + "/messages",
            Map.of("clientId", clientId, "text", text));
        assertEquals(201, response.status(), response.body());
        return response.json(ChatMessage.class);
    }

    private static List<ChatMessage> history(TestUser user, UUID conversation) {
        TestResponse response = app.client().as(user).get("/chat/conversations/" + conversation + "/messages");
        assertEquals(200, response.status(), response.body());
        return Arrays.asList(response.json(ChatMessage[].class));
    }

    private static Conversation conversation(TestUser user, UUID id) {
        TestResponse response = app.client().as(user).get("/chat/conversations/" + id);
        assertEquals(200, response.status(), response.body());
        return response.json(Conversation.class);
    }

    private static List<ChatMember> members(TestUser user, UUID id) {
        return Arrays.asList(app.client().as(user).get("/chat/conversations/" + id + "/members").json(ChatMember[].class));
    }

    private static Role role(TestUser viewer, UUID id, TestUser member) {
        return members(viewer, id).stream().filter(m -> m.account().equals(id(member))).findFirst().orElseThrow().role();
    }

    private static ChatSync sync(TestUser user, String cursor) {
        TestResponse response = app.client().as(user).get("/chat/sync" + (cursor == null ? "" : "?since=" + cursor));
        assertEquals(200, response.status(), response.body());
        return response.json(ChatSync.class);
    }

    @Test
    void aPairHasOneDirectConversationAndOnlyItsMembersSeeIt() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        Conversation fromAda = direct(ada, bob);
        Conversation fromBob = direct(bob, ada);
        assertEquals(fromAda.id(), fromBob.id());
        assertEquals(Conversation.Kind.DIRECT, fromAda.kind());
        assertEquals(id(bob), fromAda.with());
        assertEquals(2, fromAda.members());

        TestResponse self = app.client().as(ada).post("/chat/conversations/direct", Map.of("with", id(ada)));
        assertEquals(400, self.status(), self.body());

        TestUser eve = user("eve");
        TestResponse peek = app.client().as(eve).get("/chat/conversations/" + fromAda.id() + "/messages");
        assertEquals(404, peek.status(), "an id alone gives nothing");
        assertTrue(peek.body().contains("There's no conversation"), peek.body());
    }

    @Test
    void aMessageIsStoredOnceHoweverOftenItsSent() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        try (TestSocket adaSocket = app.client().as(ada).socket("/chat");
             TestSocket bobSocket = app.client().as(bob).socket("/chat")) {
            adaSocket.send("send", Map.of("conversationId", id, "clientId", "c-1", "text", "see you at 6"));
            MessageSent sent = adaSocket.waitFor("message.sent").data(MessageSent.class);
            assertEquals("c-1", sent.clientId());
            assertEquals(1, sent.message().seq());
            ChatMessage arrived = bobSocket.waitFor("message.new").data(ChatMessage.class);
            assertEquals(sent.message().id(), arrived.id());
            assertEquals("see you at 6", arrived.text());

            // The answer was lost, so the client sends again with the same id.
            adaSocket.send("send", Map.of("conversationId", id, "clientId", "c-1", "text", "see you at 6"));
            assertEquals(sent.message().id(), adaSocket.waitFor("message.sent").data(MessageSent.class).message().id());
            adaSocket.send("send", Map.of("conversationId", id, "clientId", "c-2", "text", "or 7"));
            assertEquals(2, bobSocket.waitFor("message.new").data(ChatMessage.class).seq(),
                "bob got the retry's message once: the next one is seq 2");
        }
        assertEquals(List.of("see you at 6", "or 7"), history(bob, id).stream().map(ChatMessage::text).toList());

        TestResponse tooLong = app.client().as(ada).post("/chat/conversations/" + id + "/messages",
            Map.of("clientId", "c-3", "text", "x".repeat(4001)));
        assertEquals(400, tooLong.status());
        assertTrue(tooLong.body().contains("marlin.chat.max-length"), tooLong.body());
    }

    @Test
    void deliveredAndReadMoveTheSendersTicksAndTheUnreadCount() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        send(ada, id, "c-1", "hello");
        send(ada, id, "c-2", "are you there?");
        assertEquals(2, conversation(bob, id).unread());
        assertEquals(0, conversation(ada, id).unread(), "your own messages aren't unread");

        try (TestSocket adaSocket = app.client().as(ada).socket("/chat");
             TestSocket bobPhone = app.client().as(bob).socket("/chat");
             TestSocket bobLaptop = app.client().as(bob).socket("/chat")) {
            bobPhone.send("delivered", Map.of("conversationId", id, "seq", 2));
            assertEquals(new ReceiptMoved(id, 2), adaSocket.waitFor("message.delivered").data(ReceiptMoved.class));
            bobPhone.send("read", Map.of("conversationId", id, "seq", 1));
            assertEquals(new ReceiptMoved(id, 1), adaSocket.waitFor("message.read").data(ReceiptMoved.class));
            assertEquals(new ConversationRead(id, 1, 1), bobLaptop.waitFor("conversation.read").data(ConversationRead.class));
        }
        Conversation seenByAda = conversation(ada, id);
        assertEquals(2, seenByAda.othersDeliveredUpTo());
        assertEquals(1, seenByAda.othersReadUpTo());
        assertEquals(1, conversation(bob, id).unread());

        // Numbers only go forward.
        app.get(Chat.class).read(id(bob), new UpTo(id, 0));
        assertEquals(1, conversation(ada, id).othersReadUpTo());
    }

    @Test
    void someoneWhoHidesTheirReadsDoesntSeeOthers() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        ChatMessage hello = send(ada, id, "c-1", "hello");
        assertEquals(200, app.client().as(bob).put("/chat/settings", Map.of("showReadReceipts", false)).status());
        app.get(Chat.class).read(id(bob), new UpTo(id, 1));

        assertEquals(0, conversation(bob, id).unread(), "bob's reads still clear his unread count");
        Conversation seenByAda = conversation(ada, id);
        assertEquals(1, seenByAda.othersDeliveredUpTo(), "reading delivers");
        assertNull(seenByAda.othersReadUpTo(), "ada can't see bob's read");
        List<Receipt> receipts = Arrays.asList(app.client().as(ada)
            .get("/chat/conversations/" + id + "/messages/" + hello.id() + "/receipts").json(Receipt[].class));
        assertEquals(List.of(new Receipt(id(bob), true, null)), receipts);

        send(bob, id, "b-1", "hi");
        app.get(Chat.class).read(id(ada), new UpTo(id, 2));
        assertNull(conversation(bob, id).othersReadUpTo(), "and bob can't see ada's");
    }

    @Test
    void aGroupHasOneOwnerAndAdminsWhoManageMembers() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        TestUser dan = user("dan");
        UUID id = group(ada, "Book club", bob, cy).id();
        assertEquals(Role.OWNER, role(bob, id, ada));
        String members = "/chat/conversations/" + id + "/members";

        assertEquals(403, app.client().as(bob).post(members, Map.of("account", id(dan))).status(),
            "a member can't add members");
        assertEquals(200, app.client().as(ada).send("PATCH", members + "/" + id(bob), Map.of("role", "ADMIN")).status());
        assertEquals(201, app.client().as(bob).post(members, Map.of("account", id(dan))).status(), "an admin can");
        assertEquals(403, app.client().as(bob).send("PATCH", members + "/" + id(cy), Map.of("role", "ADMIN")).status(),
            "only the owner makes admins");
        assertEquals(403, app.client().as(bob).delete(members + "/" + id(ada)).status(), "nobody removes the owner");
        assertEquals(400, app.client().as(ada).post(members, Map.of("account", id(cy), "role", "OWNER")).status());

        // A second admin, then the owner hands the group to bob and stays as an admin.
        assertEquals(200, app.client().as(ada).send("PATCH", members + "/" + id(cy), Map.of("role", "ADMIN")).status());
        assertEquals(200, app.client().as(ada).send("PATCH", members + "/" + id(bob), Map.of("role", "OWNER")).status());
        assertEquals(Role.OWNER, role(cy, id, bob));
        assertEquals(Role.ADMIN, role(cy, id, ada));
        assertEquals(1, members(cy, id).stream().filter(m -> m.role() == Role.OWNER).count());

        // The owner leaves: the earliest admin takes over.
        assertEquals(204, app.client().as(bob).delete(members + "/" + id(bob)).status());
        assertEquals(Role.OWNER, role(cy, id, ada));
        assertEquals(404, app.client().as(bob).get("/chat/conversations/" + id + "/messages").status(),
            "someone who left sees nothing");
        List<ChatMessage.Type> notes = history(cy, id).stream().map(ChatMessage::type).toList();
        assertEquals(List.of(ChatMessage.Type.CREATED, ChatMessage.Type.ROLE, ChatMessage.Type.ADDED, ChatMessage.Type.ROLE,
            ChatMessage.Type.ROLE, ChatMessage.Type.LEFT, ChatMessage.Type.ROLE), notes);
    }

    @Test
    void someoneAddedLaterSeesFromWhenTheyJoined() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID id = group(ada, "Plans", bob).id();
        send(ada, id, "c-1", "before cy");
        try (TestSocket cySocket = app.client().as(cy).socket("/chat")) {
            assertEquals(201, app.client().as(ada).post("/chat/conversations/" + id + "/members",
                Map.of("account", id(cy))).status());
            Conversation arrived = cySocket.waitFor("conversation.new").data(Conversation.class);
            assertEquals(id, arrived.id());
            assertEquals(1, arrived.unread(), "the note that cy was added is cy's first message, and unread");
        }
        List<ChatMessage> seen = history(cy, id);
        assertEquals(List.of(ChatMessage.Type.ADDED), seen.stream().map(ChatMessage::type).toList());
        assertEquals(id(cy), seen.getFirst().about());
    }

    @Test
    void typingReachesTheOthersAtMostEveryThreeSeconds() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        try (TestSocket adaSocket = app.client().as(ada).socket("/chat");
             TestSocket bobSocket = app.client().as(bob).socket("/chat")) {
            adaSocket.send("typing", Map.of("conversationId", id));
            adaSocket.send("typing", Map.of("conversationId", id));
            adaSocket.send("send", Map.of("conversationId", id, "clientId", "c-1", "text", "done"));
            assertEquals(new TypingNotice(id, id(ada)), bobSocket.waitFor("chat.typing").data(TypingNotice.class));
            TestSocket.Message next = bobSocket.next();
            while (next.type().startsWith("presence.")) {
                next = bobSocket.next();
            }
            assertEquals("message.new", next.type(), "the second typing within 3 seconds wasn't sent");
        }
    }

    @Test
    void membersShowWhoIsOnlineAndWhenTheOthersWereLastSeen() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        try (TestSocket adaSocket = app.client().as(ada).socket("/chat")) {
            adaSocket.waitFor("presence.state");
            try (TestSocket bobSocket = app.client().as(bob).socket("/chat")) {
                bobSocket.waitFor("presence.state");
                adaSocket.waitFor("presence.joined");
                ChatMember online = members(ada, id).stream().filter(m -> m.account().equals(id(bob))).findFirst()
                    .orElseThrow();
                assertTrue(online.online());
                assertEquals("online", online.status());
            }
            adaSocket.waitFor("presence.left");
        }
        ChatMember offline = members(ada, id).stream().filter(m -> m.account().equals(id(bob))).findFirst().orElseThrow();
        assertFalse(offline.online());
        for (int i = 0; i < 50 && offline.lastSeen() == null; i++) {
            sleep(100);
            offline = members(ada, id).stream().filter(m -> m.account().equals(id(bob))).findFirst().orElseThrow();
        }
        assertNotNull(offline.lastSeen(), "last seen is written when the last connection closes");
    }

    @Test
    void aSyncCatchesUpAcrossConversationsAndPages() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID withBob = direct(ada, bob).id();
        UUID withCy = direct(cy, bob).id();
        ChatSync first = sync(bob, null);
        assertEquals(2, first.conversations().size());
        assertTrue(first.messages().isEmpty());

        // While bob is offline: five messages in two conversations, more than a page of three.
        for (int i = 1; i <= 3; i++) {
            send(ada, withBob, "a-" + i, "ada " + i);
        }
        send(cy, withCy, "c-1", "cy 1");
        send(cy, withCy, "c-2", "cy 2");

        ChatSync page1 = sync(bob, first.cursor());
        assertTrue(page1.more());
        assertEquals(3, page1.messages().size());
        assertEquals(2, page1.conversations().size(), "conversations come with the first page");
        ChatSync page2 = sync(bob, page1.cursor());
        assertFalse(page2.more());
        assertEquals(2, page2.messages().size());
        List<String> texts = new java.util.ArrayList<>();
        page1.messages().forEach(m -> texts.add(m.text()));
        page2.messages().forEach(m -> texts.add(m.text()));
        assertEquals(List.of("ada 1", "ada 2", "ada 3", "cy 1", "cy 2"), texts.stream().sorted().toList());

        ChatSync quiet = sync(bob, page2.cursor());
        assertTrue(quiet.messages().isEmpty(), quiet.toString());
        assertTrue(quiet.conversations().isEmpty(), quiet.toString());

        TestResponse forged = app.client().as(bob).get("/chat/sync?since=not-a-cursor");
        assertEquals(400, forged.status());
        assertTrue(forged.body().contains("isn't one this app gave"), forged.body());
    }

    @Test
    void aMessageThatCommitsLateIsntMissedBySync() throws Exception {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID withAda = direct(ada, bob).id();
        UUID withCy = direct(cy, bob).id();
        String cursor = sync(bob, null).cursor();
        Chat chat = app.get(Chat.class);
        Db db = app.get(Db.class);

        // Ada's message is written first but committed last.
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<Void> slow = CompletableFuture.runAsync(() -> db.inTransaction(tx -> {
            chat.send(id(ada), withAda, new NewMessage("late", "written first"));
            written.countDown();
            await(commit);
            return null;
        }));
        assertTrue(written.await(10, TimeUnit.SECONDS));
        send(cy, withCy, "c-1", "committed first");

        ChatSync before = sync(bob, cursor);
        assertEquals(List.of("committed first"), before.messages().stream().map(ChatMessage::text).toList());
        commit.countDown();
        slow.get(10, TimeUnit.SECONDS);

        ChatSync after = sync(bob, before.cursor());
        List<String> texts = after.messages().stream().map(ChatMessage::text).toList();
        assertTrue(texts.contains("written first"), "the late message comes in the next sync: " + texts);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // Phase 2: replies, mentions, edits, deletes, reactions and files

    private static TestResponse sendBody(TestUser user, UUID conversation, Map<String, Object> body) {
        return app.client().as(user).post("/chat/conversations/" + conversation + "/messages", body);
    }

    private static ChatMessage only(List<ChatMessage> messages, UUID id) {
        return messages.stream().filter(m -> m.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void aReplyQuotesItsMessageAndAMentionCountsForTheMember() throws Exception {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID id = group(ada, "Five-a-side", bob, cy).id();
        ChatMessage ask = send(ada, id, "a-1", "Who's in for 6?");

        TestResponse reply = sendBody(bob, id, Map.of("clientId", "b-1", "text", "Me, and Ada said she'd bring the ball",
            "replyTo", ask.id(), "mentions", List.of(id(ada), id(ada))));
        assertEquals(201, reply.status(), reply.body());
        ChatMessage seen = only(history(cy, id), reply.json(ChatMessage.class).id());
        assertEquals(ask.id(), seen.replyTo().id());
        assertEquals("Who's in for 6?", seen.replyTo().text());
        assertEquals(id(ada), seen.replyTo().sender());
        assertEquals(List.of(id(ada)), seen.mentions());

        Conversation forAda = conversation(ada, id);
        assertEquals(1, forAda.unread());
        assertEquals(1, forAda.mentions());
        assertEquals(0, conversation(cy, id).mentions());
        try (TestSocket socket = app.client().as(ada).socket("/chat")) {
            socket.send("read", Map.of("conversationId", id, "seq", seen.seq()));
            socket.waitFor("conversation.read");
        }
        assertEquals(0, conversation(ada, id).mentions());

        TestUser eve = user("eve");
        TestResponse outsider = sendBody(bob, id, Map.of("clientId", "b-2", "text", "hi", "mentions", List.of(id(eve))));
        assertEquals(400, outsider.status(), outsider.body());
        assertTrue(outsider.body().contains("isn't a member of this conversation, so the message can't mention them"),
            outsider.body());
        UUID elsewhere = send(ada, direct(ada, bob).id(), "a-2", "elsewhere").id();
        TestResponse wrongReply = sendBody(bob, id, Map.of("clientId", "b-3", "text", "hi", "replyTo", elsewhere));
        assertEquals(404, wrongReply.status(), wrongReply.body());
        assertTrue(wrongReply.body().contains("in this conversation to reply to"), wrongReply.body());
    }

    @Test
    void theSenderEditsWithinTheWindowAndTheOldTextIsKept() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        ChatMessage sent = send(ada, id, "a-1", "see you at 6");
        try (TestSocket bobSocket = app.client().as(bob).socket("/chat")) {
            TestResponse edited = app.client().as(ada).send("PATCH", "/chat/conversations/" + id + "/messages/" + sent.id(),
                Map.of("text", "see you at 7"));
            assertEquals(200, edited.status(), edited.body());
            assertEquals("see you at 7", edited.json(ChatMessage.class).text());
            assertNotNull(edited.json(ChatMessage.class).editedAt());
            MessageEdited told = bobSocket.waitFor("message.edited").data(MessageEdited.class);
            assertEquals(sent.id(), told.messageId());
            assertEquals("see you at 7", told.text());
        }
        assertEquals("see you at 7", only(history(bob, id), sent.id()).text());
        Db db = app.get(Db.class);
        assertEquals(List.of("see you at 6"), db.query("select text from chat_message_versions where message_id = ?",
            row -> row.getString("text"), sent.id()));

        TestResponse notTheirs = app.client().as(bob).send("PATCH", "/chat/conversations/" + id + "/messages/" + sent.id(),
            Map.of("text", "see you at 8"));
        assertEquals(403, notTheirs.status(), notTheirs.body());

        AppModule.CLOCK.advance(Duration.ofMinutes(16));
        TestResponse late = app.client().as(ada).send("PATCH", "/chat/conversations/" + id + "/messages/" + sent.id(),
            Map.of("text", "see you at 9"));
        assertEquals(403, late.status(), late.body());
        assertTrue(late.body().contains("Messages can be edited for 15 minutes after they're sent"
            + " (marlin.chat.edit-window), and this one was sent 16 minutes ago."), late.body());
    }

    @Test
    void deletingForEveryoneLeavesAPlaceholderAndHidingIsForOneAccount() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID id = group(ada, "Book club", bob, cy).id();
        ChatMessage first = send(bob, id, "b-1", "chapter 3 spoilers");
        ChatMessage second = send(bob, id, "b-2", "chapter 4 spoilers");
        String cursor = sync(cy, null).cursor();

        try (TestSocket adaSocket = app.client().as(ada).socket("/chat")) {
            assertEquals(204, app.client().as(bob).delete("/chat/conversations/" + id + "/messages/" + first.id()).status());
            MessageDeleted told = adaSocket.waitFor("message.deleted").data(MessageDeleted.class);
            assertEquals(first.seq(), told.seq());
            assertEquals(id(bob), told.by());
        }
        ChatMessage placeholder = only(history(cy, id), first.id());
        assertNull(placeholder.text());
        assertNotNull(placeholder.deletedAt());
        assertEquals(first.seq(), placeholder.seq());

        TestResponse notTheirs = app.client().as(cy).delete("/chat/conversations/" + id + "/messages/" + second.id());
        assertEquals(403, notTheirs.status(), notTheirs.body());
        assertTrue(notTheirs.body().contains("Only the sender, or the group's owner and admins, delete a message for"
            + " everyone."), notTheirs.body());

        ChatMessage third = send(bob, id, "b-3", "chapter 5 spoilers");
        AppModule.CLOCK.advance(Duration.ofMinutes(16));
        TestResponse late = app.client().as(bob).delete("/chat/conversations/" + id + "/messages/" + third.id());
        assertEquals(403, late.status(), late.body());
        assertTrue(late.body().contains("Delete it for yourself instead: POST /chat/conversations/" + id + "/messages/"
            + third.id() + "/hide."), late.body());
        assertEquals(204, app.client().as(ada).delete("/chat/conversations/" + id + "/messages/" + third.id()).status(),
            "the owner deletes at any time");

        assertEquals(204, app.client().as(cy).post("/chat/conversations/" + id + "/messages/" + second.id() + "/hide",
            null).status());
        assertTrue(history(cy, id).stream().noneMatch(m -> m.id().equals(second.id())));
        assertEquals("chapter 4 spoilers", only(history(bob, id), second.id()).text());
        ChatSync later = sync(cy, cursor);
        assertEquals(List.of(second.id()), later.hidden());
        assertTrue(later.messages().stream().noneMatch(m -> m.id().equals(second.id())));
    }

    @Test
    void reactionsAreCountedPerEmojiAndToldToMembers() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        ChatMessage sent = send(ada, id, "a-1", "we won!");
        String reactions = "/chat/conversations/" + id + "/messages/" + sent.id() + "/reactions";
        String cursor = sync(bob, null).cursor();
        try (TestSocket adaSocket = app.client().as(ada).socket("/chat")) {
            assertEquals(204, app.client().as(bob).post(reactions, Map.of("emoji", "🎉")).status());
            ReactionChanged told = adaSocket.waitFor("message.reaction").data(ReactionChanged.class);
            assertEquals(new ReactionChanged(id, sent.id(), sent.seq(), id(bob), "🎉", true, 1), told);
        }
        assertEquals(204, app.client().as(bob).post(reactions, Map.of("emoji", "🎉")).status(), "a repeat is no change");
        assertEquals(204, app.client().as(ada).post(reactions, Map.of("emoji", "🎉")).status());
        assertEquals(List.of(new Reaction("🎉", 2, true)), only(history(bob, id), sent.id()).reactions());
        assertTrue(sync(bob, cursor).messages().stream().anyMatch(m -> m.id().equals(sent.id())),
            "a reaction brings the message back in a sync");

        String emoji = URLEncoder.encode("🎉", StandardCharsets.UTF_8);
        assertEquals(204, app.client().as(bob).delete(reactions + "/" + emoji).status());
        assertEquals(List.of(new Reaction("🎉", 1, false)), only(history(bob, id), sent.id()).reactions());

        TestResponse spaced = app.client().as(bob).post(reactions, Map.of("emoji", "thumbs up"));
        assertEquals(400, spaced.status(), spaced.body());
        Conversation club = group(ada, "Club", bob);
        UUID created = history(ada, club.id()).getFirst().id();
        TestResponse note = app.client().as(bob).post("/chat/conversations/" + club.id() + "/messages/" + created
            + "/reactions", Map.of("emoji", "👍"));
        assertEquals(400, note.status(), note.body());
        assertTrue(note.body().contains("Notes about the conversation can't have reactions."), note.body());
    }

    @Test
    void filesAreCheckedSentOnceAndServedOnlyToMembers() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser eve = user("eve");
        UUID id = direct(ada, bob).id();
        String uploads = "/chat/conversations/" + id + "/attachments";

        TestResponse uploaded = app.client().as(ada).postForm(uploads,
            Map.of("file", TestClient.file("notes.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8))));
        assertEquals(201, uploaded.status(), uploaded.body());
        Attachment file = uploaded.json(Attachment.class);
        assertEquals("notes.txt", file.name());
        assertEquals(5, file.size());
        assertEquals(404, app.client().as(bob).get(uploads + "/" + file.id()).status(), "not sent yet");

        TestResponse sent = sendBody(ada, id, Map.of("clientId", "a-1", "attachments", List.of(file.id())));
        assertEquals(201, sent.status(), sent.body());
        ChatMessage message = sent.json(ChatMessage.class);
        assertNull(message.text());
        assertEquals(List.of(file), message.attachments());
        assertEquals(List.of(file), only(history(bob, id), message.id()).attachments());
        TestResponse download = app.client().as(bob).get(uploads + "/" + file.id());
        assertEquals(200, download.status(), download.body());
        assertEquals("hello", download.body());
        assertEquals(404, app.client().as(eve).get(uploads + "/" + file.id()).status());

        TestResponse twice = sendBody(ada, id, Map.of("clientId", "a-2", "attachments", List.of(file.id())));
        assertEquals(409, twice.status(), twice.body());
        TestResponse zip = app.client().as(ada).postForm(uploads,
            Map.of("file", TestClient.file("all.zip", "application/zip", new byte[] {0x50, 0x4b, 3, 4})));
        assertEquals(400, zip.status(), zip.body());
        assertTrue(zip.body().contains("Files of type application/zip can't be sent here."
            + " marlin.chat.attachments.types allows image/*, text/plain."), zip.body());
        TestResponse big = app.client().as(ada).postForm(uploads,
            Map.of("file", TestClient.file("big.txt", "text/plain", "x".repeat(3 * 1024).getBytes(StandardCharsets.UTF_8))));
        assertEquals(400, big.status(), big.body());
        assertTrue(big.body().contains("The file is 3 KB; the most is 2 KB (marlin.chat.attachments.max-size)."),
            big.body());

        // A signed link: the client uploads straight to storage, then sends.
        TestResponse link = app.client().as(bob).post(uploads + "/links",
            Map.of("name", "plan.txt", "contentType", "text/plain", "size", 4));
        assertEquals(201, link.status(), link.body());
        AttachmentUpload upload = link.json(AttachmentUpload.class);
        assertEquals("PUT", upload.upload().method());
        TestResponse early = sendBody(bob, id, Map.of("clientId", "b-1", "attachments", List.of(upload.attachment().id())));
        assertEquals(409, early.status(), early.body());
        assertTrue(early.body().contains("hasn't been uploaded yet"), early.body());
        Storage storage = app.get(Storage.class);
        String key = "chat/" + id + "/" + upload.attachment().id();
        storage.put(key, "plan".getBytes(StandardCharsets.UTF_8), "text/plain");
        TestResponse late = sendBody(bob, id, Map.of("clientId", "b-1", "text", "the plan",
            "attachments", List.of(upload.attachment().id())));
        assertEquals(201, late.status(), late.body());
        assertEquals(4, late.json(ChatMessage.class).attachments().getFirst().size());

        assertEquals(204, app.client().as(bob).delete("/chat/conversations/" + id + "/messages/"
            + late.json(ChatMessage.class).id()).status());
        assertFalse(storage.exists(key), "deleting the message deletes its files");
        assertEquals(404, app.client().as(ada).get(uploads + "/" + upload.attachment().id()).status());
    }

    // Phase 3: threads, pins, blocks, reports, search, limits, keeping and forgetting

    private static TestResponse patch(TestUser user, String path, Object body) {
        return app.client().as(user).send("PATCH", path, body);
    }

    private static List<ChatMessage> search(TestUser user, String query) {
        TestResponse response = app.client().as(user).get("/chat/search?q="
            + URLEncoder.encode(query, StandardCharsets.UTF_8));
        assertEquals(200, response.status(), response.body());
        return Arrays.asList(response.json(ChatMessage[].class));
    }

    @Test
    void repliesInAThreadStayOutOfTheConversationAndCountTheirOwnUnread() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID id = group(ada, "Launch", bob, cy).id();
        ChatMessage root = send(ada, id, "a-1", "Release notes draft is up");
        long unreadBefore = conversation(cy, id).unread();

        TestResponse first = sendBody(bob, id, Map.of("clientId", "b-1", "text", "Typo in line 3", "thread", root.id()));
        assertEquals(201, first.status(), first.body());
        ChatMessage reply = first.json(ChatMessage.class);
        assertEquals(root.id(), reply.thread());
        assertEquals(201, sendBody(cy, id, Map.of("clientId", "c-1", "text", "Looks good", "thread", root.id())).status());

        List<ChatMessage> main = history(ada, id);
        assertTrue(main.stream().noneMatch(m -> m.thread() != null), "replies stay in their thread");
        ThreadInfo replies = only(main, root.id()).replies();
        assertEquals(2, replies.replies());
        assertEquals(2, replies.unread());
        assertEquals(0, only(history(cy, id), root.id()).replies().unread(), "replying reads the thread up to the reply");
        assertEquals(unreadBefore, conversation(cy, id).unread(), "thread replies don't count in the conversation");
        TestResponse thread = app.client().as(cy).get("/chat/conversations/" + id + "/messages?thread=" + root.id());
        assertEquals(200, thread.status(), thread.body());
        assertEquals(List.of("Typo in line 3", "Looks good"),
            Arrays.stream(thread.json(ChatMessage[].class)).map(ChatMessage::text).toList());

        try (TestSocket socket = app.client().as(ada).socket("/chat")) {
            socket.send("read", Map.of("conversationId", id, "seq", reply.seq(), "thread", root.id()));
            assertEquals(new ThreadRead(id, root.id(), reply.seq()), socket.waitFor("thread.read").data(ThreadRead.class));
        }
        assertEquals(1, only(history(ada, id), root.id()).replies().unread(), "cy's reply came after");

        TestResponse nested = sendBody(cy, id, Map.of("clientId", "c-2", "text", "+1", "thread", reply.id()));
        assertEquals(400, nested.status(), nested.body());
        assertTrue(nested.body().contains("is a reply in a thread. Send replies to the thread's first message: thread "
            + root.id()), nested.body());
    }

    @Test
    void ownersAndAdminsPinUpToTenMessages() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = group(ada, "Office", bob).id();
        ChatMessage wifi = send(bob, id, "b-1", "Wi-Fi password is on the fridge");
        String pin = "/chat/conversations/" + id + "/messages/" + wifi.id() + "/pin";

        TestResponse member = app.client().as(bob).post(pin, Map.of());
        assertEquals(403, member.status(), member.body());
        assertTrue(member.body().contains("Only the group's owner and admins pin messages."), member.body());
        try (TestSocket socket = app.client().as(bob).socket("/chat")) {
            assertEquals(204, app.client().as(ada).post(pin, Map.of()).status());
            assertEquals(new PinChanged(id, wifi.id(), true, id(ada)), socket.waitFor("message.pinned").data(PinChanged.class));
        }
        List<ChatMessage> seen = history(bob, id);
        assertTrue(only(seen, wifi.id()).pinned());
        ChatMessage note = seen.getLast();
        assertEquals(ChatMessage.Type.PINNED, note.type());
        assertEquals(wifi.id(), note.replyTo().id());
        List<Pin> pins = Arrays.asList(app.client().as(bob).get("/chat/conversations/" + id + "/pins").json(Pin[].class));
        assertEquals(List.of(wifi.id()), pins.stream().map(p -> p.message().id()).toList());
        assertEquals(id(ada), pins.getFirst().pinnedBy());

        for (int i = 2; i <= 10; i++) {
            UUID next = send(ada, id, "a-" + i, "Notice " + i).id();
            assertEquals(204, app.client().as(ada).post("/chat/conversations/" + id + "/messages/" + next + "/pin",
                Map.of()).status());
        }
        UUID eleventh = send(ada, id, "a-11", "One too many").id();
        TestResponse full = app.client().as(ada).post("/chat/conversations/" + id + "/messages/" + eleventh + "/pin",
            Map.of());
        assertEquals(409, full.status(), full.body());
        assertTrue(full.body().contains("The conversation has 10 pinned messages, the most. Unpin one first"), full.body());
        assertEquals(204, app.client().as(ada).delete(pin).status());
        assertFalse(only(history(bob, id), wifi.id()).pinned());
    }

    @Test
    void aBlockStopsDirectMessagesBothWaysButNotGroups() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID direct = direct(ada, bob).id();
        UUID together = group(ada, "Book club", bob).id();

        TestResponse blocked = app.client().as(ada).post("/chat/blocks", Map.of("account", id(bob)));
        assertEquals(201, blocked.status(), blocked.body());
        assertEquals(id(bob), blocked.json(Block.class).account());
        TestResponse fromBob = sendBody(bob, direct, Map.of("clientId", "b-1", "text", "hello?"));
        assertEquals(403, fromBob.status(), fromBob.body());
        assertTrue(fromBob.body().contains(id(ada) + " doesn't take messages from you."), fromBob.body());
        TestResponse fromAda = sendBody(ada, direct, Map.of("clientId", "a-1", "text", "hi"));
        assertEquals(403, fromAda.status(), fromAda.body());
        assertTrue(fromAda.body().contains("You've blocked " + id(bob) + ". Unblock them to send: DELETE /chat/blocks/"
            + id(bob) + "."), fromAda.body());
        send(bob, together, "b-2", "Chapter 4 for Thursday");
        TestUser cy = user("cy");
        app.client().as(cy).post("/chat/blocks", Map.of("account", id(ada)));
        TestResponse newPair = app.client().as(ada).post("/chat/conversations/direct", Map.of("with", id(cy)));
        assertEquals(403, newPair.status(), newPair.body());

        assertEquals(List.of(id(bob)), Arrays.stream(app.client().as(ada).get("/chat/blocks").json(Block[].class))
            .map(Block::account).toList());
        assertEquals(204, app.client().as(ada).delete("/chat/blocks/" + id(bob)).status());
        send(bob, direct, "b-1", "hello?");
    }

    @Test
    void aReportKeepsTheTextAndModeratorsResolveIt() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser moderator = user("mod").roles("admin");
        UUID id = direct(ada, bob).id();
        ChatMessage rude = send(ada, id, "a-1", "something rude");
        assertEquals(200, patch(ada, "/chat/conversations/" + id + "/messages/" + rude.id(),
            Map.of("text", "something milder")).status());
        String report = "/chat/conversations/" + id + "/messages/" + rude.id() + "/report";

        TestResponse made = app.client().as(bob).post(report, Map.of("reason", "harassment"));
        assertEquals(201, made.status(), made.body());
        Report first = made.json(Report.class);
        assertEquals("something milder", first.text());
        assertEquals(id(ada), first.sender());
        assertEquals(first.id(), app.client().as(bob).post(report, Map.of()).json(Report.class).id(), "once per reporter");
        TestResponse own = app.client().as(ada).post(report, Map.of());
        assertEquals(400, own.status(), own.body());
        assertEquals(403, app.client().as(bob).get("/chat/reports").status());

        List<ReportView> open = Arrays.asList(app.client().as(moderator).get("/chat/reports").json(ReportView[].class));
        ReportView view = open.stream().filter(r -> r.report().id().equals(first.id())).findFirst().orElseThrow();
        assertEquals(List.of("something rude"), view.versions().stream().map(MessageVersion::text).toList());
        TestResponse resolved = patch(moderator, "/chat/reports/" + first.id(),
            Map.of("resolution", "removed and warned", "deleteMessage", true));
        assertEquals(200, resolved.status(), resolved.body());
        assertNotNull(resolved.json(ReportView.class).report().resolvedAt());
        assertNotNull(only(history(bob, id), rude.id()).deletedAt(), "deleted for everyone");
        TestResponse again = patch(moderator, "/chat/reports/" + first.id(), Map.of("resolution", "again"));
        assertEquals(409, again.status(), again.body());
        assertTrue(Arrays.stream(app.client().as(moderator).get("/chat/reports").json(ReportView[].class))
            .noneMatch(r -> r.report().id().equals(first.id())), "no longer open");
    }

    @Test
    void reportsPageByCursorOpenOnesOldestFirst() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        List<UUID> made = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            ChatMessage message = send(ada, id, "p-" + i, "rude " + i);
            made.add(app.client().as(bob).post("/chat/conversations/" + id + "/messages/" + message.id() + "/report",
                Map.of("reason", "spam")).json(Report.class).id());
        }
        Chat chat = app.get(Chat.class);
        List<UUID> seen = new ArrayList<>();
        String after = null;
        do {
            ReportPage page = chat.reportPage(true, 2, after);
            assertTrue(page.reports().size() <= 2);
            page.reports().forEach(r -> seen.add(r.report().id()));
            after = page.next();
        } while (after != null);
        assertEquals(seen.size(), new HashSet<>(seen).size(), "no report twice");
        List<UUID> ours = seen.stream().filter(made::contains).toList();
        assertEquals(made, ours, "oldest first");

        chat.resolve("mod", made.getFirst(), new ResolveReport("no action", false));
        assertTrue(chat.reportPage(false, 200, null).reports().stream().anyMatch(r -> r.report().id().equals(made.getFirst())));
        assertTrue(chat.reportPage(true, 200, null).reports().stream().noneMatch(r -> r.report().id().equals(made.getFirst())));
        assertEquals("spam", chat.reportById(made.get(1)).orElseThrow().report().reason());
        assertTrue(chat.reportById(UUID.randomUUID()).isEmpty());

        HttpStatusException bad = assertThrows(HttpStatusException.class, () -> chat.reportPage(true, 2, "nonsense"));
        assertEquals(400, bad.status());
        assertEquals(400, assertThrows(HttpStatusException.class, () -> chat.reportPage(null, 0, null)).status());
    }

    @Test
    void searchFindsWordsInTheCallersConversationsOnly() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser eve = user("eve");
        UUID id = direct(ada, bob).id();
        String word = "quarterly" + UUID.randomUUID().toString().substring(0, 6);
        ChatMessage budget = send(ada, id, "a-1", "The " + word + " budget is ready");
        send(ada, id, "a-2", "Lunch at noon?");
        ChatMessage gone = send(ada, id, "a-3", "Old " + word + " numbers");
        app.client().as(ada).delete("/chat/conversations/" + id + "/messages/" + gone.id());

        assertEquals(List.of(budget.id()), search(bob, word).stream().map(ChatMessage::id).toList());
        assertEquals(List.of(budget.id()), search(bob, "\"" + word + " budget\"").stream().map(ChatMessage::id).toList());
        assertEquals(List.of(), search(eve, word));
        TestResponse empty = app.client().as(bob).get("/chat/search?q=");
        assertEquals(400, empty.status(), empty.body());
        assertTrue(empty.body().contains("q is missing: send the words to search for."), empty.body());
    }

    @Test
    void filtersMaskOrRefuseAndTheRateLimitsSenders() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        assertEquals("d**n, missed the bus", send(ada, id, "a-1", "darn, missed the bus").text());
        TestResponse spam = sendBody(ada, id, Map.of("clientId", "a-2", "text", "win at spam-link.example"));
        assertEquals(400, spam.status(), spam.body());
        assertTrue(spam.body().contains("Links to spam-link.example aren't allowed here."), spam.body());

        for (int i = 3; i <= 21; i++) {
            send(ada, id, "a-" + i, "message " + i);
        }
        TestResponse limited = sendBody(ada, id, Map.of("clientId", "a-22", "text", "one more"));
        assertEquals(429, limited.status(), limited.body());
        assertTrue(limited.body().contains("You've sent 20 messages in the last minute, the most marlin.chat.rate"
            + " allows. Wait a moment, then send again."), limited.body());
        send(bob, id, "b-1", "bob isn't limited by ada's messages");
    }

    @Test
    void eachStepIsAnAppEvent() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        try (AppEvents.Recording seen = app.get(AppEvents.class).record()) {
            UUID id = group(ada, "Events", bob).id();
            app.client().as(ada).post("/chat/conversations/" + id + "/members", Map.of("account", id(cy)));
            ChatMessage hello = send(bob, id, "b-1", "hello");
            app.client().as(cy).post("/chat/conversations/" + id + "/messages/" + hello.id() + "/reactions",
                Map.of("emoji", "👋"));

            assertEquals(1, seen.of(ChatEvent.ConversationCreated.class).size());
            assertEquals(List.of(id(cy)), seen.of(ChatEvent.MemberJoined.class).stream()
                .map(ChatEvent.MemberJoined::account).toList());
            assertEquals(List.of(hello.id()), seen.of(ChatEvent.MessageSent.class).stream()
                .map(e -> e.message().id()).toList());
            assertEquals("👋", seen.of(ChatEvent.Reacted.class).getFirst().reaction().emoji());
            assertTrue(seen.of(ChatEvent.class).stream().allMatch(e -> e.conversationId().equals(id)));
        }
    }

    @Test
    void eachTenantSeesOnlyItsOwnConversations() {
        TestUser ada = user("ada", "t-acme");
        TestUser bob = user("bob", "t-acme");
        TestUser globex = user("bob", "t-globex");
        UUID id = direct(ada, bob).id();
        send(ada, id, "a-1", "Acme only");

        TestUser bobElsewhere = TestUser.of(id(bob)).claim("tenant", "t-globex");
        assertEquals(404, app.client().as(bobElsewhere).get("/chat/conversations/" + id).status());
        assertTrue(Arrays.stream(app.client().as(bobElsewhere).get("/chat/conversations").json(Conversation[].class))
            .noneMatch(c -> c.id().equals(id)));
        assertEquals(List.of(), search(bobElsewhere, "Acme"));
        UUID other = direct(bobElsewhere, ada).id();
        assertFalse(other.equals(id), "the same pair has a conversation per tenant");
        assertEquals(0, history(globex, direct(globex, ada).id()).size());

        TestResponse noTenant = app.client().as(TestUser.of(id(ada))).get("/chat/conversations");
        assertEquals(403, noTenant.status(), noTenant.body());
        assertTrue(noTenant.body().contains("Your sign-in has no 'tenant' claim"), noTenant.body());
    }

    @Test
    void messagesCanBeKeptEncryptedAtRest() {
        Db db = app.get(Db.class);
        Chat sealed = Chat.builder(db, app.get(Sockets.class)).encrypt(true).rate(0).build();
        String ada = "ada-" + UUID.randomUUID();
        String bob = "bob-" + UUID.randomUUID();
        UUID id = sealed.direct(ada, bob).id();
        ChatMessage sent = sealed.send(ada, id, new NewMessage("a-1", "my door code is 4512"));

        assertTrue(db.queryOne("select text is null as sealed from chat_messages where id = ?",
            row -> row.getBoolean("sealed"), sent.id()).orElseThrow(), "no plain text in the table");
        byte[] stored = db.queryOne("select text_sealed from chat_messages where id = ?", row -> row.getBytes("text_sealed"),
            sent.id()).orElseThrow();
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("4512"));
        assertEquals("my door code is 4512", only(sealed.history(bob, id, null, null), sent.id()).text());
        assertEquals("my door code is 4512", sealed.conversation(bob, id).lastMessage().text());
        HttpStatusException search = org.junit.jupiter.api.Assertions.assertThrows(HttpStatusException.class,
            () -> sealed.search(bob, "door", null, null));
        assertTrue(search.getMessage().contains("Search is off: messages are kept encrypted (marlin.chat.encrypt)"),
            search.getMessage());
    }

    @Test
    void forgettingAnAccountClearsWhatItWroteAndHandsOverItsGroups() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        TestUser cy = user("cy");
        UUID direct = direct(ada, bob).id();
        UUID club = group(ada, "Chess club", bob, cy).id();
        ChatMessage secret = send(ada, direct, "a-1", "my address is 1 Elm St");
        ChatMessage hello = send(bob, club, "b-1", "hello all");
        app.client().as(ada).post("/chat/conversations/" + club + "/messages/" + hello.id() + "/reactions",
            Map.of("emoji", "👍"));

        app.get(Chat.class).forget(id(ada));

        ChatMessage placeholder = only(history(bob, direct), secret.id());
        assertNull(placeholder.text());
        assertNotNull(placeholder.deletedAt());
        assertEquals(List.of(), only(history(bob, club), hello.id()).reactions());
        assertEquals(Role.OWNER, role(bob, club, bob), "the earliest member takes over");
        assertEquals(0, app.get(Db.class).queryOne("select count(*) as n from chat_members where account = ?"
            + " and left_at is null", row -> row.getInt("n"), id(ada)).orElseThrow());
        assertEquals(404, app.client().as(ada).get("/chat/conversations/" + club).status());
    }

    @Test
    void oldMessagesAndUnsentFilesArePurged() {
        TestUser ada = user("ada");
        TestUser bob = user("bob");
        UUID id = direct(ada, bob).id();
        ChatMessage old = send(ada, id, "a-1", "from long ago");
        TestResponse uploaded = app.client().as(ada).postForm("/chat/conversations/" + id + "/attachments",
            Map.of("file", TestClient.file("never-sent.txt", "text/plain", "x".getBytes(StandardCharsets.UTF_8))));
        Attachment unsent = uploaded.json(Attachment.class);
        String key = "chat/" + id + "/" + unsent.id();
        Storage storage = app.get(Storage.class);
        assertTrue(storage.exists(key));

        AppModule.CLOCK.advance(Duration.ofDays(31));
        ChatMessage recent = send(ada, id, "a-2", "from today");
        assertTrue(app.get(Chat.class).purge() >= 1);

        List<UUID> left = history(bob, id).stream().map(ChatMessage::id).toList();
        assertFalse(left.contains(old.id()), "older than marlin.chat.retention");
        assertTrue(left.contains(recent.id()));
        assertFalse(storage.exists(key), "uploaded a day ago and never sent");
        assertEquals("from today", conversation(bob, id).lastMessage().text());
    }
}
