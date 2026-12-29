package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs when a client has connected to a {@link Socket}, after its access checks. It may take the
 * {@link SocketSession} and {@code @Query} or {@code @Header} values as {@code String} (required:
 * the connection is refused with 400 without it) or {@code Optional<String>}.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface OnOpen {
}
