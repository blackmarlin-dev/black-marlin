---
title: Seeding the dev database
---

# Seeding the dev database

`marlin seed` fills the dev database with made-up rows, so screens and queries have something to
show:

```bash
marlin seed                       # 10 rows in each table
marlin seed --count 50 --seed 42  # the same 50 rows every time
marlin seed --only orders,order_lines
```

It builds the app and starts it with the dev profile as far as its migrations, then runs the
app's seeders and fills the tables of its `@Table` records, parents first, and the many-to-many
tables between them. Then the app exits without opening its port. It prints the seed it used, so
you can pass `--seed` to get the same rows again.

```text
Ran AdminAccountSeeder
Seed 48213 (pass --seed 48213 for the same rows again)
  customers    10 rows
  orders       10 rows
  order_lines  10 rows
```

The rows follow what the build and the database know:

- **Types and sizes:** a `varchar(20)` gets at most 20 characters, a `numeric(6, 2)` fits, and
  columns the database fills (identity columns, sequences, generated columns) are left to it.
  Column names pick the kind of value: `email` gets an address at `example.com`, `phone` a
  555 number, `city`, `price`, `quantity` and `birth_date` something that fits.
- **Enums:** an enum column holds one of the enum's constants, or one of its `@Stored` codes.
  Postgres enum types and their labels work too.
- **Unique values:** `@Unique` columns, unique indexes and primary keys get values that aren't in
  the table yet, so seeding twice adds rows.
- **Relations:** a foreign key points at a row of its parent, which is filled first. With
  `--only`, the parents need rows already.
- **Markers:** `@TenantId` columns get `--tenant` (default `default`), `@CreatedBy` gets
  `marlin-seed`, `@DeletedAt` stays empty so the rows aren't hidden, and `@UpdatedAt` comes after
  `@CreatedAt`. `@Encrypt` columns are encrypted with the app's keys, and their blind index
  matches, so `findByTaxId` finds a seeded row.

Marlin's own tables, such as accounts, the outbox and flags, are never filled, and nor is the
Flyway history.

## Seeders

For rows the app needs by name, such as an admin account or a product catalogue, write a seeder:

```bash
marlin g seed admin-account
```

It writes `seed/AdminAccountSeeder.java`, and the first time, `seed/SeedModule.java`, which
imports the module that provides your `Db`. `marlin seed` runs every seeder, lowest `order()`
first, before it makes up rows, so made-up orders can belong to your known customers.

```java
@Injectable
public class AdminAccountSeeder implements Seeder {

    private final Db db;

    public AdminAccountSeeder(Db db) {
        this.db = db;
    }

    @Override
    public void seed() {
        db.update("insert into customers (id, email, name) values (?, ?, ?)"
                + " on conflict do nothing",
            UUID.fromString("00000000-0000-0000-0000-000000000001"), "admin@example.com",
            "Admin");
    }
}
```

`marlin seed` can run again on the same database, so write rows that can be inserted twice.
`--no-rows` runs only the seeders, and `--skip <table>` leaves out a table a seeder fills.

`marlin seed` refuses the prod profile. Another profile, such as `--profile staging`, seeds the
database that profile points at.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `data.sql`, or a `CommandLineRunner` | A seed script, or `prisma db seed` | `marlin seed` |
| Datafaker in a script | `@faker-js/faker` in a script | Rows made from the schema, with no code |
| Known rows in `data.sql` | Known rows in the seed script | A `Seeder`, from `marlin g seed` |

## When it fails

**The prod profile**:

```text
error: marlin seed refuses the prod profile: it writes made-up rows. Seed a dev or staging
  database (`--profile dev`).
```

## Related pages

- [Migrations](migrations.md): the tables `marlin seed` fills
- [Entities](entities.md): the annotations seeding follows
- [Dev mode](../fundamentals/dev-mode.md): browsing the rows in the Dev UI
