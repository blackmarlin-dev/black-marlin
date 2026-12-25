package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Seeder;
import java.util.UUID;

/** The rows `marlin seed` can't make up: here, one known tag. */
public final class TagSeeder implements Seeder {

    private final Db db;

    public TagSeeder(Db db) {
        this.db = db;
    }

    @Override
    public void seed() {
        db.update("insert into tags (id, label) values (?, 'from-a-seeder')", UUID.randomUUID());
    }
}
