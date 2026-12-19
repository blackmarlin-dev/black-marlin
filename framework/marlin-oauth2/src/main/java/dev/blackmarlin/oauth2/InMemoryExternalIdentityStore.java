package dev.blackmarlin.oauth2;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Identities in memory, for tests and single-instance experiments: they're lost on restart. */
public final class InMemoryExternalIdentityStore implements ExternalIdentityStore {

    private final List<ExternalIdentity> identities = new ArrayList<>();

    @Override
    public synchronized Optional<ExternalIdentity> find(String provider, String subject) {
        return identities.stream().filter(i -> i.provider().equals(provider) && i.subject().equals(subject)).findFirst();
    }

    @Override
    public synchronized List<ExternalIdentity> forAccount(String accountId) {
        return identities.stream().filter(i -> i.accountId().equals(accountId)).toList();
    }

    @Override
    public synchronized boolean link(ExternalIdentity identity) {
        boolean taken = identities.stream().anyMatch(i -> i.provider().equals(identity.provider())
            && (i.subject().equals(identity.subject()) || i.accountId().equals(identity.accountId())));
        return !taken && identities.add(identity);
    }

    @Override
    public synchronized boolean unlink(String accountId, String provider) {
        return identities.removeIf(i -> i.accountId().equals(accountId) && i.provider().equals(provider));
    }
}
