package dev.blackmarlin.core.http;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The stream behind a route's {@link EventStream}. The request's thread runs the route's handler
 * and then waits for the stream to close. Meanwhile a virtual thread writes what other threads
 * queued (channel events, sends from elsewhere) and a heartbeat when nothing was written for a
 * while, so a client that went away is noticed even while the handler loops. Every write holds one
 * lock, so events never interleave.
 */
final class DefaultEventStream implements EventStream {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.core.http");
    /** Wakes the owner when the stream is closed from another thread. */
    private static final String CLOSE = new String("close");

    private final EventChannels channels;
    private final String route;
    private final Duration heartbeat;
    private final ArrayBlockingQueue<String> queue;
    private final String lastEventId;
    private final ReentrantLock writing = new ReentrantLock();
    private final Set<String> subscriptions = ConcurrentHashMap.newKeySet();
    /** Guarded by itself, so a task added while the stream finishes runs exactly once. */
    private final List<Runnable> onClose = new java.util.ArrayList<>();
    private final AtomicBoolean finished = new AtomicBoolean();
    private volatile boolean closed;
    private volatile Thread owner;
    private final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    private volatile long lastWrite = System.nanoTime();
    private OutputStream out;

    DefaultEventStream(EventChannels channels, String route, Duration heartbeat, int buffer, String lastEventId) {
        this.channels = channels;
        this.route = route;
        this.heartbeat = heartbeat;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, buffer));
        this.lastEventId = lastEventId;
    }

    /** Runs on the request's thread once the response headers are ready, until the stream closes. */
    void run(OutputStream out, Handler handler) {
        this.out = out;
        this.owner = Thread.currentThread();
        channels.opened(this);
        try {
            // Sends the headers now, so the client knows the stream is open before the first event.
            write(": open\n\n");
            Thread writer = Thread.ofVirtual().name("marlin-events").start(this::drain);
            try {
                handler.accept(this);
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                if (!closed) {
                    LOG.log(System.Logger.Level.WARNING, "The event stream of " + route + " failed, so it was closed", e);
                }
            } finally {
                close();
                writer.join(heartbeat.toMillis() + 1000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            finish();
        }
    }

    /** Writes queued events, and a heartbeat when nothing was written for a while, until the stream closes. */
    private void drain() {
        try {
            while (!closed) {
                long idle = System.nanoTime() - lastWrite;
                long wait = Math.max(1, heartbeat.toNanos() - idle);
                String next = queue.poll(wait, TimeUnit.NANOSECONDS);
                if (next == null) {
                    if (System.nanoTime() - lastWrite >= heartbeat.toNanos()) {
                        write(": keep-alive\n\n");
                    }
                } else if (next != CLOSE) {
                    StringBuilder batch = new StringBuilder(next);
                    for (String more; (more = queue.poll()) != null; ) {
                        if (more != CLOSE) {
                            batch.append(more);
                        }
                    }
                    write(batch.toString());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void send(ServerEvent event) {
        if (closed) {
            return;
        }
        String wire = event.wire();
        if (Thread.currentThread() == owner) {
            write(wire);
        } else {
            enqueue(wire);
        }
    }

    @Override
    public void comment(String text) {
        StringBuilder s = new StringBuilder();
        for (String line : String.valueOf(text).split("\r\n|\r|\n", -1)) {
            s.append(": ").append(line).append('\n');
        }
        String wire = s.append('\n').toString();
        if (Thread.currentThread() == owner) {
            write(wire);
        } else {
            enqueue(wire);
        }
    }

    /** Queues an event for the owner to write. A client that can't keep up is disconnected, so it reconnects. */
    void enqueue(String wire) {
        if (closed) {
            return;
        }
        if (!queue.offer(wire)) {
            LOG.log(System.Logger.Level.WARNING, "A client of " + route + " isn't reading its event stream: " + queue.size()
                + " events are waiting (marlin.server.events.buffer). Closing it so it reconnects.");
            close();
        }
    }

    @Override
    public EventStream subscribe(String channel) {
        if (!closed && subscriptions.add(channel)) {
            channels.subscribe(channel, this);
        }
        return this;
    }

    @Override
    public EventStream unsubscribe(String channel) {
        if (subscriptions.remove(channel)) {
            channels.unsubscribe(channel, this);
        }
        return this;
    }

    @Override
    public Optional<String> lastEventId() {
        return Optional.ofNullable(lastEventId);
    }

    @Override
    public boolean isOpen() {
        return !closed;
    }

    @Override
    public EventStream onClose(Runnable task) {
        synchronized (onClose) {
            if (!finished.get()) {
                onClose.add(task);
                return this;
            }
        }
        task.run();
        return this;
    }

    @Override
    public void close() {
        closed = true;
        queue.clear();
        queue.offer(CLOSE);
        done.countDown();
    }

    private void write(String text) {
        writing.lock();
        try {
            if (closed) {
                return;
            }
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            lastWrite = System.nanoTime();
        } catch (IOException | java.io.UncheckedIOException e) {
            // The client went away. Helidon reports it unchecked.
            close();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "Writing to an event stream of " + route + " failed, so it was closed", e);
            close();
        } finally {
            writing.unlock();
        }
    }

    private void finish() {
        closed = true;
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        for (String channel : subscriptions) {
            channels.unsubscribe(channel, this);
        }
        subscriptions.clear();
        channels.closed(this);
        List<Runnable> tasks;
        synchronized (onClose) {
            tasks = List.copyOf(onClose);
        }
        for (Runnable task : tasks) {
            try {
                task.run();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "An event stream's onClose task failed", e);
            }
        }
    }
}
