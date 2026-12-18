package dev.blackmarlin.storage;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Stream helpers the storages share. */
final class Streams {

    private Streams() {
    }

    /** At most {@code length} bytes of {@code in}; all of it when {@code length} is negative. */
    static InputStream bounded(InputStream in, long length) {
        if (length < 0) {
            return in;
        }
        return new FilterInputStream(in) {
            private long left = length;

            @Override
            public int read() throws IOException {
                if (left <= 0) {
                    return -1;
                }
                int b = super.read();
                if (b >= 0) {
                    left--;
                }
                return b;
            }

            @Override
            public int read(byte[] buffer, int offset, int count) throws IOException {
                if (left <= 0) {
                    return -1;
                }
                int n = super.read(buffer, offset, (int) Math.min(count, left));
                if (n > 0) {
                    left -= n;
                }
                return n;
            }

            @Override
            public long skip(long n) throws IOException {
                long skipped = super.skip(Math.min(n, left));
                left -= skipped;
                return skipped;
            }

            @Override
            public int available() throws IOException {
                return (int) Math.min(super.available(), left);
            }
        };
    }

    /** Fails when a stream's size doesn't match the length its caller declared. */
    static void checkLength(String storage, String key, long declared, long actual) {
        if (declared >= 0 && declared != actual) {
            throw new StorageException("Storage '" + storage + "' was told '" + key + "' has " + declared + " bytes, but the stream"
                + " had " + actual + ". Pass the stream's real length, or -1 when it isn't known.");
        }
    }

    /** The content type to store: the given one, or one guessed from the key. */
    static String contentType(String key, String contentType) {
        return contentType == null || contentType.isBlank() ? dev.blackmarlin.core.http.MediaTypes.forFilename(key) : contentType;
    }
}
