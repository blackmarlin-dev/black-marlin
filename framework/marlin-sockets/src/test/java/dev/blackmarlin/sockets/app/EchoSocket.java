package dev.blackmarlin.sockets.app;

import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.sockets.OnBinary;
import dev.blackmarlin.sockets.OnText;
import dev.blackmarlin.sockets.Socket;
import dev.blackmarlin.sockets.SocketSession;

@Public
@Socket("/echo")
public class EchoSocket {

    @OnText
    void text(SocketSession session, String text) {
        session.sendText(session.caller().map(c -> c.subject() + ": ").orElse("") + text);
    }

    @OnBinary
    void bytes(SocketSession session, byte[] bytes) {
        session.sendBinary(bytes);
    }
}
