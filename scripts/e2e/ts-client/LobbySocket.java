package com.example.tsshop.orders.controller;

import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.sockets.OnMessage;
import dev.blackmarlin.sockets.OnOpen;
import dev.blackmarlin.sockets.Sends;
import dev.blackmarlin.sockets.Socket;
import dev.blackmarlin.sockets.SocketSession;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.validation.NotBlank;

/** A socket the TypeScript client opens: a welcome, then what anyone in the room says. */
@Public
@Sends(type = "said", data = LobbySocket.Said.class)
@Socket("/lobby")
public class LobbySocket {

    public record Say(@NotBlank String text) {
    }

    public record Said(String room, String text) {
    }

    private final Sockets sockets;

    public LobbySocket(Sockets sockets) {
        this.sockets = sockets;
    }

    @OnOpen
    public void entered(SocketSession session, @Query("room") String room) {
        session.join("room:" + room);
        session.attribute("room", room);
        session.send("said", new Said(room, "welcome"));
    }

    @OnMessage("say")
    public void say(SocketSession session, Say say) {
        sockets.to(session.rooms()).send("said", new Said(session.attribute("room"), say.text()));
    }
}
