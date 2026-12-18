package {{pkg}};

import dev.blackmarlin.data.CrudRepository;
import dev.blackmarlin.data.Repository;
import java.util.UUID;

/**
 * {{Plural}} in the {{table}} table. Black Marlin generates the implementation at build time:
 * findById, findAll (sorted or paged), insert, update (checks the version), deleteById and more.
 *
 * <p>Add queries by name, such as {@code List<{{Singular}}> findByNameContaining(String part);},
 * or with SQL, such as {@code @Query("name = :name") Optional<{{Singular}}> named(String name);}.
 */
@Repository
public interface {{Plural}}Repository extends CrudRepository<{{Singular}}, UUID> {
}
