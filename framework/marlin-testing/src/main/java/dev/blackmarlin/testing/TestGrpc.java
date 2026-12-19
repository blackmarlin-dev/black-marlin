package dev.blackmarlin.testing;

import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.okhttp.OkHttpChannelBuilder;
import io.grpc.stub.MetadataUtils;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Channels to a test app's gRPC services, apart from TestApp so apps without gRPC never load these
 * types. One plaintext HTTP/2 connection per test app, closed with it.
 */
final class TestGrpc {

    private final int port;
    private final List<ManagedChannel> open = new CopyOnWriteArrayList<>();
    private volatile ManagedChannel channel;

    TestGrpc(int port) {
        this.port = port;
    }

    Channel channel(String header, String value) {
        ManagedChannel base = base();
        if (header == null) {
            return base;
        }
        Metadata metadata = new Metadata();
        metadata.put(Metadata.Key.of(header.toLowerCase(Locale.ROOT), Metadata.ASCII_STRING_MARSHALLER), value);
        return ClientInterceptors.intercept(base, MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    private ManagedChannel base() {
        ManagedChannel c = channel;
        if (c == null) {
            synchronized (this) {
                c = channel;
                if (c == null) {
                    try {
                        c = OkHttpChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
                    } catch (NoClassDefFoundError e) {
                        throw new IllegalStateException("TestApp.grpc needs marlin-grpc on the test classpath. Run marlin add grpc.", e);
                    }
                    open.add(c);
                    channel = c;
                }
            }
        }
        return c;
    }

    void close() {
        for (ManagedChannel c : open) {
            c.shutdownNow();
            try {
                c.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
