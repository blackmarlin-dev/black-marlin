package dev.blackmarlin.bench.jmh.libs;

import com.dslplatform.json.CompiledJson;
import java.util.List;

/** The request benchmark's request body, without its validation annotations. */
@CompiledJson
public record CreateOrder(String customer, List<OrderLine> lines) {
}
