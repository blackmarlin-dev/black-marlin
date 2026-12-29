package dev.blackmarlin.sockets.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.sockets.OnMessage;
import dev.blackmarlin.sockets.OnOpen;
import dev.blackmarlin.sockets.Presence;
import dev.blackmarlin.sockets.Sends;
import dev.blackmarlin.sockets.Socket;
import dev.blackmarlin.sockets.SocketSession;
import dev.blackmarlin.sockets.Sockets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

@Authenticated
@Presence(statuses = {"online", "away", "busy"})
@Sends(type = "said", data = Said.class)
@Sends(type = "trace")
@Socket("/room")
public class RoomSocket {

    final List<String> offline = new CopyOnWriteArrayList<>();
    private final Sockets sockets;

    public RoomSocket(Sockets sockets) {
        this.sockets = sockets;
        sockets.onOffline(offline::add);
    }

    @OnOpen
    void entered(SocketSession session, @Query("topic") String topic) {
        session.join("topic:" + topic);
    }

    @OnMessage("busy")
    void busy(SocketSession session) {
        session.status("busy");
    }

    @OnMessage("leave")
    void leave(SocketSession session) {
        session.rooms().forEach(session::leave);
    }

    @OnMessage("members")
    void members(SocketSession session) {
        String room = session.rooms().iterator().next();
        session.send("members", sockets.members(room).stream().map(m -> m.subject() + ":" + m.status() + ":"
            + m.connections()).toList());
    }

    @OnMessage("trace")
    void trace(SocketSession session) {
        Context ctx = Context.current();
        session.send("trace", Map.of("traceId", ctx.traceId(), "spanId", ctx.spanId()));
    }
}
