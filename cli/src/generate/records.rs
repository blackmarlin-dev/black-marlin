//! Records from a field list (ADR 0070): `marlin g entity Transaction amount:decimal type:enum`,
//! and the same fields for `g dto`, `g enum`, `g event` and `g config`. The fields are parsed and
//! typed in `fields.rs`; this writes the files and registers what needs registering.

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

use anyhow::{bail, Result};
use serde_json::json;

use super::{has_postgres, module_dir, nearest_module, next_migration_version, uses_mongo, GenerateArgs, Kind, Plan, Registration};
use crate::arch::{Arch, Role};
use crate::fields::{self, AppTypes, Field, Target};
use crate::names;
use crate::output::Output;
use crate::project::Project;

/// Whether `marlin g <kind>` writes the record from fields instead of its template. Without
/// fields and flags, `g entity`, `g dto` and `g event` write what they always have.
pub(super) fn wants_record(kind: Kind, args: &GenerateArgs) -> bool {
    let record_flags = args.builder || args.with || args.nested;
    match kind {
        Kind::Config => true,
        Kind::Enum => !args.fields.is_empty(),
        Kind::Dto | Kind::Event => !args.fields.is_empty() || record_flags,
        Kind::Entity => {
            !args.fields.is_empty() || record_flags || args.repo || args.migration || args.store.is_some() || args.plain
                || args.from_table.is_some()
        }
        _ => false,
    }
}

/// Fails for fields and flags on a kind that doesn't take them.
pub(super) fn check_flags(kind: Kind, args: &GenerateArgs) -> Result<()> {
    let name = if args.name.is_empty() { "Order" } else { args.name.as_str() };
    // An admin takes more records: `marlin g admin Order Account`.
    let takes_fields = matches!(kind, Kind::Entity | Kind::Dto | Kind::Event | Kind::Config | Kind::Resource | Kind::Enum
        | Kind::Admin);
    if let (Some(extra), false) = (args.fields.first(), takes_fields) {
        bail!(
            "unexpected '{extra}': `marlin g {}` takes one name. Fields, such as amount:decimal, are for entity, dto, \
             event, config and res, and constants for enum",
            args.kind
        );
    }
    let records = matches!(kind, Kind::Entity | Kind::Dto | Kind::Event);
    if args.with && !records {
        bail!("--with is for builders and new records: `marlin g builder {name} --with`, or `marlin g entity {name} amount:decimal --with`");
    }
    if args.builder && !records {
        bail!("--builder is for new entities, dtos and events. For a record that exists, run `marlin g builder {name}`");
    }
    if args.from_table.is_some() && args.migration {
        bail!("--from-table reads a table that exists, so there's no migration to write: leave out --migration");
    }
    for (set, flag) in [(args.store.is_some(), "--store"), (args.plain, "--plain"), (args.repo, "--repo"), (args.migration, "--migration"),
        (args.from_table.is_some(), "--from-table")] {
        if set && kind != Kind::Entity {
            bail!("{flag} is for `marlin g entity`, such as `marlin g entity {name} amount:decimal {flag}`");
        }
    }
    if args.nested && !records {
        bail!("--nested puts a record's enums inside it: it's for entity, dto and event");
    }
    Ok(())
}

/// `marlin g entity --types`.
pub(super) fn types() -> Output {
    let mut text = String::from("Field types, written name:type. Short names are case-insensitive; Java types are written as they are.\n\n");
    for (short, java, column) in fields::SHORT_TYPES {
        text.push_str(&format!("  {short:<20} {java}\n  {:<20} column: {column}\n", ""));
    }
    text.push_str("\nModifiers, after the type:\n\n");
    for (m, meaning) in fields::MODIFIERS {
        text.push_str(&format!("  {m:<20} {meaning}\n"));
    }
    text.push_str(
        "\nExamples:\n\n  marlin g entity Transaction amount:decimal! type:enum(DEPOSIT,WITHDRAWAL) note:text? createdAt:instant\n  \
         marlin g dto CreateTransaction amount:decimal! note:text?\n  \
         marlin g config payments gatewayUrl:url timeout:duration=10s retries:int=3\n  \
         marlin g entity 'Transaction(BigDecimal amount, Instant createdAt)'\n",
    );
    let types: Vec<_> = fields::SHORT_TYPES.iter().map(|(s, j, c)| json!({ "short": s, "java": j, "column": c })).collect();
    let modifiers: Vec<_> = fields::MODIFIERS.iter().map(|(m, d)| json!({ "modifier": m, "meaning": d })).collect();
    Output::new(json!({ "types": types, "modifiers": modifiers }), text)
}

#[derive(Clone, Copy, PartialEq, Debug)]
pub(super) enum Store {
    Sql,
    Mongo,
}

/// Where an entity is stored: the app's database (ADR 0048), or `--store` when it has both.
pub(super) fn entity_store(project: &Project, args: &GenerateArgs) -> Result<Option<Store>> {
    let (sql, mongo) = (has_postgres(project), uses_mongo(project));
    match args.store.as_deref().map(str::to_lowercase).as_deref() {
        Some("sql" | "postgres" | "mysql" | "oracle") if sql => Ok(Some(Store::Sql)),
        Some("sql" | "postgres" | "mysql" | "oracle") => bail!("--store sql needs a SQL database: run `marlin add postgres` first"),
        Some("mongo" | "mongodb") if mongo => Ok(Some(Store::Mongo)),
        Some("mongo" | "mongodb") => bail!("--store mongo needs MongoDB: run `marlin add mongo` first"),
        Some(other) => bail!("--store is sql or mongo, not {other}"),
        None if sql && mongo => bail!(
            "this app has a SQL database and MongoDB: add --store sql for a @Table record or --store mongo for a @Document"
        ),
        // Hexagonal domain records stay free of @Table, as `marlin g res` writes them.
        None if project.architecture == Arch::Hexagonal => Ok(None),
        None if sql => Ok(Some(Store::Sql)),
        None if mongo => Ok(Some(Store::Mongo)),
        None => Ok(None),
    }
}

/// Whether the app scopes rows to tenants, so a `tenantId` field gets `@TenantId`.
pub(super) fn uses_tenants(project: &Project) -> bool {
    let main = project.java_main();
    crate::capabilities::java_files(project).iter().filter(|f| f.starts_with(&main)).any(|f| {
        std::fs::read_to_string(f).is_ok_and(|t| {
            t.contains("dev.blackmarlin.data.Tenants") || t.contains("dev.blackmarlin.mongo.MongoTenants") || t.contains("@TenantId")
        })
    })
}

pub(super) fn app_types(project: &Project) -> AppTypes {
    let main = project.java_main();
    let files: Vec<PathBuf> = crate::capabilities::java_files(project).into_iter().filter(|f| f.starts_with(&main)).collect();
    AppTypes::scan(&files)
}

