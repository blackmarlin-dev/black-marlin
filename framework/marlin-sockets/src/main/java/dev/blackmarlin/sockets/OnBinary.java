package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Takes every binary message. It may take the {@link SocketSession} and the {@code byte[]}. A
 * socket without one closes a connection that sends binary with 1003.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface OnBinary {
}
