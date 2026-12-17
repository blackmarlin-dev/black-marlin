package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.http.IdempotencyStore;
import dev.blackmarlin.core.http.InMemoryIdempotencyStore;
import dev.blackmarlin.core.spi.Broadcast;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Shared stores are found among the providers, as marlin-redis provides them. */
class SharedProvidersTest {

    private static MarlinApp app() {
        Config config = Config.load(Path.of("."), new String[] {"--marlin.server.port=0", "--marlin.server.host=127.0.0.1",
            "--marlin.server.engine=jdk"}, Map.of(), SharedProvidersTest.class.getClassLoader());
        return new MarlinApp(config);
    }

    static final class Recorder implements Broadcast {
        final List<String> published = new ArrayList<>();

        @Override
        public void publish(String channel, String message) {
            published.add(channel + " " + message);
        }

        @Override
        public void subscribe(String channel, Listener listener) {
        }
    }

    static final class Cache implements Broadcast.Subscriber {
        Broadcast connected;

        @Override
        public void connect(Broadcast broadcast) {
            connected = broadcast;
        }
    }

    @Test
    void aProvidedStoreAndBroadcastAreUsed() {
        MarlinApp app = app();
        IdempotencyStore store = new InMemoryIdempotencyStore();
        Recorder broadcast = new Recorder();
        Cache cache = new Cache();
        app.container().register(IdempotencyStore.class, store);
        app.container().register(Recorder.class, broadcast);
        app.container().register(Cache.class, cache);
        RunningApp running = app.listen();
        try {
            assertSame(store, app.idempotencyStore());
            assertSame(broadcast, app.broadcast());
            assertSame(broadcast, cache.connected, "subscribers are connected to the app's broadcast");
        } finally {
            running.stop();
        }
    }

    @Test
    void withoutProvidersBroadcastsStayInTheProcess() {
        MarlinApp app = app();
        Cache cache = new Cache();
        app.container().register(Cache.class, cache);
        RunningApp running = app.listen();
        try {
            List<String> heard = new ArrayList<>();
            cache.connected.subscribe("c", heard::add);
            app.broadcast().publish("c", "hello");
            assertTrue(heard.contains("hello"));
            assertTrue(app.idempotencyStore() instanceof InMemoryIdempotencyStore);
        } finally {
            running.stop();
        }
    }

    @Test
    void twoBroadcastsAreAnError() {
        MarlinApp app = app();
        app.container().register(Recorder.class, new Recorder());
        app.container().register(Broadcast.class, Broadcast.local());
        IllegalStateException e = assertThrows(IllegalStateException.class, app::listen);
        assertTrue(e.getMessage().contains("Only one Broadcast"), e.getMessage());
    }
}