/// The folder an entity's enums go to: where the architecture puts enums, next to the record
/// with `--flat`, or inside it with `--nested`.
pub(super) fn enum_dir(project: &Project, args: &GenerateArgs, dir: &Path) -> PathBuf {
    if args.flat || args.nested {
        dir.to_path_buf()
    } else {
        project.architecture.place(&module_dir(project, dir), Role::Enum)
    }
}

/// The files for an enum a field declares, or its lines inside the record with `--nested`.
pub(super) fn enum_files(
    plan: &mut Plan, list: &[Field], owner: &str, stored: bool, nested: bool, enum_dir: &Path, enum_pkg: &str,
) -> Vec<String> {
    let mut body = Vec::new();
    for f in list {
        let Some(e) = &f.new_enum else { continue };
        if nested {
            body.push(String::new());
            body.push(fields::render_enum(e, owner, &f.name, stored, "    ").trim_end().to_string());
        } else {
            plan.files.push((
                enum_dir.join(format!("{}.java", e.name)),
                format!("package {enum_pkg};\n\n{}", fields::render_enum(e, owner, &f.name, stored, "")),
            ));
        }
    }
    body
}

/// Writes the record for `marlin g entity|dto|event|config|enum` with fields. `topic` is the
/// event's, already checked.
#[allow(clippy::too_many_arguments)]
pub(super) fn plan_record(
    project: &Project, kind: Kind, args: &GenerateArgs, mut plan: Plan, dir: &Path, pkg: &str, simple: &str, topic: Option<&str>,
) -> Result<Plan> {
    if kind == Kind::Enum {
        let list: Vec<&str> = args.fields.iter().map(String::as_str).collect();
        let constants = fields::constants_of(&list)?;
        let body = constants.iter().map(|c| format!("    {c}")).collect::<Vec<_>>().join(",\n");
        plan.files.push((dir.join(format!("{simple}.java")), format!("package {pkg};\n\npublic enum {simple} {{\n{body}\n}}\n")));
        if args.path.is_none() {
            plan.notes.push(format!("placed in {pkg}; use -p to put it next to its feature"));
        }
        return Ok(plan);
    }
    let class = format!("{simple}{}", kind.suffix());
    let store = if kind == Kind::Entity { entity_store(project, args)? } else { None };
    let target = match (kind, store) {
        (Kind::Entity, Some(Store::Sql)) => Target::Sql,
        (Kind::Entity, Some(Store::Mongo)) => Target::Mongo,
        (Kind::Entity, None) => Target::Plain,
        (Kind::Dto, _) => Target::Request,
        (Kind::Event, _) => Target::Event,
        _ => Target::Config,
    };
    if store.is_none() && (args.repo || args.migration) {
        let flag = if args.repo { "--repo" } else { "--migration" };
        bail!("{flag} needs a database, and this app has none{}. Run `marlin add postgres` or `marlin add mongo` first",
            if project.architecture == Arch::Hexagonal { " outside the hexagonal domain (add --store sql)" } else { "" });
    }
    if store == Some(Store::Mongo) && args.migration {
        bail!("--migration writes a SQL table; MongoDB collections need none. `marlin g mongo-migration` changes documents that exist");
    }
    let app = app_types(project);
    let edir = enum_dir(project, args, dir);
    let enum_pkg = project.package_of(&edir);
    let owner = fields::owner(&class);
    let mut specs = Vec::new();
    let mut table = names::snake(&names::plural(&names::singular(&args.name)));
    let mut columns = Vec::new();
    let mut table_tenants = false;
    if let Some(from) = &args.from_table {
        if store != Some(Store::Sql) {
            bail!("--from-table reads db/schema.json, which is for a SQL database: run `marlin add postgres` first");
        }
        let read = super::fieldedit::from_table(project, from)?;
        table = read.table;
        specs = read.specs;
        columns = read.columns;
        table_tenants = read.tenants;
        plan.notes.extend(read.notes);
    }
    for f in &args.fields {
        specs.push(fields::parse_pair(f)?);
    }
    let resolver = fields::Resolve { owner: &owner, target, app: &app, allow_missing: args.allow_missing, nested: args.nested, enum_package: &enum_pkg };
    let mut list = fields::resolve(&specs, &resolver)?;
    fields::require_money(&list, &std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default())?;
    for (f, (column, id)) in list.iter_mut().zip(columns) {
        f.column = column;
        f.id |= id;
        if f.id && matches!(f.base, fields::Base::Int | fields::Base::Long) {
            f.java = f.boxed.clone();
        }
    }
    // A table with a tenant_id column is split by tenant even before the app provides Tenants:
    // the build then names the provider to add.
    let tenants = store.is_some() && (table_tenants || uses_tenants(project));
    let mut imports = BTreeSet::new();
    let mut annotations = Vec::new();
    let mut doc = None;

    let role = match kind {
        Kind::Entity => {
            if !list.iter().any(|f| f.id) {
                list.insert(0, fields::resolve(&[fields::parse_pair("id:uuid")?], &resolver)?.remove(0));
            }
            let id = list.iter().find(|f| f.id).map(|f| f.base.clone());
            match store {
                Some(Store::Sql) => {
                    annotations.push(format!("@Table(\"{table}\")"));
                    imports.insert("dev.blackmarlin.data.Table".to_string());
                    doc = Some(format!(
                        "A row of {table}. Components map to snake_case columns, and {}.",
                        match id {
                            Some(fields::Base::Uuid) => "an id left null gets a UUIDv7",
                            Some(fields::Base::Int | fields::Base::Long) => "a null id is left to the identity column",
                            _ => "the id is set by whoever inserts the row",
                        }
                    ));
                }
                Some(Store::Mongo) => {
                    annotations.push(format!("@Document(\"{table}\")"));
                    imports.insert("dev.blackmarlin.mongo.Document".to_string());
                    doc = Some(format!(
                        "A document in the {table} collection. {}",
                        if id == Some(fields::Base::Uuid) { "An id left null gets a UUID." } else { "Its id is the document's _id." }
                    ));
                }
                None => {
                    if list.iter().any(|f| f.unique || f.index) {
                        plan.notes.push("this app has no database, so :unique and :index were left out".into());
                    }
                }
            }
            if list.iter().any(|f| f.required) {
                plan.notes.push("! marks fields required in requests; the entity's columns are not null unless the field has ?".into());
            }
            match store {
                Some(s) => fields::Role::Stored { sql: s == Store::Sql, plain: args.plain, tenants },
                None => fields::Role::Plain,
            }
        }
        Kind::Dto => {
            if list.iter().any(|f| f.required || f.size.is_some() || f.base == fields::Base::Email) {
                doc = Some("Checked before the controller runs; a bad request gets a 400 listing every invalid field.".into());
            }
            ignored(&mut plan, &list, "a request");
            fields::Role::Create
        }
        Kind::Event => {
            let topic = topic.unwrap_or_default();
            annotations.push(format!("@Event(\"{topic}\")"));
            imports.insert("dev.blackmarlin.kafka.Event".to_string());
            if list.is_empty() {
                list.push(fields::resolve(&[fields::parse_pair("id:uuid")?], &resolver)?.remove(0));
            }
            doc = Some(format!(
                "Published to Kafka topic {topic} with {{@code events.publish(new {class}(...))}}; a @Consumer method takes it \
                 as a parameter. Events with the same @Key are consumed in the order they were published."
            ));
            ignored(&mut plan, &list, "an event");
            fields::Role::Event
        }
        _ => {
            let prefix = config_prefix(&args.name);
            annotations.push(format!("@Config(\"{prefix}\")"));
            imports.insert("dev.blackmarlin.annotations.Config".to_string());
            let example = list.first().map(|f| format!("{prefix}.{}", names::kebab(&f.name))).unwrap_or_else(|| format!("{prefix}.timeout"));
            doc = Some(format!(
                "Read from the config keys under {prefix}: a component's key is the prefix and its name in kebab case, such as \
                 {example}, which {} also sets. Startup fails with every missing or invalid key.",
                example.replace(['.', '-'], "_").to_uppercase()
            ));
            ignored(&mut plan, &list, "a config record");
            plan.notes.push(format!(
                "any provider can take {class} in its constructor; set its keys under `{prefix}:` in application.yml, or with environment variables"
            ));
            fields::Role::Config
        }
    };
    let key = (kind == Kind::Event).then(|| event_key(&list));
    let mut components = Vec::new();
    for f in &list {
        let c = fields::component(f, role);
        imports.extend(c.imports);
        if key.as_deref() == Some(f.name.as_str()) {
            imports.insert("dev.blackmarlin.kafka.Key".to_string());
            components.push(format!("@Key {}", c.text));
        } else {
            components.push(c.text);
        }
    }
    let mut implements = None;
    if args.builder {
        annotations.push("@Builder".into());
        imports.insert("dev.blackmarlin.annotations.Builder".to_string());
        plan.notes.push(format!("the next build writes {class}Builder: {class}Builder.builder()...build()"));
    }
    if args.with {
        annotations.push("@With".into());
        imports.insert("dev.blackmarlin.annotations.With".to_string());
        implements = Some(format!("{class}With"));
        plan.notes.push(format!("the next build writes {class}With, with a with...() method for each component"));
    }
    let body = enum_files(&mut plan, &list, &owner, kind == Kind::Entity && store.is_some(), args.nested, &edir, &enum_pkg);
    let source = fields::render_record(&fields::RecordFile {
        package: pkg, imports, doc, annotations, name: &class, components, implements, body,
    });
    plan.files.push((dir.join(format!("{class}.java")), source));

    if store == Some(Store::Sql) {
        let migrations = project.resources().join("db/migration");
        if args.migration {
            let refs: Vec<&Field> = list.iter().collect();
            plan.files.push((
                migrations.join(format!("V{}__create_{table}.sql", next_migration_version(&migrations))),
                fields::create_table(&table, &format!("The {table} table, for {class}. Flyway applies it when the app starts."), &refs, args.plain, tenants),
            ));
        } else if args.from_table.is_some() {
            // The table exists already.
        } else if project.root.join("db/schema.json").is_file() {
            plan.notes.push(format!("`marlin g migration create_{table}` drafts its table from the record"));
        } else {
            plan.notes.push(format!(
                "write its table in a migration: `marlin g migration create_{table}`, or pass --migration to have marlin write it from the fields"
            ));
        }
    }
    if store == Some(Store::Sql) {
        relation_notes(&mut plan, &class, &list);
    }
    if let (true, Some(store)) = (args.repo, store) {
        repository(project, args, &mut plan, dir, pkg, &class, &table, &list, store)?;
    }
    if kind != Kind::Event && args.path.is_none() {
        plan.notes.push(format!("placed in {pkg}; use -p to put it next to its feature"));
    }
    Ok(plan)
}

