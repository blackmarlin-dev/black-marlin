package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Tracks who is in each room of this socket, across instances (ADR 0096). Members are accounts,
 * not connections: three tabs are one member. Marlin sends {@code presence.state} to a
 * connection when it joins a room, and {@code presence.joined}, {@code presence.left} and
 * {@code presence.status} to the room as members come, go and change status. A member who
 * comes back within {@code marlin.sockets.presence.grace} (5s) never left.
 *
 * <pre>{@code
 * @Authenticated
 * @Presence(statuses = {"online", "away", "busy"})
 * @Socket("/reading-room")
 * public class ReadingRoomSocket { ... }
 * }</pre>
 *
 * <p>Clients set their status with {@code {"type": "presence.status", "data": {"status":
 * "away"}}}, and the server with {@code session.status("busy")}. Callers who didn't sign in, on
 * a {@code @Public} socket, aren't tracked.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Presence {

    /**
     * The statuses a member may have, the first being where new members start. Empty allows any
     * status of up to 32 characters, starting at {@code online}.
     */
    String[] statuses() default {};
}
