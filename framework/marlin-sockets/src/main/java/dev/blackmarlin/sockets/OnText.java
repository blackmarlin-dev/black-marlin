package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Takes every text message as it is, for a socket with a protocol of its own instead of
 * {@link OnMessage} envelopes. It may take the {@link SocketSession} and the {@code String}.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface OnText {
}