/// For each `ref(...)` field, the result shape that reads the related row with it (ADR 0014).
pub(super) fn relation_notes(plan: &mut Plan, class: &str, list: &[Field]) {
    for f in list {
        let Some(r) = &f.reference else { continue };
        let related = names::words(&f.name[..f.name.len() - 2]).join(" ");
        let component = fields::camel(&f.name[..f.name.len() - 2]);
        plan.notes.push(format!(
            "{} references {}. To read a {class} with its {related}, declare a result shape and return it from the repository: \
             `record {class}With{}({class} {}, @Via(\"{}\") {} {component}) {{}}`",
            fields::column_name(f), r.table, names::pascal(&component), fields::camel(class), fields::column_name(f), r.entity
        ));
    }
}

/// Notes modifiers a record of this kind doesn't use.
fn ignored(plan: &mut Plan, list: &[Field], what: &str) {
    if list.iter().any(|f| f.unique || f.index) {
        plan.notes.push(format!(":unique and :index are for entities, so {what} leaves them out"));
    }
}

/// The component an event is keyed by: `id`, else the first one named like `orderId`, else the first.
fn event_key(list: &[Field]) -> String {
    list.iter()
        .find(|f| f.name == "id")
        .or_else(|| list.iter().find(|f| f.name.ends_with("Id")))
        .or(list.first())
        .map(|f| f.name.clone())
        .unwrap_or_default()
}

/// `payments` stays `payments`; `ShopCheckout` and `shop-checkout-config` give `shop-checkout`.
pub(super) fn config_prefix(name: &str) -> String {
    if !name.is_empty() && name.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '.' || c == '-') && !name.ends_with("-config") {
        return name.to_string();
    }
    let words = names::words(name);
    let kept: Vec<String> = match words.split_last() {
        Some((last, rest)) if last == "config" && !rest.is_empty() => rest.to_vec(),
        _ => words,
    };
    kept.join("-")
}

