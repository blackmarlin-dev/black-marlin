package {{pkg}};

{{imports}}

/**
 * {{Plural}} in the {{table}} table. Black Marlin generates the implementation at build time:
 * findById, findAll (sorted or paged), insert, update (checks the version), deleteById and more.
 *
 * <p>Add queries by name, such as {@code List<{{Entity}}> findByIdIn(List<{{Id}}> ids);}, or with
 * SQL, such as {@code @Query("id = any(:ids)") List<{{Entity}}> some(List<{{Id}}> ids);}.
 */
@Repository
public interface {{Plural}}Repository extends CrudRepository<{{Entity}}, {{Id}}> {
}
