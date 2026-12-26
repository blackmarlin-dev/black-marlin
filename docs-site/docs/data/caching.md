---
title: Caching
---

# Caching

marlin-cache keeps method results so the next call with the same arguments skips the database or
the slow service. There is no proxy: the build finds `@Cached` and `@CacheEvict`, checks them, and
writes a subclass that looks the key up before calling your method.

```bash
marlin add cache
```

`marlin add cache` adds the dependency and the `marlin.cache` settings.

## Caching a result

Put `@Cached` on a public method of a provider, and `@CacheEvict` on the methods that change what
it returns:

```java
@Injectable
public class Catalogue {

    private final ProductRepository products;

    public Catalogue(ProductRepository products) {
        this.products = products;
    }

    @Cached(value = "products", ttl = "PT10M")
    public Optional<Product> product(long id) {
        return products.findById(id);
    }

    @Transactional
    @CacheEvict(value = "products", key = "id")
    public void rename(long id, String name) {
        products.rename(id, name);
    }

    @CacheEvict(value = "products", all = true)
    public void importAll(List<Product> rows) {
        products.insertAll(rows);
    }
}
```

- **The key is the method's parameters**, or the ones `key` names. `@CacheEvict(key = ...)` names
  the parameters that match the cached method's key, in the same order and of the same types.
  `all = true` empties the cache.
- **Calls from the same class are cached too**, because the generated subclass overrides the method
  itself. `both()` calling `product(1)` goes through the cache.
- `Optional` results cache the value inside. An empty `Optional` or `null` isn't cached, so the next
  call looks again.
- `ttl` is an ISO-8601 duration. Without one, the cache uses `marlin.cache.ttl`.

In memory, cached values are shared: every caller gets the same object. Cache records and
immutable lists, and don't change what a cached method returns.

## What the build checks

The build fails, saying what to change, when:

- a key parameter can't make a stable key. Primitives, `String`, `UUID`, enums, `java.time` values,
  `BigDecimal`, records and lists of them can. A `Context`, a `Principal` or a class without a value
  form can't: name the parameters that identify the result with `key`;
- two `@Cached` methods use the same cache name;
- a `@CacheEvict` names a cache no `@Cached` method declares, or its key doesn't match that
  method's key;
- a `@Cached` method returns nothing or an async type, or is `private`, `final` or `static`;
- a result has `@Encrypt` fields and the cache isn't `local = true`, which would put decrypted
  values in Redis.

## Transactions and tenants

- **Evictions wait for the commit.** Inside a transaction, `@CacheEvict` runs when it commits, and
  not at all when it rolls back. A reader can't load the old row back between your update and the
  commit.
- **Inside a transaction the cache is skipped.** `@Cached` methods neither read nor fill it, so
  uncommitted rows are never cached and the transaction sees its own writes.
- **Each tenant has its own entries** when the app provides `Tenants`: the key includes the current
  tenant, and work inside `acrossTenants` uses entries of its own. A result that depends on the
  caller in any other way needs the caller's id as a parameter.
- **One caller loads a missing value.** When many requests miss the same key at once, one calls
  the method and the others wait for its result.
- **A value loaded during an eviction isn't stored**, so a slow reader that started before a change
  can't put the old value back.

## Stores and settings

```yaml
marlin:
  cache:
    store: memory        # or redis: shared by every instance
    ttl: PT10M           # for caches whose @Cached doesn't set one
    max-entries: 10000   # per cache, in each instance's memory
  caches:
    products:
      ttl: PT1M          # overrides the annotation
      store: redis
      enabled: true
```

- **memory** keeps values in the process. When a cache is full, the entry read least recently goes
  first.
- **redis** keeps values as JSON in Redis, shared by every instance. It needs `marlin add redis`;
  without it, startup fails and says so.
- **Evictions reach every instance.** They're published on the app's broadcast channel, so with
  Redis each instance drops its memory copy too. If messages may have been missed, memory caches
  are emptied.
- `@Cached(local = true)` keeps a cache in memory whatever the settings.
- `marlin.cache.enabled: false` turns caching off, such as while debugging; `marlin.caches.<name>.enabled: false`
  turns off one cache. Settings are read again on a [config reload](../overview/configuration.md).

## ETags from cached results