/// The repository `--repo` writes next to the entity, registered in the nearest module with the
/// module that provides its database.
#[allow(clippy::too_many_arguments)]
fn repository(
    project: &Project, args: &GenerateArgs, plan: &mut Plan, dir: &Path, entity_pkg: &str, entity: &str, table: &str, list: &[Field], store: Store,
) -> Result<()> {
    let plural = names::pascal(&names::plural(&names::singular(&args.name)));
    let class = format!("{plural}Repository");
    let repo_dir = if args.flat { dir.to_path_buf() } else { project.architecture.place(&module_dir(project, dir), Role::RepositoryAdapter) };
    let repo_pkg = project.package_of(&repo_dir);
    let id = list.iter().find(|f| f.id).map(|f| (f.boxed.clone(), f.imports.clone())).unwrap_or_default();
    let mut imports: BTreeSet<String> = id.1;
    if entity_pkg != repo_pkg {
        imports.insert(format!("{entity_pkg}.{entity}"));
    }
    let source = match store {
        Store::Sql => {
            imports.extend(["dev.blackmarlin.data.CrudRepository".to_string(), "dev.blackmarlin.data.Repository".to_string()]);
            format!(
                "package {repo_pkg};\n\n{}\n{}@Repository\npublic interface {class} extends CrudRepository<{entity}, {}> {{\n}}\n",
                fields::java_imports(&imports, &repo_pkg),
                fields::javadoc(&format!(
                    "{plural} in the {table} table. Black Marlin generates the implementation at build time: findById, findAll \
                     (sorted or paged), insert, update, deleteById and more. Add queries by name, or with @Query."
                ), ""),
                id.0
            )
        }
        Store::Mongo => {
            imports.extend(["dev.blackmarlin.mongo.CrudRepository".to_string(), "dev.blackmarlin.mongo.Repository".to_string()]);
            format!(
                "package {repo_pkg};\n\n{}\n{}@Repository\npublic interface {class} extends CrudRepository<{entity}, {}> {{\n}}\n",
                fields::java_imports(&imports, &repo_pkg),
                fields::javadoc(&format!(
                    "{plural} in the {table} collection. Black Marlin generates the implementation at build time: findById, \
                     findAll, insert, update, deleteById and finders by name, such as findByStatus."
                ), ""),
                id.0
            )
        }
    };
    plan.files.push((repo_dir.join(format!("{class}.java")), source));
    let Some(module) = nearest_module(project, &repo_dir) else {
        plan.notes.push(format!("no module found above {}; add {class} to a module's providers by hand", project.relative(&repo_dir)));
        return Ok(());
    };
    plan.registrations.push(Registration {
        module_file: module.clone(),
        key: "providers",
        class_simple: class.clone(),
        class_fqn: format!("{repo_pkg}.{class}"),
    });
    let (db_class, db_import) = match store {
        Store::Sql => crate::capabilities::database_module(project, &mut plan.files),
        Store::Mongo => crate::capabilities::mongo_module(project, &mut plan.files),
    };
    let fqn = db_import.trim().trim_start_matches("import ").trim_end_matches(';').to_string();
    if module.file_stem().is_none_or(|stem| stem.to_string_lossy() != db_class) {
        plan.registrations.push(Registration { module_file: module, key: "imports", class_simple: db_class, class_fqn: fqn });
    }
    Ok(())
}

// ---------------------------------------------------------------- resources (ADR 0070, phase 2)

/// The field-dependent files of `marlin g res transaction amount:decimal! ...`, as templates the
/// resource planner fills like its own: by file name, plus the enums and the migration.
pub(super) struct ResourceFiles {
    pub files: std::collections::HashMap<String, String>,
    pub notes: Vec<String>,
    /// File name and template of each enum the fields declare.
    pub enums: Vec<(String, String)>,
    pub migration: String,
}

/// What a resource's service passes for a component the database or the service sets.
fn managed(f: &Field, data: bool, tenants: bool) -> bool {
    fields::convention(f, data && tenants).is_some()
}

#[allow(clippy::too_many_arguments)]
pub(super) fn resource(
    project: &Project, args: &GenerateArgs, singular: &str, plural: &str, table: &str, data: bool, hexagonal: bool, enum_pkg: &str,
) -> Result<ResourceFiles> {
    let app = app_types(project);
    let target = if data { Target::Sql } else { Target::Plain };
    let resolver = fields::Resolve { owner: singular, target, app: &app, allow_missing: args.allow_missing, nested: false, enum_package: enum_pkg };
    let specs = args.fields.iter().map(|f| fields::parse_pair(f)).collect::<Result<Vec<_>>>()?;
    if specs.iter().any(|s| fields::camel(&s.name) == "id") {
        bail!("a resource's id is a UUID the database sets: leave id out of the fields");
    }
    let mut list = fields::resolve(&specs, &resolver)?;
    fields::require_money(&list, &std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default())?;
    let tenants = data && uses_tenants(project);
    // The components the templates always have: the id first, and the version and timestamps
    // (only createdAt in memory, which sorts by it) unless the fields name them.
    list.insert(0, fields::resolve(&[fields::parse_pair("id:uuid")?], &resolver)?.remove(0));
    let extra: &[&str] = if data { &["version:long", "createdAt:instant", "updatedAt:instant"] } else { &["createdAt:instant"] };
    for pair in extra {
        let spec = fields::parse_pair(pair)?;
        if !list.iter().any(|f| f.name == spec.name) {
            list.push(fields::resolve(&[spec], &resolver)?.remove(0));
        }
    }
    // A column is not null unless its field is optional, so the create request requires it too.
    for f in list.iter_mut().filter(|f| !f.optional && f.default.is_none()) {
        f.required = true;
    }
    let requested: Vec<&Field> = list.iter().filter(|f| f.name != "id" && !managed(f, data, tenants)).collect();
    if requested.is_empty() {
        bail!("the fields are all ones the database sets; add at least one the requests carry, such as name:string!");
    }

    let mut files = std::collections::HashMap::new();
    let stored = fields::Role::Stored { sql: true, plain: false, tenants };
    // The entity.
    let mut imports = BTreeSet::new();
    let mut components = Vec::new();
    for f in &list {
        let c = fields::component(f, if data { stored } else { fields::Role::Plain });
        imports.extend(c.imports);
        components.push(c.text);
    }
    let mut annotations = Vec::new();
    let doc = if data {
        imports.insert("dev.blackmarlin.data.Table".to_string());
        annotations.push("@Table(\"{{table}}\")".to_string());
        Some(format!("A row of {table}. Components map to snake_case columns; the database sets the id (a UUIDv7 when null), the timestamps and the version."))
    } else {
        None
    };
    imports.retain(|i| !i.starts_with(&format!("{enum_pkg}.")));
    files.insert(format!("{singular}.java"), fields::render_record(&fields::RecordFile {
        package: "{{pkg}}", imports, doc, annotations, name: "{{Singular}}", components, implements: None, body: vec![],
    }));
    // The requests: required fields in create; every field optional in update.
    for (role, prefix) in [(fields::Role::Create, "Create"), (fields::Role::Update, "Update")] {
        let mut imports = BTreeSet::new();
        let mut components = Vec::new();
        for f in &requested {
            let c = fields::component(f, role);
            imports.extend(c.imports);
            components.push(c.text);
        }
        imports.retain(|i| !i.starts_with(&format!("{enum_pkg}.")));
        files.insert(format!("{prefix}{singular}Request.java"), fields::render_record(&fields::RecordFile {
            package: "{{pkg}}", imports,
            doc: Some(if prefix == "Create" {
                "Checked before the controller runs; a bad request gets a 400 listing every invalid field.".into()
            } else {
                "The fields to change; the ones left out keep their values. Checked like the create request.".into()
            }),
            annotations: vec![], name: &format!("{prefix}{{{{Singular}}}}Request"), components, implements: None, body: vec![],
        }));
    }
    files.insert(format!("{plural}Service.java"), service(&list, &requested, data, hexagonal, tenants, enum_pkg));
    if hexagonal {
        files.insert(format!("{plural}Controller.java"), hex_controller(&requested));
    }
    let mut notes = Vec::new();
    let unsampled: Vec<&str> = requested.iter().filter(|f| f.required && fields::sample(f, false).is_none()).map(|f| f.name.as_str()).collect();
    if !unsampled.is_empty() {
        notes.push(format!(
            "the controller test only checks a request without fields: it can't make up {} for a new {singular}. Add a test that creates one",
            unsampled.join(" and ")
        ));
    }
    files.insert(format!("{plural}ControllerTest.java"), controller_test(&requested, unsampled.is_empty()));
    if data {
        let mut plan = Plan::default();
        relation_notes(&mut plan, singular, &list);
        notes.extend(plan.notes);
    }
    let refs: Vec<&Field> = list.iter().collect();
    let comment = if data {
        "Table for the {{plural}} resource. Flyway applies it when the app starts."
    } else {
        "Table for the {{plural}} resource. Flyway applies it when the app starts (marlin add postgres)."
    };
    let migration = fields::create_table(table, comment, &refs, !data, tenants);
    let mut enums = Vec::new();
    for f in &list {
        if let Some(e) = &f.new_enum {
            enums.push((format!("{}.java", e.name), format!("package {{{{pkg}}}};\n\n{}", fields::render_enum(e, singular, &f.name, data, ""))));
        }
    }
    Ok(ResourceFiles { files, notes, enums, migration })
}

