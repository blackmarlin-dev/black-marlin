package dev.blackmarlin.bench.jmh.libs;

import com.dslplatform.json.CompiledJson;

/** A line of {@link CreateOrder}. */
@CompiledJson
public record OrderLine(String sku, int quantity) {
}
