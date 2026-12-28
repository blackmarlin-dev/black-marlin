package dev.blackmarlin.core.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.access.TenantHosts;
import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.audit.AuditEvent;
import dev.blackmarlin.core.config.Config;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tenants from the request's host, and the host and the token agreeing (ADR 0077). */
class TenantHostsTest {

    private final List<AuditEvent> audited = new CopyOnWriteArrayList<>();
    private final Audit audit = new Audit(List.of(audited::add), false, Clock.systemUTC()).install();

    @AfterEach
    void resetAudit() {
        Audit.logOnly().install();
    }

    private static Config config(String... args) {
        return Config.load(Path.of("build/no-config-here"), args, Map.of(), TenantHostsTest.class.getClassLoader());
    }

    private static DefaultContext request(Config config, Map<String, String> headers) {
        return new DefaultContext(new FakeExchange("GET", "/books", headers, ""), config,
            TrustedProxies.fromConfig(config));
    }

    private static DefaultContext request(String host) {
        return request(config(), Map.of("Host", host));
    }

    private static DefaultContext signedIn(DefaultContext ctx, String tenant, String... roles) {
        ctx.attribute(Principal.ATTRIBUTE, new Principal("ann", Set.of(roles), Set.of(), Map.of("tenant", tenant)));
        return ctx;
    }

    @Test
    void theLabelUnderTheBaseDomainIsTheTenant() {
        TenantHosts hosts = TenantHosts.fromSubdomain("shelf.app");
        assertEquals(Optional.of("acme"), hosts.resolve(request("acme.shelf.app")));
        assertEquals(Optional.of("acme"), hosts.resolve(request("ACME.Shelf.App:8443")), "case and port don't matter");
        assertEquals(Optional.of("acme"), hosts.resolve(request("acme.shelf.app.")), "nor a trailing dot");
        assertEquals(Optional.empty(), hosts.resolve(request("shelf.app")), "the base domain has no tenant");
        assertEquals(Optional.empty(), hosts.resolve(request("www.shelf.app")), "reserved names aren't tenants");
        assertEquals(Optional.empty(), hosts.resolve(request("api.shelf.app")));
        assertEquals(Optional.empty(), hosts.resolve(request("127.0.0.1:6275")), "an address has none");
        assertEquals(Optional.empty(), hosts.resolve(request("books.acme.com")), "other hosts need customDomains");
        assertEquals(404, assertThrows(HttpStatusException.class, () -> hosts.resolve(request("a.b.shelf.app"))).status(),
            "one label only");
        assertEquals(404, assertThrows(HttpStatusException.class, () -> hosts.resolve(request("-x.shelf.app"))).status());
        assertEquals(Optional.of("www"), hosts.reserved("admin").resolve(request("www.shelf.app")),
            "reserved(...) replaces the defaults");
    }

    @Test
    void longerBaseDomainsWinAndConfigAddsMore() {
        Config config = config("--marlin.tenants.subdomain.base=eu.shelf.app,shelf.app");
        TenantHosts hosts = TenantHosts.fromSubdomain();
        assertEquals(Optional.of("acme"), hosts.resolve(request(config, Map.of("Host", "acme.eu.shelf.app"))));
        assertEquals(Optional.of("globex"), hosts.resolve(request(config, Map.of("Host", "globex.shelf.app"))));
        IllegalStateException none = assertThrows(IllegalStateException.class, () -> hosts.resolve(request("acme.shelf.app")));
        assertEquals("Tenants come from subdomains, but no base domain is set. Name it in fromSubdomain(\"shelf.app\") or in"
            + " marlin.tenants.subdomain.base.", none.getMessage());
        IllegalArgumentException bad = assertThrows(IllegalArgumentException.class,
            () -> TenantHosts.fromSubdomain("https://*.shelf.app"));
        assertEquals("fromSubdomain has 'https://*.shelf.app', which isn't a domain. Write the base domain alone, such as"
            + " shelf.app, without a scheme, port or *.", bad.getMessage());
    }

