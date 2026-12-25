package dev.blackmarlin.accounts;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.spi.Feature;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Connects the app's {@link SecondFactorSetup}, from {@code marlin add mfa}'s MfaModule, to its
 * {@link Accounts} as the app starts (ADR 0072), so AccountsModule stays as `marlin add accounts`
 * wrote it.
 */
public final class AccountsFeature implements Feature {

    @Override
    public String name() {
        return "accounts";
    }

    @Override
    public void install(MarlinApp app) {
        List<SecondFactorSetup> setups = provided(app, SecondFactorSetup.class);
        if (setups.isEmpty()) {
            return;
        }
        if (setups.size() > 1) {
            throw new IllegalStateException("Accounts take one SecondFactorSetup, but " + setups.size() + " are provided."
                + " Keep one provider, such as the one in MfaModule.");
        }
        List<Accounts> accounts = provided(app, Accounts.class);
        if (accounts.isEmpty()) {
            throw new IllegalStateException("A SecondFactorSetup is provided, but the app has no Accounts to ask for second"
                + " factors. Add them with `marlin add accounts`, or remove MfaModule.");
        }
        accounts.forEach(a -> a.secondFactors(setups.getFirst()));
    }

    private static <T> List<T> provided(MarlinApp app, Class<T> type) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }
}
