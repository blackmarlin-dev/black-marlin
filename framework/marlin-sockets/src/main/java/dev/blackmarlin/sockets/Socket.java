package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Serves WebSocket connections at a path (ADR 0069). Messages are JSON envelopes,
 * {@code {"type": "say", "data": {...}}}, each sent to the {@link OnMessage} method for its type:
 *
 * <pre>{@code
 * @Authenticated
 * @Socket("/chat")
 * public class ChatSocket {
 *
 *     private final Sockets sockets;
 *
 *     public ChatSocket(Sockets sockets) {
 *         this.sockets = sockets;
 *     }
 *
 *     @OnOpen
 *     void joined(SocketSession session, @Query("room") String room) {
 *         session.join("room:" + room);
 *     }
 *
 *     @OnMessage("say")
 *     void say(SocketSession session, Say message) {
 *         sockets.to(session.rooms()).send("said", new Said(session.user().subject(), message.text()));
 *     }
 * }
 * }</pre>
 *
 * <p>List the class in its module's {@code controllers}. Access is denied by default, as for
 * routes: put {@code @Public}, {@code @Authenticated}, {@code @Roles} or {@code @Permission} on
 * the class, checked when the client connects, and on an {@code @OnMessage} method for a rule
 * of its own, checked on each message. The app's global prefix applies to the path.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Socket {

    /** The path clients connect to, such as {@code /chat}. */
    String value();
}
