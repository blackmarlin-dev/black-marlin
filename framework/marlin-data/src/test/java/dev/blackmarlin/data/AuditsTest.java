package dev.blackmarlin.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.inject.Container;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** marlin.audit (ADR 0090): the level each repository is built at, and the settings' mistakes. */
class AuditsTest {

    @TempDir
    Path dir;

    private Audits audits(String... args) {
        return new Audits(Config.load(dir, args, Map.of(), AuditsTest.class.getClassLoader()));
    }

    /** Which of the three repositories the settings choose for a table. */
    private static String built(Audits audits, String table, Audited.Level coded) {
        return audits.repository(table, coded, () -> "plain", () -> "basic", () -> "advanced");
    }

    private static final java.util.function.Supplier<Set<String>> TABLES = () -> Set.of("orders", "payments", "notes");

    @Test
    void withoutSettingsTheCodeDecides() {
        Audits audits = audits();
        assertEquals("plain", built(audits, "orders", null));
        assertEquals("basic", built(audits, "notes", Audited.Level.BASIC));
        assertEquals("advanced", built(audits, "payments", Audited.Level.ADVANCED));
        audits.check(TABLES);
        assertEquals(Map.of("orders", "", "notes", "basic, @Audited", "payments", "advanced, @Audited"), audits.tables());
    }

    @Test
    void configAddsTablesAndRaisesLevelsButNeverLowersThem() {
        Audits audits = audits("--marlin.audit.tables=orders,notes", "--marlin.audit.levels.notes=advanced");
        assertEquals("basic", built(audits, "orders", null), "listed tables get marlin.audit.level, basic by default");
        assertEquals("advanced", built(audits, "notes", Audited.Level.BASIC), "a level raises @Audited's");
        assertEquals("advanced", built(audits, "payments", Audited.Level.ADVANCED));
        audits.check(TABLES);
        assertEquals("basic, marlin.audit.tables", audits.tables().get("orders"));
        assertEquals("advanced, marlin.audit.levels", audits.tables().get("notes"));

        Audits lower = audits("--marlin.audit.tables=payments", "--marlin.audit.level=basic");
        assertEquals("advanced", built(lower, "payments", Audited.Level.ADVANCED), "config can't lower @Audited");
        assertEquals("advanced, @Audited", lower.tables().get("payments"));
    }

    @Test
    void allAuditsEveryTableAndALevelAloneAuditsItsTable() {
        Audits all = audits("--marlin.audit.tables=all", "--marlin.audit.level=advanced");
        assertEquals("advanced", built(all, "orders", null));
        assertEquals("advanced", built(all, "notes", Audited.Level.BASIC));
        Audits one = audits("--marlin.audit.levels.orders=basic");
        assertEquals("basic", built(one, "orders", null));
        assertEquals("plain", built(one, "notes", null));
    }

    @Test
    void offTurnsEverythingOffButNotInProd() {
        Audits off = audits("--marlin.audit.enabled=false");
        assertEquals("plain", built(off, "payments", Audited.Level.ADVANCED), "@Audited too");
        ConfigException prod = assertThrows(ConfigException.class, () -> {
            java.nio.file.Files.createDirectories(dir.resolve("config"));
            java.nio.file.Files.writeString(dir.resolve("config/application-prod.yml"), "marlin.audit.enabled: false\n");
            audits("--profile=prod");
        });
        assertTrue(prod.getMessage().contains("marlin.audit.enabled is false in the prod profile")
            && prod.getMessage().contains("Remove it from the prod config"), prod.getMessage());
    }

    @Test
    void mistakesNameTheFix() {
        ConfigException level = assertThrows(ConfigException.class, () -> audits("--marlin.audit.level=full"));
        assertEquals("marlin.audit.level is full. Set it to basic or advanced.", level.getMessage());
        ConfigException perTable = assertThrows(ConfigException.class, () -> audits("--marlin.audit.levels.orders=all"));
        assertEquals("marlin.audit.levels.orders is all. Set it to basic or advanced.", perTable.getMessage());
        ConfigException mixed = assertThrows(ConfigException.class, () -> audits("--marlin.audit.tables=all,orders"));
        assertTrue(mixed.getMessage().contains("Write `tables: all` alone, or list the tables."), mixed.getMessage());

        Audits unknown = audits("--marlin.audit.tables=order");
        built(unknown, "orders", null);
        ConfigException missing = assertThrows(ConfigException.class, () -> unknown.check(TABLES));
        assertEquals("marlin.audit names order, but no @Table record in this app maps a table of that name. The tables"
            + " are notes, orders, payments.", missing.getMessage());

        Audits excluded = audits("--marlin.audit.tables=notes");
        built(excluded, "orders", null);
        excluded.notAudited("notes", "Note", "plain");
        ConfigException notAudited = assertThrows(ConfigException.class, () -> excluded.check(TABLES));
        assertEquals("marlin.audit names notes, but its record Note is @NotAudited. Remove @NotAudited from Note, or notes"
            + " from marlin.audit.", notAudited.getMessage());
    }

    @Test
    void allSkipsNotAuditedRecords() {
        Audits all = audits("--marlin.audit.tables=all");
        all.notAudited("notes", "Note", "plain");
        assertEquals("basic", built(all, "orders", null));
        all.check(TABLES);
    }

    @Test
    void settingsInAnAppThatCantAuditStopIt() {
        Container container = new Container();
        Config config = Config.load(dir, new String[] {"--marlin.audit.tables=orders"}, Map.of(),
            AuditsTest.class.getClassLoader());
        ConfigException none = assertThrows(ConfigException.class, () -> Audits.startup(container, config, TABLES));
        assertTrue(none.getMessage().startsWith("marlin.audit names orders, but no repository in this app can write audit"
            + " entries. Run `marlin add audit`"), none.getMessage());
        Audits.startup(new Container(), Config.load(dir, new String[0], Map.of(), AuditsTest.class.getClassLoader()),
            () -> {
                throw new AssertionError("the tables are read only when settings name some");
            });
    }

    @Test
    void ofKeepsOnePerContainer() {
        Container container = new Container();
        container.register(Config.class, Config.load(dir, new String[0], Map.of(), AuditsTest.class.getClassLoader()));
        assertTrue(Audits.of(container) == Audits.of(container));
    }
}
