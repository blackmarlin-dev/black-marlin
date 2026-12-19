package dev.blackmarlin.grpc;

import io.grpc.Status;

/**
 * Ends an rpc with a gRPC status. Marlin's other exceptions map from the HTTP status they carry
 * (404 is {@code NOT_FOUND}, 409 is {@code ABORTED}, and so on); throw this for any other status.
 */
public class GrpcException extends RuntimeException {

    private final Status.Code code;

    public GrpcException(Status.Code code, String message) {
        super(message);
        this.code = code;
    }

    public GrpcException(Status.Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /** The status the call ends with. */
    public Status.Code code() {
        return code;
    }
}
