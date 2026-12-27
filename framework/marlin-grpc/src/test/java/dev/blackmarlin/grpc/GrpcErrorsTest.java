package dev.blackmarlin.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.validation.ValidationException;
import dev.blackmarlin.core.validation.Violation;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Errors that only gRPC tells apart. */
class GrpcErrorsTest {

    private static final SQLException DUPLICATE = new SQLException("duplicate key value violates unique constraint", "23505");

    @Test
    void aUniqueViolationIsAlreadyExists() {
        // As marlin-data's repositories report it: a 409 with the database error as its cause.
        HttpStatusException conflict = new HttpStatusException(409, "A Book with this id already exists.",
            new RuntimeException("insert failed", DUPLICATE));
        assertEquals(Status.Code.ALREADY_EXISTS, GrpcErrors.of(conflict, "m", false).status().getCode());
        // Straight from JDBC code that didn't translate it.
        assertEquals(Status.Code.ALREADY_EXISTS,
            GrpcErrors.of(new RuntimeException("insert failed", DUPLICATE), "m", false).status().getCode());
    }

    @Test
    void aTakenFieldIsAlreadyExistsWithTheField() {
        // A declared @Unique: a 409 naming its fields, with the database error as its cause.
        ValidationException taken = new ValidationException(409, "A User with this email already exists.",
            List.of(new Violation("email", "is already taken")), new RuntimeException("insert failed", DUPLICATE));
        GrpcErrors.Outcome outcome = GrpcErrors.of(taken, "m", false);
        assertEquals(Status.Code.ALREADY_EXISTS, outcome.status().getCode());
        com.google.rpc.Status rich = io.grpc.protobuf.StatusProto.fromStatusAndTrailers(outcome.status(), outcome.trailers());
        assertTrue(rich.toString().contains("is already taken") && rich.toString().contains("email"), rich.toString());
        // A plain validation failure stays INVALID_ARGUMENT.
        ValidationException invalid = new ValidationException(List.of(new Violation("email", "must not be blank")));
        assertEquals(Status.Code.INVALID_ARGUMENT, GrpcErrors.of(invalid, "m", false).status().getCode());
    }

    @Test
    void anyOtherConflictIsAborted() {
        assertEquals(Status.Code.ABORTED,
            GrpcErrors.of(HttpStatusException.conflict("Changed by someone else."), "m", false).status().getCode());
        HttpStatusException foreignKey = new HttpStatusException(409, "Refers to a missing row.",
            new RuntimeException(new SQLException("violates foreign key", "23503")));
        assertEquals(Status.Code.ABORTED, GrpcErrors.of(foreignKey, "m", false).status().getCode());
    }

    @Test
    void anUnavailableDatabaseIsUnavailable() {
        class Down extends dev.blackmarlin.core.errors.DatabaseException {
            private final boolean unavailable;

            Down(boolean unavailable) {
                super("Cannot connect to jdbc:postgresql://db/shop", null);
                this.unavailable = unavailable;
            }

            @Override public String store() { return "postgres"; }

            @Override public boolean unavailable() { return unavailable; }
        }
        GrpcErrors.Outcome down = GrpcErrors.of(new RuntimeException("wrapped", new Down(true)), "m", false);
        assertEquals(Status.Code.UNAVAILABLE, down.status().getCode());
        assertEquals("The database is unavailable. Try again shortly.", down.status().getDescription());
        assertEquals(Status.Code.INTERNAL, GrpcErrors.of(new Down(false), "m", false).status().getCode());
    }
}
