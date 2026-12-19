# 0028. @Cached: method results cached from generated code

**Status:** accepted · **Date:** 2026-12-19

## Context
Apps cache to spare the database and slow services: a product by id, a price list, a token
introspection. Done by hand, the same mistakes recur:

- an entry is evicted before the transaction that changed the row commits, and a reader puts the
  old row back; or a read inside a transaction caches data that then rolls back;
- a tenant-scoped result is cached under a key without the tenant, and another tenant gets it;
- keys built from `toString()` of an object that doesn't define one, so nothing ever hits;
- each instance keeps its own copy and only the instance that wrote the change evicts it;
- a hundred requests miss at once and all load the same value (a stampede).

ADR 0016 planned `@Cached` as its own step after Redis, generated like `@Transactional`.

What others do: Spring's `@Cacheable` and `@CacheEvict` run through proxies, so a call from the
same class skips the cache; keys are SpEL strings checked at run time; evictions run before the
commit unless configured otherwise. Quarkus's `@CacheResult` and `@CacheInvalidate` are close to
Spring's, with build-time interception. NestJS's `CacheInterceptor` caches whole responses by URL.

## Decision

### K1. Annotations and the generated subclass
A new module, **marlin-cache**, with `@Cached` and `@CacheEvict`:

```java
public class Catalogue {

    @Cached(value = "products", ttl = "PT10M")
    public Product product(long id) { ... }

    @Transactional
    @CacheEvict(value = "products", key = "id")
    public void rename(long id, String name) { ... }

    @CacheEvict(value = "products", all = true)
    public void importAll(List<Product> products) { ... }
}
```

- The class's generated subclass (ADR 0009) overrides each method: `@Cached` looks the key up
  and calls `super` on a miss; `@CacheEvict` calls `super`, then evicts. A class with
  `@Transactional` and caching gets one subclass that does both, named `<Class>_Cached`; classes
  with transactions only keep `<Class>_Transactional`. Calls from the same class go through the
  override, so they're cached too.
- **The key is the method's parameters**, or the ones `key` names, written as a JSON array. Key
  parameters must be types that make a stable key: primitives and their boxes, `String`, `UUID`,
  enums, `java.time` values, `BigDecimal`, records, and collections of them. Anything else (a
  `Context`, a `Principal`, a class without a value form) fails the build, saying to name the
  parameters that identify the result.
- **Checked at build time:** a cache name belongs to one `@Cached` method; `@CacheEvict` must name
  a declared cache, and its key parameters must match that method's key in number and type;
  `@Cached` methods return a value (not `void` or an async type) and can't be `private`, `final`
  or `static`; `ttl` is a positive ISO-8601 duration.
- `Optional` results cache the value inside; an empty `Optional` or `null` isn't cached.

### K2. Stores and settings
```yaml
marlin:
  cache:
    store: memory        # or redis: shared by every instance (marlin-redis)
    ttl: PT10M           # for caches whose annotation doesn't set one
    max-entries: 10000   # per cache, in memory; least recently used go first
  caches:
    products:
      ttl: PT1M          # overrides the annotation
      store: redis
```
- **memory** keeps values in this process: fastest, and values aren't copied, so cache immutable
  values such as records. **redis** keeps them as JSON in Redis, shared by every instance.
- **Evictions reach every instance:** they're published on the app's `Broadcast` (ADR 0016), so
  with marlin-redis each instance's memory cache drops the entry. A gap in messages clears memory
  caches.
- `@Cached(local = true)` keeps a cache in memory whatever the settings. Results with `@Encrypt`
  components need it, so decrypted values never reach Redis; otherwise the build fails.
- `marlin.cache.enabled: false` turns caching off, such as to rule it out while debugging.

### K3. Correctness rules
- **Tenants:** when the app provides `Tenants` (ADR 0014), keys include the current tenant, and
  work inside `acrossTenants` uses its own entries. Through a core `DataScope` SPI that `Tenants`
  implements, so marlin-cache doesn't depend on marlin-data. Results that depend on the caller
  in other ways need the caller's id as a key parameter.
