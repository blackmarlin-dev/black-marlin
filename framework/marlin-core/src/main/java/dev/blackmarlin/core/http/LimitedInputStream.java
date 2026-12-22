package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.spi.Refusals;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * A request body as Marlin reads it: refused with 413 past its limit, with 408 when it stops
 * arriving for longer than {@code marlin.server.read-timeout}, and with 400 when the engine can't
 * read it (a malformed chunk, a client that went away).
 */
final class LimitedInputStream extends FilterInputStream {

    private final long limit;
    private final String key;
    private final ReadWatch watch;
    private long read;
    /** When the read in progress started, or 0 between reads. */
    private volatile long readingSince;
    private volatile Thread reader;
    private boolean stalled;

    LimitedInputStream(InputStream in, long limit, String key) {
        this(in, limit, key, ReadWatch.NONE);
    }

    LimitedInputStream(InputStream in, long limit, String key, ReadWatch watch) {
        super(in);
        this.limit = limit;
        this.key = key;
        this.watch = watch;
        watch.watch(this);
    }

    static HttpStatusException tooLarge(long limit, String key) {
        return new HttpStatusException(413, "The request body is larger than " + Config.formatSize(limit)
            + ". Send a smaller one, or raise " + key + ".");
    }

    @Override
    public int read() throws IOException {
        begin();
        int b;
        try {
            b = super.read();
        } catch (IOException | RuntimeException e) {
            throw failed(e);
        } finally {
            end();
        }
        if (b >= 0) {
            count(1);
        }
        return b;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        begin();
        int n;
        try {
            n = super.read(buffer, offset, length);
        } catch (IOException | RuntimeException e) {
            throw failed(e);
        } finally {
            end();
        }
        if (n > 0) {
            count(n);
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        begin();
        long skipped;
        try {
            skipped = super.skip(n);
        } catch (IOException | RuntimeException e) {
            throw failed(e);
        } finally {
            end();
        }
        count(skipped);
        return skipped;
    }

    @Override
    public void close() throws IOException {
        watch.release(this);
        super.close();
    }

    /** Stops watching without closing: the request is over. */
    void release() {
        watch.release(this);
    }

    private void begin() {
        if (watch.enabled()) {
            reader = Thread.currentThread();
            readingSince = System.nanoTime() | 1;
        }
    }

    private void end() {
        if (!watch.enabled()) {
            return;
        }
        synchronized (this) {
            readingSince = 0;
            if (stalled) {
                // The sweeper interrupted this read: don't let the interrupt reach later code.
                Thread.interrupted();
                throw stalledError();
            }
        }
    }

    /** Called by the sweeper: interrupts the reader when its read has been blocked past the timeout. */
    void interruptIfStalled(long now, long timeoutNanos) {
        long since = readingSince;
        if (since == 0 || now - since <= timeoutNanos) {
            return;
        }
        synchronized (this) {
            if (readingSince == since && !stalled) {
                stalled = true;
                Thread thread = reader;
                if (thread != null) {
                    thread.interrupt();
                }
            }
        }
    }

    private RuntimeException failed(Exception e) {
        if (e instanceof HttpStatusException status) {
            return status;
        }
        // A read the sweeper interrupted ends as 408: end() runs next and throws that instead.
        return new HttpStatusException(400, "The request body couldn't be read: " + e.getMessage(), e);
    }

    private HttpStatusException stalledError() {
        String limit = Refusals.format(watch.timeout());
        Refusals.log(ReadWatch.KEY, "a request body stopped arriving for longer than " + limit);
        return new HttpStatusException(408, "The request body stopped arriving for longer than " + limit
            + ". Send it without pauses, or raise " + ReadWatch.KEY + ".");
    }

    private void count(long n) {
        read += n;
        if (read > limit) {
            throw tooLarge(limit, key);
        }
    }
}
