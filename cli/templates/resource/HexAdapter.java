package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stores {{plural}} in memory so the resource works immediately. For the database, run
 * `marlin add postgres`, write a Db-backed adapter next to this one and list it in the module.
 */
@Injectable
public class InMemory{{Plural}}Repository implements {{Plural}}Repository {

    private final Map<UUID, {{Singular}}> rows = new ConcurrentHashMap<>();

    @Override
    public List<{{Singular}}> findAll() {
        return rows.values().stream().sorted(Comparator.comparing({{Singular}}::createdAt)).toList();
    }

    @Override
    public Optional<{{Singular}}> findById(UUID id) {
        return Optional.ofNullable(rows.get(id));
    }

    @Override
    public {{Singular}} save({{Singular}} row) {
        rows.put(row.id(), row);
        return row;
    }

    @Override
    public boolean delete(UUID id) {
        return rows.remove(id) != null;
    }
}
