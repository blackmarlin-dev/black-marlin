package bench;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The five routes every app in benchmarks/frameworks serves, written the way Spring's guides show. */
@RestController
public class BenchController {

    public record Message(String message) {
    }

    public record OrderLine(@NotBlank String sku, @Positive int quantity) {
    }

    public record CreateOrder(@NotBlank @Size(max = 64) String customer, @Size(min = 1, max = 50) List<@Valid OrderLine> lines) {
    }

    public record Order(UUID id, String customer, int items) {
    }

    private final Worlds worlds;

    public BenchController(Worlds worlds) {
        this.worlds = worlds;
    }

    @GetMapping(value = "/plaintext", produces = MediaType.TEXT_PLAIN_VALUE)
    public String plaintext() {
        return "Hello, World!";
    }

    @GetMapping("/json")
    public Message json() {
        return new Message("Hello, World!");
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    public Order create(@Valid @RequestBody CreateOrder request) {
        return new Order(UUID.randomUUID(), request.customer(), request.lines().size());
    }

    @GetMapping("/db")
    public World db() {
        return worlds.findById(randomId()).orElseThrow();
    }

    @GetMapping("/queries")
    public List<World> queries(@RequestParam(required = false) Integer count) {
        int n = count == null ? 1 : Math.clamp(count, 1, 500);
        List<World> result = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            result.add(worlds.findById(randomId()).orElseThrow());
        }
        return result;
    }

    private static int randomId() {
        return ThreadLocalRandom.current().nextInt(1, 10_001);
    }
}
