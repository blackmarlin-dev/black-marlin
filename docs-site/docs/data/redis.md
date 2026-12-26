---
title: Redis
---

# Redis

One instance of an app can keep its state in memory. Behind a load balancer, a retry can reach
another instance and a revoked role can still be cached on another instance. `marlin add redis`
gives every instance one shared store:

```bash
marlin add redis
```

It adds `marlin-redis`, `marlin.redis.url` (from `REDIS_URL`), a key prefix, and
`redis/RedisModule`:

```java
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
```

Providing these is enough. Your controllers and services stay as they are:

| What | Before | With Redis |
| --- | --- | --- |
| `@Idempotent` responses | This instance's memory | Redis: a retry on any instance replays the first response |
| Access cache (`marlin add access`) | Cleared on the instance that changed it; others wait up to `cache-ttl` | Cleared on every instance at once |
| Readiness | | `/health/ready` checks Redis |

The app doesn't start if Redis can't be reached, and the error names the URL it tried, without
the password.

## Settings

```yaml
marlin:
  redis:
    url: ${REDIS_URL:redis://localhost:6379}   # rediss:// for TLS; redis://user:pass@host:6379/2
    prefix: "shop:"                            # starts every key and channel; quoted, as it ends in ":"
    pool-size: 16
    timeout: 2s
```

With `rediss://`, the server's certificate is checked against the JVM's trust store, with the
hostname. The prefix lets apps share a Redis without seeing each other's keys or messages.

## Using Redis yourself

Inject `Redis`. Calls block, which is what virtual threads are for; there's no reactive API.

```java
@Injectable
public class ReportCache {

    private final Redis redis;

    public ReportCache(Redis redis) {
        this.redis = redis;
    }

    public void save(String id, String json) {
        redis.set("report:" + id, json, Duration.ofMinutes(10));
    }

    public Optional<String> find(String id) {
        return redis.get("report:" + id);
    }
}
```

Other calls work the same way:

```java
if (redis.setIfAbsent("lock:payouts", instanceId, Duration.ofMinutes(5))) {
    // only one instance runs this
}

long views = redis.increment("views:" + postId, Duration.ofDays(1));   // expires a day after the first view
```

| Method | Does |
| --- | --- |
| `get(key)` | The value, or empty |
| `set(key, value, ttl)` | Sets it, expiring after `ttl` |
| `setIfAbsent(key, value, ttl)` | Sets it only if new; true when it did. A lock or a claim |
| `replace(key, value, ttl)` | Sets it only if it exists |
| `delete(key)` | True when it existed |
| `increment(key, ttl)` | Counts within a window that starts at the first increment |
| `eval(script, keys, args)` | A Lua script, run atomically; keys get the prefix |
| `jedis()` | The Jedis client, for everything else; wrap keys in `redis.key(...)` |

Every value expires. Leaving keys behind forever is the most common way a Redis fills up.

## Sessions in Redis

[Cookie sessions](../security/accounts.md#cookie-sessions-for-browsers) are kept in Postgres by
`marlin add accounts`, which every instance already shares. To keep them in Redis instead, so
they expire on their own and each request skips a database read, change the store in
`AccountsModule` and import `RedisModule` there:

```java
@Provides
static Sessions sessions(Redis redis, Config config) {
    return Sessions.builder(new RedisSessionStore(redis)).fromConfig(config).build();
}
```

Signing out everywhere still ends every session of the account; each account's session ids are
kept in a set, so that's one call.

## Messages between instances

`Redis` is also the app's `Broadcast`: a message published on one instance reaches every
instance with the same prefix. marlin-access uses it to clear its cache. Your own caches can use
it too:

```java
@Injectable
public class PriceCache implements Broadcast.Subscriber {

    private final Map<String, Price> prices = new ConcurrentHashMap<>();
    private Broadcast broadcast;

    @Override
    public void connect(Broadcast broadcast) {        // called when the app starts
        this.broadcast = broadcast;
        broadcast.subscribe("prices", new Broadcast.Listener() {
            public void onMessage(String sku) { prices.remove(sku); }
            public void onGap() { prices.clear(); }     // reconnected: messages may have been missed
        });
    }

    public void changed(String sku) {
        broadcast.publish("prices", sku);               // every instance, this one included
    }
}
```

Delivery is best effort, as with Redis pub/sub: while the connection is down, messages are
lost. When it comes back, every listener's `onGap()` runs, so a cache throws away what it may
have missed. Without Redis, the broadcast stays within the process.

## In tests

With `marlin-testcontainers` (which `marlin add redis` adds), tests get their own Redis in
Docker, started once per run, and `marlin.redis.url` points at it:

```yaml
# application-test.yml
marlin:
  test:
    redis:
      enabled: true          # false to use marlin.redis.url as configured
      image: redis:8-alpine
```
