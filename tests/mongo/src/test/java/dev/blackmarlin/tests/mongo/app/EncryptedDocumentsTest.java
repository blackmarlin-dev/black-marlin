package dev.blackmarlin.tests.mongo.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.mongo.Mongo;
import dev.blackmarlin.mongo.MongoEncryption;
import dev.blackmarlin.mongo.PageRequest;
import dev.blackmarlin.mongo.Sort;
import dev.blackmarlin.security.EncryptionException;
import dev.blackmarlin.testing.MarlinTest;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/** @Encrypt on MongoDB documents (ADR 0053), on a real replica set. In this package to reach Patients_Impl. */
@EnabledIf("dev.blackmarlin.tests.mongo.Docker#available")
@MarlinTest(MongoTestModule.class)
class EncryptedDocumentsTest {

    @BeforeEach
    void empty(Mongo mongo) {
        mongo.database().getCollection("patients").deleteMany(new Document());
    }

    @Test
    void encryptedFieldsRoundTripAndAreStoredAsCiphertext(Patients patients, Mongo mongo) {
        Patient ada = patients.insert(new Patient(null, "Ada", "NG-1001", new byte[] {1, 2, 3}));

        Patient read = patients.getById(ada.id());
        assertEquals("NG-1001", read.nationalId());
        assertArrayEquals(new byte[] {1, 2, 3}, read.scan());

        Document stored = mongo.database().getCollection("patients").find().first();
        assertTrue(stored.get("nationalId") instanceof String text && !text.contains("NG-1001"), stored.toJson());
        assertTrue(stored.get("scan") instanceof String, "bytes are stored as text too: " + stored.toJson());
        assertTrue(stored.getString("nationalId_idx").length() > 40, stored.toJson());
        assertFalse(stored.containsKey("scan_idx"), "only searchable fields keep a hash");

        Patient bob = patients.insert(new Patient(null, "Bob", "NG-2002", null));
        assertNull(patients.getById(bob.id()).scan());
        assertEquals("NG-1001", patients.update(new Patient(ada.id(), "Ada L.", "NG-1001", null)).nationalId());
    }

    @Test
    void searchableFieldsAreFoundByTheirHash(Patients patients) {
        Patient ada = patients.insert(new Patient(null, "Ada", "NG-1001", null));
        Patient bob = patients.insert(new Patient(null, "Bob", "NG-2002", null));

        assertEquals(ada.id(), patients.findByNationalId("NG-1001").orElseThrow().id());
        assertTrue(patients.findByNationalId("NG-9999").isEmpty());
        assertEquals(2, patients.findByNationalIdIn(List.of("NG-1001", "NG-2002", "NG-3")).size());
        assertEquals(List.of(bob.id()), patients.select().where(Patient_.nationalId.eq("NG-2002")).list().stream()
            .map(Patient::id).toList());
        assertEquals(1, patients.select().where(Patient_.nationalId.in(List.of("NG-1001"))).count());
        assertEquals(2, patients.select().where(Patient_.scan.isNull()).count());

        HttpStatusException duplicate = assertThrows(HttpStatusException.class,
            () -> patients.insert(new Patient(null, "Eve", "NG-1001", null)));
        assertTrue(duplicate.getMessage().contains("duplicate value for nationalId"), duplicate.getMessage());
        HttpStatusException sorted = assertThrows(HttpStatusException.class,
            () -> patients.findAll(PageRequest.of(0, 10, Sort.by("nationalId"))));
        assertTrue(sorted.getMessage().contains("Patient.nationalId is encrypted, so it can't be sorted"), sorted.getMessage());
    }

    @Test
    void aValueCopiedFromAnotherDocumentFieldDoesntDecrypt(Patients patients, Mongo mongo) {
        Patient ada = patients.insert(new Patient(null, "Ada", "NG-1001", new byte[] {9}));
        var collection = mongo.database().getCollection("patients");
        String scan = collection.find().first().getString("scan");
        collection.updateOne(new Document("_id", ada.id()), new Document("$set", new Document("nationalId", scan)));

        EncryptionException moved = assertThrows(EncryptionException.class, () -> patients.getById(ada.id()));
        assertTrue(moved.getMessage().contains("A value of patients.nationalId doesn't decrypt"), moved.getMessage());
    }

    @Test
    void plainValuesAreEncryptedByTheMigrationHelper(Patients patients, Mongo mongo) {
        var collection = mongo.database().getCollection("patients");
        collection.insertOne(new Document("name", "Old").append("nationalId", "NG-7").append("scan", null));

        EncryptionException plain = assertThrows(EncryptionException.class, () -> patients.findAll());
        assertTrue(plain.getMessage().contains("A value of patients.nationalId isn't encrypted (it's a String)")
            && plain.getMessage().contains("`marlin g mongo-migration encrypt-patients --encrypt patients.nationalId`"),
            plain.getMessage());

        assertEquals(1L, mongo.withKeys(() -> MongoEncryption.encryptExisting(collection, "nationalId", true)));
        assertEquals(0L, mongo.withKeys(() -> MongoEncryption.encryptExisting(collection, "nationalId", true)),
            "values that decrypt are left alone");
        assertEquals("NG-7", patients.findByNationalId("NG-7").orElseThrow().nationalId());
        assertEquals(0L, mongo.withKeys(() -> MongoEncryption.reencrypt(collection, "nationalId")), "already on the primary key");
        assertEquals(0L, mongo.withKeys(() -> MongoEncryption.reindex(collection, "nationalId")), "the hash is already right");
        collection.updateOne(new Document("name", "Old"), new Document("$set", new Document("nationalId_idx", "stale")));
        assertTrue(patients.findByNationalId("NG-7").isEmpty(), "a stale hash misses");
        assertEquals(1L, mongo.withKeys(() -> MongoEncryption.reindex(collection, "nationalId")));
        assertTrue(patients.findByNationalId("NG-7").isPresent());
    }

    @Test
    void aMigrationRunsWithTheAppsKeys(Mongo mongo) {
        // V2EncryptPatientsNationalId calls encryptExisting, which needs the keys bound.
        assertEquals("encrypt patients nationalId", mongo.database().getCollection(
            dev.blackmarlin.mongo.MongoMigrationRunner.HISTORY_COLLECTION).find(new Document("_id", 2)).first()
            .getString("description"));
    }

    @Test
    void withoutKeysTheRepositoryWontStart(Config config) {
        try (Mongo none = Mongo.builder().url(config.getString("mongo.url", null)).database("keyless").build()) {
            ConfigException missing = assertThrows(ConfigException.class, () -> new Patients_Impl(none));
            assertTrue(missing.getMessage().startsWith("Patient has @Encrypt fields, but marlin.encryption has no keys. Make one"
                + " with `marlin secrets set marlin.encryption.keys.k1 --generate --profile <profile>`"), missing.getMessage());
        }
    }
}
