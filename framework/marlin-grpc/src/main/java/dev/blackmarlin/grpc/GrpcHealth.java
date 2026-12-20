package dev.blackmarlin.grpc;

import dev.blackmarlin.core.MarlinApp;
import io.grpc.Status;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthCheckResponse.ServingStatus;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Set;

/**
 * The standard {@code grpc.health.v1.Health} service, answering from the same checks as
 * {@code /health/ready}: {@code SERVING} when the app is ready, {@code NOT_SERVING} otherwise.
 * Kubernetes' gRPC probes and load balancers ask it. The empty service name means the whole app;
 * each of the app's services answers the same, and other names are {@code NOT_FOUND}.
 */
final class GrpcHealth extends HealthGrpc.HealthImplBase {

    private final MarlinApp app;
    private final Set<String> services;
    private final Duration watchEvery;

    GrpcHealth(MarlinApp app, Set<String> services, Duration watchEvery) {
        this.app = app;
        this.services = services;
        this.watchEvery = watchEvery;
    }

    @Override
    public void check(HealthCheckRequest request, StreamObserver<HealthCheckResponse> replies) {
        if (!known(request.getService())) {
            replies.onError(Status.NOT_FOUND.withDescription("This app doesn't serve " + request.getService() + ".")
                .asRuntimeException());
            return;
        }
        replies.onNext(response(status()));
        replies.onCompleted();
    }

    /** Sends the status, then each change, until the client goes away. */
    @Override
    public void watch(HealthCheckRequest request, StreamObserver<HealthCheckResponse> replies) {
        ServerCallStreamObserver<HealthCheckResponse> call = (ServerCallStreamObserver<HealthCheckResponse>) replies;
        boolean known = known(request.getService());
        ServingStatus last = null;
        try {
            while (!call.isCancelled()) {
                ServingStatus now = known ? status() : ServingStatus.SERVICE_UNKNOWN;
                if (now != last) {
                    call.onNext(response(now));
                    last = now;
                }
                Thread.sleep(watchEvery);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // The client went away while we were sending.
        }
    }

    private boolean known(String service) {
        return service.isEmpty() || services.contains(service);
    }

    private ServingStatus status() {
        return "UP".equals(app.health().get("status")) ? ServingStatus.SERVING : ServingStatus.NOT_SERVING;
    }

    private static HealthCheckResponse response(ServingStatus status) {
        return HealthCheckResponse.newBuilder().setStatus(status).build();
    }
}
