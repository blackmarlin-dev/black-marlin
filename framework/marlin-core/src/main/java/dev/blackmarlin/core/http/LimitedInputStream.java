package dev.blackmarlin.core.http;

import dev.blackmarlin.core.config.Config;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/** A request body that fails with 413 once it passes its limit, however the client sent it. */
final class LimitedInputStream extends FilterInputStream {

    private final long limit;
    private final String key;
    private long read;

    LimitedInputStream(InputStream in, long limit, String key) {
        super(in);
        this.limit = limit;
        this.key = key;
    }

    static HttpStatusException tooLarge(long limit, String key) {
        return new HttpStatusException(413, "The request body is larger than " + Config.formatSize(limit)
            + ". Send a smaller one, or raise " + key + ".");
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        if (b >= 0) {
            count(1);
        }
        return b;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int n = super.read(buffer, offset, length);
        if (n > 0) {
            count(n);
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        long skipped = super.skip(n);
        count(skipped);
        return skipped;
    }

    private void count(long n) {
        read += n;
        if (read > limit) {
            throw tooLarge(limit, key);
        }
    }
}
