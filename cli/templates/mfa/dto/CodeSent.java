package {{pkg}};

import java.time.Instant;

/** When the code sent by email or SMS stops working. */
public record CodeSent(Instant expiresAt) {
}