    @Test
    void localhostIsABaseDomainInDev(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("config"));
        Files.writeString(dir.resolve("config/application-dev.yml"), "marlin: {}\n");
        Config dev = Config.load(dir, new String[] {"--profile=dev"}, Map.of(), TenantHostsTest.class.getClassLoader());
        TenantHosts hosts = TenantHosts.fromSubdomain("shelf.app");
        assertEquals(Optional.of("acme"), hosts.resolve(request(dev, Map.of("Host", "acme.localhost:6275"))));
        assertEquals(Optional.empty(), hosts.resolve(request("acme.localhost:6275")), "only in dev");
    }

    @Test
    void forwardedHostCountsOnlyFromATrustedProxy() {
        Map<String, String> headers = Map.of("Host", "internal:6275", "X-Forwarded-Host", "acme.shelf.app");
        TenantHosts hosts = TenantHosts.fromSubdomain("shelf.app");
        assertEquals(Optional.empty(), hosts.resolve(request(config(), headers)), "anyone can send X-Forwarded-Host");
        Config trusted = config("--marlin.server.trusted-proxies=127.0.0.1");
        assertEquals(Optional.of("acme"), hosts.resolve(request(trusted, headers)));
    }

    @Test
    void customDomainsAndKnownTenantsAreLookedUpOnceAWhile() {
        AtomicInteger lookups = new AtomicInteger();
        TenantHosts hosts = TenantHosts.fromSubdomain("shelf.app")
            .customDomains(host -> {
                lookups.incrementAndGet();
                return host.equals("books.acme.com") ? Optional.of("acme") : Optional.empty();
            })
            .knownBy(id -> {
                lookups.incrementAndGet();
                return id.equals("acme");
            });
        assertEquals(Optional.of("acme"), hosts.resolve(request("books.acme.com")));
        assertEquals(Optional.of("acme"), hosts.resolve(request("books.acme.com")));
        assertEquals(Optional.empty(), hosts.resolve(request("nobody.example")));
        assertEquals(Optional.empty(), hosts.resolve(request("nobody.example")));
        assertEquals(Optional.of("acme"), hosts.resolve(request("acme.shelf.app")));
        HttpStatusException unknown = assertThrows(HttpStatusException.class, () -> hosts.resolve(request("globex.shelf.app")));
        assertThrows(HttpStatusException.class, () -> hosts.resolve(request("globex.shelf.app")));
        assertEquals(404, unknown.status());
        assertEquals("Nothing is served at this address. Check the address you used.", unknown.getMessage(),
            "the same answer as for any address with nothing there");
        assertEquals(4, lookups.get(), "two hosts and two tenants, each looked up once, misses included");
    }

    @Test
    void theHostAndTheCallersClaimMustAgree() {
        TenantHosts hosts = TenantHosts.fromSubdomain("shelf.app").orClaim("tenant");
        assertEquals(Optional.of("acme"), hosts.resolve(signedIn(request("acme.shelf.app"), "acme")));
        assertEquals(Optional.of("acme"), hosts.resolve(signedIn(request("api.shelf.app"), "acme")),
            "without a tenant in the host, the claim decides");
        assertEquals(Optional.of("acme"), hosts.resolve(request("acme.shelf.app")), "a public route has no claim");

        HttpStatusException refused = assertThrows(HttpStatusException.class,
            () -> hosts.resolve(signedIn(request("globex.shelf.app"), "acme")));
        assertEquals(403, refused.status());
        assertEquals("This account belongs to another organisation than this address. Sign in at your own organisation's"
            + " address.", refused.getMessage());
        assertFalse(refused.getMessage().contains("acme") || refused.getMessage().contains("globex"), "names neither");
        AuditEvent event = audited.getLast();
        assertEquals("tenancy.mismatch", event.action());
        assertEquals(AuditEvent.Outcome.DENIED, event.outcome());
        assertEquals("globex", event.target());
        assertEquals(Map.of("claimed", "acme"), event.details());
    }

    @Test
    void anOperatorRoleMayVisitAnyTenantAndIsAudited() {
        TenantHosts hosts = TenantHosts.fromSubdomain("shelf.app").orClaim("tenant").allowCrossTenant("operator");
        DefaultContext ctx = signedIn(request("globex.shelf.app"), "platform", "operator");
        assertEquals(Optional.of("globex"), hosts.resolve(ctx));
        assertEquals(Optional.of("globex"), hosts.resolve(ctx));
        List<AuditEvent> cross = audited.stream().filter(e -> e.action().equals("tenancy.cross-tenant")).toList();
        assertEquals(1, cross.size(), "once per request");
        assertEquals(Map.of("home", "platform", "role", "operator"), cross.getFirst().details());
        assertTrue(assertThrows(HttpStatusException.class,
            () -> hosts.resolve(signedIn(request("globex.shelf.app"), "acme", "member"))).status() == 403);
        assertEquals(audit, Audit.current());
    }

    @Test
    void theHostIsWorkedOutOncePerRequest() {
        AtomicInteger lookups = new AtomicInteger();
        TenantHosts hosts = TenantHosts.fromSubdomain("shelf.app").customDomains(host -> {
            lookups.incrementAndGet();
            return Optional.of("acme");
        });
        DefaultContext ctx = request("books.acme.com");
        for (int i = 0; i < 5; i++) {
            hosts.resolve(ctx);
        }
        assertEquals(1, lookups.get());
        assertEquals(404, hosts.noTenant().status());
    }
}
