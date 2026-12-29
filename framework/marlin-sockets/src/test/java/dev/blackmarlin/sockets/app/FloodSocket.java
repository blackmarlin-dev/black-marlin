package dev.blackmarlin.sockets.app;

import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.sockets.CloseReason;
import dev.blackmarlin.sockets.OnClose;
import dev.blackmarlin.sockets.OnOpen;
import dev.blackmarlin.sockets.Socket;
import dev.blackmarlin.sockets.SocketSession;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Sends far more than a client that doesn't read can take. */
@Public
@Socket("/flood")
public class FloodSocket {

    final List<CloseReason> closed = new CopyOnWriteArrayList<>();

    @OnOpen
    void opened(SocketSession session) {
        String chunk = "x".repeat(32 * 1024);
        Thread.ofVirtual().start(() -> {
            for (int i = 0; i < 5_000 && session.open(); i++) {
                session.sendText(chunk);
            }
        });
    }

    @OnClose
    void closed(SocketSession session, CloseReason reason) {
        closed.add(reason);
    }
}
