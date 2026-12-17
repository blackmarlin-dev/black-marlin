package dev.blackmarlin.security.groups;

import dev.blackmarlin.core.access.AccessGroup;
import dev.blackmarlin.core.access.AccessRule;
import dev.blackmarlin.core.access.AccessSource;
import dev.blackmarlin.core.access.Principal;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** A company directory: ada is a backend engineer, and the on-call rota is the SRE role. */
public final class DirectorySource implements AccessSource {

    private final Map<String, Set<String>> roles = Map.of("ada", Set.of("BACKEND"), "grace", Set.of("SRE"));

    @Override
    public Principal resolve(Principal caller) {
        Set<String> all = new HashSet<>(caller.roles());
        all.addAll(roles.getOrDefault(caller.subject(), Set.of()));
        return new Principal(caller.subject(), all, caller.permissions(), caller.claims());
    }

    @Override
    public boolean storesGroups() {
        return true;
    }

    @Override
    public Set<String> members(AccessGroup group, AccessRule.Kind kind) {
        return group.name().equals(Groups.ON_CALL) ? Set.of("SRE") : Set.of();
    }
}
