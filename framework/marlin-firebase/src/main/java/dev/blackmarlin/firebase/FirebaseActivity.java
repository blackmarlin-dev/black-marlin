package dev.blackmarlin.firebase;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;

/**
 * The last checks a Firebase authenticator or App Check guard made, for the Dev UI's Firebase
 * section: what was checked, for whom, and why it failed. Tokens are never kept.
 */
final class FirebaseActivity {

    /** One check: {@code kind} is id-token, session-cookie, app-check or push; {@code who} a uid or app id, or null. */
    record Check(Instant at, String kind, String who, boolean ok, String reason) {
        Map<String, Object> toJson() {
            return Map.of("at", at.toString(), "kind", kind, "who", who == null ? "" : who, "ok", ok,
                "reason", reason == null ? "" : reason);
        }
    }

    private static final int KEEP = 50;
    private final Deque<Check> checks = new ArrayDeque<>();
    private final Clock clock;

    FirebaseActivity(Clock clock) {
        this.clock = clock;
    }

    synchronized void ok(String kind, String who) {
        add(new Check(clock.instant(), kind, who, true, null));
    }

    synchronized void failed(String kind, String reason) {
        add(new Check(clock.instant(), kind, null, false, reason));
    }

    synchronized void failed(String kind, String who, String reason) {
        add(new Check(clock.instant(), kind, who, false, reason));
    }

    private void add(Check check) {
        checks.addFirst(check);
        while (checks.size() > KEEP) {
            checks.removeLast();
        }
    }

    /** The checks, newest first. */
    synchronized List<Check> recent() {
        return List.copyOf(checks);
    }
}
