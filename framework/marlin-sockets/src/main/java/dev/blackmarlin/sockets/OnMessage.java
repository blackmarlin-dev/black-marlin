package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Takes the messages of one type, {@code {"type": "say", "data": {...}}}. It may take the
 * {@link SocketSession} and one parameter for the data, such as a record, read from JSON and
 * checked against its constraints. A failure is sent back as an {@code error} message, and the
 * connection stays open.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface OnMessage {

    /** The message type, such as {@code say}. */
    String value();
}
