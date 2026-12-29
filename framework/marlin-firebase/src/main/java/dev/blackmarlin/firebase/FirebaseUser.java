package dev.blackmarlin.firebase;

import dev.blackmarlin.core.access.Principal;
import java.util.Map;
import java.util.Optional;

/**
 * Who Firebase says the caller is, from a verified ID token or session cookie.
 *
 * <pre>{@code
 * FirebaseUser user = FirebaseUser.of(principal).orElseThrow();
 * if (!user.emailVerified()) { ... }
 * }</pre>
 *
 * @param uid            the Firebase user id; the principal's subject unless accounts are linked
 * @param email          the user's email, or null
 * @param signInProvider how they signed in: {@code password}, {@code google.com}, {@code phone},
 *                       {@code anonymous}, {@code custom}...
 * @param tenant         the Identity Platform tenant, or null
 */
public record FirebaseUser(String uid, String email, boolean emailVerified, String name, String picture,
                           String phoneNumber, String signInProvider, String tenant) {

    /** The Firebase user behind this principal, or empty when it didn't sign in with Firebase. */
    public static Optional<FirebaseUser> of(Principal principal) {
        Map<String, Object> claims = principal.claims();
        if (!(claims.get("iss") instanceof String iss) || !(iss.startsWith("https://securetoken.google.com/")
            || iss.startsWith("https://session.firebase.google.com/"))) {
            return Optional.empty();
        }
        Map<?, ?> firebase = claims.get("firebase") instanceof Map<?, ?> f ? f : Map.of();
        return Optional.of(new FirebaseUser(String.valueOf(claims.get("sub")), text(claims.get("email")),
            Boolean.TRUE.equals(claims.get("email_verified")), text(claims.get("name")), text(claims.get("picture")),
            text(claims.get("phone_number")), text(firebase.get("sign_in_provider")), text(firebase.get("tenant"))));
    }

    private static String text(Object value) {
        return value instanceof String s ? s : null;
    }
}
