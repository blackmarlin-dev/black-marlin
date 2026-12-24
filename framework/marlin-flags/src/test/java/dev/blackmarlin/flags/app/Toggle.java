package dev.blackmarlin.flags.app;

import dev.blackmarlin.flags.FlagRule;
import dev.blackmarlin.flags.Flags;

/** Flips the database flag beta-banner. */
public class Toggle {

    private final Flags flags;

    public Toggle(Flags flags) {
        this.flags = flags;
    }

    public void flip() {
        boolean on = flags.rule("beta-banner", true).map(FlagRule::everyone).orElse(false);
        flags.set("beta-banner", new FlagRule.Change(null, null, !on, null, null, null, null, null));
    }
}
