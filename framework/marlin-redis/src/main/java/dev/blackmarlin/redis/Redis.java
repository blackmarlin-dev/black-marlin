package dev.blackmarlin.redis;

import dev.blackmarlin.core.Lifecycle;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import dev.blackmarlin.core.spi.Broadcast;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import redis.clients.jedis.ConnectionPoolConfig;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.RedisClient;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.exceptions.JedisException;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.util.JedisURIHelper;

/**
 * The app's Redis: a small set of commands with key prefixes, a health check, and the app's
 * {@link Broadcast} over Redis pub/sub. Calls block, which is what virtual threads are for. For
 * other commands use {@link #jedis()}, the underlying Jedis client.
 *
 * <pre>{@code
 * @Provides
 * static Redis redis(Config config) {
 *     return Redis.builder().fromConfig(config).build();
 * }
 *
 * redis.set("greeting", "hello", Duration.ofMinutes(5));
 * long views = redis.increment("views:" + postId, Duration.ofDays(1));
 * }</pre>
 *
 * <p>Every key passes through {@link #key(String)}, which adds {@code marlin.redis.prefix}, so
 * apps can share a Redis. Connection failures are thrown as {@link RedisException} saying how to
 * fix them.
 */
public final class Redis implements Lifecycle, HealthCheck, Broadcast, AutoCloseable {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.redis");

    private final UnifiedJedis jedis;
    private final String prefix;
    private final String where;
    private final Map<String, List<Listener>> listeners = new ConcurrentHashMap<>();
    private volatile Thread subscriber;
    private volatile JedisPubSub pubSub;
    private volatile boolean closed;

    private Redis(UnifiedJedis jedis, String prefix, String where) {
        this.jedis = jedis;
        this.prefix = prefix;
        this.where = where;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** A Redis over a Jedis client you built, such as a cluster client. */
    public static Redis of(UnifiedJedis jedis, String prefix) {
        return new Redis(jedis, prefix, "the configured Redis");
    }

    // ---------------------------------------------------------------- commands

    /** {@code key} with the app's prefix, as it is in Redis. Use it with {@link #jedis()}. */
    public String key(String key) {
        return prefix + key;
    }

    public Optional<String> get(String key) {
        return call(() -> Optional.ofNullable(jedis.get(key(key))));
    }

    /** Sets {@code key}, expiring after {@code ttl}. */
    public void set(String key, String value, Duration ttl) {
        call(() -> jedis.set(key(key), value, SetParams.setParams().px(millis(ttl))));
    }

    /** Sets {@code key} only if it already exists; true when it was set. */
    public boolean replace(String key, String value, Duration ttl) {
        return call(() -> "OK".equals(jedis.set(key(key), value, SetParams.setParams().xx().px(millis(ttl)))));
    }

    /** Sets {@code key} only if it doesn't exist; true when it was set. A lock or a claim. */
    public boolean setIfAbsent(String key, String value, Duration ttl) {
        return call(() -> "OK".equals(jedis.set(key(key), value, SetParams.setParams().nx().px(millis(ttl)))));
    }

    /** Deletes {@code key}; true when it existed. */
    public boolean delete(String key) {
        return call(() -> jedis.del(key(key)) > 0);
    }

    /**
     * Adds one to a counter and returns the new value. A new counter expires after {@code ttl};
     * later increments keep that expiry, so it counts within a fixed window.
     */
    public long increment(String key, Duration ttl) {
        Object result = eval("""
            local n = redis.call('INCR', KEYS[1])
            if n == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
            return n""", List.of(key), List.of(Long.toString(millis(ttl))));
        return (Long) result;
    }

    /**
     * Runs a Lua script atomically. {@code keys} get the prefix; read them as {@code KEYS[n]}
     * and the arguments as {@code ARGV[n]}.
     */
    public Object eval(String script, List<String> keys, List<String> args) {
        return call(() -> jedis.eval(script, keys.stream().map(this::key).toList(), args));
    }

    /** The Jedis client, for commands this class doesn't have. Keys aren't prefixed there: use {@link #key(String)}. */
    public UnifiedJedis jedis() {
        return jedis;
    }

    // ---------------------------------------------------------------- broadcast

    @Override
    public void publish(String channel, String message) {
        call(() -> jedis.publish(key(channel), message));
    }

    /**
     * Listens on {@code channel}. One background virtual thread receives every channel; when the
     * connection drops it reconnects and tells listeners of the gap.
     */
    @Override
    public void subscribe(String channel, Listener listener) {
        listeners.computeIfAbsent(key(channel), c -> new CopyOnWriteArrayList<>()).add(listener);
        startSubscriber();
    }

    private synchronized void startSubscriber() {
        if (subscriber != null || closed) {
            return;
        }
        subscriber = Thread.ofVirtual().name("marlin-redis-subscriber").start(this::receive);
    }

    private void receive() {
        Duration backoff = Duration.ofMillis(100);
        boolean connectedBefore = false;
        while (!closed) {
            boolean[] subscribed = {false};
            boolean reconnect = connectedBefore;
            JedisPubSub handler = new JedisPubSub() {
                @Override
                public void onPSubscribe(String pattern, int count) {
                    subscribed[0] = true;
                    if (reconnect) {
                        listeners.values().forEach(list -> list.forEach(Redis::gap));
                        LOG.log(System.Logger.Level.INFO, "Reconnected to Redis for broadcasts");
                    }
                }

                @Override
                public void onPMessage(String pattern, String channel, String message) {
                    for (Listener listener : listeners.getOrDefault(channel, List.of())) {
                        try {
                            listener.onMessage(message);
                        } catch (RuntimeException e) {
                            LOG.log(System.Logger.Level.WARNING, "A listener of " + channel + " failed", e);
                        }
                    }
                }
            };
            pubSub = handler;
            try {
                jedis.psubscribe(handler, prefix + "*");       // blocks until unsubscribed or disconnected
            } catch (JedisException e) {
                if (closed) {
                    return;
                }
                LOG.log(System.Logger.Level.WARNING, "Lost the Redis connection for broadcasts (" + e.getMessage()
                    + "); retrying in " + backoff.toMillis() + " ms");
            }
            connectedBefore |= subscribed[0];
            if (subscribed[0]) {
                backoff = Duration.ofMillis(100);
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = backoff.multipliedBy(2).compareTo(Duration.ofSeconds(5)) > 0 ? Duration.ofSeconds(5) : backoff.multipliedBy(2);
        }
    }

    private static void gap(Listener listener) {
        try {
            listener.onGap();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "A broadcast listener failed after a reconnect", e);
        }
    }

    // ---------------------------------------------------------------- lifecycle and health

    /** Fails startup when Redis can't be reached, with the URL to check. */
    @Override
    public void onStart() {
        call(jedis::ping);
    }

    @Override
    public void onStop() {
        close();
    }

    @Override
    public void close() {
        closed = true;
        JedisPubSub handler = pubSub;
        if (handler != null && handler.isSubscribed()) {
            try {
                handler.punsubscribe();
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "Unsubscribing from Redis failed", e);
            }
        }
        Thread thread = subscriber;
        if (thread != null) {
            thread.interrupt();
        }
        jedis.close();
    }

