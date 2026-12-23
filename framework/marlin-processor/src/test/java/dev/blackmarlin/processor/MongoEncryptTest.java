package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code @Encrypt} on MongoDB documents (ADR 0053): the generated code, and the checks. */
class MongoEncryptTest {

    private static Map<String, String> sources(String patient, String repository) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("clinic.Patient", """
            package clinic;
            import dev.blackmarlin.mongo.*;
            import org.bson.types.ObjectId;
            """ + patient);
        sources.put("clinic.Patients", """
            package clinic;
            import dev.blackmarlin.mongo.*;
            import java.util.List;
            import java.util.Optional;
            import org.bson.types.ObjectId;
            """ + repository);
        sources.put("clinic.ClinicModule", """
            package clinic;
            import dev.blackmarlin.annotations.Module;
            import dev.blackmarlin.annotations.Provides;
            import dev.blackmarlin.core.config.Config;
            import dev.blackmarlin.mongo.Mongo;
            @Module(providers = Patients.class)
            public final class ClinicModule {
                @Provides static Mongo mongo(Config config) { return Mongo.builder().fromConfig(config).build(); }
            }
            """);
        return sources;
    }

    private static final String PATIENT = """
        @Document("patients")
        @Index("nationalId")
        public record Patient(@Id ObjectId id, String name, @Encrypt(searchable = true) String nationalId,
                              @Encrypt byte[] scan, @Encrypt @Field("notes_v1") String notes) {}
        """;

    private static final String PATIENTS = """
        @Repository
        public interface Patients extends CrudRepository<Patient, ObjectId> {
            Optional<Patient> findByNationalId(String nationalId);
            List<Patient> findByNationalIdIn(List<String> nationalIds);
            List<Patient> findByName(String name);
        }
        """;

    @Test
    void encryptedFieldsAreSealedThroughTheMongosKeys() {
        var compilation = Compilation.compile(sources(PATIENT, PATIENTS));
        compilation.assertSucceeded();

        String codec = compilation.generatedSource("clinic.Patient_Codec");
        assertTrue(codec.contains("document.put(\"nationalId\", dev.blackmarlin.mongo.MongoEncryption.encrypt(value.nationalId(),"
            + " \"patients.nationalId\"));"), codec);
        assertTrue(codec.contains("document.put(\"nationalId_idx\", dev.blackmarlin.mongo.MongoEncryption.index(value.nationalId(),"
            + " \"patients.nationalId\"));"), codec);
        assertTrue(codec.contains("MongoEncryption.decryptBytes(document.get(\"scan\"), \"patients.scan\")"), codec);
        assertTrue(codec.contains("MongoEncryption.decryptString(document.get(\"notes_v1\"), \"patients.notes_v1\")"), codec);
        assertFalse(codec.contains("scan_idx"), "only searchable fields keep a hash: " + codec);
        assertTrue(codec.contains("new dev.blackmarlin.mongo.EncryptedField(\"patients\", \"nationalId\", \"nationalId_idx\", false)"),
            codec);
        assertTrue(codec.contains("new dev.blackmarlin.mongo.EncryptedField(\"patients\", \"scan\", null, true)"), codec);
        // Stored as text, and the index is on the hash.
        assertTrue(codec.contains("\\\"scan\\\":{\\\"bsonType\\\":[\\\"string\\\",\\\"null\\\"]}"), codec);
        assertTrue(codec.contains("\\\"nationalId_idx\\\":{\\\"bsonType\\\":[\\\"string\\\",\\\"null\\\"]}"), codec);
        assertTrue(codec.contains("new org.bson.Document(\"nationalId_idx\", Integer.valueOf(1))"), codec);

        String repository = compilation.generatedSource("clinic.Patients_Impl");
        assertTrue(repository.contains("MongoEncryption.matches(\"nationalId_idx\", nationalId, \"patients.nationalId\")"), repository);
        assertTrue(repository.contains("MongoEncryption.matchesAny(\"nationalId_idx\", nationalIds, \"patients.nationalId\")"),
            repository);

        String metamodel = compilation.generatedSource("clinic.Patient_");
        assertTrue(metamodel.contains("SearchableProperty<clinic.Patient, java.lang.String> nationalId"), metamodel);
        assertTrue(metamodel.contains("EncryptedProperty<clinic.Patient> scan"), metamodel);
    }

    @Test
    void comparingOrQueryingAnEncryptedFieldFailsTheBuild() {
        Compilation.compile(sources(PATIENT, """
            @Repository
            public interface Patients extends CrudRepository<Patient, ObjectId> {
                List<Patient> findByScan(byte[] scan);
            }
            """)).assertError("findByScan compares Patient.scan, which is encrypted", "Add @Encrypt(searchable = true)");
        Compilation.compile(sources(PATIENT, """
            @Repository
            public interface Patients extends CrudRepository<Patient, ObjectId> {
                List<Patient> findByNationalIdGreaterThan(String nationalId);
            }
            """)).assertError("which is encrypted. Only exact matches work on it: use findByNationalId or findByNationalIdIn");
        Compilation.compile(sources(PATIENT, """
            @Repository
            public interface Patients extends CrudRepository<Patient, ObjectId> {
                @Query("{nationalId: {$regex: ?0}}") List<Patient> like(String pattern);
            }
            """)).assertError("MongoDB query reads Patient.nationalId, which is encrypted", "findByNationalId");
        Compilation.compile(sources(PATIENT, """
            @Repository
            public interface Patients extends CrudRepository<Patient, ObjectId> {
                @Aggregate("{$sort: {notes: 1}}") List<Patient> sorted();
            }
            """)).assertError("MongoDB query reads Patient.notes, which is encrypted");
    }

    @Test
    void encryptGoesOnTextOrBytesOfTheDocumentItself() {
        Compilation.compile(sources("""
            @Document("patients")
            public record Patient(@Id ObjectId id, @Encrypt int age) {}
            """, "@Repository public interface Patients extends CrudRepository<Patient, ObjectId> {}"))
            .assertError("@Encrypt on Patient.age needs a String or byte[] component, not int");
        Compilation.compile(sources("""
            @Document("patients")
            public record Patient(@Encrypt @Id String id) {}
            """, "@Repository public interface Patients extends CrudRepository<Patient, String> {}"))
            .assertError("@Encrypt on Patient.id can't go on an @Id, @Ref or system field");
        Map<String, String> embedded = sources("""
            @Document("patients")
            public record Patient(@Id ObjectId id, Address address) {}
            """, "@Repository public interface Patients extends CrudRepository<Patient, ObjectId> {}");
        embedded.put("clinic.Address", "package clinic; public record Address(@dev.blackmarlin.mongo.Encrypt String street) {}");
        Compilation.compile(embedded).assertError("@Encrypt on Address.street is on an embedded record",
            "component of the @Document record itself");
        Compilation.compile(sources("""
            @Document("patients")
            @Index("scan")
            public record Patient(@Id ObjectId id, @Encrypt String scan) {}
            """, "@Repository public interface Patients extends CrudRepository<Patient, ObjectId> {}"))
            .assertError("@Index on Patient names scan, which is encrypted", "Add @Encrypt(searchable = true)");
        Compilation.compile(sources("""
            @Document("patients")
            public record Patient(@Id ObjectId id, @Encrypt(searchable = true) String code, @Field("code_idx") String other) {}
            """, "@Repository public interface Patients extends CrudRepository<Patient, ObjectId> {}"))
            .assertError("its hash is stored as code_idx, but another component uses that name");
    }
}
