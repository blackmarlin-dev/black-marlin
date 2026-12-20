package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.config.ConfigKey;
import dev.blackmarlin.core.config.ConfigReader;
import dev.blackmarlin.core.config.ConfigRecords;
import dev.blackmarlin.core.config.ConfigReloader;
import dev.blackmarlin.core.config.Live;
import dev.blackmarlin.core.config.Secret;
import dev.blackmarlin.core.inject.Container;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @Config records: the generated reader, what it reports at startup, and the mistakes the build catches. */
class ConfigRecordsTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        import dev.blackmarlin.validation.*;
        import dev.blackmarlin.core.config.Live;
        import dev.blackmarlin.core.config.Secret;
        import java.net.URI;
        import java.time.Duration;
        import java.util.*;
        """;

    private static final String PAYMENTS = """
        /**
         * Settings for the payment gateway.
         *
         * @param gatewayUrl where payments go
         * @param timeout    how long to wait
         *                   for the gateway
         */
        @Config("payments")
        public record PaymentsConfig(
            URI gatewayUrl,
            @Default("10s") Duration timeout,
            @Default("3") @Min(1) int retries,
            Optional<String> region,
            List<String> currencies,
            Map<String, String> headers,
            Mode mode,
            Retry retry) {

            public enum Mode { LIVE, TEST_ONLY }

            public record Retry(@Default("2") int attempts, @Default("1s") Duration backoff) {}
        }
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    private static Config config(Map<String, String> env, String... args) {
        return Config.load(Path.of("build/no-config-here"), args, env, ConfigRecordsTest.class.getClassLoader());
    }

    @SuppressWarnings("unchecked")
    private static ConfigReader<Object> reader(Compilation c, String name) throws Exception {
        return (ConfigReader<Object>) c.load(name).getField("READER").get(null);
    }

    @Test
    void theReaderConvertsEveryComponentAndAppliesDefaults() throws Exception {
        Compilation c = compile("PaymentsConfig", PAYMENTS);
        c.assertSucceeded();
        ConfigReader<Object> reader = reader(c, "shop.PaymentsConfig_Config");
        Object value = reader.read(config(Map.of("PAYMENTS_REGION", "eu-west-1"),
            "--payments.gateway-url=https://pay.example.com", "--payments.currencies=EUR, USD", "--payments.headers.X-Shop=north",
            "--payments.mode=test-only", "--payments.retry.attempts=5"));
        assertEquals("PaymentsConfig[gatewayUrl=https://pay.example.com, timeout=PT10S, retries=3, region=Optional[eu-west-1],"
            + " currencies=[EUR, USD], headers={X-Shop=north}, mode=TEST_ONLY, retry=Retry[attempts=5, backoff=PT1S]]", value.toString());
        assertEquals("payments", reader.prefix());
        assertEquals(List.of("payments.gateway-url", "payments.timeout", "payments.retries", "payments.region", "payments.currencies",
            "payments.headers", "payments.mode", "payments.retry.attempts", "payments.retry.backoff"),
            reader.keys().stream().map(ConfigKey::key).toList());
        ConfigKey gateway = reader.keys().getFirst();
        assertEquals(new ConfigKey("payments.gateway-url", "URI", ConfigKey.Shape.VALUE, null, true, "where payments go", false), gateway);
        assertEquals("how long to wait for the gateway", reader.keys().get(1).description());
        assertEquals("live | test-only", reader.keys().get(6).type());
    }

    @Test
    void startupReportsEveryProblemAtOnceWithTheFix() throws Exception {
        Compilation c = compile("PaymentsConfig", PAYMENTS);
        c.assertSucceeded();
        ConfigReader<Object> reader = reader(c, "shop.PaymentsConfig_Config");
        ConfigException e = assertThrows(ConfigException.class, () -> reader.read(config(Map.of(),
            "--payments.timeout=soon", "--payments.retries=0", "--payments.gatway-url=https://x", "--payments.retry.atempts=4",
            "--payments.mode=paused", "--payments.colour=blue")));
        assertEquals("""
            PaymentsConfig (payments.*) has 7 problems:
              - payments.gateway-url is missing. Set it in application.yml, or set PAYMENTS_GATEWAY_URL.
              - payments.timeout must be a duration such as 500ms, 10s, 2m or PT10S, but is 'soon' (from command line).
              - payments.mode must be one of live, test-only, but is 'paused' (from command line).
              - payments.retries must be at least 1, but is '0' (from command line).
              - payments.colour isn't a key of PaymentsConfig (from command line). Remove it, or add a component for it to PaymentsConfig.
              - payments.gatway-url isn't a key of PaymentsConfig (from command line). Did you mean payments.gateway-url?
              - payments.retry.atempts isn't a key of PaymentsConfig (from command line). Did you mean payments.retry.attempts?""",
            e.getMessage());
    }

    @Test
    void secretsAreReadAsWrittenAndNeverShown() throws Exception {
        Compilation c = compile("GatewayConfig", """
            @Config("gateway")
            public record GatewayConfig(Secret apiKey, Optional<Secret> previousKey, @Default("8") @Min(8) int tokenLength) {}
            """, "AppModule", "@Module\npublic final class AppModule {}");
        c.assertSucceeded();
        ConfigReader<Object> reader = reader(c, "shop.GatewayConfig_Config");
        Object value = reader.read(config(Map.of("GATEWAY_API_KEY", " k-${1} ")));
        assertEquals("GatewayConfig[apiKey=******, previousKey=Optional.empty, tokenLength=8]", value.toString());
        Secret key = (Secret) value.getClass().getMethod("apiKey").invoke(value);
        assertEquals(" k-${1} ", key.reveal());
        assertTrue(reader.keys().getFirst().secret());
        assertTrue(reader.keys().get(1).secret());
        assertTrue(Config.isSecretKey("gateway.previous-key"));
        assertEquals("\"******\"", dev.blackmarlin.core.json.Json.write(key));
        assertTrue(c.resource("META-INF/marlin/marlin-metadata.json").contains("\"key\":\"gateway.api-key\",\"type\":\"Secret\""
            + ",\"shape\":\"value\",\"default\":null,\"required\":true,\"description\":\"\",\"live\":false,\"secret\":true}"));

        // A rejected value under a secret-looking name isn't echoed in the error either.
        ConfigException e = assertThrows(ConfigException.class,
            () -> reader.read(config(Map.of(), "--gateway.api-key=k", "--gateway.token-length=3")));
        assertTrue(e.getMessage().contains("gateway.token-length must be at least 8, but is '******' (from command line)."),
            e.getMessage());
    }

    @Test
    void aLiveSecretRotatesInAppCode() throws Exception {
        Compilation c = compile("WebhookConfig", """
            @Config("webhook")
            public record WebhookConfig(Live<Secret> signingKey) {}
            """);
        c.assertSucceeded();
        ConfigReader<Object> reader = reader(c, "shop.WebhookConfig_Config");
        ConfigKey key = reader.keys().getFirst();
        assertTrue(key.live() && key.secret(), key.toString());
        Object value = reader.read(config(Map.of(), "--webhook.signing-key=whsec_1"));
        assertEquals("WebhookConfig[signingKey=******]", value.toString());
    }

    @Test
    void aSecretTakesNoDefault() {
        compile("Settings", "@Config(\"settings\")\npublic record Settings(@Default(\"hunter2\") Secret password) {}")
            .assertError("Settings.password is a Secret with @Default, which would put the secret in the source code and the build."
                + " Remove @Default and set settings.password in a secret file, an encrypted secrets-<profile>.yml or the"
                + " environment (SETTINGS_PASSWORD), or use Optional<Secret>.");
    }

    @Test
    void camelCaseKeysPointToTheirKebabForm() throws Exception {
        Compilation c = compile("Shop", """
            @Config("shop")
            public record Shop(@Default("x") String maxBasketSize) {}
            """);
        c.assertSucceeded();
        ConfigException e = assertThrows(ConfigException.class,
            () -> reader(c, "shop.Shop_Config").read(config(Map.of(), "--shop.maxBasketSize=3")));
        assertTrue(e.getMessage().contains("shop.maxBasketSize isn't a key of Shop (from command line). Did you mean shop.max-basket-size?"),
            e.getMessage());
    }

    @Test
    void providersAskForARecordWithoutAModuleListingIt() {
        Compilation c = compile("PaymentsConfig", PAYMENTS,
            "Payments", "public class Payments {\n    public Payments(PaymentsConfig config) {}\n}",
            "AppModule", "@Module(providers = Payments.class)\npublic final class AppModule {}");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertTrue(wiring.contains("new shop.Payments(dev.blackmarlin.core.config.ConfigRecords.bind(c, shop.PaymentsConfig.class,"
            + " shop.PaymentsConfig_Config.READER))"), wiring);
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("\"config\": [{\"record\":\"shop.PaymentsConfig\",\"prefix\":\"payments\",\"keys\":[{\"key\":"
            + "\"payments.gateway-url\",\"type\":\"URI\",\"shape\":\"value\",\"default\":null,\"required\":true,"
            + "\"description\":\"where payments go\",\"live\":false,\"secret\":false}"), metadata);
    }

    private static final String RATES = """
        @Config("rates")
        public record RatesConfig(
            Live<Integer> perMinute,
            @Default("1m") Live<Duration> window,
            Live<List<String>> exempt,
            int shards,
            Burst burst) {

            public record Burst(@Default("10") @Min(1) Live<Integer> size, @Default("off") boolean logged) {}
        }
        """;

    private static void write(Path dir, String yaml) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application.yml"), yaml);
    }

    @Test
    void aReloadChangesLiveValuesTogetherAndReportsTheRest(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Compilation c = compile("RatesConfig", RATES);
        c.assertSucceeded();
        String generated = c.generatedSource("shop.RatesConfig_Config");
        for (String line : List.of(
            "    public void update(shop.RatesConfig current, shop.RatesConfig fresh, LiveChanges changes) {",
            "        changes.set(current.perMinute(), fresh.perMinute().get());",
            "        updateBurst(current.burst(), fresh.burst(), changes);",
            "        return new shop.RatesConfig(Live.of(perMinute), Live.of(window), Live.of(exempt), shards, burst);")) {
            assertTrue(generated.contains(line), line + "\n" + generated);
        }
        write(dir, "rates:\n  per-minute: 100\n  shards: 4\n");
        Config startup = Config.load(dir, new String[0], Map.of(), ConfigRecordsTest.class.getClassLoader());
        Container container = new Container();
        container.register(Config.class, startup);
        ConfigReloader reloader = new ConfigReloader(startup, container);
        Object record = bind(container, reader(c, "shop.RatesConfig_Config"));
        Live<?> perMinute = (Live<?>) record.getClass().getMethod("perMinute").invoke(record);
        Object burst = record.getClass().getMethod("burst").invoke(record);
        Live<?> size = (Live<?>) burst.getClass().getMethod("size").invoke(burst);
        List<String> seen = new ArrayList<>();
        perMinute.onChange(v -> seen.add("perMinute=" + v + " size=" + size.get()));

        write(dir, "rates:\n  per-minute: 250\n  shards: 8\n  burst:\n    size: 20\n");
        ConfigReloader.Change change = reloader.reload();
        assertTrue(change.applied(), change.toString());
        assertEquals(2, change.version());
        assertEquals(List.of("rates.burst.size", "rates.per-minute"), change.live());
        assertEquals(List.of("rates.shards"), change.restartRequired());
        assertEquals(250, perMinute.get());
        assertEquals(20, size.get());
        assertEquals(List.of("perMinute=250 size=20"), seen, "listeners run once every live value has changed");
        assertEquals(4, record.getClass().getMethod("shards").invoke(record), "startup-only values keep their startup value");
        assertEquals(List.of("rates.shards"), reloader.restartRequired());
        assertEquals(Map.of("version", 2, "restartRequired", List.of("rates.shards")), reloader.check().details());
        assertTrue(change.hashes().get("rates.per-minute").matches("[0-9a-f]{12}"), change.hashes().toString());

        write(dir, "rates:\n  per-minute: lots\n  shards: 8\n  burst:\n    size: 0\n");
        ConfigReloader.Change rejected = reloader.reload();
        assertTrue(!rejected.applied());
        assertTrue(rejected.error().contains("rates.per-minute must be a whole number, but is 'lots'"), rejected.error());
        assertTrue(rejected.error().contains("rates.burst.size must be at least 1"), rejected.error());
        assertEquals(250, perMinute.get(), "a rejected reload changes nothing");
        assertEquals(20, size.get());
        assertEquals(2, reloader.version());

        ConfigReloader.Change back = reloader.rollback();
        assertTrue(back.applied());
        assertEquals(100, perMinute.get());
        assertEquals(10, size.get(), "the default is back");
        assertEquals(List.of(), reloader.restartRequired(), "shards is back to its startup value");
    }

    private static Object bind(Container container, ConfigReader<Object> reader) {
        return ConfigRecords.bind(container, reader.type(), reader);
    }

    @Test
    void liveHoldsAValueNotARecord() {
        compile("Settings", "@Config(\"settings\")\npublic record Settings(dev.blackmarlin.core.config.Live<Inner> inner) {\n"
            + "public record Inner(int size) {}\n}")
            .assertError("Live holds one value, not a record. Make the components of Settings.Inner Live instead.");
    }

    @Test
    void aRecordIsntListedInProviders() {
        compile("PaymentsConfig", PAYMENTS, "AppModule", "@Module(providers = PaymentsConfig.class)\npublic final class AppModule {}")
            .assertError("PaymentsConfig is a @Config record: it's read from config wherever a constructor asks for it, so it isn't"
                + " a provider. Remove it from providers, or move it to config to scope it to AppModule.");
    }

    @Test
    void configGoesOnARecord() {
        compile("Settings", "@Config(\"settings\")\npublic class Settings {}")
            .assertError("@Config goes on a record", "Change Settings to a record.");
    }

    @Test
    void thePrefixIsLowercaseWords() {
        compile("Settings", "@Config(\"Payments_Gateway\")\npublic record Settings(String url) {}")
            .assertError("@Config(\"Payments_Gateway\") isn't a valid prefix", "such as \"payments\" or \"shop.checkout\"");
    }

    @Test
    void twoRecordsDontShareAPrefix() {
        compile("A", "@Config(\"payments\")\npublic record A(String url) {}", "B", "@Config(\"payments\")\npublic record B(String key) {}")
            .assertError("already reads @Config(\"payments\")", "another prefix, or merge the two records");
    }

    @Test
    void prefixesDontOverlap() {
        compile("A", "@Config(\"payments\")\npublic record A(String url) {}",
            "B", "@Config(\"payments.retry\")\npublic record B(int attempts) {}")
            .assertError("overlaps @Config(\"payments\")", "a component of A without @Config");
    }

    @Test
    void unsupportedTypesNameTheSupportedOnes() {
        compile("Settings", "@Config(\"settings\")\npublic record Settings(Thread worker) {}")
            .assertError("Settings.worker is a Thread, which config can't read", "Duration, URI, Path");
    }

    @Test
    void mapsHaveStringKeys() {
        compile("Settings", "@Config(\"settings\")\npublic record Settings(Map<Integer, String> names) {}")
            .assertError("config maps have String keys. Use Map<String, ...>.");
    }

    @Test
    void defaultsConvertAtBuildTime() {
        compile("Settings", "@Config(\"settings\")\npublic record Settings(@Default(\"ten seconds\") Duration timeout) {}")
            .assertError("@Default(\"ten seconds\") on Settings.timeout doesn't convert to Duration. Write it like 500ms, 10s, 2m or PT10S.");
        compile("Settings", "@Config(\"settings\")\npublic record Settings(@Default(\"fast\") Mode mode) {\n"
            + "public enum Mode { LIVE, TEST }\n}")
            .assertError("@Default(\"fast\") on Settings.mode must be one of live, test.");
    }

    @Test
    void optionalsAndCollectionsTakeNoDefault() {
        compile("Settings", "@Config(\"settings\")\npublic record Settings(@Default(\"eu\") Optional<String> region) {}")
            .assertError("Settings.region is an Optional", "Remove @Default, or use the plain type String with @Default.");
    }

    @Test
    void aNestedRecordWithItsOwnConfigIsInjectedInstead() {
        compile("A", "@Config(\"a\")\npublic record A(B b) {}", "B", "@Config(\"b\")\npublic record B(String url) {}")
            .assertError("A.b is B, which has its own @Config. Ask for B in a constructor instead, or remove @Config from it");
    }

    @Test
    void constraintsFitTheirComponent() {
        compile("Settings", "@Config(\"settings\")\npublic record Settings(@Email int port) {}")
            .assertError("Settings.port");
    }

    private static final String PAYMENTS_SERVICE = "public class Payments {\n    public Payments(PaymentsConfig config) {}\n}";
    private static final String ORDERS_SERVICE = "public class Orders {\n    public Orders(PaymentsConfig config) {}\n}";

    @Test
    void aScopedRecordIsWiredForItsModuleAndNamedInTheMetadataAndReader() throws Exception {
        Compilation c = compile("PaymentsConfig", PAYMENTS, "Payments", PAYMENTS_SERVICE,
            "PaymentsModule", "@Module(providers = Payments.class, config = PaymentsConfig.class)\npublic final class PaymentsModule {}");
        c.assertSucceeded();
        assertTrue(c.generatedSource("shop.PaymentsModule_Wiring").contains("shop.PaymentsConfig_Config.READER"));
        String metadata = c.resource("META-INF/marlin/marlin-metadata.json");
        assertTrue(metadata.contains("{\"record\":\"shop.PaymentsConfig\",\"prefix\":\"payments\",\"module\":\"shop.PaymentsModule\""), metadata);
        assertTrue(metadata.contains("\"config\":[\"shop.PaymentsConfig\"]"), metadata);
        ConfigReader<?> reader = (ConfigReader<?>) c.load("shop.PaymentsConfig_Config").getField("READER").get(null);
        assertEquals("shop.PaymentsModule", reader.module());
    }

    @Test
    void anotherModuleCantAskForAScopedRecord() {
        compile("PaymentsConfig", PAYMENTS, "Payments", PAYMENTS_SERVICE, "Orders", ORDERS_SERVICE,
            "PaymentsModule", "@Module(providers = Payments.class, config = PaymentsConfig.class)\npublic final class PaymentsModule {}",
            "OrdersModule", "@Module(providers = Orders.class)\npublic final class OrdersModule {}")
            .assertError("Orders asks for PaymentsConfig, which is scoped to PaymentsModule. Ask for it from a provider in PaymentsModule,"
                + " or add PaymentsConfig to PaymentsModule's exports and import PaymentsModule into OrdersModule.");
    }

    @Test
    void aModuleThatExportsTheRecordOnlyNeedsImporting() {
        String payments = "@Module(providers = Payments.class, config = PaymentsConfig.class, exports = PaymentsConfig.class)\n"
            + "public final class PaymentsModule {}";
        compile("PaymentsConfig", PAYMENTS, "Payments", PAYMENTS_SERVICE, "Orders", ORDERS_SERVICE, "PaymentsModule", payments,
            "OrdersModule", "@Module(providers = Orders.class)\npublic final class OrdersModule {}")
            .assertError("Orders asks for PaymentsConfig, which is scoped to PaymentsModule. Ask for it from a provider in PaymentsModule,"
                + " or import PaymentsModule into OrdersModule.");
        compile("PaymentsConfig", PAYMENTS, "Payments", PAYMENTS_SERVICE, "Orders", ORDERS_SERVICE, "PaymentsModule", payments,
            "OrdersModule", "@Module(imports = PaymentsModule.class, providers = Orders.class)\npublic final class OrdersModule {}")
            .assertSucceeded();
    }

    @Test
    void aModuleThatAlreadyImportsTheOwnerIsToldToExportIt() {
        compile("PaymentsConfig", PAYMENTS, "Payments", PAYMENTS_SERVICE, "Orders", ORDERS_SERVICE,
            "PaymentsModule", "@Module(providers = Payments.class, config = PaymentsConfig.class)\npublic final class PaymentsModule {}",
            "OrdersModule", "@Module(imports = PaymentsModule.class, providers = Orders.class)\npublic final class OrdersModule {}")
            .assertError("Orders asks for PaymentsConfig, which is scoped to PaymentsModule. Ask for it from a provider in PaymentsModule,"
                + " or add PaymentsConfig to PaymentsModule's exports.");
    }

    @Test
    void aRecordHasOneOwner() {
        compile("PaymentsConfig", PAYMENTS,
            "PaymentsModule", "@Module(config = PaymentsConfig.class)\npublic final class PaymentsModule {}",
            "BillingModule", "@Module(config = PaymentsConfig.class)\npublic final class BillingModule {}")
            .assertError("PaymentsConfig is in the config of both BillingModule and PaymentsModule. A record has one owner: keep it in"
                + " BillingModule's config and exports, and import BillingModule into PaymentsModule.");
    }

    @Test
    void onlyConfigRecordsGoInConfig() {
        compile("Payments", PAYMENTS_SERVICE.replace("PaymentsConfig config", ""),
            "PaymentsModule", "@Module(config = Payments.class)\npublic final class PaymentsModule {}")
            .assertError("Payments is listed in PaymentsModule's config, but only @Config records go there. Annotate it with"
                + " @Config(\"prefix\"), or move it to providers.");
    }

    @Test
    void aRecordIsExportedOnlyByTheModuleThatScopesIt() {
        compile("PaymentsConfig", PAYMENTS,
            "PaymentsModule", "@Module(exports = PaymentsConfig.class)\npublic final class PaymentsModule {}")
            .assertError("PaymentsModule exports PaymentsConfig, which isn't in its config. Add PaymentsConfig to config to scope it to"
                + " PaymentsModule, or remove it from exports: a record no module lists can be asked for anywhere.");
    }
}
