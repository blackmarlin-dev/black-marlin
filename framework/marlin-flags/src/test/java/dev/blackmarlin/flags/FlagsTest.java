package dev.blackmarlin.flags;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.HttpStatusException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** Flag rules: who they're on for, configuration, and changes at runtime (ADR 0060). */
class FlagsTest {

    private static Config config(String... args) {
        return Config.load(Path.of("build/no-config"), args, Map.of(), FlagsTest.class.getClassLoader());
    }

    private static Flags flags(String... args) {
        return Flags.builder(new InMemoryFlagStore()).fromConfig(config(args)).build();
    }

    @Test
    void aFlagIsOnForTheCallersItNames() {
        Flags flags = flags("--marlin.flags.beta.roles=beta,staff", "--marlin.flags.beta.accounts=u-7",
            "--marlin.flags.beta.tenants=acme");
        assertTrue(flags.on("beta", new Caller("u-1", Set.of("beta"), null)));
        assertTrue(flags.on("beta", Caller.account("u-7")));
        assertTrue(flags.on("beta", new Caller("u-2", Set.of(), "acme")));
        assertFalse(flags.on("beta", new Caller("u-2", Set.of("viewer"), "globex")));
        assertFalse(flags.on("beta", Caller.anonymous()));
        assertFalse(flags.on("nobody-set-this", Caller.account("u-7")), "a flag nobody set is off");
    }

    @Test
    void aPercentageKeepsEachAccountInOrOutAndGrowsWithoutDroppingAnyone() {
        Flags ten = flags("--marlin.flags.rollout.percentage=10");
        Flags thirty = flags("--marlin.flags.rollout.percentage=30");
        long in = IntStream.range(0, 2000).filter(i -> ten.on("rollout", Caller.account("user-" + i))).count();
        assertTrue(in > 140 && in < 260, "about 10% of 2000: " + in);
        for (int i = 0; i < 2000; i++) {
            Caller c = Caller.account("user-" + i);
            assertEquals(ten.on("rollout", c), ten.on("rollout", c), "the same answer every time");
            if (ten.on("rollout", c)) {
                assertTrue(thirty.on("rollout", c), "raising the percentage keeps user-" + i);
            }
        }
        assertFalse(ten.on("rollout", Caller.anonymous()), "a percentage needs an account");
    }

    @Test
    void enabledFalseTurnsAFlagOffForEveryoneAndTrueAloneIsEveryone() {
        Flags flags = flags("--marlin.flags.pricing.everyone=true", "--marlin.flags.pricing.enabled=false", "--marlin.flags.dark=true");
        assertFalse(flags.on("pricing", Caller.account("u-1")));
        assertTrue(flags.on("dark", Caller.anonymous()));
    }

    @Test
    void settingsThatArentFlagSettingsFailNamingTheChoices() {
        var unknown = assertThrows(ConfigException.class, () -> flags("--marlin.flags.beta.rolse=beta"));
        assertTrue(unknown.getMessage().contains("marlin.flags.beta.rolse isn't a flag setting"), unknown.getMessage());
        var percent = assertThrows(ConfigException.class, () -> flags("--marlin.flags.beta.percentage=150"));
        assertTrue(percent.getMessage().contains("use 0 to 100"), percent.getMessage());
        var name = assertThrows(ConfigException.class, () -> flags("--marlin.flags.Beta=true"));
        assertTrue(name.getMessage().contains("isn't a flag name"), name.getMessage());
    }

    @Test
    void databaseFlagsChangeAtRuntimeAndConfigurationFlagsDont() {
        Flags flags = flags("--marlin.flags.fixed=true");
        FlagRule set = flags.set("beta-banner", new FlagRule.Change("The banner", null, null, null, Set.of("beta"), null, 25, null));
        assertEquals(FlagRule.Source.DATABASE, set.source());
        assertTrue(set.enabled(), "a new flag is enabled");
        assertEquals(25, set.percentage());
        assertTrue(flags.on("beta-banner", new Caller("u", Set.of("beta"), null)));

        FlagRule changed = flags.set("beta-banner", new FlagRule.Change(null, false, null, null, null, null, null, null));
        assertEquals(Set.of("beta"), changed.roles(), "what the change leaves out stays");
        assertFalse(flags.on("beta-banner", new Caller("u", Set.of("beta"), null)));

        assertEquals(409, assertThrows(HttpStatusException.class, () -> flags.set("fixed", null)).status());
        assertEquals(409, assertThrows(HttpStatusException.class, () -> flags.remove("fixed")).status());
        assertEquals(400, assertThrows(HttpStatusException.class,
            () -> flags.set("x", new FlagRule.Change(null, null, null, null, null, null, 101, null))).status());
        assertEquals(400, assertThrows(HttpStatusException.class, () -> flags.set("Not A Name", null)).status());

        assertTrue(flags.remove("beta-banner"));
        assertFalse(flags.on("beta-banner", new Caller("u", Set.of("beta"), null)));
        assertFalse(flags.remove("beta-banner"));
    }
}
