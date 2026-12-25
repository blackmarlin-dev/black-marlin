package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.data.Seeder;

/**
 * Rows the app needs by name, for `marlin seed`. It runs every Seeder, lowest {@code order()} first,
 * then fills the tables with made-up rows that point at these. `marlin seed` can run again on the
 * same database, so write rows that can be inserted twice: {@code on conflict do nothing}.
 */
@Injectable
public class {{Name}}Seeder implements Seeder {

    private final Db db;

    public {{Name}}Seeder(Db db) {
        this.db = db;
    }

    @Override
    public void seed() {
        // For example:
        // db.update("insert into roles (name) values (?) on conflict do nothing", "admin");
    }
}