    @Override
    public String name() {
        return "redis";
    }

    @Override
    public Health check() {
        return "PONG".equals(jedis.ping()) ? Health.up() : Health.down("Redis didn't answer PING");
    }

    private <T> T call(java.util.function.Supplier<T> command) {
        try {
            return command.get();
        } catch (redis.clients.jedis.exceptions.JedisConnectionException e) {
            String reason = e.getMessage() == null ? "no answer" : e.getMessage().replaceAll("\\.+$", "");
            throw new RedisException("Can't reach Redis at " + where + ": " + reason + ". Start it (docker run -p 6379:6379"
                + " redis:8-alpine), or set REDIS_URL / marlin.redis.url.", e);
        } catch (JedisException e) {
            throw new RedisException("Redis failed: " + e.getMessage(), e);
        }
    }

    private static long millis(Duration ttl) {
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("A Redis expiry must be positive, not " + ttl + ".");
        }
        return Math.max(1, ttl.toMillis());
    }

    /** A failed Redis command, or a Redis that can't be reached. */
    public static final class RedisException extends RuntimeException {
        RedisException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static final class Builder {
        private String url = "redis://localhost:6379";
        private String prefix = "";
        private int poolSize = 16;
        private Duration timeout = Duration.ofSeconds(2);
        private String username;
        private String password;
        private Config config;

        /**
         * {@code redis://[user:password@]host:port[/database]}, or {@code rediss://} for TLS.
         * Default {@code redis://localhost:6379}.
         */
        public Builder url(String url) {
            this.url = Objects.requireNonNull(url);
            return this;
        }

        /** Put in front of every key and channel, such as {@code shop:}, so apps can share a Redis. */
        public Builder prefix(String prefix) {
            this.prefix = Objects.requireNonNull(prefix);
            return this;
        }

        /** The most connections open at once. Default 16; the broadcast subscriber holds one. */
        public Builder poolSize(int size) {
            this.poolSize = size;
            return this;
        }

        /** How long to wait to connect and for each reply. Default 2 seconds. */
        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        /**
         * Reads {@code marlin.redis.url}, {@code .prefix}, {@code .pool-size}, {@code .timeout},
         * and {@code .username} and {@code .password}, which take the place of the URL's. A
         * reload that changes {@code .username} or {@code .password} rotates them without a
         * restart.
         */
        public Builder fromConfig(Config config) {
            this.config = config;
            config.get("marlin.redis.url").ifPresent(this::url);
            config.get("marlin.redis.username").filter(v -> !v.isBlank()).ifPresent(v -> username = v);
            config.get("marlin.redis.password").filter(v -> !v.isBlank()).ifPresent(v -> password = v);
            prefix = config.getString("marlin.redis.prefix", prefix);
            poolSize = config.getInt("marlin.redis.pool-size", poolSize);
            timeout = config.getDuration("marlin.redis.timeout", timeout);
            return this;
        }

        public Redis build() {
            URI uri;
            try {
                uri = URI.create(url.strip());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("marlin.redis.url isn't a URL: use redis://host:6379, or rediss:// for TLS.", e);
            }
            if (!"redis".equals(uri.getScheme()) && !"rediss".equals(uri.getScheme()) || uri.getHost() == null) {
                throw new IllegalStateException("marlin.redis.url must look like redis://host:6379 or rediss://host:6380"
                    + " (TLS), not " + redact(uri) + ".");
            }
            if (poolSize < 2) {
                throw new IllegalStateException("marlin.redis.pool-size must be at least 2: the broadcast subscriber keeps one connection.");
            }
            ConnectionPoolConfig pool = new ConnectionPoolConfig();
            pool.setMaxTotal(poolSize);
            pool.setMaxIdle(poolSize);
            pool.setMaxWait(timeout);
            String user = username != null ? username : JedisURIHelper.getUser(uri);
            String pass = password != null ? password : JedisURIHelper.getPassword(uri);
            // New connections ask for the credentials, so a rotation reaches every connection opened after it.
            var credentials = new java.util.concurrent.atomic.AtomicReference<redis.clients.jedis.RedisCredentials>(
                new redis.clients.jedis.DefaultRedisCredentials(user, pass));
            RedisClient client = RedisClient.builder()
                .hostAndPort(JedisURIHelper.getHostAndPort(uri))
                .clientConfig(clientConfig(uri, pass == null ? null : credentials::get))
                .poolConfig(pool)
                .build();
            Redis redis = new Redis(client, prefix, redact(uri));
            if (config != null && password != null) {
                config.watch(List.of("marlin.redis.username", "marlin.redis.password"), rotation(uri, credentials));
            }
            return redis;
        }

        private redis.clients.jedis.JedisClientConfig clientConfig(URI uri,
                                                                   java.util.function.Supplier<redis.clients.jedis.RedisCredentials> credentials) {
            int millis = (int) timeout.toMillis();
            var config = redis.clients.jedis.DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(millis)
                .socketTimeoutMillis(millis)
                .clientName("marlin");
            if (credentials != null) {
                config.credentialsProvider(credentials);
            }
            if (JedisURIHelper.isRedisSSLScheme(uri)) {
                config.sslOptions(redis.clients.jedis.SslOptions.defaults());     // the JVM's trust store, hostname checked
            }
            if (JedisURIHelper.hasDbIndex(uri)) {
                config.database(JedisURIHelper.getDBIndex(uri));
            }
            return config.build();
        }

        /**
         * Takes a rotated username or password: a reload first signs in with them, and fails
         * without changing anything if Redis refuses. Connections opened after that use them;
         * open ones stay signed in.
         */
        private dev.blackmarlin.core.config.ConfigChange rotation(URI uri,
                java.util.concurrent.atomic.AtomicReference<redis.clients.jedis.RedisCredentials> credentials) {
            return new dev.blackmarlin.core.config.ConfigChange() {
                @Override
                public void check(Config fresh) {
                    var next = next(fresh);
                    try (var probe = new redis.clients.jedis.Jedis(JedisURIHelper.getHostAndPort(uri), clientConfig(uri, () -> next))) {
                        probe.ping();
                    } catch (JedisException e) {
                        throw new RedisException("Redis at " + redact(uri) + " refused them (" + e.getMessage() + "). Give the"
                            + " Redis user the new password first (ACL SETUSER), then change marlin.redis.password", e);
                    }
                }

                @Override
                public void apply(Config fresh) {
                    credentials.set(next(fresh));
                    LOG.log(System.Logger.Level.INFO, "Redis credentials rotated: new connections use them.");
                }

                private redis.clients.jedis.RedisCredentials next(Config fresh) {
                    String pass = fresh.get("marlin.redis.password").filter(v -> !v.isBlank()).orElseThrow(() -> new RedisException(
                        "marlin.redis.password is now empty. Set the new password, or restart to connect without one", null));
                    String user = fresh.get("marlin.redis.username").filter(v -> !v.isBlank()).orElse(JedisURIHelper.getUser(uri));
                    return new redis.clients.jedis.DefaultRedisCredentials(user, pass);
                }
            };
        }

        /** The URL without its password, for messages. */
        private static String redact(URI uri) {
            String info = uri.getUserInfo();
            return info == null ? uri.toString() : uri.toString().replace(info + "@", (info.contains(":")
                ? info.substring(0, info.indexOf(':')) + ":***" : "***") + "@");
        }
    }
}
