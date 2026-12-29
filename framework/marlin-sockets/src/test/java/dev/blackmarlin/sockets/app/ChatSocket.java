package dev.blackmarlin.sockets.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.sockets.CloseReason;
import dev.blackmarlin.sockets.OnClose;
import dev.blackmarlin.sockets.OnMessage;
import dev.blackmarlin.sockets.OnOpen;
import dev.blackmarlin.sockets.Socket;
import dev.blackmarlin.sockets.SocketSession;
import dev.blackmarlin.sockets.Sockets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

@Authenticated
@Socket("/chat")
public class ChatSocket {

    final List<CloseReason> closed = new CopyOnWriteArrayList<>();
    private final Sockets sockets;

    public ChatSocket(Sockets sockets) {
        this.sockets = sockets;
    }

    @OnOpen
    void joined(SocketSession session, @Query("room") String room) {
        session.join("room:" + room);
        session.send("welcome", Map.of("room", room, "user", session.user().subject()));
    }

    @OnMessage("say")
    void say(SocketSession session, Say message) {
        sockets.to(session.rooms()).send("said", new Said(session.user().subject(), message.text()));
    }

    @Roles("ADMIN")
    @OnMessage("kick")
    void kick(SocketSession session, Kick kick) {
        sockets.user(kick.who()).send("kicked", Map.of("by", session.user().subject()));
    }

    @OnMessage("fail")
    void fail(SocketSession session) {
        throw new IllegalStateException("boom");
    }

    @OnMessage("conflict")
    void conflict(SocketSession session) {
        throw HttpStatusException.conflict("Already said");
    }

    @OnClose
    void left(SocketSession session, CloseReason reason) {
        closed.add(reason);
    }
}
