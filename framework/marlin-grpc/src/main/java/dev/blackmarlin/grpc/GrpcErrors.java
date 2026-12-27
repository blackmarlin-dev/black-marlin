package dev.blackmarlin.grpc;

import com.google.protobuf.Any;
import com.google.rpc.BadRequest;
import com.google.rpc.ErrorInfo;
import dev.blackmarlin.core.errors.ErrorAnswer;
import dev.blackmarlin.core.errors.Errors;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.validation.ValidationException;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusException;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.Optional;

/**
 * How an rpc's exception becomes a gRPC status: from the app's own error answers
 * ({@code @ErrorStatus}, {@code ErrorMapper}), then from the HTTP status Marlin's exceptions carry.
 */
final class GrpcErrors {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.grpc");

    /** A status and the trailers that go with it. */
    record Outcome(Status status, Metadata trailers) {
    }

    private GrpcErrors() {
    }

    static Outcome of(Throwable error, String method, boolean expose) {
        return of(error, method, expose, null);
    }

    /** As {@link #of(Throwable, String, boolean)}, consulting the app's own error answers first (ADR 0051). */
    static Outcome of(Throwable error, String method, boolean expose, Errors errors) {
        Throwable cause = error;
        while ((cause instanceof java.lang.reflect.InvocationTargetException || cause instanceof java.util.concurrent.ExecutionException)
            && cause.getCause() != null) {
            cause = cause.getCause();
        }
        Optional<ErrorAnswer> own = errors == null ? Optional.empty() : errors.answer(cause);
        if (own.isPresent()) {
            return answered(own.get(), cause, method);
        }
        switch (cause) {
            case GrpcException g -> {
                return new Outcome(Status.fromCode(g.code()).withDescription(g.getMessage()), new Metadata());
            }
            case StatusRuntimeException s -> {
                return new Outcome(s.getStatus(), s.getTrailers() == null ? new Metadata() : s.getTrailers());
            }
            case StatusException s -> {
                return new Outcome(s.getStatus(), s.getTrailers() == null ? new Metadata() : s.getTrailers());
            }
            case ValidationException invalid -> {
                BadRequest.Builder details = BadRequest.newBuilder();
                invalid.violations().forEach(v -> details.addFieldViolations(
                    BadRequest.FieldViolation.newBuilder().setField(v.field()).setDescription(v.message())));
                // A taken unique value is a 409 with its fields: ALREADY_EXISTS, still with the fields.
                Status.Code code = invalid.status() == 409 && uniqueViolation(invalid) ? Status.Code.ALREADY_EXISTS
                    : invalid.status() == 400 ? Status.Code.INVALID_ARGUMENT : code(invalid.status());
                com.google.rpc.Status rich = com.google.rpc.Status.newBuilder()
                    .setCode(code.value())
                    .setMessage(invalid.getMessage())
                    .addDetails(Any.pack(details.build()))
                    .build();
                StatusException mapped = StatusProto.toStatusException(rich);
                return new Outcome(mapped.getStatus(), mapped.getTrailers());
            }
            case HttpStatusException http -> {
                if (http.responseStatus() >= 500) {
                    LOG.log(System.Logger.Level.WARNING, method + " answered " + http.responseStatus() + ": " + http.getMessage());
                }
                Status.Code code = http.responseStatus() == 409 && uniqueViolation(http)
                    ? Status.Code.ALREADY_EXISTS : code(http.responseStatus());
                return new Outcome(code.toStatus().withDescription(expose ? http.getMessage() : http.detail()), new Metadata());
            }
            default -> {
                if (uniqueViolation(cause)) {
                    return new Outcome(Status.ALREADY_EXISTS.withDescription(expose ? cause.getMessage()
                        : "A row with this id or another unique value already exists."), new Metadata());
                }
                var down = dev.blackmarlin.core.errors.DatabaseException.unavailableIn(cause);
                if (down.isPresent()) {
                    LOG.log(System.Logger.Level.WARNING, method + " answered UNAVAILABLE: " + down.get().store()
                        + " is unavailable: " + down.get().getMessage());
                    return new Outcome(Status.UNAVAILABLE.withDescription(expose ? down.get().getMessage()
                        : dev.blackmarlin.core.http.HttpPipeline.DATABASE_UNAVAILABLE), new Metadata());
                }
                LOG.log(System.Logger.Level.ERROR, "Unhandled error in " + method, cause);
                return new Outcome(Status.INTERNAL.withDescription(expose ? cause.toString() : "Unexpected error. See the server log."),
                    new Metadata());
            }
        }
    }

    /**
     * An {@code @ErrorStatus} or mapper answer: the code for its status, its detail (shown, since
     * the class was marked as safe to show), and its type, title and members as ErrorInfo.
     */
    private static Outcome answered(ErrorAnswer answer, Throwable cause, String method) {
        if (answer.status() >= 500) {
            LOG.log(System.Logger.Level.WARNING, method + " answered " + answer.status() + " for " + cause.getClass().getName()
                + ": " + cause.getMessage());
        }
        Status.Code code = code(answer.status());
        String description = answer.detail() != null ? answer.detail()
            : answer.title() != null ? answer.title() : dev.blackmarlin.core.http.Problem.reason(answer.status());
        if (answer.type() == null && answer.title() == null && answer.members().isEmpty()) {
            return new Outcome(code.toStatus().withDescription(description), new Metadata());
        }
        ErrorInfo.Builder info = ErrorInfo.newBuilder()
            .setReason(answer.title() != null ? answer.title() : dev.blackmarlin.core.http.Problem.reason(answer.status()));
        if (answer.type() != null) {
            info.setDomain(answer.type());
        }
        answer.members().forEach((k, v) -> info.putMetadata(k, String.valueOf(v)));
        com.google.rpc.Status rich = com.google.rpc.Status.newBuilder()
            .setCode(code.value())
            .setMessage(description)
            .addDetails(Any.pack(info.build()))
            .build();
        StatusException mapped = StatusProto.toStatusException(rich);
        return new Outcome(mapped.getStatus(), mapped.getTrailers());
    }

    /** Whether a database unique violation (SQLSTATE 23505) is among the causes. */
    static boolean uniqueViolation(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.sql.SQLException sql && "23505".equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    /** The gRPC code for an HTTP status, as ADR 0037's table has it. */
    static Status.Code code(int http) {
        return switch (http) {
            case 400, 422 -> Status.Code.INVALID_ARGUMENT;
            case 401 -> Status.Code.UNAUTHENTICATED;
            case 403 -> Status.Code.PERMISSION_DENIED;
            case 404 -> Status.Code.NOT_FOUND;
            case 409 -> Status.Code.ABORTED;
            case 412 -> Status.Code.FAILED_PRECONDITION;
            case 429 -> Status.Code.RESOURCE_EXHAUSTED;
            case 501 -> Status.Code.UNIMPLEMENTED;
            case 503 -> Status.Code.UNAVAILABLE;
            case 504 -> Status.Code.DEADLINE_EXCEEDED;
            default -> http >= 400 && http < 500 ? Status.Code.FAILED_PRECONDITION : Status.Code.INTERNAL;
        };
    }
}
