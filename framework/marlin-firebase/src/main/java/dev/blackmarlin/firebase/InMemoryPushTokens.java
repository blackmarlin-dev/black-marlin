package dev.blackmarlin.firebase;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Push tokens in memory, for tests and single-instance trials. */
public final class InMemoryPushTokens implements PushTokens {

    private final Map<String, PushToken> tokens = new ConcurrentHashMap<>();

    @Override
    public void register(String accountId, String token, String platform, Instant now) {
        tokens.put(token, new PushToken(token, accountId, platform, now));
    }

    @Override
    public boolean remove(String accountId, String token) {
        PushToken found = tokens.get(token);
        return found != null && found.accountId().equals(accountId) && tokens.remove(token, found);
    }

    @Override
    public void remove(String token) {
        tokens.remove(token);
    }

    @Override
    public List<PushToken> forAccount(String accountId) {
        return tokens.values().stream().filter(t -> t.accountId().equals(accountId))
            .sorted(Comparator.comparing(PushToken::createdAt).reversed()).toList();
    }
}