/// `new Transaction(a, b, c)`, on one line when it fits, else one argument a line.
fn construct(lead: &str, args: &[String], close: &str) -> String {
    let one = format!("{lead}new {{{{Singular}}}}({}){close}", args.join(", "));
    if one.len() + 8 <= 100 {
        return format!("        {one}");
    }
    format!("        {lead}new {{{{Singular}}}}(\n{}){close}", args.iter().map(|a| format!("            {a}")).collect::<Vec<_>>().join(",\n"))
}

fn service(list: &[Field], requested: &[&Field], data: bool, hexagonal: bool, tenants: bool, enum_pkg: &str) -> String {
    let source = |f: &Field| if hexagonal { f.name.clone() } else { format!("request.{}()", f.name) };
    let mut uses_instant = false;
    let create: Vec<String> = list.iter().map(|f| {
        if f.id {
            return if data { "null".into() } else { "UUID.randomUUID()".into() };
        }
        if !managed(f, data, tenants) {
            return source(f);
        }
        match (fields::convention(f, tenants), data) {
            (Some("Version"), _) => if f.primitive { "0".into() } else { "0L".into() },
            (Some("CreatedAt" | "UpdatedAt"), false) => {
                uses_instant = true;
                "Instant.now()".into()
            }
            _ => "null".into(),
        }
    }).collect();
    let update: Vec<String> = list.iter().map(|f| {
        if f.id {
            return "existing.id()".into();
        }
        if !managed(f, data, tenants) {
            return format!("or({}, existing.{}())", source(f), f.name);
        }
        match (fields::convention(f, tenants), data) {
            (Some("UpdatedAt"), false) => "Instant.now()".into(),
            (Some("Version"), false) => "existing.version() + 1".into(),
            _ => format!("existing.{}()", f.name),
        }
    }).collect();
    let mut imports: BTreeSet<String> = ["dev.blackmarlin.annotations.Injectable", "java.util.List", "java.util.UUID"].map(String::from).into();
    if data {
        imports.insert("dev.blackmarlin.data.Sort".into());
    }
    if uses_instant {
        imports.insert("java.time.Instant".into());
    }
    let (create_params, update_params) = if hexagonal {
        for f in requested {
            imports.extend(f.imports.iter().filter(|i| !i.starts_with(&format!("{enum_pkg}."))).cloned());
        }
        let create = requested.iter().map(|f| format!("{} {}", if f.required { &f.boxed } else { &f.java }, f.name)).collect::<Vec<_>>();
        let update = requested.iter().map(|f| format!("{} {}", f.boxed, f.name)).collect::<Vec<_>>();
        (create.join(", "), format!("UUID id, {}", update.join(", ")))
    } else {
        ("Create{{Singular}}Request request".to_string(), "UUID id, Update{{Singular}}Request request".to_string())
    };
    let (save_new, save) = match (data, hexagonal) {
        (true, _) => ("repository.insert(", "repository.update("),
        (false, _) => ("repository.save(", "repository.save("),
    };
    let find_all = if data { "repository.findAll(Sort.by(\"createdAt\"))" } else { "repository.findAll()" };
    let delete = if data { "repository.deleteById(id)" } else { "repository.delete(id)" };
    let doc = if hexagonal { "/** The {{plural}} use cases. Depends on the domain port, never on an adapter. */\n" } else { "" };
    let method = |name: &str, params: &str| {
        let line = format!("    public {{{{Singular}}}} {name}({params}) {{");
        if line.len() <= 100 { line } else {
            let parts: Vec<&str> = params.split(", ").collect();
            format!("    public {{{{Singular}}}} {name}(\n{}) {{", parts.iter().map(|p| format!("            {p}")).collect::<Vec<_>>().join(",\n"))
        }
    };
    format!(
        "package {{{{pkg}}}};\n\n{imports}\n{doc}@Injectable\npublic class {{{{Plural}}}}Service {{\n\n\
         \x20   private final {{{{Plural}}}}Repository repository;\n\n\
         \x20   public {{{{Plural}}}}Service({{{{Plural}}}}Repository repository) {{\n        this.repository = repository;\n    }}\n\n\
         \x20   public List<{{{{Singular}}}}> findAll() {{\n        return {find_all};\n    }}\n\n\
         \x20   public {{{{Singular}}}} findById(UUID id) {{\n\
         \x20       return repository.findById(id).orElseThrow(() -> new {{{{Singular}}}}NotFoundException(id));\n    }}\n\n\
         {}\n{}\n    }}\n\n\
         {}\n        {{{{Singular}}}} existing = findById(id);\n{}\n    }}\n\n\
         \x20   public void delete(UUID id) {{\n        if (!{delete}) {{\n            throw new {{{{Singular}}}}NotFoundException(id);\n        }}\n    }}\n\n\
         \x20   /** The request's value, or the current one when the request leaves it out. */\n\
         \x20   private static <T> T or(T value, T current) {{\n        return value != null ? value : current;\n    }}\n}}\n",
        method("create", &create_params),
        construct(&format!("return {save_new}"), &create, ");"),
        method("update", &update_params),
        construct(&format!("return {save}"), &update, ");"),
        imports = fields::java_imports(&imports, ""),
    )
}

