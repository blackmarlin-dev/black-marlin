package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.data.Sort;
import java.util.List;
import java.util.UUID;

@Injectable
public class {{Plural}}Service {

    private final {{Plural}}Repository repository;

    public {{Plural}}Service({{Plural}}Repository repository) {
        this.repository = repository;
    }

    public List<{{Singular}}> findAll() {
        return repository.findAll(Sort.by("createdAt"));
    }

    public {{Singular}} findById(UUID id) {
        return repository.findById(id).orElseThrow(() -> new {{Singular}}NotFoundException(id));
    }

    public {{Singular}} create(Create{{Singular}}Request request) {
        return repository.insert({{Singular}}.named(request.name().trim()));
    }

    public {{Singular}} update(UUID id, Update{{Singular}}Request request) {
        return repository.update(findById(id).withName(request.name().trim()));
    }

    public void delete(UUID id) {
        if (!repository.deleteById(id)) {
            throw new {{Singular}}NotFoundException(id);
        }
    }
}
