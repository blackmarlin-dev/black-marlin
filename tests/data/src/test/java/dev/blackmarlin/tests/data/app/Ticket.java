package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Stored;
import dev.blackmarlin.data.Table;
import java.util.UUID;

/** Enums stored as codes: a letter for the state, a number for the priority. */
@Table("tickets")
public record Ticket(@Id UUID id, String title, State state, Priority priority) {

    public enum State {
        @Stored("O") OPEN,
        @Stored("W") WAITING,
        @Stored("C") CLOSED
    }

    public enum Priority {
        @Stored("1") LOW,
        @Stored("2") NORMAL,
        @Stored("3") URGENT
    }

    public static Ticket of(String title, State state, Priority priority) {
        return new Ticket(null, title, state, priority);
    }
}
