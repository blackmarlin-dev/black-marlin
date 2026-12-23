package dev.blackmarlin.network;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The Tor exit list: parsing, lookups and downloads that fail. Never reaches the real list. */
class TorExitsTest {

    @Test
    void parsesTheListAndMatchesEverySpellingOfAnAddress() {
        TorExits tor = TorExits.of(List.of("# exits", "185.220.101.1", "", "2a0b:f4c2:0000:0000:0000:0000:0000:0010", "junk", "example.com"));
        assertEquals(2, tor.size());
        assertEquals(Optional.of(true), tor.contains("185.220.101.1"));
        assertEquals(Optional.of(true), tor.contains("2a0b:f4c2::10"));
        assertEquals(Optional.of(true), tor.contains("::ffff:185.220.101.1"));
        assertEquals(Optional.of(false), tor.contains("41.58.3.4"));
        assertEquals(Optional.of(false), tor.contains("not an address"));
    }

    @Test
    void untilTheFirstDownloadTorIsUnknownNotNo() {
        TorExits tor = TorExits.from(URI.create("http://127.0.0.1:9/list"), Duration.ofDays(1));
        assertFalse(tor.loaded());
        assertEquals(Optional.empty(), tor.contains("185.220.101.1"));
    }

    @Test
    void aFailedDownloadKeepsTheLastList() throws Exception {
        AtomicInteger status = new AtomicInteger(200);
        AtomicReference<String> body = new AtomicReference<>("185.220.101.1\n185.220.101.2\n");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/list", exchange -> {
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            TorExits tor = TorExits.from(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/list"), Duration.ofDays(1));
            tor.refresh();
            assertEquals(2, tor.size());

            status.set(503);
            IOException unavailable = assertThrows(IOException.class, tor::refresh);
            assertTrue(unavailable.getMessage().contains("503"), unavailable.getMessage());
            status.set(200);
            body.set("<html>maintenance</html>");
            IOException notAList = assertThrows(IOException.class, tor::refresh);
            assertTrue(notAList.getMessage().contains("no addresses"), notAList.getMessage());
            assertEquals(Optional.of(true), tor.contains("185.220.101.2"), "the last list is kept");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void refreshingTooOftenIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
            () -> TorExits.from(TorExits.LIST, Duration.ofMinutes(1)));
        assertTrue(e.getMessage().contains("PT10M or longer"), e.getMessage());
    }
}
