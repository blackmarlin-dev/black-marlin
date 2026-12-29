package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Runs when a connection has closed, whoever closed it. It may take the {@link SocketSession} and
 * the {@link CloseReason}. Nothing can be sent by then.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface OnClose {
}