fn hex_controller(requested: &[&Field]) -> String {
    let call = |method: &str, lead: &str| {
        let mut args: Vec<String> = lead.split(", ").filter(|a| !a.is_empty()).map(String::from).collect();
        args.extend(requested.iter().map(|f| format!("request.{}()", f.name)));
        let one = format!("service.{method}({})", args.join(", "));
        if one.len() + "        return ;".len() <= 100 {
            one
        } else {
            format!("service.{method}(\n{})", args.iter().map(|a| format!("            {a}")).collect::<Vec<_>>().join(",\n"))
        }
    };
    crate::templates::RES_HEX_CONTROLLER
        .replace("service.create(request.name())", &call("create", ""))
        .replace("service.update(id, request.name())", &call("update", "id"))
}

/// The resource's controller test, with values made up from the fields' types.
fn controller_test(requested: &[&Field], round_trip: bool) -> String {
    let entries = |second: bool, only: Option<&str>| -> Vec<String> {
        requested.iter()
            .filter(|f| only.is_none_or(|n| n == f.name))
            .filter_map(|f| fields::sample(f, second).map(|v| format!("\"{}\", {v}", f.name)))
            .collect()
    };
    let map = |entries: Vec<String>, indent: &str| -> String {
        match entries.len() {
            0 => "Map.of()".to_string(),
            1..=10 if entries.join(", ").len() <= 60 => format!("Map.of({})", entries.join(", ")),
            1..=10 => format!("Map.of(\n{})", entries.iter().map(|e| format!("{indent}    {e}")).collect::<Vec<_>>().join(",\n")),
            _ => format!("Map.ofEntries(\n{})", entries.iter().map(|e| format!("{indent}    Map.entry({e})")).collect::<Vec<_>>().join(",\n")),
        }
    };
    let created = entries(false, None);
    let uses_list = created.iter().any(|e| e.contains("List.of("));
    // A text field reads back as it was sent; the first one is checked.
    let text = requested.iter().find(|f| matches!(f.base, fields::Base::Str | fields::Base::Text | fields::Base::Email) && fields::sample(f, false).is_some());
    let read = match text {
        Some(f) => format!(
            "        assertEquals({}, client.get(\"/{{{{path}}}}/\" + row.id()).json({{{{Singular}}}}.class).{}());\n",
            fields::sample(f, false).unwrap_or_default(), f.name
        ),
        None => "        assertEquals(200, client.get(\"/{{path}}/\" + row.id()).status());\n".to_string(),
    };
    let changed = requested.iter().find(|f| fields::sample(f, true).is_some()).map(|f| f.name.clone());
    let update = map(changed.as_deref().map(|n| entries(true, Some(n))).unwrap_or_default(), "        ");
    let required = requested.iter().find(|f| f.required);
    let mut imports = vec!["import static org.junit.jupiter.api.Assertions.assertEquals;".to_string()];
    if required.is_some() {
        imports.push("import static org.junit.jupiter.api.Assertions.assertTrue;".into());
    }
    let mut plain = vec![
        "import {{basePkg}}.AppModule;".to_string(),
        "import dev.blackmarlin.testing.MarlinTest;".into(),
        "import dev.blackmarlin.testing.TestClient;".into(),
        "import java.util.Map;".into(),
        "import org.junit.jupiter.api.Test;".into(),
    ];
    if uses_list {
        plain.insert(3, "import java.util.List;".into());
    }
    let rejects = required.map(|f| format!(
        "\n    @Test\n    void rejectsAMissing{}(TestClient client) {{\n        var response = client.post(\"/{{{{path}}}}\", Map.of());\n\
         \x20       assertEquals(400, response.status());\n\
         \x20       assertTrue(response.body().contains(\"\\\"field\\\":\\\"{}\\\"\"), response.body());\n    }}\n",
        names::pascal(&f.name), f.name
    )).unwrap_or_default();
    let round = if round_trip {
        format!(
            "\n    @Test\n    void createsReadsUpdatesAndDeletes(TestClient client) {{\n\
             \x20       var created = client.post(\"/{{{{path}}}}\", {});\n\
             \x20       assertEquals(201, created.status(), created.body());\n\
             \x20       {{{{Singular}}}} row = created.json({{{{Singular}}}}.class);\n\n{read}\
             \x20       assertEquals(200, client.put(\"/{{{{path}}}}/\" + row.id(), {update}).status());\n\
             \x20       assertEquals(204, client.delete(\"/{{{{path}}}}/\" + row.id()).status());\n\
             \x20       assertEquals(404, client.get(\"/{{{{path}}}}/\" + row.id()).status());\n    }}\n",
            map(created, "        ")
        )
    } else {
        String::new()
    };
    if !round_trip {
        plain.retain(|i| !i.contains("java.util.List"));
    }
    format!(
        "package {{{{pkg}}}};\n\n{}\n\n{}\n\n\
         /** One app serves every test in this class; each test makes its own {{{{plural}}}}. */\n{{{{testUser}}}}\n\
         @MarlinTest(AppModule.class)\nclass {{{{Plural}}}}ControllerTest {{\n{round}{rejects}}}\n",
        imports.join("\n"), plain.join("\n"),
    )
}

#[cfg(test)]
mod tests {
    use super::super::{plan, GenerateArgs, Kind, Plan};
    use crate::project::Project;

    fn app(tag: &str, build: &str) -> Project {
        let root = std::env::temp_dir().join(format!("marlin-records-test{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let base = root.join("src/main/java/com/acme/shop");
        std::fs::create_dir_all(&base).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\narchitecture: layer\n").unwrap();
        std::fs::write(base.join("AppModule.java"), "package com.acme.shop;\n\n@Module\npublic final class AppModule {}\n").unwrap();
        std::fs::write(root.join("build.gradle.kts"), format!("dependencies {{\n{build}}}\n")).unwrap();
        Project::load(&root).unwrap()
    }

    const SQL: &str = "    implementation(\"dev.blackmarlin:marlin-data\")\n";
    const MONGO: &str = "    implementation(\"dev.blackmarlin:marlin-mongo\")\n";

    fn args(name: &str, fields: &[&str]) -> GenerateArgs {
        GenerateArgs { name: name.into(), fields: fields.iter().map(|f| f.to_string()).collect(), dry_run: true, force: true, ..Default::default() }
    }

    fn file<'a>(plan: &'a Plan, p: &Project, rel: &str) -> &'a str {
        plan.files.iter().find(|(f, _)| p.relative(f) == rel).map(|(_, c)| c.as_str())
            .unwrap_or_else(|| panic!("{rel} not planned; got {:?}", plan.files.iter().map(|(f, _)| p.relative(f)).collect::<Vec<_>>()))
    }

