package dev.blackmarlin.flags;

import dev.blackmarlin.data.Db;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Flags in {@code marlin_flags} (see {@code marlin_flags.sql}). */
public final class DatabaseFlagStore implements FlagStore {

    private static final String COLUMNS = "name, description, enabled, everyone, accounts, roles, tenants, percentage, client, updated_at,"
        + " updated_by";

    private final Db db;

    public DatabaseFlagStore(Db db) {
        this.db = db;
    }

    @Override
    public List<FlagRule> all() {
        return db.query("select " + COLUMNS + " from marlin_flags order by name", DatabaseFlagStore::rule);
    }

    @Override
    public void save(FlagRule r) {
        Object[] values = {r.description(), r.enabled(), r.everyone(), join(r.accounts()), join(r.roles()), join(r.tenants()),
            r.percentage(), r.client(), r.updatedAt().atOffset(ZoneOffset.UTC), r.updatedBy(), r.name()};
        if (db.update("update marlin_flags set description = ?, enabled = ?, everyone = ?, accounts = ?, roles = ?, tenants = ?,"
            + " percentage = ?, client = ?, updated_at = ?, updated_by = ? where name = ?", values) == 0) {
            db.update("insert into marlin_flags (description, enabled, everyone, accounts, roles, tenants, percentage, client, updated_at,"
                + " updated_by, name) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", values);
        }
    }

    @Override
    public boolean delete(String name) {
        return db.update("delete from marlin_flags where name = ?", name) > 0;
    }

    private static String join(Set<String> values) {
        return values.stream().sorted().collect(Collectors.joining(","));
    }

    private static Set<String> split(String text) {
        return text == null || text.isBlank() ? Set.of() : Set.copyOf(Arrays.asList(text.split(",")));
    }

    private static FlagRule rule(ResultSet row) throws SQLException {
        OffsetDateTime updated = row.getObject("updated_at", OffsetDateTime.class);
        return new FlagRule(row.getString("name"), row.getString("description"), row.getBoolean("enabled"), row.getBoolean("everyone"),
            split(row.getString("accounts")), split(row.getString("roles")), split(row.getString("tenants")), row.getInt("percentage"),
            row.getBoolean("client"), FlagRule.Source.DATABASE, updated == null ? null : updated.toInstant(), row.getString("updated_by"));
    }
}
