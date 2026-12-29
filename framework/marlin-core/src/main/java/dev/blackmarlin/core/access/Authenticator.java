package dev.blackmarlin.core.access;

import dev.blackmarlin.core.http.Context;
import java.util.Map;
import java.util.Optional;

/**
 * Finds out who is calling. Provide one or more as providers; Marlin asks each in turn on every
 * route that isn't {@code @Public}, and the first that recognises the caller wins.
 *
 * <p>Return empty when the request doesn't carry your kind of credential, so the next
 * authenticator can try. Throw {@link dev.blackmarlin.core.http.HttpStatusException} with 401 when
 * it does carry one that's invalid, such as an expired token. The authenticators after it are
 * still asked, since the credential may be theirs; when none signs the caller in, the 401 says
 * what each that refused found wrong.
 *
 * <pre>{@code
 * @Provides
 * static JwtAuthenticator jwt(Config config) {
 *     return JwtAuthenticator.builder().secret(config.require("auth.jwt-secret")).build();
 * }
 * }</pre>
 */
public interface Authenticator {

    /** The caller, or empty if this request has no credential of this kind. */
    Optional<Principal> authenticate(Context ctx) throws Exception;

    /**
     * The {@code WWW-Authenticate} challenge sent with 401 responses, such as {@code Bearer}, or
     * null for none.
     */
    default String challenge() {
        return null;
    }

    /** How a caller signs in, for 401 messages, such as {@code send an Authorization: Bearer <token> header}. */
    default String hint() {
        return "send credentials";
    }

    /** OpenAPI security schemes by name, such as {@code bearerAuth}, listed in /openapi.json. */
    default Map<String, Map<String, Object>> openApiSchemes() {
        return Map.of();
    }
}
