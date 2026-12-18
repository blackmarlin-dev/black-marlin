package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.client.Http;
import dev.blackmarlin.testing.StubServer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** {{Name}}Client against a stand-in for the {{name}} service. */
class {{Name}}ClientTest {

    private final StubServer service = StubServer.start();
    private final Http http = Http.builder().baseUrl(service.url()).build();
    private final {{Name}}Client client = new {{Name}}Client_Client(http);

    @AfterEach
    void stop() {
        http.close();
        service.close();
    }

    @Test
    void lists() {
        service.on("GET", "/items").reply(200, List.of(Map.of("id", "1", "name", "First")));

        assertEquals(List.of(new {{Name}}Client.Item("1", "First")), client.list(20));
        assertEquals("20", service.lastRequest().queryParam("limit").orElseThrow());
    }

    @Test
    void aMissingItemIsEmpty() {
        service.on("GET", "/items/{id}").reply(404);

        assertTrue(client.find("nope").isEmpty());
    }

    @Test
    void creates() {
        service.on("POST", "/items").reply(201, Map.of("id", "2", "name", "Second"));

        assertEquals("Second", client.create(new {{Name}}Client.NewItem("Second")).name());
        assertEquals(Map.of("name", "Second"), service.lastRequest().json(Map.class));
    }
}
