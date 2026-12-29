package dev.blackmarlin.sockets;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A message type this socket sends, so the TypeScript client can type its {@code on(...)}
 * handlers and the Dev UI can list it. It changes nothing at run time:
 *
 * <pre>{@code
 * @Sends(type = "said", data = Said.class)
 * @Sends(type = "cleared")
 * @Socket("/chat")
 * public class ChatSocket { ... }
 * }</pre>
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
@Repeatable(Sends.List.class)
public @interface Sends {

    /** The message type, such as {@code said}. */
    String type();

    /** The record its data is, or {@code Void} for a message whose data clients don't read. */
    Class<?> data() default Void.class;

    /** Several {@link Sends} on one socket. */
    @Retention(RetentionPolicy.CLASS)
    @Target(ElementType.TYPE)
    @interface List {
        Sends[] value();
    }
}
