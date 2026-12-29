package dev.blackmarlin.security;

import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Json;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Public keys from a JSON Web Key Set, or from a map of key ids to X.509 certificates as Google
 * publishes them for Firebase, fetched over HTTPS and cached. The set is fetched again
 * when it is older than the refresh interval, or when a token names a key id the cache doesn't
 * have (at most once per {@link #MIN_REFETCH}), so an identity provider can rotate keys at any
 * time. If a fetch fails, the keys already known keep working; with none, requests get 503.
 *
 * <p>With an OIDC issuer, the JWKS address comes from the issuer's
 * {@code /.well-known/openid-configuration}, whose {@code issuer} must equal the configured one.
 */
final class Jwks {

    static final Duration MIN_REFETCH = Duration.ofSeconds(30);
    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.security");
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    /** One verification key from the set. {@code alg} and {@code kid} may be null. */
    record Jwk(String kid, String alg, Key key) {
    }

    private record Snapshot(List<Jwk> keys, Instant fetchedAt) {
    }

    private final URI issuer;
    private volatile URI jwksUri;
    private final HttpClient http;
    private final Duration refresh;
    private final Clock clock;
    private volatile Snapshot snapshot;
    private volatile Instant lastAttempt = Instant.EPOCH;
    private volatile HttpStatusException lastFailure;

    private Jwks(URI issuer, URI jwksUri, HttpClient http, Duration refresh, Clock clock) {
        this.issuer = issuer;
        this.jwksUri = jwksUri;
        this.http = http;
        this.refresh = refresh;
        this.clock = clock;
    }

    static Jwks at(URI jwksUri, HttpClient http, Duration refresh, Clock clock) {
        return new Jwks(null, Objects.requireNonNull(jwksUri), http, refresh, clock);
    }

    static Jwks discovered(URI issuer, HttpClient http, Duration refresh, Clock clock) {
        return new Jwks(Objects.requireNonNull(issuer), null, http, refresh, clock);
    }

    /** The keys that could have signed a token with this key id (all keys when it has none). */
    List<Jwk> keysFor(JwtAlgorithm algorithm, String kid) {
        Snapshot current = snapshot;
        Instant now = clock.instant();
        boolean mayFetch = now.isAfter(lastAttempt.plus(MIN_REFETCH));
        if (current == null && !mayFetch && lastFailure != null) {
            throw lastFailure;                      // don't make every request wait for a provider that's down
        }
        if (current == null || (now.isAfter(current.fetchedAt().plus(refresh)) && mayFetch)) {
            current = fetch(current);
        }
        List<Jwk> found = matching(current, algorithm, kid);
        if (found.isEmpty() && kid != null && now.isAfter(lastAttempt.plus(MIN_REFETCH))) {
            // An unknown key id: the provider may have rotated its keys since the last fetch.
            found = matching(fetch(current), algorithm, kid);
        }
        return found;
    }

    private static List<Jwk> matching(Snapshot snapshot, JwtAlgorithm algorithm, String kid) {
        return snapshot.keys().stream()
            .filter(k -> kid == null || kid.equals(k.kid()))
            .filter(k -> k.alg() == null || k.alg().equals(algorithm.name()))
            .filter(k -> algorithm.accepts(k.key()))
            .toList();
    }

    private synchronized Snapshot fetch(Snapshot seen) {
        if (snapshot != seen && snapshot != null) {
            return snapshot;                       // another request fetched while this one waited
        }
        if (seen == null && lastFailure != null && !clock.instant().isAfter(lastAttempt.plus(MIN_REFETCH))) {
            throw lastFailure;                     // another request just failed to fetch
        }
        lastAttempt = clock.instant();
        try {
            if (jwksUri == null) {
                jwksUri = discover();
            }
            Snapshot fresh = new Snapshot(parse(get(jwksUri)), clock.instant());
            snapshot = fresh;
            lastFailure = null;
            return fresh;
        } catch (RuntimeException e) {
            String where = jwksUri != null ? jwksUri.toString() : discoveryUri().toString();
            if (seen != null) {
                LOG.log(System.Logger.Level.WARNING, "Can't refresh the token keys from " + where + " (" + e.getMessage()
                    + "); using the " + seen.keys().size() + " keys fetched at " + seen.fetchedAt());
                return seen;
            }
            lastFailure = new HttpStatusException(503, "Can't check the token: the identity provider's keys at " + where
                + " can't be fetched (" + e.getMessage() + "). Try again shortly.");
            throw lastFailure;
        }
    }

    /** {@code <issuer>/.well-known/openid-configuration}, with one slash whether or not the issuer ends in one. */
    private URI discoveryUri() {
        String base = issuer.toString().endsWith("/") ? issuer.toString().substring(0, issuer.toString().length() - 1)
            : issuer.toString();
        return URI.create(base + "/.well-known/openid-configuration");
    }

    @SuppressWarnings("unchecked")
    private URI discover() {
        Map<String, Object> config = (Map<String, Object>) Json.parse(get(discoveryUri()));
        if (!issuer.toString().equals(config.get("issuer"))) {
            throw new IllegalStateException("the discovery document's issuer is " + config.get("issuer") + ", not " + issuer
                + "; use exactly the issuer your tokens carry in iss");
        }
        if (!(config.get("jwks_uri") instanceof String uri) || uri.isBlank()) {
            throw new IllegalStateException("the discovery document has no jwks_uri");
        }
        return URI.create(uri);
    }

    private String get(URI uri) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException(uri + " answered " + response.statusCode());
            }
            return response.body();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /**
     * The signing keys in a JWKS document, or in a map of key ids to PEM certificates; keys of
     * other types or uses are skipped.
     */
    @SuppressWarnings("unchecked")
    static List<Jwk> parse(String json) {
        Object parsed = Json.parse(json);
        if (parsed instanceof Map<?, ?> map && !map.isEmpty() && map.values().stream()
            .allMatch(v -> v instanceof String pem && pem.contains("BEGIN CERTIFICATE"))) {
            return certificates((Map<String, String>) map);
        }
        if (!(parsed instanceof Map<?, ?> document) || !(document.get("keys") instanceof List<?> keys)) {
            throw new IllegalStateException("the response isn't a JWKS document ({\"keys\": [...]}) or a map of key ids"
                + " to X.509 certificates");
        }
        List<Jwk> found = new ArrayList<>();
        for (Object item : keys) {
            if (!(item instanceof Map<?, ?> raw)) {
                continue;
            }
            Map<String, Object> jwk = (Map<String, Object>) raw;
            if (jwk.get("use") != null && !"sig".equals(jwk.get("use"))) {
                continue;
            }
            Key key = switch (String.valueOf(jwk.get("kty"))) {
                case "RSA" -> rsa(jwk);
                case "EC" -> ec(jwk);
                default -> null;
            };
            if (key != null) {
                found.add(new Jwk((String) jwk.get("kid"), (String) jwk.get("alg"), key));
            }
        }
        return List.copyOf(found);
    }

    /** Keys from {@code {"<kid>": "-----BEGIN CERTIFICATE-----..."}}; certificates that don't parse are skipped. */
    private static List<Jwk> certificates(Map<String, String> pems) {
        List<Jwk> found = new ArrayList<>();
        try {
            java.security.cert.CertificateFactory factory = java.security.cert.CertificateFactory.getInstance("X.509");
            pems.forEach((kid, pem) -> {
                try {
                    java.security.cert.Certificate cert = factory.generateCertificate(
                        new java.io.ByteArrayInputStream(pem.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
                    found.add(new Jwk(kid, null, cert.getPublicKey()));
                } catch (java.security.cert.CertificateException ignored) {
                    // skip it, as JWKS keys of unknown types are skipped
                }
            });
        } catch (java.security.cert.CertificateException e) {
            throw new IllegalStateException("X.509 certificates can't be read: " + e.getMessage(), e);
        }
        return List.copyOf(found);
    }

    private static Key rsa(Map<String, Object> jwk) {
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(number(jwk, "n"), number(jwk, "e")));
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    private static Key ec(Map<String, Object> jwk) {
        String curve = switch (String.valueOf(jwk.get("crv"))) {
            case "P-256" -> "secp256r1";
            case "P-384" -> "secp384r1";
            case "P-521" -> "secp521r1";
            default -> null;
        };
        if (curve == null) {
            return null;
        }
        try {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec(curve));
            ECParameterSpec spec = parameters.getParameterSpec(ECParameterSpec.class);
            ECPoint point = new ECPoint(number(jwk, "x"), number(jwk, "y"));
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec));
        } catch (GeneralSecurityException | RuntimeException e) {
            return null;
        }
    }

    private static BigInteger number(Map<String, Object> jwk, String name) {
        return new BigInteger(1, DECODER.decode((String) jwk.get(name)));
    }
}