A route that answers with a `@Cached` result, as it came from the cache, gets the entry's version
as its [ETag](../fundamentals/servers.md#etags). A client that already has that version gets a 304, and the
result isn't written as JSON at all:

```java
@Get("/products/{id}")
public Product product(@Param long id) {
    return catalogue.product(id);   // the Catalogue above; product() is @Cached
}
```

- The version changes each time the entry is stored, so after an eviction the next answer has a
  new ETag and clients fetch the new data.
- In Redis, the version is a hash of the stored JSON, so every instance gives the same one. In
  memory, each instance has its own versions, and a client that moves between instances
  downloads the data again.
- The first answer, the miss that fills the entry, has an ETag hashed from its body. The next
  answers have the version, so a client downloads the data once more before getting 304s.
- Only the cached object itself counts. A handler that builds another value from it gets an
  ETag hashed from its body, like any answer.

## Telling frontends

With live changes on (`marlin.client.changes.enabled: true`), each eviction is also sent to the
TypeScript client's caches as a tag named after the cache. Screens that show routes with
`@Reads("products")` refresh when `@CacheEvict("products")` runs, on any instance and from any
code, routes or jobs. See [Changes made elsewhere](../apis/typescript-client.md#changes-made-elsewhere).

## Using caches directly

Inject `Caches` to evict from code that has no annotation, such as a message handler:

```java
@Injectable
public class PriceUpdates {

    private final Caches caches;

    public PriceUpdates(Caches caches) {
        this.caches = caches;
    }

    public void priceChanged(long id) {
        caches.evict("products", id);      // the key parameters, in order
    }
}
```

It also empties a cache and reports on them all:

```java
caches.clear("products");
caches.stats();                    // hits, misses, bypasses and evictions per cache
```

`evict` and `clear` also wait for the current transaction to commit.

## Testing

With the memory store, each test app starts with empty caches. To check that a value is
cached, count calls to what it loads from, or read `caches.stats()`. An empty `Optional` isn't
cached, so store a product first:

```java
package com.example.shelf.catalogue;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.shelf.AppModule;
import dev.blackmarlin.cache.Caches;
import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class CatalogueTest {

    @Test
    void aProductIsReadOnce(Catalogue catalogue, ProductRepository products,
            Caches caches) {
        Product lamp = products.insert(new Product(null, "Lamp"));

        catalogue.product(lamp.id());
        catalogue.product(lamp.id());

        Caches.Stats stats = caches.stats().stream()
            .filter(s -> s.name().equals("products"))
            .findFirst()
            .orElseThrow();
        assertEquals(1, stats.misses());
        assertEquals(1, stats.hits());
    }
}
```

## What it doesn't do

- Cache HTTP responses by URL. JSON answers get [ETags](../fundamentals/servers.md#etags), so clients can skip
  downloading unchanged data; to skip running handlers, set `Cache-Control` on routes and cache
  responses in a CDN or proxy.
- `@CachePut`. Evict instead: the next read loads exactly what a read would.
- Refresh entries before they expire.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `@EnableCaching` and a `CacheManager` | `CacheModule.register()` | `marlin add cache` |
| `@Cacheable("products")` | `CacheInterceptor` on a route, or `cacheManager.get` and `set` | `@Cached("products")` |
| `@CacheEvict` | `cacheManager.del` | `@CacheEvict`, run after the commit |
| A proxy, which skips calls from the same class | | A generated subclass, which caches calls from the same class too |
| A Redis `CacheManager` | A Redis store for `cache-manager` | `store: redis`, with `marlin add redis` |

## When it fails

**Two methods with the same cache name**:

```text
Catalogue.java:25: error: Cache products is filled by two @Cached methods:
  Catalogue.product and Catalogue.named. Give one another name, such as
  @Cached("products-summary").
```

**An eviction for a cache nothing declares**:

```text
Catalogue.java:26: error: @CacheEvict on Catalogue.rename names cache product, but no
  @Cached method fills it. Caches here: products.
```

**A method the generated subclass can't override**:

```text
Catalogue.java:20: error: @Cached method product can't be final: caching is added by
  overriding it. Remove final.
```

## Related pages

- [Redis](redis.md): the shared store
- [Repositories](repositories.md): what's usually behind a cached method
- [Servers](../fundamentals/servers.md#etags): ETags for responses
