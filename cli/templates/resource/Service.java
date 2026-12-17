package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.HttpStatusException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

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

    public {{Singular}} create(Create{{Singular}}Request request) {
        return repository.save(new {{Singular}}(UUID.randomUUID(), requireName(request.name()), Instant.now()));
    }

    public {{Singular}} update(UUID id, Update{{Singular}}Request request) {
        {{Singular}} existing = findById(id);
        return repository.save(new {{Singular}}(id, requireName(request.name()), existing.createdAt()));
    }

    public void delete(UUID id) {
        if (!repository.delete(id)) {
            throw new {{Singular}}NotFoundException(id);
        }
    }

    private static String requireName(String name) {
        if (name == null || name.isBlank()) {
            throw HttpStatusException.badRequest("name is required");
        }
        return name.trim();
    }
}
