package dev.blackmarlin.processor;

import java.util.List;
import javax.lang.model.element.Element;

/** Names and messages for {@code @Socket} classes (ADR 0069); MarlinProcessor checks them and writes their wiring. */
final class SocketClasses {

    private static final String P = "dev.blackmarlin.sockets.";
    static final String SOCKET = P + "Socket";
    static final String ON_OPEN = P + "OnOpen";
    static final String ON_MESSAGE = P + "OnMessage";
    static final String ON_CLOSE = P + "OnClose";
    static final String ON_TEXT = P + "OnText";
    static final String ON_BINARY = P + "OnBinary";
    static final List<String> HANDLERS = List.of(ON_OPEN, ON_MESSAGE, ON_CLOSE, ON_TEXT, ON_BINARY);
    static final String PRESENCE = P + "Presence";
    static final String SENDS = P + "Sends";
    static final String SENDS_LIST = P + "Sends.List";
    static final String SESSION = P + "SocketSession";
    static final String CLOSE_REASON = P + "CloseReason";
    /** Created on first use from the container; socket classes and providers inject it to send to rooms. */
    static final String SOCKETS = P + "Sockets";

    private SocketClasses() {
    }

    static boolean isSocket(Element element) {
        return ScheduledJobs.annotation(element, SOCKET) != null;
    }

    /** What to do instead of an HTTP annotation on a socket. */
    static String instead(String annotation) {
        return switch (annotation) {
            case "Idempotent" -> "Remove it, and send an id in the message for the method to check.";
            case "UseInterceptors" -> "Remove it; check the connection with @UseGuards on the class, and the messages in"
                + " the methods.";
            case "UseGuards" -> "Guards run when a client connects: put @UseGuards on the class.";
            case "RateLimit" -> "Remove it; marlin.sockets.max-messages-per-second limits each connection.";
            case "QueryBudget" -> "Remove it.";
            case "SecondFactor" -> "Remove it, and check the caller's claims in a guard on the class.";
            default -> "Remove it.";
        };
    }

    /** What a handler kind's method may take, for errors. */
    static String takes(String kind) {
        return switch (kind) {
            case ON_OPEN -> "the SocketSession, and @Query or @Header values as String or Optional<String>";
            case ON_MESSAGE -> "the SocketSession and one parameter for the message's data, such as a record";
            case ON_CLOSE -> "the SocketSession and the CloseReason";
            case ON_TEXT -> "the SocketSession and the String";
            default -> "the SocketSession and the byte[]";
        };
    }
}