- **Transactions:** evictions run after the transaction commits (`Transactions.afterCommit`), or
  now when none is open. Inside an open transaction, `@Cached` methods neither read nor fill the
  cache, so uncommitted rows are never cached and the transaction sees its own writes.
- **Stampedes:** one caller per key and instance loads a missing value; the others wait for it.
- **Load-evict races:** a value loaded while its cache saw an eviction isn't stored, so a reader
  that started before a change can't put the old value back.
- Long keys are stored by their SHA-256.

### K4. Using caches directly
`Caches` can be injected: `caches.evict("products", id)`, `caches.clear("products")`, and
`caches.stats()` (hits, misses, bypasses, evictions per cache). The Dev UI section for caches comes
with the Dev UI work (next on the roadmap).

## Not doing
- **Caching HTTP responses** by URL: `ETag` and `Cache-Control` belong to routes, and response
  caching sits better in a CDN or proxy.
- **`@CachePut`** (writing a value into the cache on update): evicting is simpler and can't store
  a value that differs from what a read would load.
- **Caffeine or JCache** as dependencies: a small LRU map covers the memory store; a provider for
  either can follow behind `CacheStore`.
- **Refresh-ahead and stale-while-revalidate.** Possible later as settings on a cache.

## Consequences
- Core gains `DataScope`, `Transactions.active()`, and the processor's generated subclass handles
  caching. marlin-cache depends on core only, and on marlin-redis when `store: redis`.
- In memory, cached values are shared objects: a caller that changes one changes it for everyone.
  The docs say to cache records and immutable lists.
- `marlin add cache` adds the module and settings.

## As built
- **K1** is `framework/marlin-cache`: `@Cached(value, ttl, key, local)` and `@CacheEvict(value, key,
  all)`, repeatable. `TransactionalSubclass` in the processor writes one subclass per class:
  `<Class>_Cached` with a `Cache<T>` field per cached method, built by `caches.cache(name, source,
  ttl, local, TypeReference)`, so values read back from Redis keep their generic type. An evicting
  method calls `super` (inside the transaction when `@Transactional`), then `caches.evict` or
  `caches.clear`. `CacheChecks` holds the build checks; duplicate names and eviction keys are
  checked across the whole compilation.
- **K2:** `InMemoryCacheStore` (an access-ordered map per cache) and `RedisCacheStore` (keys
  `cache:<name>:<key>` under the app's Redis prefix; `clear` scans and unlinks). `CacheFeature`
  starts `Caches` with the transactions, the one `DataScope` and, when marlin-redis is on the
  classpath and the app provides `Redis`, the Redis store, built only if a cache uses it. Evictions
  are published as `origin\nname\nkey` on `marlin.cache`; an instance ignores its own messages.
  A reload re-reads `marlin.cache.*` and `marlin.caches.*` and empties memory caches.
- **K3:** `Tenants` implements `DataScope` (`tenant:<id>`, or `across-tenants`); `Db` implements
  `Transactions.active()`. Each `Cache` keeps an epoch bumped by every eviction; a load that saw
  the epoch change isn't stored. Single-flight uses a `CompletableFuture` per key. If the store
  can't be read, the method runs directly; a failed eviction in Redis is logged and the entry
  expires after its ttl.
- **K4:** `Caches.stats()` returns `Stats(name, source, store, ttl, hits, misses, bypasses,
  evictions)`; `store` is `off` for a disabled cache. Calls inside a transaction count as bypasses.
- Tests: `CachedMethodsTest` in the processor (generated code and each failing check);
  `CachingTest`, `CachesTest`, `InMemoryCacheStoreTest` and `RedisCacheStoreTest` (Redis in
  Docker) in marlin-cache; the generated-app e2e adds cache with `store: redis` to a Postgres app
  and evicts after a `@Transactional` change.
