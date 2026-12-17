package dev.blackmarlin.ai;

import java.util.List;
import java.util.stream.Collectors;

/** A message in a conversation. */
public record Message(Role role, List<Part> parts) {

    public Message {
        parts = List.copyOf(parts);
    }

    public static Message user(String text) {
        return new Message(Role.USER, List.of(new Part.Text(text)));
    }

    public static Message assistant(String text) {
        return new Message(Role.ASSISTANT, List.of(new Part.Text(text)));
    }

    /** All text parts joined. */
    public String text() {
        return parts.stream().filter(Part.Text.class::isInstance).map(p -> ((Part.Text) p).text())
            .collect(Collectors.joining());
    }

    public List<Part.ToolCall> toolCalls() {
        return parts.stream().filter(Part.ToolCall.class::isInstance).map(Part.ToolCall.class::cast).toList();
    }
}
