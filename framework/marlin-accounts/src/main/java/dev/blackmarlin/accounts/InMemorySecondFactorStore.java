package dev.blackmarlin.accounts;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Second factors in memory, for tests. The TOTP secret isn't encrypted here. */
public final class InMemorySecondFactorStore implements SecondFactorStore {

    private final ConcurrentHashMap<String, SecondFactors> factors = new ConcurrentHashMap<>();
    // Recovery code hash -> used.
    private final ConcurrentHashMap<String, Map<String, Boolean>> recovery = new ConcurrentHashMap<>();

    @Override
    public Optional<SecondFactors> find(String accountId) {
        return Optional.ofNullable(factors.get(accountId));
    }

    @Override
    public void save(SecondFactors f) {
        factors.put(f.accountId(), f);
    }

    @Override
    public boolean useTotpStep(String accountId, long step) {
        AtomicBoolean used = new AtomicBoolean();
        factors.computeIfPresent(accountId, (id, f) -> {
            if (step <= f.totpLastStep()) {
                return f;
            }
            used.set(true);
            return new SecondFactors(id, f.totpSecret(), f.totpEnabledAt(), step, f.emailCodes(), f.phone(), f.phoneVerifiedAt());
        });
        return used.get();
    }

    @Override
    public void replaceRecoveryCodes(String accountId, List<String> hashes) {
        Map<String, Boolean> codes = new HashMap<>();
        hashes.forEach(h -> codes.put(h, false));
        recovery.put(accountId, codes);
    }

    @Override
    public boolean useRecoveryCode(String accountId, String hash) {
        Map<String, Boolean> codes = recovery.get(accountId);
        if (codes == null) {
            return false;
        }
        synchronized (codes) {
            return Boolean.FALSE.equals(codes.replace(hash, true));
        }
    }

    @Override
    public int recoveryCodesLeft(String accountId) {
        Map<String, Boolean> codes = recovery.getOrDefault(accountId, Map.of());
        synchronized (codes) {
            return (int) codes.values().stream().filter(used -> !used).count();
        }
    }

    @Override
    public void delete(String accountId) {
        factors.remove(accountId);
        recovery.remove(accountId);
    }
}
