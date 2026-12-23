package dev.blackmarlin.tests.mongo.app;

import dev.blackmarlin.mongo.CrudRepository;
import dev.blackmarlin.mongo.Repository;
import java.util.List;
import java.util.Optional;
import org.bson.types.ObjectId;

@Repository
public interface Patients extends CrudRepository<Patient, ObjectId> {
    Optional<Patient> findByNationalId(String nationalId);

    List<Patient> findByNationalIdIn(List<String> nationalIds);
}