    const MAIN: &str = "src/main/java/com/acme/shop";

    #[test]
    fn a_sql_entity_gets_its_table_conventions_enums_migration_and_repository() {
        let p = app("-sql", SQL);
        let mut a = args("transaction", &["amount:decimal", "type:enum(deposit,withdrawal)", "note:text?", "reference:string(40):unique",
            "createdAt:instant", "version:long", "deletedAt:instant?"]);
        a.migration = true;
        a.repo = true;
        a.builder = true;
        a.with = true;
        let planned = plan(&p, Kind::Entity, &a).unwrap();
        let entity = file(&planned, &p, &format!("{MAIN}/entity/Transaction.java"));
        assert!(entity.contains("@Table(\"transactions\")\n@Builder\n@With\npublic record Transaction(\n    @Id UUID id,\n    BigDecimal amount,\n    TransactionType type,\n"), "{entity}");
        assert!(entity.contains("    @Unique String reference,\n    @CreatedAt Instant createdAt,\n    @Version long version,\n    @DeletedAt Instant deletedAt) implements TransactionWith {\n}"), "{entity}");
        assert!(entity.contains("import com.acme.shop.enums.TransactionType;\nimport dev.blackmarlin.annotations.Builder;"), "{entity}");
        let kind = file(&planned, &p, &format!("{MAIN}/enums/TransactionType.java"));
        assert!(kind.contains("public enum TransactionType {\n    DEPOSIT,\n    WITHDRAWAL\n}"), "{kind}");
        let migration = file(&planned, &p, "src/main/resources/db/migration/V1__create_transactions.sql");
        assert!(migration.contains("    reference   varchar(40) not null unique,\n    created_at  timestamp with time zone not null default now(),"), "{migration}");
        assert!(migration.contains("    version     bigint not null default 0,\n    deleted_at  timestamp with time zone\n);"), "{migration}");
        let repo = file(&planned, &p, &format!("{MAIN}/repository/TransactionsRepository.java"));
        assert!(repo.contains("public interface TransactionsRepository extends CrudRepository<Transaction, UUID> {"), "{repo}");
        assert!(planned.registrations.iter().any(|r| r.key == "providers" && r.class_simple == "TransactionsRepository"));
        assert!(planned.registrations.iter().any(|r| r.key == "imports" && r.class_simple == "DatabaseModule"));

        // --plain skips the conventions; --nested keeps the enum inside the record.
        let mut a = args("transaction", &["type:enum(A,B)", "createdAt:instant"]);
        a.plain = true;
        a.nested = true;
        let planned = plan(&p, Kind::Entity, &a).unwrap();
        let entity = file(&planned, &p, &format!("{MAIN}/entity/Transaction.java"));
        assert!(entity.contains("public record Transaction(@Id UUID id, Type type, Instant createdAt) {\n\n    /** The type of a Transaction, stored by the constant's name. */\n    public enum Type {\n        A,\n        B\n    }\n}"), "{entity}");
        assert_eq!(planned.files.len(), 1);
    }

    #[test]
    fn the_store_decides_the_shape() {
        let mongo = app("-mongo", MONGO);
        let mut a = args("order", &["email:email:unique", "total:decimal"]);
        a.repo = true;
        let planned = plan(&mongo, Kind::Entity, &a).unwrap();
        let entity = file(&planned, &mongo, &format!("{MAIN}/entity/Order.java"));
        assert!(entity.contains("@Document(\"orders\")\npublic record Order(@Id UUID id, @Unique String email, BigDecimal total) {"), "{entity}");
        assert!(entity.contains("import dev.blackmarlin.mongo.Unique;"), "{entity}");
        let repo = file(&planned, &mongo, &format!("{MAIN}/repository/OrdersRepository.java"));
        assert!(repo.contains("import dev.blackmarlin.mongo.CrudRepository;"), "{repo}");
        assert!(planned.registrations.iter().any(|r| r.class_simple == "MongoModule"));
        let e = plan(&mongo, Kind::Entity, &args("order", &["meta:json"])).err().unwrap().to_string();
        assert!(e.contains("marlin-mongo can't store") && e.contains("nested record"), "{e}");

        let none = app("-none", "");
        let planned = plan(&none, Kind::Entity, &args("order", &["total:decimal", "site:url"])).unwrap();
        let entity = file(&planned, &none, &format!("{MAIN}/entity/Order.java"));
        assert!(entity.contains("public record Order(UUID id, BigDecimal total, URI site) {"), "{entity}");
        let mut a = args("order", &["total:decimal"]);
        a.repo = true;
        assert!(plan(&none, Kind::Entity, &a).err().unwrap().to_string().contains("`marlin add postgres` or `marlin add mongo` first"));

        let both = app("-both", &format!("{SQL}{MONGO}"));
        let e = plan(&both, Kind::Entity, &args("order", &["total:decimal"])).err().unwrap().to_string();
        assert!(e.contains("--store sql") && e.contains("--store mongo"), "{e}");
        let mut a = args("order", &["total:decimal"]);
        a.store = Some("mongo".into());
        assert!(file(&plan(&both, Kind::Entity, &a).unwrap(), &both, &format!("{MAIN}/entity/Order.java")).contains("@Document"));
    }

    #[test]
    fn dtos_events_configs_and_enums_take_fields_too() {
        let p = app("-parts", "");
        let dto = plan(&p, Kind::Dto, &args("create-transaction", &["amount:decimal!", "note:string(500)?", "email:email:required"])).unwrap();
        let source = file(&dto, &p, &format!("{MAIN}/dto/CreateTransaction.java"));
        assert!(source.contains("    @NotNull BigDecimal amount,\n    @Size(max = 500) String note,\n    @NotBlank @Email String email) {"), "{source}");

        let event = plan(&p, Kind::Event, &args("transaction-posted", &["amount:decimal", "transactionId:uuid"])).unwrap();
        let source = file(&event, &p, &format!("{MAIN}/event/TransactionPosted.java"));
        assert!(source.contains("@Event(\"transaction.posted\")\npublic record TransactionPosted(BigDecimal amount, @Key UUID transactionId) {"), "{source}");

        let config = plan(&p, Kind::Config, &args("payments", &["gatewayUrl:url", "timeout:duration=10s", "retries:int=3", "region:string?"])).unwrap();
        let source = file(&config, &p, &format!("{MAIN}/PaymentsConfig.java"));
        assert!(source.contains("@Config(\"payments\")\npublic record PaymentsConfig(\n    URI gatewayUrl,\n    @Default(\"10s\") Duration timeout,\n    @Default(\"3\") int retries,\n    Optional<String> region) {"), "{source}");

        let kind = plan(&p, Kind::Enum, &args("currency", &["ngn", "usd"])).unwrap();
        assert!(file(&kind, &p, &format!("{MAIN}/enums/Currency.java")).contains("public enum Currency {\n    NGN,\n    USD\n}"));

        // Without fields, the generators write what they always have.
        let plain = plan(&p, Kind::Dto, &args("create-transaction", &[])).unwrap();
        assert!(file(&plain, &p, &format!("{MAIN}/dto/CreateTransaction.java")).contains("public record CreateTransaction() {"));
    }

