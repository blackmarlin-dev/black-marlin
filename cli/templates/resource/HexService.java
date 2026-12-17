package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The {{plural}} use cases. Depends on the domain port, never on an adapter. */
@Injectable
public class {{Plural}}Service {

    private final {{Plural}}Repository repository;

    public {{Plural}}Service({{Plural}}Repository repository) {
        this.repository = repository;
    }

    public List<{{Singular}}> findAll() {
        return repository.findAll();
    }

    public {{Singular}} findById(UUID id) {
        return repository.findById(id).orElseThrow(() -> new {{Singular}}NotFoundException(id));
    }

    public {{Singular}} create(String name) {
        return repository.save(new {{Singular}}(UUID.randomUUID(), name.trim(), Instant.now()));
    }

    public {{Singular}} update(UUID id, String name) {
        {{Singular}} existing = findById(id);
        return repository.save(new {{Singular}}(id, name.trim(), existing.createdAt()));
    }

    public void delete(UUID id) {
        if (!repository.delete(id)) {
            throw new {{Singular}}NotFoundException(id);
        }
    }
}
