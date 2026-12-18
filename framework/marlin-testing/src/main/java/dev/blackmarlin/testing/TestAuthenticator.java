package dev.blackmarlin.testing;

import dev.blackmarlin.core.access.Authenticator;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.json.Json;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Signs in the {@link TestUser} a {@link TestClient} sends. The header carries a random secret
 * made for one TestApp, so only that app's own client can use it; apps not started by TestApp
 * never have this authenticator.
 */
final class TestAuthenticator implements Authenticator {

    static final String HEADER = "X-Marlin-Test-User";

    private final String secret;

    TestAuthenticator() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        this.secret = HexFormat.of().formatHex(bytes);
    }

    String header(TestUser user) {
        Principal p = user.principal();
        String json = Json.write(Map.of("sub", p.subject(), "roles", List.copyOf(p.roles()), "permissions", List.copyOf(p.permissions()),
            "claims", p.claims()));
        return secret + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Optional<Principal> authenticate(Context ctx) {
        Optional<String> value = ctx.header(HEADER);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        int dot = value.get().indexOf('.');
        if (dot < 0 || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
            value.get().substring(0, dot).getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        Map<String, Object> user = (Map<String, Object>) Json.parse(
            new String(Base64.getUrlDecoder().decode(value.get().substring(dot + 1)), StandardCharsets.UTF_8));
        return Optional.of(new Principal((String) user.get("sub"), Set.copyOf((List<String>) user.get("roles")),
            Set.copyOf((List<String>) user.get("permissions")), (Map<String, Object>) user.getOrDefault("claims", Map.of())));
    }

    @Override
    public String hint() {
        return "in tests, sign in with client.as(TestUser.of(\"ada\")) or @WithUser";
    }
}
