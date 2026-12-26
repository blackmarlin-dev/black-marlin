package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Cached and @CacheEvict: the subclass that adds them, and the mistakes the build catches. */
class CachedMethodsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.cache.*;
        import java.util.*;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    /** A Catalogue with {@code body}, listed in a module with a Product record. */
    private static Compilation catalogue(String body) {
        return compile("Product", "public record Product(long id, String name) {}",
            "Catalogue", "public class Catalogue {\n" + body + "\n}",
            "AppModule", "@Module(providers = Catalogue.class)\npublic final class AppModule {}");
    }

    @Test
    void theSubclassReadsThroughTheCacheAndEvictsAfterChanges() {
        Compilation c = catalogue("""
            @Cached(value = "products", ttl = "PT10M")
            public Product product(long id) { return new Product(id, "p" + id); }

            @Cached("product-names")
            public Optional<String> name(long id, String locale) { return Optional.of("n"); }

            @Cached(value = "counts", key = "region")
            public int count(String region, boolean fresh) { return 1; }

            @CacheEvict(value = "products", key = "id")
            @CacheEvict(value = "counts", all = true)
            public Product rename(long id, String name) { return new Product(id, name); }

            @CacheEvict(value = "product-names")
            public void forget(long id, String locale) {}
            """);
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("new shop.Catalogue_Cached(dev.blackmarlin.cache.Caches.of(c))"), wiring);
        String source = c.generatedSource("shop.Catalogue_Cached");
        assertTrue(source.contains("this.productCache = caches.cache(\"products\", \"shop.Catalogue#product\", \"PT10M\", false,"
            + " new tools.jackson.core.type.TypeReference<shop.Product>() {});"), source);
        assertTrue(source.contains("""
                @Override
                public shop.Product product(long id) {
                    return this.productCache.get(new Object[] {id}, () -> super.product(id));
                }
            """), source);
        assertTrue(source.contains("return this.nameCache.getOptional(new Object[] {id, locale}, () -> super.name(id, locale));"), source);
        assertTrue(source.contains("private final dev.blackmarlin.cache.Cache<java.lang.Integer> countCache;"), source);
        assertTrue(source.contains("return this.countCache.get(new Object[] {region}, () -> super.count(region, fresh));"), source);
        assertTrue(source.contains("""
                    shop.Product result = super.rename(id, name);
                    this.caches.evict("products", new Object[] {id});
                    this.caches.clear("counts");
                    return result;
            """), source);
        assertTrue(source.contains("""
                    super.forget(id, locale);
                    this.caches.evict("product-names", new Object[] {id, locale});
            """), source);
    }

    @Test
    void transactionsAndCachingShareOneSubclass() {
        Compilation c = compile("Product", "public record Product(long id, String name) {}",
            "FakeTx", """
                public class FakeTx implements dev.blackmarlin.core.tx.Transactions {
                    public <T, X extends Throwable> T inTransaction(Work<T, X> work) throws X { return work.run(); }
                }
                """,
            "Catalogue", """
                public class Catalogue {
                    @Cached("products")
                    public Product product(long id) { return null; }

                    @Transactional
                    @CacheEvict(value = "products", key = "id")
                    public void rename(long id, String name) {}

                    @Transactional
                    public void audit() {}
                }
                """,
            "AppModule", """
                @Module(providers = Catalogue.class)
                public final class AppModule {
                    @Provides static FakeTx tx() { return new FakeTx(); }
                }
                """);
        c.assertSucceeded();
        String source = c.generatedSource("shop.Catalogue_Cached");
        assertTrue(source.contains("public Catalogue_Cached(dev.blackmarlin.core.tx.Transactions transactions,"
            + " dev.blackmarlin.cache.Caches caches) {"), source);
        assertTrue(source.contains("""
                    this.transactions.inTransaction(() -> {
                        super.rename(id, name);
                        return null;
                    });
                    this.caches.evict("products", new Object[] {id});
            """), source);
        assertTrue(source.contains("return this.transactions.inTransaction(() -> super.audit());")
            || source.contains("super.audit();"), source);
    }

    @Test
    void aCachedMethodReturnsAValue() {
        catalogue("@Cached(\"products\") public void warm(long id) {}")
            .assertError("@Cached method warm returns nothing, so there's nothing to cache.");
    }

    @Test
    void keysAreValuesWithAStableForm() {
        catalogue("@Cached(\"products\") public Product product(Map<String, String> filter) { return null; }")
            .assertError("@Cached on product keys by filter, a Map, whose order isn't stable");
        catalogue("@Cached(\"products\") public Product product(StringBuilder filter) { return null; }")
            .assertError("@Cached on product keys by filter, a StringBuilder, which has no stable value form for a key.");
        catalogue("@Cached(value = \"products\", key = \"id\") public Product product(long id, StringBuilder log) { return null; }")
            .assertSucceeded();
    }

    @Test
    void keyNamesNameParameters() {
        catalogue("@Cached(value = \"products\", key = \"productId\") public Product product(long id) { return null; }")
            .assertError("@Cached(key = \"productId\") on product names no parameter. Its parameters: id.");
    }

    @Test
    void aCacheNameBelongsToOneMethod() {
        catalogue("""
            @Cached("products") public Product product(long id) { return null; }
            @Cached("products") public Product bySlug(String slug) { return null; }
            """).assertError("Cache products is filled by two @Cached methods: Catalogue.product and Catalogue.bySlug.");
    }

    @Test
    void anEvictionNamesADeclaredCache() {
        Compilation c = catalogue("""
            @Cached("products") public Product product(long id) { return null; }
            @CacheEvict("prodcuts") public void rename(long id) {}
            """);
        c.assertError("@CacheEvict on Catalogue.rename names cache prodcuts, but no @Cached method fills it. Caches here: products.");
        assertTrue(c.errorLine("names cache prodcuts") > 0, "the error points at the method, so an editor can jump to it");
    }

    @Test
    void anEvictionsKeyMatchesTheCaches() {
        catalogue("""
            @Cached("products") public Product product(long id) { return null; }
            @CacheEvict("products") public void rename(String slug, String name) {}
            """).assertError("@CacheEvict on Catalogue.rename evicts products by (String, String), but its key is (long), from"
                + " Catalogue.product.");
        catalogue("""
            @Cached("products") public Product product(long id) { return null; }
            @CacheEvict(value = "products", key = "id") public void rename(Long id, String name) {}
            """).assertSucceeded();
    }

    @Test
    void theTtlIsAPositiveDuration() {
        catalogue("@Cached(value = \"products\", ttl = \"10m\") public Product product(long id) { return null; }")
            .assertError("@Cached(ttl = \"10m\") on product isn't a positive ISO-8601 duration.");
    }

    @Test
    void cacheNamesFitConfigKeys() {
        catalogue("@Cached(\"all products\") public Product product(long id) { return null; }")
            .assertError("@Cached(\"all products\") on product isn't a usable cache name.");
    }

    @Test
    void aMethodDoesntBothReadAndEvict() {
        catalogue("""
            @Cached("products")
            @CacheEvict("products")
            public Product product(long id) { return null; }
            """).assertError("product is both @Cached and @CacheEvict.");
    }

    @Test
    void clearingTakesNoKey() {
        catalogue("""
            @Cached("products") public Product product(long id) { return null; }
            @CacheEvict(value = "products", all = true, key = "id") public void reload(long id) {}
            """).assertError("@CacheEvict(all = true) on reload clears the whole cache, so key = {...} means nothing.");
    }

    @Test
    void asyncResultsArentCached() {
        catalogue("@Cached(\"products\") public java.util.concurrent.CompletableFuture<Product> product(long id) { return null; }")
            .assertError("@Cached method product returns CompletionStage, so the cache would hold the CompletionStage, not its value.");
    }

    @Test
    void aCachedClassIsntFinal() {
        compile("Catalogue", "public final class Catalogue { @Cached(\"names\") public String name(long id) { return \"\"; } }",
            "AppModule", "@Module(providers = Catalogue.class)\npublic final class AppModule {}")
            .assertError("Catalogue uses @Cached, so it can't be final: Black Marlin adds caching in a generated subclass.");
    }

    @Test
    void encryptedValuesStayInMemory() {
        Compilation refused = compile("Customer", """
                @dev.blackmarlin.data.Table("customers")
                public record Customer(@dev.blackmarlin.data.Id long id, @dev.blackmarlin.data.Encrypt String taxId) {}
                """,
            "Customers", "public class Customers { @Cached(\"customers\") public Customer customer(long id) { return null; } }",
            "AppModule", "@Module(providers = Customers.class)\npublic final class AppModule {}");
        refused.assertError("@Cached method customer returns Customer.taxId, which is @Encrypt, so the cache would hold it"
            + " decrypted, in Redis when marlin.cache.store is redis. Add local = true");
        compile("Customer", """
                @dev.blackmarlin.data.Table("customers")
                public record Customer(@dev.blackmarlin.data.Id long id, @dev.blackmarlin.data.Encrypt String taxId) {}
                """,
            "Customers", "public class Customers { @Cached(value = \"customers\", local = true) public Customer customer(long id) { return null; } }",
            "AppModule", "@Module(providers = Customers.class)\npublic final class AppModule {}").assertSucceeded();
    }
}
