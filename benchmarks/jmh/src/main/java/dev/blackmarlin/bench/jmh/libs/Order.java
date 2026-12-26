package dev.blackmarlin.bench.jmh.libs;

import com.dslplatform.json.CompiledJson;
import java.util.UUID;

/** The request benchmark's order, with DSL-JSON's annotation; Jackson ignores it. */
@CompiledJson
public record Order(UUID id, String customer, int items) {
}