    #[test]
    fn a_resource_follows_its_fields() {
        let p = app("-res", SQL);
        let planned = plan(&p, Kind::Resource, &args("transaction", &["amount:decimal", "type:enum(DEPOSIT,WITHDRAWAL)", "note:text?"])).unwrap();
        let base = format!("{MAIN}/transaction");
        let entity = file(&planned, &p, &format!("{base}/entity/Transaction.java"));
        assert!(entity.contains("    BigDecimal amount,\n    TransactionType type,\n    String note,\n    @Version long version,"), "{entity}");
        assert!(entity.contains("import com.acme.shop.transaction.enums.TransactionType;"), "{entity}");
        let create = file(&planned, &p, &format!("{base}/dto/CreateTransactionRequest.java"));
        assert!(create.contains("    @NotNull BigDecimal amount,\n    @NotNull TransactionType type,\n    String note) {"), "{create}");
        let update = file(&planned, &p, &format!("{base}/dto/UpdateTransactionRequest.java"));
        assert!(update.contains("public record UpdateTransactionRequest(BigDecimal amount, TransactionType type, String note) {"), "{update}");
        let service = file(&planned, &p, &format!("{base}/service/TransactionsService.java"));
        assert!(service.contains("return repository.insert(new Transaction(\n            null,\n            request.amount(),\n            request.type(),\n            request.note(),\n            0,\n            null,\n            null));"), "{service}");
        assert!(service.contains("            or(request.amount(), existing.amount()),\n"), "{service}");
        let migration = planned.files.iter().find(|(f, _)| f.ends_with("V1__create_transactions.sql")).unwrap().1.as_str();
        assert!(migration.contains("    type        varchar(32) not null,\n    note        text,\n"), "{migration}");
        let test = planned.files.iter().find(|(f, _)| f.ends_with("TransactionsControllerTest.java")).unwrap().1.as_str();
        assert!(test.contains("Map.of(\"amount\", 19.99, \"type\", \"DEPOSIT\", \"note\", \"First\")"), "{test}");
        assert!(test.contains("void rejectsAMissingAmount(TestClient client)"), "{test}");
        assert!(plan(&p, Kind::Resource, &args("transaction", &["id:long", "a:int"])).err().unwrap().to_string().contains("leave id out"));
    }

    #[test]
    fn fields_and_flags_on_the_wrong_kind_fail_with_the_fix() {
        let p = app("-flags", "");
        let e = |kind: &str, a: GenerateArgs| super::super::run(&p, &GenerateArgs { kind: kind.into(), ..a }).err().unwrap().to_string();
        assert!(e("service", args("payments", &["a:int"])).contains("takes one name"));
        let mut a = args("payments", &[]);
        a.repo = true;
        assert!(e("dto", a).contains("--repo is for `marlin g entity`"));
        let mut a = args("payments", &[]);
        a.builder = true;
        assert!(e("service", a).contains("--builder is for new entities"));
        assert!(e("module", args("Order(BigDecimal total)", &[])).contains("a record header is for entity"));
    }

    #[test]
    fn a_reference_is_the_related_entitys_key() {
        let p = app("-ref", SQL);
        let dir = p.root.join(format!("{MAIN}/customers"));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("Customer.java"),
            "package com.acme.shop.customers;\n\n@Table(\"customers\")\npublic record Customer(@Id Long id, String name) {}\n").unwrap();
        let mut a = args("order", &["customer:ref(Customer)", "total:decimal"]);
        a.migration = true;
        let planned = plan(&p, Kind::Entity, &a).unwrap();
        let entity = file(&planned, &p, &format!("{MAIN}/entity/Order.java"));
        assert!(entity.contains("public record Order(@Id UUID id, Long customerId, BigDecimal total) {"), "{entity}");
        let migration = file(&planned, &p, "src/main/resources/db/migration/V1__create_orders.sql");
        assert!(migration.contains("customer_id  bigint not null references customers (id),"), "{migration}");
        assert!(planned.notes.iter().any(|n| n.contains("record OrderWithCustomer(Order order, @Via(\"customer_id\") Customer customer) {}")), "{:?}", planned.notes);
        let e = plan(&p, Kind::Entity, &args("order", &["payer:ref(Payer)"])).err().unwrap().to_string();
        assert!(e.contains("`marlin g entity Payer ...`") && e.contains("--allow-missing"), "{e}");

        let mongo = app("-ref-mongo", MONGO);
        let dir = mongo.root.join(format!("{MAIN}/customers"));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("Customer.java"),
            "package com.acme.shop.customers;\n\n@Document(\"customers\")\npublic record Customer(@Id UUID id) {}\n").unwrap();
        let planned = plan(&mongo, Kind::Entity, &args("order", &["customer:ref(Customer)"])).unwrap();
        let entity = file(&planned, &mongo, &format!("{MAIN}/entity/Order.java"));
        assert!(entity.contains("public record Order(@Id UUID id, @Ref(Customer.class) Customer customer) {"), "{entity}");
        assert!(entity.contains("import com.acme.shop.customers.Customer;") && entity.contains("import dev.blackmarlin.mongo.Ref;"), "{entity}");
    }

    #[test]
    fn a_header_is_the_same_as_pairs() {
        let p = app("-header", "");
        let out = super::super::run(&p, &GenerateArgs { kind: "entity".into(), ..args("Order(BigDecimal total, Instant placedAt)", &["note:text?"]) }).unwrap();
        assert_eq!(out.json["name"], "Order");
        let planned = plan(&p, Kind::Entity, &args("Order", &["total:BigDecimal", "placedAt:Instant", "note:text?"])).unwrap();
        assert!(file(&planned, &p, &format!("{MAIN}/entity/Order.java")).contains("public record Order(UUID id, BigDecimal total, Instant placedAt, String note) {"));
    }
}
