package dev.blackmarlin.cache.app;

import dev.blackmarlin.core.http.RequestScope;
import dev.blackmarlin.core.spi.DataScope;

/** The tenant from an {@code X-Tenant} header, as marlin-data's Tenants would resolve it. */
public class HeaderTenant implements DataScope {

    @Override
    public String dataScope() {
        return RequestScope.find().flatMap(ctx -> ctx.header("X-Tenant")).map(t -> "tenant:" + t).orElse(null);
    }
}
