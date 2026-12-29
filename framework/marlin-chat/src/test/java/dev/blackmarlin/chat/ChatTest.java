package dev.blackmarlin.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.chat.Conversation.Role;
import dev.blackmarlin.chat.app.AppModule;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.storage.Storage;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import dev.blackmarlin.testing.TestSocket;
import dev.blackmarlin.testing.TestUser;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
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
        return TestUser.of(name + "-" + UUID.randomUUID().toString().substring(0, 8));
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
}
