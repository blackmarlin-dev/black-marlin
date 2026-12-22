package dev.blackmarlin.grpc;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;
import dev.blackmarlin.core.http.Interceptor;
import dev.blackmarlin.core.http.Invocation;
import dev.blackmarlin.core.http.RateLimitInterceptor;
import dev.blackmarlin.core.metrics.Metrics;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Runs one rpc of a {@link GrpcService}: each call gets its own virtual thread, which runs the
 * access check, the guards, the interceptors and the handler as a request (so authenticators,
 * tenancy and audit work as for routes) and answers with a gRPC status. Streamed requests are
 * taken as they arrive (Helidon holds them in memory either way, and tells us the client is done
 * only after handing over the ones asked for), and replies wait while the client isn't ready. A
 * deadline that passes, or a client that cancels, interrupts the handler's thread.
 */
final class CallHandler<Q, R> implements ServerCallHandler<Q, R> {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.grpc");
    private static final Object NOT_CALLED = new Object();
    private static final Metadata.Key<String> TIMEOUT = Metadata.Key.of("grpc-timeout", Metadata.ASCII_STRING_MARSHALLER);
    /** Ends calls at their deadline; one daemon thread for the whole app. */
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "marlin-grpc-deadlines");
        t.setDaemon(true);
        return t;
    });

    private final MarlinApp app;
    private final GrpcCalls.Call<Q, R> call;
    private final boolean expose;
    private final int maxMessageSize;
    private volatile Class<?> replyType;

    CallHandler(MarlinApp app, GrpcCalls.Call<Q, R> call, boolean expose, int maxMessageSize) {
        this.app = app;
        this.call = call;
        this.expose = expose;
        this.maxMessageSize = maxMessageSize;
    }

    /**
     * The interceptors around this rpc: its rate limit first, so refused calls do no work; then the
     * app's gRPC interceptors; then the class's and the method's, as for routes.
     */
    private List<Interceptor> chain() {
        List<Interceptor> global = app.interceptors(Invocation.Type.GRPC);
        if (global.isEmpty()) {
            return call.interceptors();
        }
        List<Interceptor> chain = new ArrayList<>(global.size() + call.interceptors().size());
        call.interceptors().stream().filter(RateLimitInterceptor.class::isInstance).forEach(chain::add);
        chain.addAll(global);
        call.interceptors().stream().filter(i -> !(i instanceof RateLimitInterceptor)).forEach(chain::add);
        return chain;
    }

    /** The reply's message class, from the descriptor protoc generated; Object if it doesn't say. */
    private Class<?> replyType() {
        Class<?> type = replyType;
        if (type == null) {
            type = call.descriptor().getResponseMarshaller() instanceof MethodDescriptor.PrototypeMarshaller<?> prototype
                && prototype.getMessagePrototype() != null ? prototype.getMessagePrototype().getClass() : Object.class;
            replyType = type;
        }
        return type;
    }

    @Override
    public ServerCall.Listener<Q> startCall(ServerCall<Q, R> serverCall, Metadata headers) {
        Run run = new Run(serverCall, headers);
        run.begin();
        return run;
    }

    /** One call in progress, and its listener. */
    private final class Run extends ServerCall.Listener<Q> {

        private final ServerCall<Q, R> serverCall;
        private final Metadata headers;
        private final String method = call.descriptor().getFullMethodName();
        private final long started = System.nanoTime();
        /** Guards every use of serverCall, which isn't thread-safe, and the fields below. */
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private final ArrayDeque<Q> inbox = new ArrayDeque<>();
        private boolean halfClosed;
        private boolean cancelled;
        private boolean finished;
        private boolean headersSent;
        private Q single;
        private int received;
        private Thread worker;
        private ScheduledFuture<?> deadlineTimer;
        private Instant deadline;
        private int sent;

        Run(ServerCall<Q, R> serverCall, Metadata headers) {
            this.serverCall = serverCall;
            this.headers = headers;
        }

        void begin() {
            String timeout = headers.get(TIMEOUT);
            Duration left = timeout == null ? null : parseTimeout(timeout);
            if (left != null) {
                deadline = Instant.now().plus(left);
                deadlineTimer = DEADLINES.schedule(() -> expire(left), left.toNanos(), TimeUnit.NANOSECONDS);
            }
            boolean streamingIn = call.kind() == GrpcCalls.Kind.CLIENT_STREAMING || call.kind() == GrpcCalls.Kind.BIDI_STREAMING;
            if (streamingIn) {
                // All of them: Helidon queues what the client sends without bound anyway, and
                // signals half-close after delivering only what was asked for, so asking one at a
                // time would lose the messages still queued when the client finishes.
                withLock(() -> serverCall.request(Integer.MAX_VALUE));
                startWorker();
            } else {
                // Two, so a client that sends a second message to a unary rpc is caught.
                withLock(() -> serverCall.request(2));
            }
        }

        // ------------------------------------------------------------ listener (Helidon's thread)

        @Override
        public void onMessage(Q message) {
            lock.lock();
            try {
                if (finished) {
                    return;
                }
                received++;
                // Helidon reads a whole message before handing it over, and has no limit of its own.
                if (message instanceof com.google.protobuf.MessageLite lite && lite.getSerializedSize() > maxMessageSize) {
                    finishLocked(Status.RESOURCE_EXHAUSTED.withDescription(method + " takes messages up to "
                        + size(maxMessageSize) + ", but the client sent " + size(lite.getSerializedSize()) + ". Send less per"
                        + " message, or raise marlin.grpc.max-message-size."), new Metadata());
                    interruptWorkerLocked();
                    return;
                }
                if (call.kind() == GrpcCalls.Kind.UNARY || call.kind() == GrpcCalls.Kind.SERVER_STREAMING) {
                    if (received > 1) {
                        finishLocked(Status.INTERNAL.withDescription(method + " takes one request, but the client sent more."),
                            new Metadata());
                        return;
                    }
                    single = message;
                } else {
                    inbox.add(message);
                    changed.signalAll();
                }
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void onHalfClose() {
            boolean start;
            lock.lock();
            try {
                halfClosed = true;
                changed.signalAll();
                start = (call.kind() == GrpcCalls.Kind.UNARY || call.kind() == GrpcCalls.Kind.SERVER_STREAMING) && !finished;
                if (start && single == null) {
                    finishLocked(Status.INTERNAL.withDescription(method + " takes one request, but the client sent none."),
                        new Metadata());
                    start = false;
                }
            } finally {
                lock.unlock();
            }
            if (start) {
                startWorker();
            }
        }

        @Override
        public void onCancel() {
            Thread t;
            lock.lock();
            try {
                cancelled = true;
                finished = true;
                changed.signalAll();
                t = worker;
            } finally {
                lock.unlock();
            }
            cancelTimer();
            if (t != null) {
                t.interrupt();
            }
        }

        @Override
        public void onReady() {
            lock.lock();
            try {
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        // ------------------------------------------------------------ the handler's thread

        private void startWorker() {
            Thread t = Thread.ofVirtual().name("marlin-grpc " + method).unstarted(this::work);
            lock.lock();
            try {
                worker = t;
            } finally {
                lock.unlock();
            }
            t.start();
        }

        private void work() {
            Status status;
            try {
                R result = app.call(new GrpcExchange(method, metadata(headers), remote()), () -> {
                    Context ctx = Context.current();
                    if (call.access() != null) {
                        call.access().handle(ctx, () -> {
                        });
                    }
                    GrpcContext grpc = new GrpcContext(method, metadata(headers), Optional.ofNullable(deadline),
                        Principal.current(ctx));
                    return ScopedValue.where(GrpcContext.CURRENT, grpc).call(() -> {
                        for (Guard guard : call.guards()) {
                            if (!guard.canActivate(ctx)) {
                                throw new GrpcException(Status.Code.PERMISSION_DENIED, "Access denied by "
                                    + guard.getClass().getSimpleName() + ".");
                            }
                        }
                        List<Interceptor> chain = chain();
                        return chain.isEmpty() ? handle(ctx, grpc) : reply(intercept(ctx, grpc, chain, 0));
                    });
                });
                if (call.kind() == GrpcCalls.Kind.UNARY || call.kind() == GrpcCalls.Kind.CLIENT_STREAMING) {
                    if (result == null) {
                        throw new IllegalStateException(call.source() + " returned null. Return a reply message; use an empty"
                            + " message type such as google.protobuf.Empty when there's nothing to say.");
                    }
                    send(result);
                }
                status = Status.OK;
                finish(status, new Metadata());
            } catch (Throwable error) {
                GrpcErrors.Outcome outcome = finishedAlready() ? null : GrpcErrors.of(error, method, expose);
                status = outcome == null ? null : outcome.status();
                if (outcome != null) {
                    finish(outcome.status(), outcome.trailers());
                }
            } finally {
                cancelTimer();
                Thread.interrupted();
            }
            record(status);
        }

        /** Runs the method; returns its reply, or null for a streamed reply. */
        private R handle(Context ctx, GrpcContext grpc) throws Exception {
            return switch (call.kind()) {
                case UNARY -> call.unary().handle(ctx, single, grpc);
                case SERVER_STREAMING -> {
                    call.serverStreaming().handle(ctx, single, this::send, grpc);
                    yield null;
                }
                case CLIENT_STREAMING -> call.clientStreaming().handle(ctx, requests(), grpc);
                case BIDI_STREAMING -> {
                    call.bidiStreaming().handle(ctx, requests(), this::send, grpc);
                    yield null;
                }
            };
        }

        /**
         * Runs interceptor {@code index} around the rest. For a single reply, what it returns is
         * the reply: the one {@code proceed()} gave, or another of the same message type.
         */
        private Object intercept(Context ctx, GrpcContext grpc, List<Interceptor> chain, int index) throws Exception {
            if (index == chain.size()) {
                return handle(ctx, grpc);
            }
            Interceptor interceptor = chain.get(index);
            Object[] inner = {NOT_CALLED};
            Object out = interceptor.intercept(Invocation.of(Invocation.Type.GRPC, ctx, call.source(), grpc, () -> {
                inner[0] = intercept(ctx, grpc, chain, index + 1);
                return inner[0];
            }));
            if (streamsOut()) {
                // Replies went out as the method sent them; there's nothing to replace.
                return null;
            }
            if (out == inner[0]) {
                // Passed on unchanged, null included: a null from the method is reported as the method's.
                return out;
            }
            if (out == null) {
                throw new IllegalStateException(interceptor.getClass().getName() + " returned null for " + method + ". Return the"
                    + " reply invocation.proceed() gave, or another " + replyType().getSimpleName() + ".");
            }
            if (!replyType().isInstance(out)) {
                throw new IllegalStateException(interceptor.getClass().getName() + " returned a " + out.getClass().getName()
                    + " for " + method + ", which replies with " + replyType().getName() + ". Return the reply"
                    + " invocation.proceed() gave, or another " + replyType().getSimpleName() + ".");
            }
            return out;
        }

        @SuppressWarnings("unchecked")
        private R reply(Object value) {
            return (R) value;
        }

        private boolean streamsOut() {
            return call.kind() == GrpcCalls.Kind.SERVER_STREAMING || call.kind() == GrpcCalls.Kind.BIDI_STREAMING;
        }

        /** Sends one reply, waiting while the client isn't ready for more. */
        private void send(R reply) {
            if (reply == null) {
                throw new IllegalArgumentException("Replies.send(null) in " + call.source() + ": send a message.");
            }
            lock.lock();
            try {
                while (!finished && !serverCall.isReady()) {
                    try {
                        changed.await(100, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new GrpcException(Status.Code.CANCELLED, "Interrupted while waiting for the client to read.", e);
                    }
                }
                if (finished) {
                    throw new GrpcException(cancelled ? Status.Code.CANCELLED : Status.Code.DEADLINE_EXCEEDED,
                        cancelled ? "The client cancelled " + method + "." : method + " passed its deadline.");
                }
                if (!headersSent) {
                    serverCall.sendHeaders(new Metadata());
                    headersSent = true;
                }
                serverCall.sendMessage(reply);
                sent++;
            } finally {
                lock.unlock();
            }
        }

        /** The streamed requests, in the order the client sent them. */
        private Requests<Q> requests() {
            return new Requests<>() {
                private boolean taken;

                @Override
                public Iterator<Q> iterator() {
                    if (taken) {
                        throw new IllegalStateException("The requests of " + method + " can be read once. Keep what you need"
                            + " from the first loop.");
                    }
                    taken = true;
                    return new Iterator<>() {
                        @Override
                        public boolean hasNext() {
                            lock.lock();
                            try {
                                while (inbox.isEmpty() && !halfClosed && !finished) {
                                    changed.await();
                                }
                                if (finished && cancelled) {
                                    throw new GrpcException(Status.Code.CANCELLED, "The client cancelled " + method + ".");
                                }
                                return !inbox.isEmpty();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new GrpcException(Status.Code.CANCELLED, "Interrupted while waiting for the next request.", e);
                            } finally {
                                lock.unlock();
                            }
                        }

                        @Override
                        public Q next() {
                            if (!hasNext()) {
                                throw new NoSuchElementException("The client sent no more requests to " + method + ".");
                            }
                            lock.lock();
                            try {
                                return inbox.poll();
                            } finally {
                                lock.unlock();
                            }
                        }
                    };
                }
            };
        }

        // ------------------------------------------------------------ ending

        private void expire(Duration after) {
            Thread t;
            lock.lock();
            try {
                if (finished) {
                    return;
                }
                finishLocked(Status.DEADLINE_EXCEEDED.withDescription(method + " didn't finish within its deadline of "
                    + after.toMillis() + " ms."), new Metadata());
                t = worker;
            } finally {
                lock.unlock();
            }
            if (t != null) {
                t.interrupt();
            }
        }

        private void finish(Status status, Metadata trailers) {
            lock.lock();
            try {
                finishLocked(status, trailers);
            } finally {
                lock.unlock();
            }
        }

        private void finishLocked(Status status, Metadata trailers) {
            if (finished) {
                return;
            }
            finished = true;
            changed.signalAll();
            try {
                serverCall.close(status, trailers);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "Couldn't close " + method + "; the client may have gone", e);
            }
        }

        private void interruptWorkerLocked() {
            if (worker != null) {
                worker.interrupt();
            }
        }

        private boolean finishedAlready() {
            lock.lock();
            try {
                return finished;
            } finally {
                lock.unlock();
            }
        }

        private void cancelTimer() {
            ScheduledFuture<?> timer = deadlineTimer;
            if (timer != null) {
                timer.cancel(false);
            }
        }

        private void withLock(Runnable action) {
            lock.lock();
            try {
                action.run();
            } finally {
                lock.unlock();
            }
        }

        private void record(Status status) {
            String code = status == null ? (cancelled ? "CANCELLED" : "DEADLINE_EXCEEDED") : status.getCode().name();
            long nanos = System.nanoTime() - started;
            Metrics metrics = app.metrics();
            if (metrics != null) {
                metrics.counter("grpc.server.calls", "gRPC calls served, by method and status", "method", method, "status", code)
                    .increment();
                metrics.timer("grpc.server.duration", "How long gRPC calls took", "method", method).recordNanos(nanos);
                int count;
                lock.lock();
                try {
                    count = sent + (call.kind() == GrpcCalls.Kind.CLIENT_STREAMING || call.kind() == GrpcCalls.Kind.BIDI_STREAMING
                        ? received : 0);
                } finally {
                    lock.unlock();
                }
                if (count > 0 && call.kind() != GrpcCalls.Kind.UNARY) {
                    metrics.counter("grpc.server.messages", "Messages streamed in and out of gRPC calls", "method", method)
                        .add(count);
                }
            }
            if (LOG.isLoggable(System.Logger.Level.INFO)) {
                LOG.log(System.Logger.Level.INFO, "gRPC " + method + " " + code + " in " + nanos / 1_000_000 + " ms");
            }
        }

        private String remote() {
            SocketAddress address = serverCall.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
            return address instanceof InetSocketAddress inet ? inet.getHostString() : "unknown";
        }
    }

    /** A byte count as people write it: 512 bytes, 4KB, 4.5MB. */
    static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " bytes";
        }
        if (bytes < 1024 * 1024) {
            return trim(bytes / 1024.0) + "KB";
        }
        return trim(bytes / (1024.0 * 1024)) + "MB";
    }

    private static String trim(double value) {
        String text = String.format(Locale.ROOT, "%.1f", value);
        return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
    }

    /** The metadata by lower-case key, without binary values. */
    static Map<String, List<String>> metadata(Metadata headers) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String key : headers.keys()) {
            if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX)) {
                continue;
            }
            Iterable<String> values = headers.getAll(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER));
            if (values != null) {
                List<String> list = new java.util.ArrayList<>();
                values.forEach(list::add);
                out.put(key.toLowerCase(Locale.ROOT), List.copyOf(list));
            }
        }
        return out;
    }

    /** A {@code grpc-timeout} value, such as {@code 500m} or {@code 10S}, or null when it can't be read. */
    static Duration parseTimeout(String value) {
        if (value.length() < 2) {
            return null;
        }
        long amount;
        try {
            amount = Long.parseLong(value.substring(0, value.length() - 1));
        } catch (NumberFormatException e) {
            return null;
        }
        return switch (value.charAt(value.length() - 1)) {
            case 'H' -> Duration.ofHours(amount);
            case 'M' -> Duration.ofMinutes(amount);
            case 'S' -> Duration.ofSeconds(amount);
            case 'm' -> Duration.ofMillis(amount);
            case 'u' -> Duration.ofNanos(amount * 1_000);
            case 'n' -> Duration.ofNanos(amount);
            default -> null;
        };
    }
}
