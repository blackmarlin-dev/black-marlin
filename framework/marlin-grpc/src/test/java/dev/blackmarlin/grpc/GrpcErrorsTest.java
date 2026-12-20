package dev.blackmarlin.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.blackmarlin.core.http.HttpStatusException;
import io.grpc.Status;
import java.sql.SQLException;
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
    void anyOtherConflictIsAborted() {
        assertEquals(Status.Code.ABORTED,
            GrpcErrors.of(HttpStatusException.conflict("Changed by someone else."), "m", false).status().getCode());
        HttpStatusException foreignKey = new HttpStatusException(409, "Refers to a missing row.",
            new RuntimeException(new SQLException("violates foreign key", "23503")));
        assertEquals(Status.Code.ABORTED, GrpcErrors.of(foreignKey, "m", false).status().getCode());
    }
}
