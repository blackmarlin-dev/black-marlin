package {{pkg}};

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The port the application stores {{plural}} through. Adapters in adapter.persistence implement it;
 * the module lists the one to use in providers.
 */
public interface {{Plural}}Repository {

    List<{{Singular}}> findAll();

    Optional<{{Singular}}> findById(UUID id);

    {{Singular}} save({{Singular}} row);

    boolean delete(UUID id);
}
