package {{pkg}};

import static org.junit.jupiter.api.Assertions.assertEquals;

import {{basePkg}}.AppModule;
import dev.blackmarlin.accounts.Totp;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class MfaControllerTest {

    @Test
    void anAuthenticatorAppBecomesASecondFactor(TestClient client) {
        var password = Map.of("email", "dee@example.com", "password", "correct horse battery");
        client.post("/auth/register", password);
        var dee = client.withHeader("Authorization", "Bearer " + client.post("/auth/sign-in", password).json(Map.class).get("accessToken"));
        var setup = dee.post("/auth/me/mfa/totp", null).json(Map.class);
        var confirmed = dee.post("/auth/me/mfa/totp/confirm", Map.of("code", Totp.code((String) setup.get("secret"), Instant.now())));
        assertEquals(200, confirmed.status(), confirmed.body());
        var recoveryCodes = (List<?>) confirmed.json(Map.class).get("recoveryCodes");
        assertEquals(10, recoveryCodes.size());

        // Now the password alone gets a challenge, not tokens.
        var challenge = client.post("/auth/sign-in", password).json(Map.class);
        assertEquals(List.of("totp", "recovery"), challenge.get("methods"));
        var signedIn = client.post("/auth/sign-in/second-factor",
            Map.of("challenge", challenge.get("challenge"), "method", "recovery", "code", recoveryCodes.getFirst()));
        assertEquals(200, signedIn.status(), signedIn.body());

        // Turning it off needs a recent second factor: the first token had none.
        assertEquals(401, dee.delete("/auth/me/mfa/totp").status());
        var withSecondFactor = client.withHeader("Authorization", "Bearer " + signedIn.json(Map.class).get("accessToken"));
        assertEquals(204, withSecondFactor.delete("/auth/me/mfa/totp").status());
    }
}
