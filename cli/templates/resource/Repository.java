package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stores {{plural}} in memory so the resource works immediately. To use the database, run
 * `marlin add postgres`, inject dev.blackmarlin.data.Db and use the migration in db/migration.
 */
@Injectable
public class {{Plural}}Repository {

    private final Map<UUID, {{Singular}}> rows = new ConcurrentHashMap<>();

    public List<{{Singular}}> findAll() {
        return rows.values().stream().sorted(Comparator.comparing({{Singular}}::createdAt)).toList();
    }

    public Optional<{{Singular}}> findById(UUID id) {
        return Optional.ofNullable(rows.get(id));
    }

    public {{Singular}} save({{Singular}} row) {
        rows.put(row.id(), row);
        return row;
    }

    public boolean delete(UUID id) {
        return rows.remove(id) != null;
    }
}
