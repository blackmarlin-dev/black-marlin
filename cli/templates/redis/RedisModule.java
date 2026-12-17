package {{basePkg}}.redis;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.redis.Redis;
import dev.blackmarlin.redis.RedisIdempotencyStore;

/**
 * Redis, shared by every instance of the app. Providing these is enough:
 * <ul>
 *   <li>@Idempotent routes keep responses in Redis, so a retry that reaches another instance still
 *       gets the first response;
 *   <li>Redis is the app's Broadcast, so caches such as marlin-access's are cleared on every instance;
 *   <li>/health/ready checks Redis.
 * </ul>
 * Import this module to inject Redis. Added by `marlin add redis`.
 */
@Module(exports = Redis.class)
public final class RedisModule {

    @Provides
    static Redis redis(Config config) {
        return Redis.builder().fromConfig(config).build();
    }

    @Provides
    static RedisIdempotencyStore idempotencyStore(Redis redis) {
        return new RedisIdempotencyStore(redis);
    }
}
