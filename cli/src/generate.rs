//! `marlin generate` / `marlin g`: idiomatic Java files, registered in the right module.
//!
//! Where files go (see the vision doc, "Where generated files go"):
//! - `--path a.b` or `-p a/b`: exactly that package under the base package.
//! - `-p name`: the folder with that name nearest the base package; several at the same depth
//!   is an error that lists them (or a prompt in a terminal); none creates it.
//! - no `--path`: inside src/main/java, the current package; otherwise a folder named after the
//!   item. `--flat` skips the new folder. DTOs, entities, exceptions and validators go to the
//!   current or base package unless `-p` says otherwise.
//! - The item is registered in the nearest module up the folder tree, else AppModule.
//! - The project's architecture (marlin.yml) adds a folder inside the feature: in `layer`,
//!   `marlin g s payments` writes `payments/service/PaymentsService.java`. See `arch.rs`. A `-p`
//!   that already ends in that folder isn't nested again; `--flat` writes exactly where `-p` says.

use std::collections::VecDeque;
use std::io::{BufRead, IsTerminal, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::arch::{Arch, Role};
use crate::names;
use crate::output::Output;
use crate::project::Project;
use crate::templates::{self as t, fill};

mod admin;
mod fieldedit;
mod mapper;
mod records;
pub use fieldedit::remove as remove_fields;
use records::{check_flags as check_record_flags, plan_record, types, wants_record};

#[derive(clap::Args, Clone, Default)]
pub struct GenerateArgs {
    /// module (m, mo), controller (co, c), service (s), repository (repo), guard (gu), interceptor (itc),
    /// middleware (mi), entity (en), enum, dto, exception (ex), validator (va), SQL migration (mig),
    /// Mongo migration (mongo-migration), resource (res),
    /// client (cl), event (ev), consumer (cons), grpc, grpc-client, config (a @Config record),
    /// mapper (`marlin g mapper order --from Order --to OrderView`), admin (ad, an admin screen for
    /// @Table records: `marlin g admin Order Account`), or test:
    /// `marlin g test c|s|res <Class>`.
    /// builder or with: put @Builder or @With on a record that exists (`marlin g builder Order --with`).
    /// In a workspace: app or library (lib), a project in apps/ or libs/.
    pub kind: String,

    /// Name, e.g. `payments`, `user-service`, `create-payment`. For `test`: the kind (c, s, res) or the class.
    #[arg(default_value = "", required_unless_present_any = ["list_undeclared", "types", "from_table"])]
    pub name: String,

    /// For entity, dto, event, config and res: the fields, such as `amount:decimal! note:text?`
    /// (`marlin g entity --types` lists the types and modifiers). For enum: its constants. For
    /// `test`: the class to write tests for, after its kind (`marlin g test c OrdersController`). For
    /// admin: more records, each with a screen of its own.
    #[arg(value_name = "FIELDS")]
    pub fields: Vec<String>,

    /// For `test`, from the MCP tool: the class to write tests for.
    #[arg(skip)]
    pub target: Option<String>,

    /// Target package: `user.service` (exact) or `user` (nearest folder with that name).
    #[arg(short = 'p', long)]
    pub path: Option<String>,

    /// Don't create a folder for the item, and ignore the architecture's folders.
    #[arg(long)]
    pub flat: bool,

    /// Show what would be written, without writing.
    #[arg(long)]
    pub dry_run: bool,

    /// Run even if the git working tree has uncommitted changes.
    #[arg(long)]
    pub force: bool,

    /// For a SQL migration: write an empty one, without drafting SQL from the @Table records.
    #[arg(long)]
    pub empty: bool,

    /// For a SQL migration: list the indexes in db/schema.json that no @Index or @Unique declares, and write nothing.
    #[arg(long)]
    pub list_undeclared: bool,

    /// Give each class that does work (controller, service, repository, guard, interceptor,
    /// middleware, validator) an SLF4J logger, `log`.
    #[arg(long)]
    pub log: bool,

    /// For an event: its Kafka topic. Default: the name with dots, such as order.placed.
    #[arg(long)]
    pub topic: Option<String>,

    /// For a consumer: the @Event record it consumes, such as OrderPlaced.
    #[arg(long)]
    pub event: Option<String>,

    /// For a grpc-client: the service's .proto file, copied into src/main/proto.
    #[arg(long)]
    pub proto: Option<String>,

    /// For a mongo-migration: encrypt the plain values of an @Encrypt field, as `collection.field`.
    #[arg(long, value_name = "COLLECTION.FIELD")]
    pub encrypt: Option<String>,

    /// For a builder: add @With too, so the record gets withers and toBuilder(). For an entity, dto
    /// or event: add @With and `implements <Record>With`.
    #[arg(long)]
    pub with: bool,

    /// For an entity, dto or event: add @Builder.
    #[arg(long)]
    pub builder: bool,

    /// For an entity: where it's stored, sql or mongo, when the app has both.
    #[arg(long, value_name = "sql|mongo")]
    pub store: Option<String>,

    /// For an entity: no annotations from field names (@CreatedAt on createdAt, @Version on version).
    #[arg(long)]
    pub plain: bool,

    /// For an entity: also write its repository.
    #[arg(long)]
    pub repo: bool,

    /// For an entity on a SQL database: also write the migration that creates its table.
    #[arg(long)]
    pub migration: bool,

    /// Write the record's enums inside it instead of a file each.
    #[arg(long)]
    pub nested: bool,

    /// Allow field types the app doesn't have yet, for writing several records in one go.
    #[arg(long)]
    pub allow_missing: bool,

    /// Print the field types and modifiers, and write nothing.
    #[arg(long)]
    pub types: bool,

    /// For a mapper: the record it maps from, such as Order. Default: the name, as a class.
    #[arg(long, value_name = "RECORD")]
    pub from: Option<String>,

    /// For a mapper: the record it maps to, such as OrderView.
    #[arg(long, value_name = "RECORD")]
    pub to: Option<String>,

    /// For an entity: read its components from this table in db/schema.json, for a database that
    /// already exists (`marlin db sync` writes the snapshot).
    #[arg(long, value_name = "TABLE")]
    pub from_table: Option<String>,

    #[command(flatten)]
    pub workspace: crate::workspace::ProjectOptions,
}

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Kind {
    Module,
    Controller,
    Service,
    Repository,
    Guard,
    Interceptor,
    Middleware,
    Entity,
    Enum,
    Dto,
    Exception,
    Validator,
    Migration,
    MongoMigration,
    Resource,
    Client,
    Event,
    Consumer,
    Grpc,
    GrpcClient,
    Seed,
    Config,
    Mapper,
    Admin,
}

impl Kind {
    pub fn parse(s: &str) -> Result<Kind> {
        Ok(match s.to_lowercase().as_str() {
            "module" | "m" | "mo" => Kind::Module,
            "controller" | "co" | "c" => Kind::Controller,
            "service" | "s" => Kind::Service,
            "repository" | "repo" => Kind::Repository,
            "guard" | "gu" => Kind::Guard,
            "interceptor" | "itc" => Kind::Interceptor,
            "middleware" | "mi" => Kind::Middleware,
            "entity" | "en" => Kind::Entity,
            "enum" => Kind::Enum,
            "dto" => Kind::Dto,
            "exception" | "ex" => Kind::Exception,
            "validator" | "va" => Kind::Validator,
            "migration" | "mig" => Kind::Migration,
            "mongo-migration" => Kind::MongoMigration,
            "resource" | "res" => Kind::Resource,
            "client" | "cl" => Kind::Client,
            "event" | "ev" => Kind::Event,
            "consumer" | "cons" => Kind::Consumer,
            "grpc" => Kind::Grpc,
            "grpc-client" => Kind::GrpcClient,
            "seed" | "seeder" => Kind::Seed,
            "config" | "cfg" => Kind::Config,
            "mapper" | "map" => Kind::Mapper,
            "admin" | "ad" => Kind::Admin,
            other => bail!(
                "unknown kind '{other}'. Use module (m), controller (co, c), service (s), repository (repo), guard (gu), \
                 interceptor (itc), middleware (mi), entity (en), enum, dto, exception (ex), validator (va), \
                 migration (mig), mongo-migration, resource (res), client (cl), event (ev), consumer (cons), grpc, grpc-client, seed, config, mapper, admin (ad) or test."
            ),
        })
    }

    pub(crate) fn suffix(self) -> &'static str {
        match self {
            Kind::Module => "Module",
            Kind::Controller => "Controller",
            Kind::Service => "Service",
            Kind::Repository => "Repository",
            Kind::Guard => "Guard",
            Kind::Interceptor => "Interceptor",
            Kind::Middleware => "Middleware",
            Kind::Exception => "Exception",
            Kind::Validator => "Validator",
            Kind::Client => "Client",
            Kind::Consumer => "Consumer",
            Kind::Grpc => "GrpcService",
            Kind::GrpcClient => "GrpcClientModule",
            Kind::Seed => "Seeder",
            Kind::Config => "Config",
            Kind::Mapper => "Mapper",
            _ => "",
        }
    }

    /// Kinds that don't get their own folder by default.
    fn is_part(self) -> bool {
        matches!(self, Kind::Entity | Kind::Enum | Kind::Dto | Kind::Exception | Kind::Validator | Kind::Event | Kind::Config)
    }

    fn role(self) -> Role {
        match self {
            Kind::Module | Kind::Migration | Kind::MongoMigration | Kind::Resource | Kind::Config => Role::Module,
            Kind::Controller => Role::Controller,
            Kind::Service => Role::Service,
            // A single generated repository is a concrete class.
            Kind::Repository => Role::RepositoryAdapter,
            Kind::Guard => Role::Guard,
            Kind::Interceptor => Role::Interceptor,
            Kind::Middleware => Role::Middleware,
            Kind::Entity => Role::Entity,
            Kind::Enum => Role::Enum,
            Kind::Dto => Role::Dto,
            Kind::Exception => Role::Exception,
            Kind::Validator => Role::Validator,
            Kind::Client => Role::Client,
            Kind::Event => Role::Event,
            Kind::Consumer => Role::Consumer,
            // A gRPC service answers calls from outside, like a controller, and sits with them.
            Kind::Grpc => Role::Controller,
            Kind::GrpcClient => Role::Client,
            Kind::Seed => Role::Service,
            // Written beside the record it maps from, whatever the layout.
            Kind::Mapper => Role::Service,
            // Written beside the module that provides the record's repository.
            Kind::Admin => Role::Controller,
        }
    }
}

pub(super) struct Registration {
    module_file: PathBuf,
    key: &'static str,
    class_simple: String,
    class_fqn: String,
}

#[derive(Default)]
pub(super) struct Plan {
    files: Vec<(PathBuf, String)>,
    /// Existing files to update, such as application.yml.
    edits: Vec<(PathBuf, String)>,
    registrations: Vec<Registration>,
    notes: Vec<String>,
}

pub fn run(project: &Project, args: &GenerateArgs) -> Result<Output> {
    // Tests only add test code and never change a method that exists, so they don't need a clean tree.
    if args.types {
        return Ok(types());
    }
    if matches!(args.kind.to_lowercase().as_str(), "test" | "tests") {
        if args.fields.len() > 1 {
            bail!("unexpected '{}': `marlin g test` takes a kind and a class, such as `marlin g test c OrdersController`", args.fields[1]);
        }
        let target = args.target.as_ref().or(args.fields.first());
        let (kind, name) = match target {
            Some(class) => (Some(args.name.as_str()), class.as_str()),
            None => (None, args.name.as_str()),
        };
        return crate::testgen::run(project, kind, name, args.dry_run);
    }
    // @Builder and @With edit a record that exists instead of writing a file (ADR 0067).
    if crate::recordtools::is_kind(&args.kind) {
        if args.name.is_empty() {
            bail!("name the record, such as `marlin g {} Order`", args.kind.to_lowercase());
        }
        if let Some(extra) = args.fields.first() {
            bail!("unexpected '{extra}': `marlin g {}` takes the name of a record that exists", args.kind.to_lowercase());
        }
        return crate::recordtools::add(project, &args.kind, &args.name, args.with, args.dry_run, args.force);
    }
    // `marlin g field Transaction reference:string(40)` adds components to a record that exists.
    if args.kind.eq_ignore_ascii_case("field") || args.kind.eq_ignore_ascii_case("fields") {
        return fieldedit::add(project, args);
    }
    let kind = Kind::parse(&args.kind)?;
    // `--from-table transactions` names the record after the table when no name is given.
    let named;
    let args = match (&args.from_table, args.name.is_empty()) {
        (Some(table), true) => {
            named = GenerateArgs { name: names::singular(table), ..args.clone() };
            &named
        }
        _ => args,
    };
    // A record header, `'Transaction(BigDecimal amount)'`, is the same as name:type pairs.
    let from_header;
    let args = if args.name.contains('(') {
        if !matches!(kind, Kind::Entity | Kind::Dto | Kind::Event | Kind::Config) {
            bail!("a record header is for entity, dto, event and config; `marlin g {}` takes a name and fields, such as amount:decimal", args.kind);
        }
        let (name, specs) = crate::fields::parse_header(&args.name)?;
        let mut a = args.clone();
        a.name = name;
        a.fields = specs.iter().map(|s| format!("{}:{}", s.name, s.ty)).chain(args.fields.iter().cloned()).collect();
        from_header = a;
        &from_header
    } else {
        args
    };
    check_record_flags(kind, args)?;
    if args.list_undeclared {
        if kind != Kind::Migration {
            bail!("--list-undeclared lists indexes for migrations: `marlin g migration --list-undeclared`.");
        }
        return crate::db::undeclared(project);
    }
    if names::words(&args.name).is_empty() {
        bail!("give the item a name, for example `marlin g {} payments`", args.kind);
    }
    if !args.dry_run && !args.force {
        check_clean_tree(project)?;
    }
    let mut added = None;
    if kind == Kind::Client && !uses_client(project) {
        added = Some(("http-client", crate::capabilities::add(project, "http-client", args.dry_run)?));
    }
    if kind == Kind::MongoMigration && !uses_mongo(project) {
        added = Some(("mongo", crate::capabilities::add(project, "mongo", args.dry_run)?));
    }
    if kind == Kind::Admin && !uses_admin(project) {
        added = Some(("admin", crate::capabilities::add(project, "admin", args.dry_run)?));
    }
    if kind == Kind::Seed && !has_postgres(project) {
        bail!("a seeder writes rows with Db, from marlin-data. Run `marlin add postgres` first, then `marlin g seed {}`.", args.name);
    }
    if matches!(kind, Kind::Grpc | Kind::GrpcClient) && !uses_grpc(project) {
        added = Some(("grpc", crate::capabilities::add(project, "grpc", args.dry_run)?));
    }
    let mut plan = plan(project, kind, args)?;
    if project.library {
        // A library's tests start its own module; it has no AppModule.
        let test = project.java_test();
        let root = project.root_module();
        for (_, content) in plan.files.iter_mut().filter(|(p, _)| p.starts_with(&test)) {
            *content = replace_word(content, "AppModule", &root);
        }
    }
    if args.log {
        let main = project.java_main();
        for (_, content) in plan.files.iter_mut().filter(|(p, _)| p.starts_with(&main)) {
            if let Some(logged) = with_logger(content) {
                *content = logged;
            }
        }
    }

    for (path, _) in &plan.files {
        if path.exists() {
            bail!("{} already exists. Pick another name or path; marlin never overwrites files.", project.relative(path));
        }
    }

    let mut registered = Vec::new();
    let mut notes = plan.notes.clone();
    if !project.architecture_set && !matches!(kind, Kind::Migration | Kind::MongoMigration) {
        notes.push(
            "marlin.yml has no `architecture`, so this used the flat feature layout. Add `architecture: layer` \
             (or hexagonal, modular) to marlin.yml for layout folders."
                .into(),
        );
    }
    if !args.dry_run {
        for (path, content) in &plan.files {
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?;
            }
            std::fs::write(path, content).with_context(|| format!("cannot write {}", path.display()))?;
        }
        for (path, content) in &plan.edits {
            std::fs::write(path, content).with_context(|| format!("cannot write {}", path.display()))?;
        }
    }
    for r in &plan.registrations {
        let source = std::fs::read_to_string(&r.module_file)
            .with_context(|| format!("cannot read {}", r.module_file.display()))?;
        let module_pkg = package_line(&source).unwrap_or_default();
        match register(&source, r.key, &r.class_simple, &r.class_fqn, &module_pkg)? {
            Some(updated) => {
                if !args.dry_run {
                    std::fs::write(&r.module_file, updated)?;
                }
                registered.push(json!({
                    "module": project.relative(&r.module_file),
                    "key": r.key,
                    "class": r.class_fqn,
                }));
            }
            None => notes.push(format!("{} was already in {}", r.class_simple, project.relative(&r.module_file))),
        }
    }
    if !args.dry_run && matches!(kind, Kind::Module | Kind::Resource) {
        update_agents_md(project)?;
    }

    let files: Vec<String> = plan.files.iter().map(|(p, _)| project.relative(p)).collect();
    let updated: Vec<String> = plan.edits.iter().map(|(p, _)| project.relative(p)).collect();
    let mut text = String::new();
    if let Some((capability, added)) = &added {
        if let Some(changed) = added.json["changed"].as_array() {
            for c in changed {
                text.push_str(&format!("{} {} (marlin add {capability})\n", if args.dry_run { "Would update" } else { "Updated" }, c.as_str().unwrap_or_default()));
            }
        }
    }
    let verb = if args.dry_run { "Would create" } else { "Created" };
    for f in &files {
        text.push_str(&format!("{verb} {f}\n"));
    }
    for f in &updated {
        text.push_str(&format!("{} {f}\n", if args.dry_run { "Would update" } else { "Updated" }));
    }
    for r in &registered {
        text.push_str(&format!(
            "{} {} in {} ({})\n",
            if args.dry_run { "Would register" } else { "Registered" },
            r["class"].as_str().unwrap_or_default().rsplit('.').next().unwrap_or_default(),
            r["module"].as_str().unwrap_or_default(),
            r["key"].as_str().unwrap_or_default()
        ));
    }
    for n in &notes {
        text.push_str(&format!("Note: {n}\n"));
    }
    Ok(Output::new(
        json!({ "kind": format!("{kind:?}").to_lowercase(), "name": args.name, "dryRun": args.dry_run,
                "files": files, "updated": updated, "registered": registered, "notes": notes }),
        text,
    ))
}

fn plan(project: &Project, kind: Kind, args: &GenerateArgs) -> Result<Plan> {
    let mut plan = Plan::default();
    let base_pkg = project.base_package.clone();
    if kind == Kind::Mapper {
        return mapper::plan(project, args, plan);
    }
    if kind == Kind::Admin {
        return admin::plan(project, args, plan);
    }

    if kind == Kind::Migration {
        let dir = project.resources().join("db/migration");
        let next = next_migration_version(&dir);
        let file = dir.join(format!("V{next}__{}.sql", names::snake(&args.name)));
        let name = names::snake(&args.name);
        let drafted = if args.empty { None } else { crate::db::draft(project)? };
        match drafted.as_deref().map(str::trim) {
            Some("") => {
                plan.notes.push("The @Table records match db/schema.json, so there was nothing to draft: the migration is yours to write.".into());
                plan.files.push((file, fill(t::MIGRATION, &[("name", &name)])));
            }
            Some(sql) => {
                plan.notes.push("Drafted from the difference between the @Table records and db/schema.json. Review it, then run `marlin db sync` and build.".into());
                plan.files.push((file, format!("{}\n{sql}\n", fill(t::MIGRATION_DRAFT, &[("name", &name)]).trim_end())));
            }
            None => plan.files.push((file, fill(t::MIGRATION, &[("name", &name)]))),
        }
        return Ok(plan);
    }

    if kind == Kind::MongoMigration {
        let version = next_mongo_migration_version(&project.java_main());
        let simple = names::pascal(&args.name);
        let class = format!("V{version}{simple}");
        let dir = args.path.as_deref().map(|path| resolve_path(project, path))
            .transpose()?.unwrap_or_else(|| project.base_dir().join("migrations"));
        let package = project.package_of(&dir);
        let description = java_literal(&names::kebab(&args.name).replace('-', " "));
        if let Some(target) = &args.encrypt {
            let field = encrypted_field(&project.java_main(), target)?;
            let (collection, stored) = target.split_once('.').unwrap_or_default();
            let searchable = field.searchable.to_string();
            let note = if field.searchable { format!(", and writes each value's hash to {stored}_idx") } else { String::new() };
            plan.files.push((dir.join(format!("{class}.java")), fill(t::MONGO_MIGRATION_ENCRYPT, &[
                ("pkg", package.as_str()), ("version", &version.to_string()), ("Name", simple.as_str()),
                ("description", description.as_str()), ("collection", collection), ("field", stored),
                ("record", field.record.as_str()), ("component", field.component.as_str()), ("searchableNote", note.as_str()),
                ("collectionLiteral", &java_literal(collection)), ("fieldLiteral", &java_literal(stored)),
                ("searchable", searchable.as_str()),
            ])));
            plan.notes.push(format!(
                "The migration runs before the app listens, so {target} is encrypted before any request reads it. \
                 Deploy it with the @Encrypt change; instances still on the old code would write plain values."
            ));
            return Ok(plan);
        }
        plan.files.push((dir.join(format!("{class}.java")), fill(t::MONGO_MIGRATION, &[
            ("pkg", package.as_str()), ("version", &version.to_string()), ("Name", simple.as_str()),
            ("description", description.as_str()),
        ])));
        plan.notes.push("Mongo migrations run before the app listens. Keep applied migrations unchanged; add the next version for later changes.".into());
        return Ok(plan);
    }

    if kind == Kind::Resource {
        return plan_resource(project, args, plan);
    }

    let dir = target_dir(project, kind, args)?;
    let pkg = project.package_of(&dir);
    let mut simple = names::pascal(&args.name);
    let suffix = kind.suffix();
    if !suffix.is_empty() && simple.ends_with(suffix) && simple != suffix {
        simple.truncate(simple.len() - suffix.len());
    }
    let class = format!("{simple}{suffix}");
    let path = names::kebab(&simple);
    let lower = names::kebab(&simple).replace('-', " ");
    let status = exception_status(&args.name);
    let key = names::kebab(&simple);
    let values = [
        ("key", key.as_str()),
        ("pkg", pkg.as_str()),
        ("basePkg", base_pkg.as_str()),
        ("Name", simple.as_str()),
        ("name", lower.as_str()),
        ("path", path.as_str()),
        ("status", status),
    ];
    if kind != Kind::Event && wants_record(kind, args) {
        return plan_record(project, kind, args, plan, &dir, &pkg, &simple, None);
    }
    if kind == Kind::Event {
        let topic = args.topic.clone().unwrap_or_else(|| names::kebab(&simple).replace('-', "."));
        if !topic.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-')) || topic.is_empty() || topic.len() > 249 {
            bail!("'{topic}' isn't a Kafka topic name. Use letters, digits, '.', '_' and '-', such as orders.placed.");
        }
        if wants_record(kind, args) {
            plan = plan_record(project, kind, args, plan, &dir, &pkg, &simple, Some(&topic))?;
        } else {
            plan.files.push((dir.join(format!("{simple}.java")), fill(t::EVENT, &[("pkg", &pkg), ("Name", &simple), ("topic", &topic)])));
        }
        if project.library && !uses_kafka(project) {
            // A library has no broker of its own; it only needs @Event and @Key to compile. Apps
            // that publish or consume the event have marlin-kafka from `marlin add kafka`.
            let build_file = project.root.join("build.gradle.kts");
            let build = std::fs::read_to_string(&build_file).unwrap_or_default();
            let updated = crate::capabilities::insert_before(&build, "// marlin:dependencies-end",
                "compileOnly(\"dev.blackmarlin:marlin-kafka\") // marlin:kafka-events")
                .with_context(|| "build.gradle.kts has no `// marlin:dependencies-end` marker; add it as the last line of the dependencies block")?;
            plan.edits.push((build_file, updated));
            plan.notes.push("the library compiles against marlin-kafka for @Event and @Key; apps that publish or consume the event need `marlin add kafka` (at the workspace's root: `--project <apps>`)".into());
        } else if !uses_kafka(project) {
            plan.notes.push("run `marlin add kafka` to publish and consume it".into());
        }
        if args.path.is_none() {
            plan.notes.push(format!("placed in {pkg}; use -p to put it next to its feature"));
        }
        return Ok(plan);
    }
    if kind == Kind::Consumer {
        return plan_consumer(project, args, plan, &dir, &pkg, &simple);
    }
    if kind == Kind::Grpc {
        return plan_grpc(project, plan, &dir, &pkg, &simple);
    }
    if kind == Kind::GrpcClient {
        return plan_grpc_client(project, args, plan, &dir, &pkg, &simple);
    }
    let template = match kind {
        Kind::Module => t::MODULE,
        Kind::Controller => t::CONTROLLER,
        Kind::Service => t::SERVICE,
        Kind::Repository => t::REPOSITORY,
        Kind::Guard => t::GUARD,
        Kind::Interceptor => t::INTERCEPTOR,
        Kind::Middleware => t::MIDDLEWARE,
        Kind::Entity => t::ENTITY,
        Kind::Enum => t::ENUM,
        Kind::Dto => t::DTO,
        Kind::Exception => t::EXCEPTION,
        Kind::Validator => t::VALIDATOR,
        Kind::Client => t::CLIENT,
        Kind::Seed => t::SEEDER,
        Kind::Migration | Kind::MongoMigration | Kind::Resource | Kind::Event | Kind::Consumer | Kind::Grpc | Kind::GrpcClient
        | Kind::Config | Kind::Mapper | Kind::Admin => unreachable!(),
    };
    let secured = has_security(project);
    // With marlin-data, entities are @Table records and repositories @Repository interfaces, as
    // `marlin g res` writes them. Hexagonal domain records stay free of @Table.
    let data = project.architecture != Arch::Hexagonal && has_postgres(project);
    let table = names::snake(&names::plural(&names::singular(&args.name)));
    let source = match kind {
        Kind::Entity if data => fill(t::DATA_ENTITY, &[("pkg", pkg.as_str()), ("Name", simple.as_str()), ("table", table.as_str())]),
        Kind::Repository if data => data_repository(project, &pkg, &simple, &table)?,
        _ => fill(template, &values),
    };
    plan.files.push((dir.join(format!("{class}.java")), access_for(project, &source, secured)));
    match kind {
        Kind::Controller => plan.files.push((
            project.test_dir_for(&dir).join(format!("{class}Test.java")),
            access_for(project, &fill(t::CONTROLLER_TEST, &values), secured),
        )),
        Kind::Service => plan.files.push((
            project.test_dir_for(&dir).join(format!("{class}Test.java")),
            fill(t::SERVICE_TEST, &values),
        )),
        Kind::Client => {
            plan.files.push((project.test_dir_for(&dir).join(format!("{class}Test.java")), fill(t::CLIENT_TEST, &values)));
            if let Some(app) = workspace_app(project, &key) {
                plan.edits.extend(sibling_client_settings(project, &key, &app)?);
                plan.notes.push(format!(
                    "{key} is an app in this workspace, so the client finds it by name (service: {key}): `marlin dev` tells each app where the others are, and in Kubernetes {key} is its Service. Tests reach it at marlin.discovery.services.{key}; point that at a StubServer in a test that calls it. Replace the example calls in {class} with {key}'s own"
                ));
            } else {
                plan.edits.extend(client_settings(project, &key)?);
                plan.notes.push(format!(
                    "set {} in .env to the {lower} service's URL, and replace the example calls in {class} with its own",
                    client_env(&key)
                ));
            }
        }
        _ => {}
    }

    let key = match kind {
        Kind::Module => Some("imports"),
        Kind::Controller => Some("controllers"),
        Kind::Service | Kind::Repository | Kind::Guard | Kind::Interceptor | Kind::Validator | Kind::Client | Kind::Seed => Some("providers"),
        _ => None,
    };
    if let Some(key) = key {
        // A new module registers in the module above its own folder.
        let start = if kind == Kind::Module { dir.parent().map(Path::to_path_buf).unwrap_or(dir.clone()) } else { dir.clone() };
        match nearest_module(project, &start) {
            Some(module) => plan.registrations.push(Registration {
                module_file: module,
                key,
                class_simple: class.clone(),
                class_fqn: format!("{pkg}.{class}"),
            }),
            None => plan.notes.push(format!("no module found above {}; add {class} to a module's {key} by hand", project.relative(&dir))),
        }
    }
    if kind == Kind::Repository && data {
        // The generated implementation injects Db, so the repository's module imports the module
        // that provides it.
        if let Some(module) = nearest_module(project, &dir) {
            let (db_class, db_import) = crate::capabilities::database_module(project, &mut plan.files);
            let fqn = db_import.trim().trim_start_matches("import ").trim_end_matches(';').to_string();
            let own = module.file_stem().is_some_and(|stem| stem.to_string_lossy() == db_class);
            if !own {
                plan.registrations.push(Registration { module_file: module, key: "imports", class_simple: db_class, class_fqn: fqn });
            }
        }
    }
    if kind == Kind::Seed && !has_module(&dir) {
        // Seeders write through Db, which the root module doesn't import: they get a module that does.
        plan.registrations.retain(|r| r.class_simple != class);
        let (db_class, db_import) = crate::capabilities::database_module(project, &mut plan.files);
        let mut imports = vec![db_import.trim_end().to_string(), "import dev.blackmarlin.annotations.Module;".to_string()];
        imports.sort();
        plan.files.push((dir.join("SeedModule.java"), format!(
            "package {pkg};\n\n{}\n\n/** The seeders `marlin seed` runs, lowest order() first, and the Db they write through. */\n\
             @Module(imports = {db_class}.class, providers = {class}.class)\npublic final class SeedModule {{\n}}\n",
            imports.join("\n")
        )));
        plan.registrations.push(Registration {
            module_file: project.root_module_file(),
            key: "imports",
            class_simple: "SeedModule".into(),
            class_fqn: format!("{pkg}.SeedModule"),
        });
    }
    if kind == Kind::Middleware {
        plan.notes.push(format!("register it in Main with .use(new {class}())"));
    }
    if kind == Kind::Interceptor {
        plan.notes.push(format!(
            "put @UseInterceptors({class}.class) on a controller or route, or add it to every route in Main with .useInterceptor(new {class}())"
        ));
    }
    if kind.is_part() && args.path.is_none() {
        plan.notes.push(format!("placed in {pkg}; use -p to put it next to its feature"));
    }
    Ok(plan)
}

/// A `@Repository` interface on the `@Table` record its name points at: `orders` gives
/// `OrdersRepository extends CrudRepository<Order, UUID>`, with the id type the record declares.
fn data_repository(project: &Project, pkg: &str, plural: &str, table: &str) -> Result<String> {
    let entity = names::pascal(&names::singular(plural));
    let Some((entity_pkg, id)) = table_record(&project.java_main(), &entity) else {
        let kebab = names::kebab(&entity);
        bail!(
            "a repository reads and writes a @Table record, and this app has no {entity}. Run `marlin g en {kebab}` first, \
             then `marlin g repo {}` again; or `marlin g res {}` for the entity, repository, service and controller together.",
            names::kebab(plural),
            names::kebab(plural)
        );
    };
    let mut imports = vec!["dev.blackmarlin.data.CrudRepository".to_string(), "dev.blackmarlin.data.Repository".to_string()];
    if entity_pkg != pkg {
        imports.push(format!("{entity_pkg}.{entity}"));
    }
    match id.as_str() {
        "UUID" => imports.push("java.util.UUID".into()),
        "BigInteger" => imports.push("java.math.BigInteger".into()),
        _ => {}
    }
    imports.sort();
    let imports = imports.iter().map(|i| format!("import {i};")).collect::<Vec<_>>().join("\n");
    let id = match id.as_str() {
        "long" => "Long".to_string(),
        "int" => "Integer".to_string(),
        other => other.to_string(),
    };
    Ok(fill(t::DATA_REPOSITORY, &[
        ("pkg", pkg), ("imports", imports.as_str()), ("Plural", plural), ("table", table),
        ("Entity", entity.as_str()), ("Id", id.as_str()),
    ]))
}

/// The package of the `@Table` record named `name` under `java_root`, and the type of its `@Id`.
fn table_record(java_root: &Path, name: &str) -> Option<(String, String)> {
    let mut stack = vec![java_root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for path in entries.flatten().map(|e| e.path()) {
            if path.is_dir() {
                stack.push(path);
                continue;
            }
            if path.file_stem().is_none_or(|s| s.to_string_lossy() != name) || path.extension().is_none_or(|e| e != "java") {
                continue;
            }
            let Ok(text) = std::fs::read_to_string(&path) else { continue };
            if !text.contains("@Table(") || !text.contains(&format!("record {name}(")) {
                continue;
            }
            let pkg = text.lines().find_map(|l| l.trim().strip_prefix("package ").map(|p| p.trim_end_matches(';').trim().to_string()))?;
            let id = text.split("@Id").nth(1)
                .and_then(|rest| rest.split_whitespace().next())
                .map(|t| t.rsplit('.').next().unwrap_or(t).to_string())
                .unwrap_or_else(|| "UUID".to_string());
            return Some((pkg, id));
        }
    }
    None
}

/// Whether `marlin add kafka` has run.
fn uses_admin(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts")).is_ok_and(|b| b.contains("// marlin:admin"))
}

fn uses_kafka(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts")).is_ok_and(|b| b.contains("dev.blackmarlin:marlin-kafka"))
}

/// Whether `marlin add mongo` has run.
fn uses_mongo(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts"))
        .is_ok_and(|build| build.contains("dev.blackmarlin:marlin-mongo"))
}

/// An `@Encrypt` component of a `@Document` record, found from `collection.field`.
struct EncryptedField {
    record: String,
    component: String,
    searchable: bool,
}

/// Finds the `@Document("collection")` record and the `@Encrypt` component stored as `field`
/// (its name, or its `@Field` name).
fn encrypted_field(java_root: &Path, target: &str) -> Result<EncryptedField> {
    let Some((collection, field)) = target.split_once('.').filter(|(c, f)| !c.is_empty() && !f.is_empty() && !f.contains('.')) else {
        bail!("--encrypt takes collection.field, such as --encrypt orders.taxId.");
    };
    fn sources(dir: &Path, out: &mut Vec<(PathBuf, String)>) {
        let Ok(entries) = std::fs::read_dir(dir) else { return };
        for path in entries.flatten().map(|e| e.path()) {
            if path.is_dir() {
                sources(&path, out);
            } else if path.extension().is_some_and(|e| e == "java") {
                if let Ok(text) = std::fs::read_to_string(&path) {
                    out.push((path, text));
                }
            }
        }
    }
    let mut all = Vec::new();
    sources(java_root, &mut all);
    let marker = format!("@Document(\"{collection}\")");
    let Some(source) = all.iter().map(|(_, text)| text).find(|text| text.contains(&marker)) else {
        bail!("No @Document(\"{collection}\") record in src/main/java. Check the collection name in --encrypt {target}.");
    };
    let after = &source[source.find(&marker).unwrap_or(0)..];
    let header = after.find("record ").map(|at| &after[at + "record ".len()..]).unwrap_or_default();
    let record: String = header.chars().take_while(|c| c.is_alphanumeric() || *c == '_').collect();
    let open = header.find('(').map(|at| at + 1).unwrap_or(header.len());
    let mut depth = 1;
    let mut components = vec![String::new()];
    for c in header[open..].chars() {
        match c {
            '(' | '<' => depth += 1,
            ')' | '>' => depth -= 1,
            ',' if depth == 1 => {
                components.push(String::new());
                continue;
            }
            _ => {}
        }
        if depth == 0 {
            break;
        }
        components.last_mut().unwrap().push(c);
    }
    let named = |text: &str| text.split_whitespace().last().unwrap_or_default().to_string();
    let found = components.iter().find(|text| {
        text.contains(&format!("@Field(\"{field}\")")) || (!text.contains("@Field(") && named(text) == field)
    });
    let Some(text) = found else {
        bail!(
            "{record} has no component stored as {field}. Use one of: {}.",
            components.iter().map(|c| named(c)).filter(|c| !c.is_empty()).collect::<Vec<_>>().join(", ")
        );
    };
    let component = named(text);
    if !text.contains("@Encrypt") {
        bail!("{record}.{component} has no @Encrypt yet. Add @Encrypt (or @Encrypt(searchable = true)) to it, then generate the migration.");
    }
    let compact: String = text.chars().filter(|c| !c.is_whitespace()).collect();
    Ok(EncryptedField { record, component, searchable: compact.contains("searchable=true") })
}

/// The next Mongo migration version, read from existing Java migration classes.
fn next_mongo_migration_version(java_root: &Path) -> u32 {
    fn scan(dir: &Path, max: &mut u32) {
        let Ok(entries) = std::fs::read_dir(dir) else { return };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                scan(&path, max);
                continue;
            }
            if !path.extension().is_some_and(|extension| extension == "java") {
                continue;
            }
            let Ok(source) = std::fs::read_to_string(path) else { continue };
            for annotation in source.split("@Migration").skip(1) {
                let Some(parameters) = annotation.split_once('(').map(|(_, rest)| rest) else { continue };
                let Some(parameters) = parameters.split_once(')').map(|(inside, _)| inside) else { continue };
                for parameter in parameters.split(',') {
                    let Some((name, value)) = parameter.split_once('=') else { continue };
                    if name.trim() == "version" {
                        if let Ok(version) = value.trim().parse::<u32>() {
                            *max = (*max).max(version);
                        }
                    }
                }
            }
        }
    }
    let mut max = 0;
    scan(java_root, &mut max);
    max.saturating_add(1)
}

fn java_literal(value: &str) -> String {
    let escaped = value.chars().flat_map(|character| match character {
        '\\' => "\\\\".chars().collect::<Vec<_>>(),
        '"' => "\\\"".chars().collect(),
        '\n' => "\\n".chars().collect(),
        '\r' => "\\r".chars().collect(),
        '\t' => "\\t".chars().collect(),
        other => vec![other],
    }).collect::<String>();
    format!("\"{escaped}\"")
}

/// A provider with a @Consumer method for `--event`, registered in the nearest module, and a test
/// that hands it an event through TestEvents.
fn plan_consumer(project: &Project, args: &GenerateArgs, mut plan: Plan, dir: &Path, pkg: &str, simple: &str) -> Result<Plan> {
    let Some(event) = args.event.as_deref() else {
        bail!("name the event it consumes: `marlin g consumer {} --event OrderPlaced` (an @Event record; `marlin g event` writes one).", args.name);
    };
    let event = names::pascal(event);
    let (event_file, event_source) = find_event(project, &event)?;
    let event_pkg = declared_package(&event_source).unwrap_or_else(|| project.package_of(event_file.parent().unwrap_or(dir)));
    let event_import = if event_pkg == pkg { String::new() } else { format!("import {event_pkg}.{event};\n") };
    let class = format!("{simple}Consumer");
    let values = [("pkg", pkg), ("Name", simple), ("Event", event.as_str()), ("eventImport", event_import.as_str())];
    plan.files.push((dir.join(format!("{class}.java")), fill(t::CONSUMER, &values)));

    match sample_event(&event, &event_source) {
        Some(sample) => {
            let test_dir = project.test_dir_for(dir);
            let test_pkg = pkg.to_string();
            let mut imports = String::new();
            if project.base_package != test_pkg {
                imports.push_str(&format!("import {}.AppModule;\n", project.base_package));
            }
            if event_pkg != test_pkg {
                imports.push_str(&format!("import {event_pkg}.{event};\n"));
            }
            let event_simple = sample.split('(').next().unwrap_or(&event).rsplit('.').next().unwrap_or(&event).to_string();
            let test = fill(t::CONSUMER_TEST, &[("pkg", pkg), ("Name", simple), ("imports", &imports), ("Sample", &sample),
                ("EventSimple", &event_simple)]);
            plan.files.push((test_dir.join(format!("{class}Test.java")), test));
        }
        None => plan.notes.push(format!("{event} isn't a record with components marlin can fill in, so there's no test; write one with TestEvents")),
    }
    match nearest_module(project, dir) {
        Some(module) => plan.registrations.push(Registration {
            module_file: module,
            key: "providers",
            class_simple: class.clone(),
            class_fqn: format!("{pkg}.{class}"),
        }),
        None => plan.notes.push(format!("no module found above {}; add {class} to a module's providers by hand", project.relative(dir))),
    }
    if !uses_kafka(project) {
        plan.notes.push("run `marlin add kafka` so there's a broker to consume from".into());
    }
    Ok(plan)
}

/// A gRPC service (ADR 0037): its .proto file in src/main/proto, under the package's folders; the
/// @GrpcService class, listed in the nearest module's controllers; and a test that calls it.
fn plan_grpc(project: &Project, mut plan: Plan, dir: &Path, pkg: &str, simple: &str) -> Result<Plan> {
    // The proto package names the service on the wire (`com.acme.shop.greeter.Greeter/Hello`), so it
    // follows the base package and the name, not the layout's folders such as controller/.
    let proto_pkg = format!("{}.{}", project.base_package, names::snake(simple));
    let proto = project.root.join("src/main/proto").join(proto_pkg.replace('.', "/")).join(format!("{}.proto", names::snake(simple)));
    let proto_name = project.relative(&proto);
    let class = format!("{simple}GrpcService");
    let secured = has_security(project);
    let values = [("pkg", pkg), ("protoPkg", proto_pkg.as_str()), ("basePkg", project.base_package.as_str()), ("Name", simple),
        ("proto", proto_name.as_str())];
    plan.files.push((proto, fill(t::GRPC_PROTO, &values)));
    plan.files.push((dir.join(format!("{class}.java")), access_for(project, &fill(t::GRPC_SERVICE, &values), secured)));
    // TestApp.grpc calls aren't signed in; @WithUser covers the HTTP client only.
    let (stub, user_import) = if secured {
        (format!("app.grpcAs(TestUser.of(\"ada\"), {simple}Grpc::newBlockingStub)"), "import dev.blackmarlin.testing.TestUser;\n")
    } else {
        (format!("app.grpc({simple}Grpc::newBlockingStub)"), "")
    };
    let test = fill(t::GRPC_TEST, &values).replace("{{stub}}", &stub).replace("{{testUserImport}}", user_import);
    plan.files.push((project.test_dir_for(dir).join(format!("{class}Test.java")), test));
    match nearest_module(project, dir) {
        Some(module) => plan.registrations.push(Registration {
            module_file: module,
            key: "controllers",
            class_simple: class.clone(),
            class_fqn: format!("{pkg}.{class}"),
        }),
        None => plan.notes.push(format!("no module found above {}; add {class} to a module's controllers by hand", project.relative(dir))),
    }
    Ok(plan)
}

/// A client for another team's gRPC service (ADR 0037): its .proto file copied into
/// src/main/proto, a module with the @GrpcClient provider imported by the nearest module, its
/// settings, and a test against StubGrpc when the service has a unary rpc on its own messages.
fn plan_grpc_client(project: &Project, args: &GenerateArgs, mut plan: Plan, dir: &Path, pkg: &str, simple: &str) -> Result<Plan> {
    let Some(source) = args.proto.as_deref() else {
        bail!("name the service's .proto file: `marlin g grpc-client {} --proto path/to/{}.proto`. Ask the team that runs \
               the service for it; the build checks your calls against it.", args.name, names::snake(simple));
    };
    let source_path = Path::new(source);
    let text = std::fs::read_to_string(source_path).with_context(|| format!("cannot read {source}"))?;
    let file_name = source_path.file_name().map(|f| f.to_string_lossy().to_string()).unwrap_or_else(|| "service.proto".into());
    let proto = crate::proto::parse(&text, &file_name)?;
    let service = match proto.services.as_slice() {
        [] => bail!("{source} defines no service, so there's nothing to call. Name the .proto file with the `service` block."),
        [one] => one,
        several => several.iter().find(|s| s.name == simple).ok_or_else(|| anyhow::anyhow!(
            "{source} defines {} services: {}. Name the client after the one to call, such as `marlin g grpc-client {} --proto {source}`.",
            several.len(), several.iter().map(|s| s.name.as_str()).collect::<Vec<_>>().join(", "), names::kebab(&several[0].name)))?,
    };
    let java_pkg = proto.java_package();
    if java_pkg.is_empty() {
        bail!("{source} has no package and no java_package option, so its classes would land in Java's default package, which \
               the app can't import. Add `option java_package = \"com.example.{}\";` to your copy.", names::snake(simple));
    }
    let proto_dir = project.root.join("src/main/proto");
    let target = match &proto.package {
        Some(p) => proto_dir.join(p.replace('.', "/")).join(&file_name),
        None => proto_dir.join(&file_name),
    };
    match std::fs::read_to_string(&target) {
        Ok(existing) if existing == text => plan.notes.push(format!("{} is already there", project.relative(&target))),
        Ok(_) => bail!("{} exists with other contents. Compare it with {source}, then replace it yourself; marlin never \
                        overwrites files.", project.relative(&target)),
        Err(_) => plan.files.push((target.clone(), text.clone())),
    }
    let others: Vec<&str> = proto.imports.iter().map(String::as_str).filter(|i| !i.starts_with("google/protobuf/")).collect();
    if !others.is_empty() {
        plan.notes.push(format!("{source} imports {}; copy those into src/main/proto too, under the same paths", others.join(", ")));
    }

    let key = names::kebab(simple);
    let class = format!("{simple}GrpcClientModule");
    let mut method: String = simple.to_string();
    if let Some(first) = method.get(0..1) {
        method.replace_range(0..1, &first.to_lowercase());
    }
    let proto_name = project.relative(&target);
    let values = [("pkg", pkg), ("javaPkg", java_pkg.as_str()), ("Service", service.name.as_str()), ("Name", simple),
        ("key", key.as_str()), ("method", method.as_str()), ("proto", proto_name.as_str())];
    plan.files.push((dir.join(format!("{class}.java")), fill(t::GRPC_CLIENT, &values)));

    let unary = service.rpcs.iter().find(|r| !r.streams_in && !r.streams_out).and_then(|r| {
        Some((r, proto.message_class(&r.request, &file_name)?, proto.message_class(&r.response, &file_name)?))
    });
    match unary {
        Some((rpc, request, response)) => {
            let mut imports: Vec<String> = [&request, &response]
                .iter()
                .map(|c| format!("import {java_pkg}.{};\n", c.split('.').next().unwrap_or(c)))
                .collect();
            imports.dedup();
            let full = match &proto.package {
                Some(p) => format!("{p}.{}/{}", service.name, rpc.name),
                None => format!("{}/{}", service.name, rpc.name),
            };
            let rpc_method = rpc.java_name();
            let test = fill(t::GRPC_CLIENT_TEST, &[("pkg", pkg), ("javaPkg", &java_pkg), ("Service", &service.name), ("Name", simple),
                ("key", &key), ("method", &method), ("messageImports", &imports.concat()), ("Rpc", &rpc.name),
                ("rpcMethod", &rpc_method), ("Request", &request), ("Response", &response), ("fullMethod", &full)]);
            plan.files.push((project.test_dir_for(dir).join(format!("{class}Test.java")), test));
        }
        None => plan.notes.push(format!("{} has no unary rpc on messages of its own file, so there's no test; write one with StubGrpc", service.name)),
    }
    plan.edits.extend(grpc_client_settings(project, &key)?);
    match nearest_module(project, dir) {
        Some(module) => plan.registrations.push(Registration {
            module_file: module,
            key: "imports",
            class_simple: class.clone(),
            class_fqn: format!("{pkg}.{class}"),
        }),
        None => plan.notes.push(format!("no module found above {}; add {class} to a module's imports by hand", project.relative(dir))),
    }
    plan.notes.push(format!(
        "set {} in .env to the {} service's address; inject {}Grpc.{}BlockingStub to call it",
        grpc_client_env(&key), service.name, service.name, service.name
    ));
    Ok(plan)
}

/// The environment variable holding a gRPC client's address: `billing` reads BILLING_GRPC_URL.
fn grpc_client_env(key: &str) -> String {
    format!("{}_GRPC_URL", key.to_uppercase().replace('-', "_"))
}

/// `marlin.grpc.clients.<key>` in application.yml and its address in .env.example, unless already there.
fn grpc_client_settings(project: &Project, key: &str) -> Result<Vec<(PathBuf, String)>> {
    let env = grpc_client_env(key);
    let marker = format!("grpc-client-{key}");
    let mut edits = Vec::new();
    let yml = project.resources().join("application.yml");
    let text = std::fs::read_to_string(&yml).unwrap_or_default();
    if !crate::yaml::flatten(&text).contains_key(&format!("marlin.grpc.clients.{key}.url")) {
        let block = format!(
            "marlin:\n  grpc:\n    clients:\n      {key}:\n        url: ${{{env}:http://localhost:9090}}\n        # How long a call may take when the stub doesn't set a deadline.\n        deadline: 10s\n"
        );
        edits.push((yml, crate::capabilities::merge_yaml(&text, &block, &marker)));
    }
    let example = project.root.join(".env.example");
    let text = std::fs::read_to_string(&example).unwrap_or_default();
    if !text.lines().any(|l| l.starts_with(&format!("{env}="))) {
        edits.push((example, format!("{}\n\n# marlin:{marker}:start\n# The {key} gRPC service.\n{env}=http://localhost:9090\n# marlin:{marker}:end\n", text.trim_end())));
    }
    Ok(edits)
}

/// Whether `marlin add grpc` has run.
fn uses_grpc(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts")).is_ok_and(|b| b.contains("dev.blackmarlin:marlin-grpc"))
}

/// The source folders a consumer's event can come from: the project's own, then, in a workspace,
/// those of the libraries its build uses (`implementation(project(":libs:events"))`), where
/// apps keep the events they share.
fn event_source_roots(project: &Project) -> Vec<PathBuf> {
    let mut roots = vec![project.java_main()];
    if let Some(workspace) = &project.workspace {
        let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
        for rest in build.split("project(\":libs:").skip(1) {
            let Some(name) = rest.split('"').next() else { continue };
            let dir = workspace.join("libs").join(name.replace(':', "/")).join("src/main/java");
            if dir.is_dir() && !roots.contains(&dir) {
                roots.push(dir);
            }
        }
    }
    roots
}

/// The `package` a Java source declares.
fn declared_package(source: &str) -> Option<String> {
    source.lines().map(str::trim).find_map(|l| l.strip_prefix("package ")).map(|p| p.trim_end_matches(';').trim().to_string())
}

/// The file of the @Event record or sealed interface named `event`, and its source.
fn find_event(project: &Project, event: &str) -> Result<(PathBuf, String)> {
    let mut found = Vec::new();
    let roots = event_source_roots(project);
    let mut stack = roots.clone();
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                stack.push(path);
            } else if path.file_name().is_some_and(|n| n.to_string_lossy() == format!("{event}.java")) {
                let source = std::fs::read_to_string(&path).unwrap_or_default();
                if source.contains("@Event(") {
                    found.push((path, source));
                }
            }
        }
    }
    match found.len() {
        0 if roots.len() > 1 => bail!(
            "no @Event record named {event} in src/main/java or the libraries this app uses ({}). Write one with `marlin g event {}` in a library the apps share, or pass the name of an existing one.",
            roots[1..].iter().map(|r| {
                // <library>/src/main/java
                let library = r.ancestors().nth(3).unwrap_or(r);
                let workspace = project.workspace.as_deref().unwrap_or(&project.root);
                library.strip_prefix(workspace).unwrap_or(library).display().to_string().replace('\\', "/")
            }).collect::<Vec<_>>().join(", "),
            names::kebab(event)
        ),
        0 => bail!(
            "no @Event record named {event} in src/main/java. Write one with `marlin g event {}`, or pass the name of an existing one.",
            names::kebab(event)
        ),
        1 => Ok(found.remove(0)),
        _ => bail!(
            "{} @Event types are named {event}: {}. Rename one; consumers find an event by its type.",
            found.len(),
            found.iter().map(|(p, _)| project.relative(p)).collect::<Vec<_>>().join(", ")
        ),
    }
}

/// `OrderPlaced(java.util.UUID.randomUUID(), "example", 1L)` for the event's record components, or
/// for a sealed interface its first nested record (`OrderEvent.Placed(...)`); None when that can't be done.
fn sample_event(event: &str, source: &str) -> Option<String> {
    let (record, header) = if source.contains(&format!("sealed interface {event}")) {
        let at = source.find("record ")?;
        let rest = &source[at + "record ".len()..];
        let name: String = rest.chars().take_while(|c| c.is_alphanumeric() || *c == '_').collect();
        (format!("{event}.{name}"), &rest[name.len()..])
    } else {
        let at = source.find(&format!("record {event}("))?;
        (event.to_string(), &source[at + "record ".len() + event.len()..])
    };
    let open = header.find('(')?;
    let mut depth = 0;
    let mut end = None;
    for (i, c) in header[open..].char_indices() {
        match c {
            '(' | '<' => depth += 1,
            ')' | '>' => {
                depth -= 1;
                if depth == 0 && c == ')' {
                    end = Some(open + i);
                    break;
                }
            }
            _ => {}
        }
    }
    let inner = &header[open + 1..end?];
    let mut parts = Vec::new();
    let mut depth = 0;
    let mut current = String::new();
    for c in inner.chars() {
        match c {
            '(' | '<' => depth += 1,
            ')' | '>' => depth -= 1,
            ',' if depth == 0 => {
                parts.push(std::mem::take(&mut current));
                continue;
            }
            _ => {}
        }
        current.push(c);
    }
    if !current.trim().is_empty() {
        parts.push(current);
    }
    let values: Vec<String> = parts.iter().map(|p| sample_value(p.trim())).collect();
    Some(format!("{record}({})", values.join(", ")))
}

/// A value for one record component such as `@Key UUID orderId` or `@Email String email`.
fn sample_value(component: &str) -> String {
    // Drop annotations, with their arguments: `@Size(max = 5) String name` becomes `String name`.
    let mut annotations = String::new();
    let mut rest = String::new();
    let mut chars = component.chars().peekable();
    while let Some(c) = chars.next() {
        if c != '@' {
            rest.push(c);
            continue;
        }
        let mut name = String::from("@");
        while let Some(&n) = chars.peek() {
            if n.is_alphanumeric() || n == '.' || n == '_' {
                name.push(n);
                chars.next();
            } else {
                break;
            }
        }
        if chars.peek() == Some(&'(') {
            let mut depth = 0;
            for n in chars.by_ref() {
                match n {
                    '(' => depth += 1,
                    ')' => {
                        depth -= 1;
                        if depth == 0 {
                            break;
                        }
                    }
                    _ => {}
                }
            }
        }
        annotations.push_str(&name);
        annotations.push(' ');
    }
    // The type is everything before the component's name.
    let rest = rest.trim();
    let ty = rest.rsplit_once(char::is_whitespace).map(|(t, _)| t.trim()).unwrap_or("");
    let ty = ty.split('<').next().unwrap_or(ty);
    let base = ty.rsplit('.').next().unwrap_or(ty);
    match base {
        "UUID" => "java.util.UUID.randomUUID()".into(),
        "String" if annotations.contains("@Email") => "\"ada@example.com\"".into(),
        "String" => "\"example\"".into(),
        "long" | "Long" => "1L".into(),
        "int" | "Integer" => "1".into(),
        "short" | "Short" => "(short) 1".into(),
        "double" | "Double" => "1.0".into(),
        "float" | "Float" => "1.0f".into(),
        "boolean" | "Boolean" => "true".into(),
        "BigDecimal" => "java.math.BigDecimal.ONE".into(),
        "Instant" => "java.time.Instant.now()".into(),
        "LocalDate" => "java.time.LocalDate.now()".into(),
        "List" => "java.util.List.of()".into(),
        "Set" => "java.util.Set.of()".into(),
        "Map" => "java.util.Map.of()".into(),
        _ => "null".into(),
    }
}

/// The eight classes of a CRUD resource, a controller test and a migration, laid out by the
/// project's architecture.
fn plan_resource(project: &Project, args: &GenerateArgs, mut plan: Plan) -> Result<Plan> {
    let arch = project.architecture;
    let parent = match &args.path {
        Some(p) => resolve_path(project, p)?,
        None => current_package_dir(project).map(|d| module_dir(project, &d)).unwrap_or_else(|| project.base_dir()),
    };
    let dir = parent.join(names::package_segment(&args.name));
    let pkg = project.package_of(&dir);
    let plural_name = names::plural(&names::singular(&args.name));
    let plural = names::pascal(&plural_name);
    let singular = names::pascal(&names::singular(&args.name));
    let path = names::kebab(&args.name);
    let table = names::snake(&plural_name);
    let plural_lower = names::kebab(&plural_name).replace('-', " ");
    let hexagonal = arch == Arch::Hexagonal;
    // With Postgres, the repository is a generated @Repository interface on the app's Db.
    // Hexagonal resources keep their in-memory adapter: the domain record stays free of @Table.
    let data = !hexagonal && has_postgres(project);
    let (db_module, db_module_fqn) = if data {
        let (class, import) = crate::capabilities::database_module(project, &mut plan.files);
        let fqn = import.trim().trim_start_matches("import ").trim_end_matches(';').to_string();
        (class, fqn)
    } else {
        (String::new(), String::new())
    };
    let repository_class = if hexagonal { format!("InMemory{plural}Repository") } else { format!("{plural}Repository") };
    // With fields (ADR 0070), the entity, requests, service, migration and test follow them.
    let custom = if args.fields.is_empty() {
        None
    } else {
        let enum_pkg = project.package_of(&arch.place(&dir, Role::Enum));
        Some(records::resource(project, args, &singular, &plural, &table, data, hexagonal, &enum_pkg)?)
    };
    let enum_classes: Vec<String> = custom.iter().flat_map(|c| c.enums.iter().map(|(f, _)| f.trim_end_matches(".java").to_string())).collect();

    // The classes in each role, so files in other packages can import them.
    let classes = |role: Role| -> Vec<String> {
        match role {
            Role::Module => vec![format!("{plural}Module")],
            Role::Controller => vec![format!("{plural}Controller")],
            Role::Service => vec![format!("{plural}Service")],
            Role::Repository => vec![format!("{plural}Repository")],
            Role::RepositoryAdapter => vec![repository_class.clone()],
            Role::Dto => vec![format!("Create{singular}Request"), format!("Update{singular}Request")],
            Role::Entity => vec![singular.clone()],
            Role::Exception => vec![format!("{singular}NotFoundException")],
            Role::Enum => enum_classes.clone(),
            _ => vec![],
        }
    };
    use Role::*;
    let mut files: Vec<(Role, String, &str, Vec<Role>)> = vec![
        (Module, format!("{plural}Module.java"), if data { t::RES_DATA_MODULE } else { t::RES_MODULE },
            vec![Controller, Service, RepositoryAdapter]),
        (Entity, format!("{singular}.java"), if data { t::RES_DATA_ENTITY } else { t::RES_ENTITY }, vec![]),
        (Dto, format!("Create{singular}Request.java"), t::RES_CREATE, vec![]),
        (Dto, format!("Update{singular}Request.java"), t::RES_UPDATE, vec![]),
        (Exception, format!("{singular}NotFoundException.java"), t::RES_NOT_FOUND, vec![]),
    ];
    if hexagonal {
        files.extend([
            (Repository, format!("{plural}Repository.java"), t::RES_HEX_PORT, vec![Entity]),
            (RepositoryAdapter, format!("{repository_class}.java"), t::RES_HEX_ADAPTER, vec![Repository, Entity]),
            (Service, format!("{plural}Service.java"), t::RES_HEX_SERVICE, vec![Repository, Entity, Exception]),
            (Controller, format!("{plural}Controller.java"), t::RES_HEX_CONTROLLER, vec![Service, Entity, Dto]),
        ]);
    } else {
        files.extend([
            (Repository, format!("{plural}Repository.java"), if data { t::RES_DATA_REPOSITORY } else { t::RES_REPOSITORY },
                vec![Entity]),
            (Service, format!("{plural}Service.java"), if data { t::RES_DATA_SERVICE } else { t::RES_SERVICE },
                vec![Repository, Entity, Exception, Dto]),
            (Controller, format!("{plural}Controller.java"), t::RES_CONTROLLER, vec![Service, Entity, Dto]),
        ]);
    }
    if let Some(custom) = &custom {
        for (role, file, template, uses) in files.iter_mut() {
            if let Some(own) = custom.files.get(file.as_str()) {
                *template = own.as_str();
            }
            if matches!(role, Entity | Dto) || (*role == Service && hexagonal) {
                uses.push(Enum);
            }
        }
        for (file, template) in &custom.enums {
            files.push((Enum, file.clone(), template.as_str(), vec![]));
        }
    }

    let secured = has_security(project);
    let render = |template: &str, file_pkg: &str, uses: &[Role]| -> String {
        let values = [
            ("pkg", file_pkg),
            ("basePkg", project.base_package.as_str()),
            ("Plural", plural.as_str()),
            ("Singular", singular.as_str()),
            ("plural", plural_lower.as_str()),
            ("path", path.as_str()),
            ("table", table.as_str()),
            ("repositoryClass", repository_class.as_str()),
            ("dbModule", db_module.as_str()),
        ];
        let mut source = access_for(project, &fill(template, &values), secured);
        if template == t::RES_DATA_MODULE && !db_module_fqn.starts_with(&format!("{file_pkg}.")) {
            source = add_import(&source, &db_module_fqn);
        }
        for &role in uses {
            let role_pkg = project.package_of(&arch.place(&dir, role));
            if role_pkg != file_pkg {
                for class in classes(role) {
                    source = add_import(&source, &format!("{role_pkg}.{class}"));
                }
            }
        }
        source
    };
    for (role, file, template, uses) in &files {
        let folder = arch.place(&dir, *role);
        plan.files.push((folder.join(file), render(template, &project.package_of(&folder), uses)));
    }
    let controller_dir = arch.place(&dir, Controller);
    plan.files.push((
        project.test_dir_for(&controller_dir).join(format!("{plural}ControllerTest.java")),
        render(
            custom.as_ref().and_then(|c| c.files.get(&format!("{plural}ControllerTest.java"))).map_or(t::RES_CONTROLLER_TEST, String::as_str),
            &project.package_of(&controller_dir),
            &[Entity],
        ),
    ));
    let migrations = project.resources().join("db/migration");
    plan.files.push((
        migrations.join(format!("V{}__create_{table}.sql", next_migration_version(&migrations))),
        render(custom.as_ref().map_or(if data { t::RES_DATA_MIGRATION } else { t::RES_MIGRATION }, |c| c.migration.as_str()), "", &[]),
    ));
    if let Some(custom) = &custom {
        plan.notes.extend(custom.notes.iter().cloned());
    }
    if let Some(module) = nearest_module(project, &parent) {
        plan.registrations.push(Registration {
            module_file: module,
            key: "imports",
            class_simple: format!("{plural}Module"),
            class_fqn: format!("{pkg}.{plural}Module"),
        });
    } else {
        plan.notes.push(format!("no module found above {}; import {plural}Module by hand", project.relative(&parent)));
    }
    Ok(plan)
}

// ---------------------------------------------------------------- path rules

fn target_dir(project: &Project, kind: Kind, args: &GenerateArgs) -> Result<PathBuf> {
    let feature = if let Some(p) = &args.path {
        resolve_path(project, p)?
    } else if let Some(current) = current_package_dir(project) {
        current
    } else if kind == Kind::Seed {
        // Seeders sit together: they're data, not a feature.
        return Ok(project.base_dir().join("seed"));
    } else if args.flat || kind.is_part() {
        project.base_dir()
    } else {
        let mut simple = names::pascal(&args.name);
        let suffix = kind.suffix();
        if !suffix.is_empty() && simple.ends_with(suffix) && simple != suffix {
            simple.truncate(simple.len() - suffix.len());
        }
        project.base_dir().join(names::package_segment(&simple))
    };
    if args.flat {
        return Ok(feature);
    }
    Ok(project.architecture.place(&module_dir(project, &feature), kind.role()))
}

/// `dir` without a trailing architecture folder (`payments/service` gives `payments`), so
/// running `marlin g` from inside one doesn't nest folders. The base package is never trimmed.
fn module_dir(project: &Project, dir: &Path) -> PathBuf {
    let base = project.base_dir();
    match project.architecture.module_dir(dir) {
        Some(d) if dir != base && d.starts_with(&base) => d,
        _ => dir.to_path_buf(),
    }
}

/// Resolves `-p`: dotted or slashed paths are exact; a single name finds the nearest folder.
pub fn resolve_path(project: &Project, path: &str) -> Result<PathBuf> {
    let base = project.base_dir();
    let segments: Vec<String> = path
        .split(['.', '/', '\\'])
        .filter(|s| !s.is_empty())
        .map(names::package_segment)
        .collect();
    if segments.is_empty() {
        bail!("--path is empty");
    }
    if segments.len() > 1 {
        return Ok(segments.iter().fold(base, |dir, s| dir.join(s)));
    }
    let name = &segments[0];
    let matches = nearest_folders(&base, name);
    match matches.len() {
        0 => Ok(base.join(name)),
        1 => Ok(matches[0].clone()),
        _ => {
            let listed: Vec<String> = matches.iter().map(|m| project.package_of(m)).collect();
            if std::io::stdin().is_terminal() && std::io::stderr().is_terminal() {
                eprintln!("Several '{name}' folders are equally close:");
                for (i, l) in listed.iter().enumerate() {
                    eprintln!("  {}) {l}", i + 1);
                }
                eprint!("Pick one [1-{}]: ", listed.len());
                std::io::stderr().flush().ok();
                let mut line = String::new();
                std::io::stdin().lock().read_line(&mut line)?;
                if let Ok(n) = line.trim().parse::<usize>() {
                    if (1..=matches.len()).contains(&n) {
                        return Ok(matches[n - 1].clone());
                    }
                }
                bail!("no folder picked");
            }
            bail!(
                "several '{name}' folders are equally close: {}. Use a dotted path, for example -p {}.",
                listed.join(", "),
                listed[0].strip_prefix(&format!("{}.", project.base_package)).unwrap_or(&listed[0])
            )
        }
    }
}

/// Breadth-first search under `base` for folders named `name`; returns all at the shallowest depth.
fn nearest_folders(base: &Path, name: &str) -> Vec<PathBuf> {
    let mut queue = VecDeque::from([(base.to_path_buf(), 0usize)]);
    let mut found: Vec<PathBuf> = Vec::new();
    let mut found_depth = usize::MAX;
    while let Some((dir, depth)) = queue.pop_front() {
        if depth > found_depth {
            break;
        }
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        let mut children: Vec<PathBuf> = entries.flatten().map(|e| e.path()).filter(|p| p.is_dir()).collect();
        children.sort();
        for child in children {
            if child.file_name().is_some_and(|n| n == name) && depth + 1 <= found_depth {
                found_depth = depth + 1;
                found.push(child.clone());
            }
            queue.push_back((child, depth + 1));
        }
    }
    found
}

/// The package folder of the current directory, when it's inside src/main/java below the base package.
fn current_package_dir(project: &Project) -> Option<PathBuf> {
    let cwd = std::env::current_dir().ok()?.canonicalize().ok()?;
    let main = project.java_main().canonicalize().ok()?;
    let base = project.base_dir().canonicalize().ok();
    if cwd.starts_with(&main) && Some(&cwd) != base.as_ref() && cwd != main {
        Some(cwd)
    } else {
        None
    }
}

/// The nearest `*Module.java` with `@Module`, from `start` up to the base package, else AppModule.
/// Whether `dir` itself holds a @Module class.
fn has_module(dir: &Path) -> bool {
    std::fs::read_dir(dir).is_ok_and(|entries| {
        entries.flatten().map(|e| e.path()).any(|p| {
            p.file_name().is_some_and(|n| n.to_string_lossy().ends_with("Module.java"))
                && std::fs::read_to_string(&p).is_ok_and(|s| s.contains("@Module"))
        })
    })
}

pub(super) fn nearest_module(project: &Project, start: &Path) -> Option<PathBuf> {
    let base = project.base_dir();
    let mut dir = Some(start.to_path_buf());
    while let Some(d) = dir {
        if let Ok(entries) = std::fs::read_dir(&d) {
            let mut modules: Vec<PathBuf> = entries
                .flatten()
                .map(|e| e.path())
                .filter(|p| p.file_name().is_some_and(|n| n.to_string_lossy().ends_with("Module.java")))
                .filter(|p| std::fs::read_to_string(p).is_ok_and(|s| s.contains("@Module")))
                .collect();
            modules.sort();
            if let Some(first) = modules.into_iter().next() {
                return Some(first);
            }
        }
        if d == base || !d.starts_with(&base) {
            break;
        }
        dir = d.parent().map(Path::to_path_buf);
    }
    let app = project.root_module_file();
    app.is_file().then_some(app)
}

/// `text` with each whole-word `word` replaced.
fn replace_word(text: &str, word: &str, with: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(at) = rest.find(word) {
        let before = rest[..at].chars().next_back();
        let after = rest[at + word.len()..].chars().next();
        let ident = |c: Option<char>| c.is_some_and(|c| c.is_alphanumeric() || c == '_');
        out.push_str(&rest[..at]);
        out.push_str(if ident(before) || ident(after) { word } else { with });
        rest = &rest[at + word.len()..];
    }
    out.push_str(rest);
    out
}

pub fn next_migration_version(dir: &Path) -> u32 {
    let mut max = 0;
    if let Ok(entries) = std::fs::read_dir(dir) {
        for e in entries.flatten() {
            let name = e.file_name().to_string_lossy().to_string();
            if let Some(rest) = name.strip_prefix('V') {
                if let Some((v, _)) = rest.split_once("__") {
                    if let Ok(n) = v.parse::<u32>() {
                        max = max.max(n);
                    }
                }
            }
        }
    }
    max + 1
}

fn exception_status(name: &str) -> &'static str {
    let k = names::kebab(name);
    if k.contains("not-found") {
        "404"
    } else if k.contains("conflict") || k.contains("already-exists") || k.contains("duplicate") {
        "409"
    } else if k.contains("unauthorized") || k.contains("unauthenticated") {
        "401"
    } else if k.contains("forbidden") || k.contains("denied") {
        "403"
    } else {
        "400"
    }
}

pub(crate) fn check_clean_tree(project: &Project) -> Result<()> {
    let Ok(out) = Command::new("git").arg("status").arg("--porcelain").current_dir(&project.root).output() else {
        return Ok(());
    };
    if out.status.success() && !out.stdout.is_empty() {
        bail!("the git working tree has uncommitted changes. Commit or stash them so this change is easy to review, or pass --force.");
    }
    Ok(())
}

// ---------------------------------------------------------------- access (ADR 0015)

/// Whether `marlin add security` ran, so new controllers default to signed-in callers.
/// Whether `marlin add postgres` has run: the app has marlin-data.
fn uses_client(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts")).is_ok_and(|b| b.contains("dev.blackmarlin:marlin-client"))
}

/// The environment variable holding a client's URL: `payments-api` reads PAYMENTS_API_URL.
fn client_env(key: &str) -> String {
    format!("{}_URL", key.to_uppercase().replace('-', "_"))
}

/// `marlin.clients.<key>` in application.yml and its URL in .env.example, unless already there.
fn client_settings(project: &Project, key: &str) -> Result<Vec<(PathBuf, String)>> {
    let env = client_env(key);
    let marker = format!("client-{key}");
    let mut edits = Vec::new();
    let yml = project.resources().join("application.yml");
    let text = std::fs::read_to_string(&yml).unwrap_or_default();
    if !crate::yaml::flatten(&text).contains_key(&format!("marlin.clients.{key}.url")) {
        let block = format!(
            "marlin:\n  clients:\n    {key}:\n      url: ${{{env}:http://localhost:6276}}\n      # Per attempt; calls that are safe to repeat are retried on 429, 502, 503, 504 and failed connections.\n      timeout: 10s\n      retries: 2\n"
        );
        edits.push((yml, crate::capabilities::merge_yaml(&text, &block, &marker)));
    }
    let example = project.root.join(".env.example");
    let text = std::fs::read_to_string(&example).unwrap_or_default();
    if !text.lines().any(|l| l.starts_with(&format!("{env}="))) {
        edits.push((example, format!("{}\n\n# marlin:{marker}:start\n# The {key} service.\n{env}=http://localhost:6276\n# marlin:{marker}:end\n", text.trim_end())));
    }
    Ok(edits)
}

/// The other app of this workspace named `key`, such as apps/catalog for `marlin g client catalog`.
fn workspace_app(project: &Project, key: &str) -> Option<Project> {
    let dir = project.workspace.as_ref()?.join("apps").join(key);
    let same = dir.canonicalize().ok()? == project.root.canonicalize().unwrap_or_else(|_| project.root.clone());
    if same || !dir.join(crate::project::PROJECT_FILE).is_file() {
        return None;
    }
    Project::load(&dir).ok().filter(|app| !app.library)
}

/// A client of another app in the workspace: `service: <key>` in application.yml, which
/// `marlin dev`, a discovery module or Kubernetes resolves, and an address in the test profile
/// so the app starts in tests that don't call it. No URL goes in .env.example.
fn sibling_client_settings(project: &Project, key: &str, app: &Project) -> Result<Vec<(PathBuf, String)>> {
    let marker = format!("client-{key}");
    let mut edits = Vec::new();
    let yml = project.resources().join("application.yml");
    let text = std::fs::read_to_string(&yml).unwrap_or_default();
    let flat = crate::yaml::flatten(&text);
    if !["url", "urls", "service"].iter().any(|k| flat.contains_key(&format!("marlin.clients.{key}.{k}"))) {
        let block = format!(
            "marlin:\n  clients:\n    {key}:\n      # The {key} app of this workspace, found by name: marlin dev, a discovery module or Kubernetes.\n      service: {key}\n      # Per attempt; calls that are safe to repeat are retried on 429, 502, 503, 504 and failed connections.\n      timeout: 10s\n      retries: 2\n"
        );
        edits.push((yml, crate::capabilities::merge_yaml(&text, &block, &marker)));
    }
    let test_yml = project.resources().join("application-test.yml");
    let text = std::fs::read_to_string(&test_yml).unwrap_or_default();
    if !crate::yaml::flatten(&text).keys().any(|k| k.starts_with(&format!("marlin.discovery.services.{key}"))) {
        let port = crate::run::app_port(app, Some("dev"));
        let block = format!(
            "marlin:\n  discovery:\n    services:\n      # Tests don't run {key}. One that calls it points this at a StubServer.\n      {key}: [http://localhost:{port}]\n"
        );
        edits.push((test_yml, crate::capabilities::merge_yaml(&text, &block, &marker)));
    }
    Ok(edits)
}

fn has_postgres(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts")).is_ok_and(|b| b.contains("dev.blackmarlin:marlin-data"))
}

fn has_security(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts")).is_ok_and(|b| b.contains("// marlin:security"))
}

/// Whether the root module's `@Authenticated` makes signed-in callers the app's default (ADR 0034).
pub fn has_auth_default(project: &Project) -> bool {
    let root = project.root_module_file();
    std::fs::read_to_string(root).is_ok_and(|text| {
        let before = &text[..module_annotation(&text).unwrap_or(text.len())];
        before.lines().any(|l| l.trim() == "@Authenticated")
    })
}

/// [`with_access`] for this app: with the app default, a new controller carries no access line,
/// since routes without one already need a signed-in caller; its test still signs in.
fn access_for(project: &Project, source: &str, secured: bool) -> String {
    if secured && has_auth_default(project) { with_default_access(source) } else { with_access(source, secured) }
}

fn with_default_access(source: &str) -> String {
    let mut out = source.to_string();
    for what in ["routes", "rpcs"] {
        out = out.replace(
            &format!("// Who may call these {what}: @Public, @Authenticated, @Roles(...) or @Permission(...).\n{{{{access}}}}\n"),
            &format!("// Who may call these {what}: signed-in callers, the app's default (@Authenticated on AppModule).\n\
                      // @Public, @Roles(...) or @Permission(...) here or on a method changes that.\n"),
        );
    }
    with_access(&out.replace("{{access}}\n", ""), true)
}

/// Fills the access placeholders: routes are denied by default, so a new controller starts
/// `@Authenticated` once the app has security and `@Public` before that; its test signs in a
/// test user when the routes need one.
fn with_access(source: &str, secured: bool) -> String {
    let mut out = source.to_string();
    if out.contains("{{access}}") {
        let (annotation, fqn) = if secured {
            ("@Authenticated", "dev.blackmarlin.annotations.Authenticated")
        } else {
            ("@Public", "dev.blackmarlin.annotations.Public")
        };
        out = add_import(&out.replace("{{access}}", annotation), fqn);
    }
    if out.contains("{{testUser}}\n") {
        out = if secured {
            add_import(&out.replace("{{testUser}}\n", "@WithUser\n"), "dev.blackmarlin.testing.WithUser")
        } else {
            out.replace("{{testUser}}\n", "")
        };
    }
    out
}

// ---------------------------------------------------------------- editing @Module

fn package_line(source: &str) -> Option<String> {
    source.lines().find_map(|l| l.trim().strip_prefix("package ").map(|p| p.trim_end_matches(';').trim().to_string()))
}

/// Where the file's @Module annotation starts: not a mention in a comment or string, such as a
/// Javadoc's `{@code @Module(imports = ...)}`, nor a longer name such as `@ModuleInfo`.
pub(crate) fn module_annotation(source: &str) -> Option<usize> {
    let bytes = source.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'/' if bytes.get(i + 1) == Some(&b'/') => i = source[i..].find('\n').map_or(bytes.len(), |n| i + n),
            b'/' if bytes.get(i + 1) == Some(&b'*') => i = source[i + 2..].find("*/").map_or(bytes.len(), |n| i + 2 + n + 2),
            b'"' => {
                i += 1;
                while i < bytes.len() && bytes[i] != b'"' {
                    i += if bytes[i] == b'\\' { 2 } else { 1 };
                }
                i += 1;
            }
            b'@' if source[i..].starts_with("@Module")
                && !bytes.get(i + 7).is_some_and(|c| c.is_ascii_alphanumeric() || *c == b'_') =>
            {
                return Some(i);
            }
            _ => i += 1,
        }
    }
    None
}

/// Adds `Class.class` to `key` in the file's @Module annotation, plus an import if needed.
/// Returns `None` when it's already there.
pub fn register(source: &str, key: &str, simple: &str, fqn: &str, module_pkg: &str) -> Result<Option<String>> {
    let Some(at) = module_annotation(source) else { bail!("no @Module annotation found") };
    let after = at + "@Module".len();
    let entry = format!("{simple}.class");
    let mut updated = if source[after..].trim_start().starts_with('(') {
        let open = after + source[after..].find('(').unwrap_or(0);
        let close = matching(source, open, b'(', b')').context("unbalanced parentheses in @Module")?;
        let args = &source[open + 1..close];
        if contains_word(args, &entry) {
            return Ok(None);
        }
        let new_args = add_to_args(args, key, &entry);
        format!("{}{}{}", &source[..open + 1], new_args, &source[close..])
    } else {
        format!("{}({key} = {entry}){}", &source[..after], &source[after..])
    };
    updated = wrap_module(&updated);
    let class_pkg = fqn.rsplit_once('.').map(|(p, _)| p).unwrap_or("");
    if class_pkg != module_pkg && !updated.contains(&format!("import {fqn};")) {
        updated = add_import(&updated, fqn);
    }
    Ok(Some(updated))
}

/// The widest line [`register`] leaves in an @Module annotation.
const MODULE_WIDTH: usize = 100;

/// Keeps an @Module annotation readable: when a line in it is longer than [`MODULE_WIDTH`], each
/// key goes on its own line, and a list that's still too long goes one class per line. An
/// annotation that fits, or that has comments inside, is left as it is.
fn wrap_module(source: &str) -> String {
    let unchanged = || source.to_string();
    let Some(at) = module_annotation(source) else { return unchanged() };
    let after = at + "@Module".len();
    if !source[after..].trim_start().starts_with('(') {
        return unchanged();
    }
    let open = after + source[after..].find('(').unwrap_or(0);
    let Some(close) = matching(source, open, b'(', b')') else { return unchanged() };
    let line_start = source[..at].rfind('\n').map_or(0, |i| i + 1);
    let line_end = source[close..].find('\n').map_or(source.len(), |i| close + i);
    if source[line_start..line_end].lines().all(|l| l.chars().count() <= MODULE_WIDTH) {
        return unchanged();
    }
    let args = &source[open + 1..close];
    let indent = &source[line_start..at];
    if args.contains("//") || args.contains("/*") || !indent.trim().is_empty() {
        return unchanged();
    }
    let inner = format!("{indent}    ");
    let tidy = |s: &str| s.split_whitespace().collect::<Vec<_>>().join(" ");
    let mut keys = Vec::new();
    for (a, b) in top_level_items(args) {
        let Some((key, value)) = args[a..b].split_once('=') else { return unchanged() };
        let (key, value) = (key.trim(), value.trim());
        let classes: Option<Vec<String>> = value
            .strip_prefix('{')
            .and_then(|v| v.strip_suffix('}'))
            .map(|list| top_level_items(list).iter().map(|&(x, y)| tidy(&list[x..y])).collect());
        let one_line = match &classes {
            Some(classes) => format!("{key} = {{{}}}", classes.join(", ")),
            None => format!("{key} = {}", tidy(value)),
        };
        match classes {
            Some(classes) if inner.len() + one_line.len() + 1 > MODULE_WIDTH => {
                let mut lines = format!("{inner}{key} = {{\n");
                for class in classes {
                    lines.push_str(&format!("{inner}    {class},\n"));
                }
                lines.push_str(&format!("{inner}}}"));
                keys.push(lines);
            }
            _ => keys.push(format!("{inner}{one_line}")),
        }
    }
    format!("{}(\n{}\n{indent}){}", &source[..after], keys.join(",\n"), &source[close + 1..])
}

/// The reverse of [`register`]: `source` without `simple.class` in the @Module's `key` list, and
/// without `import fqn;`. None when the class isn't listed there.
pub fn unregister(source: &str, key: &str, simple: &str, fqn: &str) -> Option<String> {
    let at = module_annotation(source)?;
    let after = at + "@Module".len();
    if !source[after..].trim_start().starts_with('(') {
        return None;
    }
    let open = after + source[after..].find('(')?;
    let close = matching(source, open, b'(', b')')?;
    let args = &source[open + 1..close];
    let entry = format!("{simple}.class");
    let (start, end) = value_of(args, key)?;
    let value = &args[start..end];
    let new_value = if value.starts_with('{') {
        let inner = &value[1..value.len() - 1];
        let items = top_level_items(inner);
        let i = items.iter().position(|&(a, b)| inner[a..b].trim() == entry)?;
        let (cut_from, cut_to) = if i + 1 < items.len() {
            (items[i].0, items[i + 1].0)
        } else if i > 0 {
            (items[i - 1].1, items[i].1)
        } else {
            (0, inner.len())
        };
        format!("{{{}{}}}", &inner[..cut_from], &inner[cut_to..])
    } else if value.trim() == entry {
        "{}".to_string()
    } else {
        return None;
    };
    let mut updated = format!("{}{}{}{}{}", &source[..open + 1], &args[..start], new_value, &args[end..], &source[close..]);
    let import = format!("import {fqn};");
    if let Some(line) = updated.lines().find(|l| l.trim() == import).map(str::to_string) {
        updated = updated.replacen(&format!("{line}\n"), "", 1);
    }
    Some(updated)
}

/// Where the value of `key = ...` is in @Module's arguments: from its first character to the end
/// of the value (the closing brace of a list).
fn value_of(args: &str, key: &str) -> Option<(usize, usize)> {
    let bytes = args.as_bytes();
    let mut depth = 0i32;
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'(' | b'{' => depth += 1,
            b')' | b'}' => depth -= 1,
            b'"' => {
                i += 1;
                while i < bytes.len() && bytes[i] != b'"' {
                    i += 1;
                }
            }
            _ if depth == 0 && args[i..].starts_with(key) && (i == 0 || !is_ident(bytes[i - 1])) => {
                let rest = &args[i + key.len()..];
                let trimmed = rest.trim_start();
                if !rest.is_empty() && !is_ident(rest.as_bytes()[0]) && trimmed.starts_with('=') {
                    let value_start = i + key.len() + (rest.len() - trimmed.len()) + 1;
                    let v = value_start + (args[value_start..].len() - args[value_start..].trim_start().len());
                    if bytes.get(v) == Some(&b'{') {
                        return Some((v, matching(args, v, b'{', b'}')? + 1));
                    }
                    let end = top_level_end(args, v);
                    return Some((v, v + args[v..end].trim_end().len()));
                }
            }
            _ => {}
        }
        i += 1;
    }
    None
}

/// The spans of the comma-separated items at the top level of `s`, each trimmed.
fn top_level_items(s: &str) -> Vec<(usize, usize)> {
    let mut items = Vec::new();
    let mut from = 0;
    loop {
        let end = top_level_end(s, from);
        let raw = &s[from..end];
        let lead = raw.len() - raw.trim_start().len();
        if !raw.trim().is_empty() {
            items.push((from + lead, from + lead + raw.trim().len()));
        }
        if end >= s.len() {
            return items;
        }
        from = end + 1;
    }
}

fn add_to_args(args: &str, key: &str, entry: &str) -> String {
    let bytes = args.as_bytes();
    let mut depth = 0i32;
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'(' | b'{' => depth += 1,
            b')' | b'}' => depth -= 1,
            b'"' => {
                i += 1;
                while i < bytes.len() && bytes[i] != b'"' {
                    i += 1;
                }
            }
            _ if depth == 0 && args[i..].starts_with(key) && (i == 0 || !is_ident(bytes[i - 1])) => {
                let rest = &args[i + key.len()..];
                let trimmed = rest.trim_start();
                if !rest.is_empty() && !is_ident(rest.as_bytes()[0]) && trimmed.starts_with('=') {
                    let value_start = i + key.len() + (rest.len() - trimmed.len()) + 1;
                    let ws = args[value_start..].len() - args[value_start..].trim_start().len();
                    let v = value_start + ws;
                    if args.as_bytes().get(v) == Some(&b'{') {
                        let close = matching(args, v, b'{', b'}').unwrap_or(args.len() - 1);
                        let inner = &args[v + 1..close];
                        let body = inner.trim_end();
                        let insert = if inner.trim().is_empty() {
                            entry.to_string()
                        } else if body.contains('\n') {
                            // One class per line: the new one goes on its own line, in the list's style.
                            let last = body.rsplit('\n').next().unwrap_or_default();
                            let indent = &last[..last.len() - last.trim_start().len()];
                            match body.strip_suffix(',') {
                                Some(_) => format!("{body}\n{indent}{entry},"),
                                None => format!("{body},\n{indent}{entry}"),
                            }
                        } else {
                            format!("{body}, {entry}")
                        };
                        let tail_ws = &inner[inner.trim_end().len()..];
                        return format!("{}{{{}{}}}{}", &args[..v], insert, if inner.trim().is_empty() { "" } else { tail_ws }, &args[close + 1..]);
                    }
                    let end = top_level_end(args, v);
                    let value = args[v..end].trim_end();
                    return format!("{}{{{value}, {entry}}}{}", &args[..v], &args[v + value.len()..]);
                }
            }
            _ => {}
        }
        i += 1;
    }
    if args.trim().is_empty() {
        return format!("{key} = {entry}");
    }
    let body = args.trim_end();
    let trailing = &args[body.len()..];
    if args.contains('\n') {
        format!("{body},\n    {key} = {entry}{trailing}")
    } else {
        format!("{body}, {key} = {entry}{trailing}")
    }
}

fn top_level_end(s: &str, from: usize) -> usize {
    let bytes = s.as_bytes();
    let mut depth = 0i32;
    for (i, &b) in bytes.iter().enumerate().skip(from) {
        match b {
            b'(' | b'{' => depth += 1,
            b')' | b'}' => depth -= 1,
            b',' if depth == 0 => return i,
            _ => {}
        }
    }
    bytes.len()
}

fn matching(s: &str, open: usize, o: u8, c: u8) -> Option<usize> {
    let bytes = s.as_bytes();
    let mut depth = 0i32;
    let mut i = open;
    while i < bytes.len() {
        let b = bytes[i];
        if b == b'"' {
            i += 1;
            while i < bytes.len() && bytes[i] != b'"' {
                i += 1;
            }
        } else if b == o {
            depth += 1;
        } else if b == c {
            depth -= 1;
            if depth == 0 {
                return Some(i);
            }
        }
        i += 1;
    }
    None
}

fn is_ident(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_' || b == b'$'
}

fn contains_word(haystack: &str, needle: &str) -> bool {
    haystack.match_indices(needle).any(|(i, _)| i == 0 || !is_ident(haystack.as_bytes()[i - 1]))
}

/// `source` with `private static final Logger log` at the top of its class, for `--log`. None for
/// what doesn't do work (records, enums, interfaces, modules, exceptions) or already has a logger.
fn with_logger(source: &str) -> Option<String> {
    if source.contains("LoggerFactory") || source.lines().any(|l| l.trim_start().starts_with("@Module")) {
        return None;
    }
    let lines: Vec<&str> = source.lines().collect();
    let (at, name) = lines.iter().enumerate().find_map(|(i, l)| {
        let rest = l.strip_prefix("public ").unwrap_or(l);
        let rest = rest.strip_prefix("final ").unwrap_or(rest);
        let rest = rest.strip_prefix("abstract ").unwrap_or(rest);
        let name: String = rest.strip_prefix("class ")?.chars().take_while(|c| c.is_alphanumeric() || *c == '_').collect();
        (!name.is_empty()).then_some((i, name))
    })?;
    if name.ends_with("Exception") || lines[at].contains("Exception ") {
        return None;
    }
    let open = (at..lines.len()).find(|&i| lines[i].trim_end().ends_with('{'))?;
    let mut out: Vec<String> = lines.iter().map(|l| l.to_string()).collect();
    let field = format!("    private static final Logger log = LoggerFactory.getLogger({name}.class);");
    let empty_body = lines.get(open + 1).is_some_and(|l| l.trim() == "}");
    if empty_body {
        out.insert(open + 1, field);
    } else if lines.get(open + 1).is_some_and(|l| l.trim().is_empty()) {
        out.insert(open + 1, String::new());
        out.insert(open + 2, field);
    } else {
        out.insert(open + 1, field);
        out.insert(open + 2, String::new());
    }
    let mut joined = out.join("\n");
    if source.ends_with('\n') {
        joined.push('\n');
    }
    Some(add_import(&add_import(&joined, "org.slf4j.Logger"), "org.slf4j.LoggerFactory"))
}

pub fn add_import(source: &str, fqn: &str) -> String {
    let line = format!("import {fqn};");
    let lines: Vec<&str> = source.lines().collect();
    let last_import = lines.iter().rposition(|l| l.trim_start().starts_with("import "));
    let package = lines.iter().position(|l| l.trim_start().starts_with("package "));
    let mut out: Vec<String> = lines.iter().map(|l| l.to_string()).collect();
    match (last_import, package) {
        (Some(i), _) => {
            // Keep imports sorted where they already are.
            let mut at = i + 1;
            if let Some(first) = lines.iter().position(|l| l.trim_start().starts_with("import ")) {
                at = (first..=i).find(|&j| lines[j].trim() > line.as_str() && !lines[j].contains("import static")).unwrap_or(i + 1);
            }
            out.insert(at, line);
        }
        (None, Some(p)) => {
            out.insert(p + 1, String::new());
            out.insert(p + 2, line);
        }
        (None, None) => out.insert(0, line),
    }
    let mut joined = out.join("\n");
    if source.ends_with('\n') {
        joined.push('\n');
    }
    joined
}

/// Puts a Java file's imports in order: static imports first, each group sorted with duplicates
/// dropped, and one blank line after the block. A file whose import block holds anything but
/// imports and blank lines is returned unchanged.
pub fn sort_imports(source: &str) -> String {
    let lines: Vec<&str> = source.lines().collect();
    let is_import = |l: &str| l.starts_with("import ");
    let (Some(first), Some(last)) = (lines.iter().position(|l| is_import(l)), lines.iter().rposition(|l| is_import(l))) else {
        return source.to_string();
    };
    if lines[first..=last].iter().any(|l| !l.trim().is_empty() && !is_import(l)) {
        return source.to_string();
    }
    let mut statics: Vec<&str> = lines[first..=last].iter().copied().filter(|l| l.starts_with("import static ")).collect();
    let mut others: Vec<&str> = lines[first..=last].iter().copied().filter(|l| is_import(l) && !l.starts_with("import static ")).collect();
    for group in [&mut statics, &mut others] {
        group.sort();
        group.dedup();
    }
    let mut out: Vec<&str> = lines[..first].to_vec();
    out.extend(&statics);
    if !statics.is_empty() && !others.is_empty() {
        out.push("");
    }
    out.extend(&others);
    let rest: Vec<&str> = lines[last + 1..].iter().copied().skip_while(|l| l.trim().is_empty()).collect();
    if !rest.is_empty() {
        out.push("");
    }
    out.extend(rest);
    let mut joined = out.join("\n");
    if source.ends_with('\n') {
        joined.push('\n');
    }
    joined
}

// ---------------------------------------------------------------- AGENTS.md

/// Rewrites the module list between the marlin markers in AGENTS.md.
pub fn update_agents_md(project: &Project) -> Result<()> {
    let file = project.root.join("AGENTS.md");
    let Ok(text) = std::fs::read_to_string(&file) else { return Ok(()) };
    let (start, end) = ("<!-- marlin:modules:start -->", "<!-- marlin:modules:end -->");
    let (Some(s), Some(e)) = (text.find(start), text.find(end)) else { return Ok(()) };
    let mut modules = Vec::new();
    collect_modules(&project.java_main(), &mut modules);
    modules.sort();
    let list: String = modules
        .iter()
        .map(|p| {
            let source = std::fs::read_to_string(p).unwrap_or_default();
            let pkg = package_line(&source).unwrap_or_default();
            let name = p.file_stem().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
            format!("- `{name}` (`{pkg}`)\n")
        })
        .collect();
    let updated = format!("{}{start}\n{list}{}", &text[..s], &text[e..]);
    std::fs::write(&file, updated)?;
    Ok(())
}

fn collect_modules(dir: &Path, out: &mut Vec<PathBuf>) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    for e in entries.flatten() {
        let p = e.path();
        if p.is_dir() {
            collect_modules(&p, out);
        } else if p.file_name().is_some_and(|n| n.to_string_lossy().ends_with("Module.java"))
            && std::fs::read_to_string(&p).is_ok_and(|s| s.contains("@Module"))
        {
            out.push(p);
        }
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn sort_imports_puts_statics_first_and_leaves_a_line_before_the_class() {
        let java = "package a;\n\nimport dev.x.Y;\nimport com.b.C;\nimport static org.Z.z;\nimport com.b.C;\n/** Doc. */\nclass A {}\n";
        assert_eq!(
            super::sort_imports(java),
            "package a;\n\nimport static org.Z.z;\n\nimport com.b.C;\nimport dev.x.Y;\n\n/** Doc. */\nclass A {}\n"
        );
        let mixed = "package a;\n\nimport b.B;\nclass Odd {}\nimport a.A;\n";
        assert_eq!(super::sort_imports(mixed), mixed, "anything but imports in the block leaves the file alone");
        assert_eq!(super::sort_imports("package a;\n\nclass A {}\n"), "package a;\n\nclass A {}\n");
    }

    #[test]
    fn unregister_takes_a_module_out_of_imports() {
        let app = "package a;\n\nimport a.b.B;\nimport a.c.C;\nimport dev.blackmarlin.annotations.Module;\n\n@Module(imports = {A.class, B.class, C.class})\nclass App {}\n";
        let middle = super::unregister(app, "imports", "B", "a.b.B").unwrap();
        assert!(middle.contains("@Module(imports = {A.class, C.class})") && !middle.contains("import a.b.B;"), "{middle}");
        let last = super::unregister(app, "imports", "C", "a.c.C").unwrap();
        assert!(last.contains("@Module(imports = {A.class, B.class})") && !last.contains("import a.c.C;"), "{last}");
        let first = super::unregister(app, "imports", "A", "a.A").unwrap();
        assert!(first.contains("@Module(imports = {B.class, C.class})"), "{first}");

        let only = "@Module(imports = {B.class})\nclass App {}\n";
        assert!(super::unregister(only, "imports", "B", "a.b.B").unwrap().contains("@Module(imports = {})"));
        let single = "@Module(imports = B.class, exports = X.class)\nclass App {}\n";
        assert!(super::unregister(single, "imports", "B", "a.b.B").unwrap().contains("@Module(imports = {}, exports = X.class)"));
        let lines = "@Module(imports = {\n    A.class,\n    B.class,\n})\nclass App {}\n";
        assert_eq!(super::unregister(lines, "imports", "B", "a.b.B").unwrap(), "@Module(imports = {\n    A.class,\n})\nclass App {}\n");
        assert!(super::unregister(app, "imports", "D", "a.D").is_none());
        assert!(super::unregister(app, "imports", "BB", "a.BB").is_none(), "whole names only");
    }

    #[test]
    fn controllers_say_who_may_call_them() {
        let controller = "package a;\n\nimport dev.blackmarlin.annotations.Controller;\n\n{{access}}\n@Controller(\"/x\")\nclass X {}\n";
        let open = super::with_access(controller, false);
        assert!(open.contains("@Public\n@Controller") && open.contains("import dev.blackmarlin.annotations.Public;"), "{open}");
        let secured = super::with_access(controller, true);
        assert!(secured.contains("@Authenticated\n@Controller") && secured.contains("import dev.blackmarlin.annotations.Authenticated;"));

        let test = "package a;\n\nimport dev.blackmarlin.testing.MarlinTest;\n\n{{testUser}}\n@MarlinTest(AppModule.class)\nclass XTest {}\n";
        assert!(super::with_access(test, false).contains("\n\n@MarlinTest"));
        let signed_in = super::with_access(test, true);
        assert!(signed_in.contains("@WithUser\n@MarlinTest") && signed_in.contains("import dev.blackmarlin.testing.WithUser;"));
    }

    #[test]
    fn with_the_app_default_a_controller_carries_no_access_line() {
        let controller = format!("package a;\n\nimport dev.blackmarlin.annotations.Controller;\n\n{}\n@Controller(\"/x\")\nclass X {{}}\n",
            "// Who may call these routes: @Public, @Authenticated, @Roles(...) or @Permission(...).\n{{access}}");
        let out = super::with_default_access(&controller);
        assert!(out.contains("signed-in callers, the app's default (@Authenticated on AppModule).\n\
            // @Public, @Roles(...) or @Permission(...) here or on a method changes that.\n@Controller"), "{out}");
        assert!(!out.contains("{{access}}") && !out.contains("import dev.blackmarlin.annotations.Authenticated;"), "{out}");
        let test = "package a;\n\nimport dev.blackmarlin.testing.MarlinTest;\n\n{{testUser}}\n@MarlinTest(AppModule.class)\nclass XTest {}\n";
        assert!(super::with_default_access(test).contains("@WithUser\n@MarlinTest"), "the test still signs in");

        let root = std::env::temp_dir().join(format!("marlin-auth-default-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let project = crate::project::Project {
            root: root.clone(),
            name: "shop".into(),
            base_package: "com.acme.shop".into(),
            architecture: crate::arch::Arch::Feature,
            architecture_set: true,
            workspace: None,
            library: false,
        };
        let dir = project.java_main().join("com/acme/shop");
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("AppModule.java"), "package com.acme.shop;\n\n@Module(imports = A.class)\nfinal class AppModule {}\n").unwrap();
        assert!(!super::has_auth_default(&project));
        std::fs::write(dir.join("AppModule.java"), "package com.acme.shop;\n\n@Authenticated\n@Module(imports = A.class)\nfinal class AppModule {}\n").unwrap();
        assert!(super::has_auth_default(&project));
        assert!(!super::access_for(&project, &controller, true).contains("@Authenticated\n@Controller"));
        std::fs::remove_dir_all(&root).unwrap();
    }

    use super::*;

    #[test]
    fn adds_to_an_existing_array() {
        let src = "package a;\n\n@Module(providers = {A.class, B.class})\nfinal class M {}\n";
        let out = register(src, "providers", "C", "a.C", "a").unwrap().unwrap();
        assert!(out.contains("providers = {A.class, B.class, C.class}"), "{out}");
    }

    #[test]
    fn turns_a_single_value_into_an_array() {
        let src = "package a;\n@Module(imports = X.class)\nfinal class M {}\n";
        let out = register(src, "imports", "Y", "a.y.Y", "a").unwrap().unwrap();
        assert!(out.contains("imports = {X.class, Y.class}"), "{out}");
        assert!(out.contains("import a.y.Y;"), "{out}");
    }

    #[test]
    fn adds_a_missing_key_and_handles_bare_annotations() {
        let src = "package a;\n@Module(\n    controllers = C.class\n)\nfinal class M {}\n";
        let out = register(src, "providers", "S", "a.S", "a").unwrap().unwrap();
        assert!(out.contains("controllers = C.class,\n    providers = S.class\n)"), "{out}");
        let bare = register("package a;\n@Module\nfinal class M {}\n", "imports", "N", "a.n.N", "a").unwrap().unwrap();
        assert!(bare.contains("@Module(imports = N.class)"), "{bare}");
    }

    fn project(arch: &str) -> Project {
        project_in(arch, "")
    }

    /// A project in its own folder, so tests running in parallel don't share files.
    fn project_in(arch: &str, tag: &str) -> Project {
        let root = std::env::temp_dir().join(format!("marlin-gen-test-{arch}{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let base = root.join("src/main/java/com/acme/shop");
        std::fs::create_dir_all(&base).unwrap();
        std::fs::write(root.join("marlin.yml"), format!("name: shop\nbase-package: com.acme.shop\narchitecture: {arch}\n")).unwrap();
        std::fs::write(base.join("AppModule.java"), "package com.acme.shop;\n\n@Module\npublic final class AppModule {}\n").unwrap();
        Project::load(&root).unwrap()
    }

    #[test]
    fn log_gives_classes_that_do_work_a_logger() {
        let service = "package a;\n\nimport dev.blackmarlin.annotations.Injectable;\n\n@Injectable\npublic class PaymentsService {\n\n    public void pay() {\n    }\n}\n";
        let logged = with_logger(service).unwrap();
        assert!(logged.contains("import dev.blackmarlin.annotations.Injectable;\nimport org.slf4j.Logger;\nimport org.slf4j.LoggerFactory;\n"), "{logged}");
        assert!(logged.contains("public class PaymentsService {\n\n    private static final Logger log = LoggerFactory.getLogger(PaymentsService.class);\n\n    public void pay()"), "{logged}");
        assert!(with_logger(&logged).is_none(), "a second --log adds nothing");
        assert!(with_logger("package a;\n\npublic record Payment(String id) {\n}\n").is_none());
        assert!(with_logger("package a;\n\npublic interface Payments {\n}\n").is_none());
        assert!(with_logger("package a;\n\n@Module(providers = X.class)\npublic final class PaymentsModule {\n}\n").is_none());
        assert!(with_logger("package a;\n\npublic class PaymentNotFoundException extends HttpStatusException {\n}\n").is_none());
    }

    #[test]
    fn register_wraps_a_module_line_that_grows_too_long() {
        let src = "package a;\n\n@Module(imports = {DatabaseModule.class, KafkaModule.class}, controllers = ProductsController.class)\nfinal class M {}\n";
        let out = register(src, "providers", "ProductsService", "a.ProductsService", "a").unwrap().unwrap();
        assert!(out.contains("@Module(\n    imports = {DatabaseModule.class, KafkaModule.class},\n    controllers = ProductsController.class,\n    providers = ProductsService.class\n)\nfinal class M {}"), "{out}");
        assert!(out.lines().all(|l| l.len() <= MODULE_WIDTH), "{out}");

        // A list too long for one line goes one class per line, and the next class joins it there.
        let many: Vec<String> = (1..=8).map(|i| format!("FeatureNumber{i}Module.class")).collect();
        let src = format!("package a;\n\n@Module(imports = {{{}}})\nfinal class M {{}}\n", many.join(", "));
        let out = register(&src, "imports", "Last", "a.Last", "a").unwrap().unwrap();
        assert!(out.contains("@Module(\n    imports = {\n        FeatureNumber1Module.class,\n"), "{out}");
        assert!(out.contains("        Last.class,\n    }\n)\nfinal class M {}"), "{out}");
        let again = register(&out, "imports", "More", "a.More", "a").unwrap().unwrap();
        assert!(again.contains("        Last.class,\n        More.class,\n    }\n)"), "{again}");
        assert!(!again.contains(",,"), "{again}");
        let back = super::unregister(&again, "imports", "More", "a.More").unwrap();
        assert_eq!(back, out, "unregister undoes it");

        // A short annotation stays on one line.
        let out = register("package a;\n@Module(imports = X.class)\nfinal class M {}\n", "providers", "S", "a.S", "a").unwrap().unwrap();
        assert!(out.contains("@Module(imports = X.class, providers = S.class)\n"), "{out}");
    }

    #[test]
    fn register_skips_module_mentions_in_comments() {
        let source = "package com.acme.auth;\n\nimport dev.blackmarlin.annotations.Module;\n\n\
            /** Apps import it with {@code @Module(imports = AuthModule.class)}. // @Module */\n\
            @ModuleInfo(\"@Module(\")\n@Module(providers = AuthService.class)\npublic final class AuthModule {\n}\n";
        let updated = register(source, "controllers", "TokensController", "com.acme.auth.tokens.TokensController", "com.acme.auth")
            .unwrap()
            .unwrap();
        assert!(updated.contains("{@code @Module(imports = AuthModule.class)}"), "{updated}");
        assert!(updated.contains("@Module(providers = AuthService.class, controllers = TokensController.class)"), "{updated}");
        let back = unregister(&updated, "controllers", "TokensController", "com.acme.auth.tokens.TokensController").unwrap();
        assert!(back.contains("@Module(providers = AuthService.class"), "{back}");
        assert!(!back.contains("TokensController"), "{back}");
    }

    fn args(name: &str, path: Option<&str>) -> GenerateArgs {
        GenerateArgs { name: name.into(), path: path.map(Into::into), dry_run: true, force: true, ..Default::default() }
    }

    #[test]
    fn a_mapper_maps_two_records_both_ways_in_their_module() {
        let p = project_in("layer", "-mapper");
        let orders = p.java_main().join("com/acme/shop/orders");
        std::fs::create_dir_all(orders.join("entity")).unwrap();
        std::fs::create_dir_all(orders.join("dto")).unwrap();
        std::fs::write(orders.join("OrdersModule.java"), "package com.acme.shop.orders;\n\n@Module\npublic final class OrdersModule {}\n").unwrap();
        std::fs::write(orders.join("entity/Order.java"),
            "package com.acme.shop.orders.entity;\n\n@Table(\"orders\")\npublic record Order(@Id UUID id, String customerEmail,\n        @Default(\"0\") BigDecimal total, @Version long version) {\n}\n").unwrap();
        std::fs::write(orders.join("dto/OrderView.java"),
            "package com.acme.shop.orders.dto;\n\npublic record OrderView(UUID id, String customerEmail, BigDecimal total) {\n}\n").unwrap();
        let mut a = args("order", None);
        a.from = Some("Order".into());
        a.to = Some("OrderView".into());
        let planned = super::plan(&p, Kind::Mapper, &a).unwrap();
        let mapper = file(&planned, &p, "orders/OrderMapper.java");
        assert!(mapper.starts_with("package com.acme.shop.orders;\n\nimport com.acme.shop.orders.dto.OrderView;\n\
            import com.acme.shop.orders.entity.Order;\nimport dev.blackmarlin.annotations.Mapper;\nimport dev.blackmarlin.annotations.Mapping;\n"), "{mapper}");
        assert!(mapper.contains("@Mapper\npublic interface OrderMapper {\n\n    OrderView toOrderView(Order order);\n\n"), "{mapper}");
        assert!(mapper.contains("    // Not in OrderView, so left empty: map it with from = \"...\", or remove this method.\n\
            \x20   @Mapping(target = \"version\", ignore = true)\n    Order toOrder(OrderView orderView);\n}\n"), "{mapper}");
        assert!(mapper.lines().all(|l| l.len() <= 100), "{mapper}");
        let test = planned.files.iter().find(|(path, _)| path.ends_with("orders/OrderMapperTest.java")).map(|(_, c)| c.as_str()).unwrap();
        assert!(test.contains("private final OrderMapper mapper = new OrderMapper_Impl();") && test.contains("assertNull(mapper.toOrder(null));"), "{test}");
        assert_eq!((planned.registrations[0].key, planned.registrations[0].class_simple.as_str()), ("providers", "OrderMapper"));

        let mut missing = args("order", None);
        missing.from = Some("Order".into());
        assert!(super::plan(&p, Kind::Mapper, &missing).err().unwrap().to_string().contains("--to OrderView"));
        missing.to = Some("Receipt".into());
        assert!(super::plan(&p, Kind::Mapper, &missing).err().unwrap().to_string().contains("no record named Receipt"));
        missing.to = Some("Order".into());
        assert!(super::plan(&p, Kind::Mapper, &missing).err().unwrap().to_string().contains("--from and --to are both Order"));
    }

    #[test]
    fn an_admin_screen_sits_with_the_module_that_provides_the_repository() {
        let p = project_in("layer", "-admin");
        let orders = p.java_main().join("com/acme/shop/orders");
        std::fs::create_dir_all(orders.join("entity")).unwrap();
        std::fs::create_dir_all(orders.join("repository")).unwrap();
        std::fs::write(orders.join("OrdersModule.java"),
            "package com.acme.shop.orders;\n\n@Module(providers = OrdersRepository.class)\npublic final class OrdersModule {}\n").unwrap();
        std::fs::write(orders.join("entity/Order.java"), "package com.acme.shop.orders.entity;\n\n@Table(\"orders\")\n\
            public record Order(@Id UUID id, String number, @Mask(style = Mask.Style.EMAIL) String email,\n\
            Status status, @Json Address shipTo, @Encrypt String taxId, BigDecimal total, @Version long version, @CreatedAt Instant createdAt) {\n}\n").unwrap();
        std::fs::write(orders.join("repository/OrdersRepository.java"), "package com.acme.shop.orders.repository;\n\n\
            @Repository\npublic interface OrdersRepository extends CrudRepository<Order, UUID> {\n}\n").unwrap();
        std::fs::write(orders.join("entity/Note.java"), "package com.acme.shop.orders.entity;\n\npublic record Note(String text) {}\n").unwrap();
        std::fs::write(orders.join("entity/Refund.java"), "package com.acme.shop.orders.entity;\n\n@Table(\"refunds\")\n\
            public record Refund(@Id long id, String reason) {}\n").unwrap();

        let planned = super::plan(&p, Kind::Admin, &args("order", None)).unwrap();
        let admin = file(&planned, &p, "orders/OrderAdmin.java");
        assert!(admin.starts_with("package com.acme.shop.orders;\n\nimport com.acme.shop.orders.entity.Order;\n\
            import dev.blackmarlin.admin.Admin;\nimport dev.blackmarlin.annotations.Roles;\n\n/**\n"), "{admin}");
        assert!(admin.contains("@Admin(entity = Order.class,\n       list = {\"id\", \"number\", \"email\", \"status\", \"total\", \
            \"createdAt\"},\n       search = {\"number\", \"email\"})\n@Roles(\"admin\")\npublic class OrderAdmin {\n}\n"), "{admin}");
        assert!(admin.lines().all(|l| l.len() <= 100), "{admin}");
        let r = &planned.registrations[0];
        assert_eq!((r.key, r.class_simple.as_str(), r.class_fqn.as_str()), ("controllers", "OrderAdmin", "com.acme.shop.orders.OrderAdmin"));
        assert!(r.module_file.ends_with("orders/OrdersModule.java"));

        let error = |name: &str| super::plan(&p, Kind::Admin, &args(name, None)).err().unwrap().to_string();
        assert!(error("note").contains("Note isn't a @Table record"), "{}", error("note"));
        assert!(error("refund").contains("Run `marlin g repo refunds` first"), "{}", error("refund"));
        assert!(error("receipt").contains("no record named Receipt"), "{}", error("receipt"));
    }

    #[test]
    fn an_interceptor_is_an_interceptor_listed_in_providers() {
        let p = project_in("layer", "-interceptor");
        let planned = super::plan(&p, Kind::Interceptor, &args("timing", None)).unwrap();
        let source = file(&planned, &p, "timing/interceptor/TimingInterceptor.java");
        assert!(source.contains("@Injectable\npublic class TimingInterceptor implements Interceptor {"), "{source}");
        assert!(source.contains("public Object intercept(Invocation invocation) throws Exception {"), "{source}");
        assert!(source.contains("invocation.proceed()") && !source.contains("Middleware"), "{source}");
        let registration = planned.registrations.first().expect("registered");
        assert_eq!((registration.key, registration.class_simple.as_str()), ("providers", "TimingInterceptor"));
        assert!(planned.notes.iter().any(|n| n.contains("@UseInterceptors(TimingInterceptor.class)") && n.contains(".useInterceptor(new TimingInterceptor())")),
            "{:?}", planned.notes);

        let middleware = super::plan(&p, Kind::Middleware, &args("request-id", None)).unwrap();
        assert!(middleware.registrations.is_empty());
        assert!(middleware.notes.iter().any(|n| n.contains(".use(new RequestIdMiddleware())")), "{:?}", middleware.notes);
    }

    #[test]
    fn seeders_sit_together_and_register_as_providers() {
        let p = project_in("layer", "-seed");
        let planned = super::plan(&p, Kind::Seed, &args("admin-account", None)).unwrap();
        let source = file(&planned, &p, "seed/AdminAccountSeeder.java");
        assert!(source.contains("package com.acme.shop.seed;") && source.contains("public class AdminAccountSeeder implements Seeder"), "{source}");
        assert!(source.contains("public void seed()") && source.contains("on conflict do nothing"), "{source}");
        // The first seeder gets a module that imports the Db, and the root module imports that.
        let module = file(&planned, &p, "seed/SeedModule.java");
        assert!(module.contains("import com.acme.shop.database.DatabaseModule;\nimport dev.blackmarlin.annotations.Module;"), "{module}");
        assert!(module.contains("@Module(imports = DatabaseModule.class, providers = AdminAccountSeeder.class)"), "{module}");
        let registration = planned.registrations.first().expect("registered");
        assert_eq!((registration.key, registration.class_simple.as_str()), ("imports", "SeedModule"));
        assert!(registration.module_file.ends_with("AppModule.java"));
        // Later seeders go in that module.
        std::fs::create_dir_all(p.base_dir().join("seed")).unwrap();
        std::fs::write(p.base_dir().join("seed/SeedModule.java"), &module).unwrap();
        let planned = super::plan(&p, Kind::Seed, &args("catalogue", None)).unwrap();
        file(&planned, &p, "seed/CatalogueSeeder.java");
        assert!(!planned.files.iter().any(|(f, _)| f.ends_with("SeedModule.java")));
        let registration = planned.registrations.first().expect("registered");
        assert_eq!((registration.key, registration.class_simple.as_str()), ("providers", "CatalogueSeeder"));
        assert!(registration.module_file.ends_with("seed/SeedModule.java"));
        assert_eq!(Kind::parse("seeder").unwrap(), Kind::Seed);
    }

    #[test]
    fn mongo_migration_scaffolds_the_next_numbered_java_class() {
        let p = project_in("feature", "-mongo-migrations");
        let migrations = p.base_dir().join("migrations");
        std::fs::create_dir_all(&migrations).unwrap();
        std::fs::write(migrations.join("V1CreateOrders.java"), "@Migration(version = 1, description = \"create orders\")\n").unwrap();

        let planned = super::plan(&p, Kind::MongoMigration, &args("add-audit-field", None)).unwrap();
        let source = file(&planned, &p, "migrations/V2AddAuditField.java");
        assert!(source.contains("@Migration(version = 2, description = \"add audit field\")"), "{source}");
        assert!(source.contains("public final class V2AddAuditField implements MongoMigration"), "{source}");
        assert!(source.contains("void migrate(MongoDatabase database)"), "{source}");
        assert_eq!(Kind::parse("mongo-migration").unwrap(), Kind::MongoMigration);
    }

    #[test]
    fn an_encrypt_migration_finds_the_field_and_whether_it_is_searchable() {
        let p = project_in("feature", "-mongo-encrypt");
        let patients = p.base_dir().join("patients");
        std::fs::create_dir_all(&patients).unwrap();
        std::fs::write(patients.join("Patient.java"), "package com.acme.shop.patients;\n@Document(\"patients\")\n\
            public record Patient(@Id ObjectId id, @Encrypt(searchable = true) String nationalId,\n    \
            @Encrypt @Field(\"scan_v1\") byte[] scan, List<String> tags, String name) {}\n").unwrap();

        let mut encrypt = args("encrypt-national-ids", None);
        encrypt.encrypt = Some("patients.nationalId".into());
        let planned = super::plan(&p, Kind::MongoMigration, &encrypt).unwrap();
        let source = file(&planned, &p, "migrations/V1EncryptNationalIds.java");
        assert!(source.contains("MongoEncryption.encryptExisting(database.getCollection(\"patients\"), \"nationalId\", true);"), "{source}");
        assert!(source.contains("(Patient.nationalId)") && source.contains("hash to nationalId_idx"), "{source}");

        encrypt.encrypt = Some("patients.scan_v1".into());
        let source = super::plan(&p, Kind::MongoMigration, &encrypt).unwrap().files[0].1.clone();
        assert!(source.contains("\"scan_v1\", false);") && source.contains("(Patient.scan)"), "{source}");

        for (target, message) in [
            ("patients", "--encrypt takes collection.field"),
            ("people.name", "No @Document(\"people\") record"),
            ("patients.missing", "Patient has no component stored as missing. Use one of: id, nationalId, scan, tags, name."),
            ("patients.name", "Patient.name has no @Encrypt yet"),
        ] {
            encrypt.encrypt = Some(target.into());
            let error = super::plan(&p, Kind::MongoMigration, &encrypt).err().unwrap().to_string();
            assert!(error.contains(message), "{target}: {error}");
        }
    }

    fn file<'a>(plan: &'a Plan, project: &Project, rel: &str) -> &'a str {
        let rel = format!("src/main/java/com/acme/shop/{rel}");
        plan.files
            .iter()
            .find(|(p, _)| project.relative(p) == rel)
            .map(|(_, c)| c.as_str())
            .unwrap_or_else(|| panic!("{rel} not planned; got {:?}", plan.files.iter().map(|(p, _)| project.relative(p)).collect::<Vec<_>>()))
    }

    #[test]
    fn grpc_services_get_a_proto_file_a_class_and_a_test() {
        let p = project_in("feature", "-grpc");
        let planned = super::plan(&p, Kind::Grpc, &args("greeter", None)).unwrap();
        let proto = planned.files.iter().find(|(path, _)| path.ends_with("src/main/proto/com/acme/shop/greeter/greeter.proto")).map(|(_, c)| c.as_str()).unwrap();
        assert!(proto.contains("package com.acme.shop.greeter;") && proto.contains("option java_package = \"com.acme.shop.greeter.proto\";"), "{proto}");
        assert!(proto.contains("service Greeter {\n  rpc Hello (HelloRequest) returns (HelloReply);"), "{proto}");
        let source = file(&planned, &p, "greeter/GreeterGrpcService.java");
        assert!(source.contains("@GrpcService(GreeterGrpc.class)\npublic class GreeterGrpcService"), "{source}");
        assert!(source.contains("@Public") && source.contains("import com.acme.shop.greeter.proto.GreeterGrpc;"), "{source}");
        assert!(source.contains("from src/main/proto/com/acme/shop/greeter/greeter.proto"), "{source}");
        let test = planned.files.iter().find(|(path, _)| path.ends_with("GreeterGrpcServiceTest.java")).map(|(_, c)| c.as_str()).unwrap();
        assert!(test.contains("var stub = app.grpc(GreeterGrpc::newBlockingStub);") && !test.contains("{{"), "{test}");
        assert_eq!(planned.registrations[0].key, "controllers");
        assert_eq!(planned.registrations[0].class_fqn, "com.acme.shop.greeter.GreeterGrpcService");

        // In the layer layout the class sits in controller/, but the service keeps its wire name.
        let layer = project_in("layer", "-grpc");
        let planned = super::plan(&layer, Kind::Grpc, &args("greeter", None)).unwrap();
        let source = file(&planned, &layer, "greeter/controller/GreeterGrpcService.java");
        assert!(source.contains("package com.acme.shop.greeter.controller;") && source.contains("import com.acme.shop.greeter.proto.GreeterGrpc;"), "{source}");
        let proto = planned.files.iter().find(|(path, _)| path.ends_with("src/main/proto/com/acme/shop/greeter/greeter.proto")).map(|(_, c)| c.as_str()).unwrap();
        assert!(proto.contains("package com.acme.shop.greeter;"), "{proto}");
    }

    #[test]
    fn grpc_clients_copy_the_proto_and_get_a_module_settings_and_a_test() {
        let p = project_in("feature", "-grpc-client");
        let source = p.root.join("billing.proto");
        std::fs::write(&source, "syntax = \"proto3\";\npackage acme.billing.v1;\noption java_package = \"com.acme.billing.v1\";\n\
            option java_multiple_files = true;\nimport \"acme/common.proto\";\nservice Billing {\n  rpc Watch (ChargeRequest) returns (stream ChargeReply);\n\
              rpc Charge (ChargeRequest) returns (ChargeReply);\n}\nmessage ChargeRequest { string id = 1; }\nmessage ChargeReply { string id = 1; }\n").unwrap();
        let mut a = args("billing", None);
        a.proto = Some(source.to_string_lossy().to_string());
        let planned = super::plan(&p, Kind::GrpcClient, &a).unwrap();
        let copied = planned.files.iter().find(|(path, _)| path.ends_with("src/main/proto/acme/billing/v1/billing.proto"));
        assert!(copied.is_some_and(|(_, c)| c.contains("service Billing")), "{:?}", planned.files.iter().map(|(p, _)| p).collect::<Vec<_>>());
        let module = file(&planned, &p, "billing/BillingGrpcClientModule.java");
        assert!(module.contains("import com.acme.billing.v1.BillingGrpc;") && module.contains("@GrpcClient(\"billing\")"), "{module}");
        assert!(module.contains("static BillingGrpc.BillingBlockingStub billing(GrpcChannel channel)"), "{module}");
        assert!(module.contains("@Module(exports = BillingGrpc.BillingBlockingStub.class)"), "{module}");
        let test = planned.files.iter().find(|(path, _)| path.ends_with("BillingGrpcClientModuleTest.java")).map(|(_, c)| c.as_str()).unwrap();
        assert!(test.contains("public void charge(ChargeRequest request, StreamObserver<ChargeReply> replies)"), "{test}");
        assert!(test.contains("import com.acme.billing.v1.ChargeRequest;\nimport com.acme.billing.v1.ChargeReply;\n"), "{test}");
        assert!(test.contains("assertEquals(\"acme.billing.v1.Billing/Charge\", service.lastCall().method());") && !test.contains("{{"), "{test}");
        assert_eq!(planned.registrations[0].key, "imports");
        assert!(planned.edits.iter().any(|(path, c)| path.ends_with("application.yml") && c.contains("url: ${BILLING_GRPC_URL:http://localhost:9090}")));
        assert!(planned.notes.iter().any(|n| n.contains("imports acme/common.proto")), "{:?}", planned.notes);

        assert!(super::plan(&p, Kind::GrpcClient, &args("billing", None)).err().unwrap().to_string().contains("--proto path/to/billing.proto"));
    }

    #[test]
    fn clients_get_an_interface_a_test_and_their_settings() {
        let p = project_in("layer", "-client");
        std::fs::create_dir_all(p.resources()).unwrap();
        std::fs::write(p.resources().join("application.yml"), "app:\n  name: shop\n\nmarlin:\n  server:\n    port: 8080\n").unwrap();
        let planned = super::plan(&p, Kind::Client, &args("payments-api", Some("billing"))).unwrap();
        let client = file(&planned, &p, "billing/client/PaymentsApiClient.java");
        assert!(client.contains("@HttpClient(\"payments-api\")\npublic interface PaymentsApiClient"), "{client}");
        assert!(client.contains("package com.acme.shop.billing.client;"), "{client}");
        let test = planned.files.iter().find(|(f, _)| f.ends_with("PaymentsApiClientTest.java")).unwrap();
        assert!(test.1.contains("new PaymentsApiClient_Client(http)"), "{}", test.1);
        let yml = planned.edits.iter().find(|(f, _)| f.ends_with("application.yml")).unwrap();
        let flat = crate::yaml::flatten(&yml.1);
        assert_eq!(flat.get("marlin.clients.payments-api.url").map(String::as_str), Some("${PAYMENTS_API_URL:http://localhost:6276}"), "{}", yml.1);
        assert_eq!(flat.get("marlin.server.port").map(String::as_str), Some("8080"), "{}", yml.1);
        assert_eq!(yml.1.matches("marlin:").count(), 1 + yml.1.matches("# marlin:").count(), "one marlin: section: {}", yml.1);
        let env = planned.edits.iter().find(|(f, _)| f.ends_with(".env.example")).unwrap();
        assert!(env.1.contains("PAYMENTS_API_URL=http://localhost:6276"), "{}", env.1);
        assert_eq!(planned.registrations[0].key, "providers");
    }

    #[test]
    fn a_client_of_another_app_in_the_workspace_finds_it_by_name() {
        let root = std::env::temp_dir().join(format!("marlin-gen-test-sibling-client-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::write({ std::fs::create_dir_all(&root).unwrap(); root.join("marlin.yml") }, "workspace: shop\nbase-package: com.acme\n").unwrap();
        for (app, port) in [("catalog", 6275), ("orders", 6276)] {
            let dir = root.join("apps").join(app);
            std::fs::create_dir_all(dir.join("src/main/resources")).unwrap();
            std::fs::create_dir_all(dir.join(format!("src/main/java/com/acme/{app}"))).unwrap();
            std::fs::write(dir.join("marlin.yml"), format!("name: {app}\nbase-package: com.acme.{app}\n")).unwrap();
            std::fs::write(dir.join(format!("src/main/java/com/acme/{app}/AppModule.java")),
                format!("package com.acme.{app};\n\n@Module\npublic final class AppModule {{}}\n")).unwrap();
            std::fs::write(dir.join("src/main/resources/application.yml"), format!("marlin:\n  server:\n    port: {port}\n")).unwrap();
            std::fs::write(dir.join("src/main/resources/application-test.yml"), "marlin:\n  server:\n    port: 0\n").unwrap();
        }
        let orders = Project::load(&root.join("apps/orders")).unwrap();
        let planned = super::plan(&orders, Kind::Client, &args("catalog", None)).unwrap();
        let yml = planned.edits.iter().find(|(f, _)| f.ends_with("application.yml")).unwrap();
        let flat = crate::yaml::flatten(&yml.1);
        assert_eq!(flat.get("marlin.clients.catalog.service").map(String::as_str), Some("catalog"), "{}", yml.1);
        assert!(!flat.contains_key("marlin.clients.catalog.url"), "{}", yml.1);
        let test = planned.edits.iter().find(|(f, _)| f.ends_with("application-test.yml")).unwrap();
        assert!(test.1.contains("      catalog: [http://localhost:6275]\n"), "the catalog's dev port: {}", test.1);
        assert!(!planned.edits.iter().any(|(f, _)| f.ends_with(".env.example")), "no URL to set");
        assert!(planned.notes.iter().any(|n| n.contains("app in this workspace") && n.contains("StubServer")), "{:?}", planned.notes);

        // A name that isn't an app here is an outside service with a URL, as before.
        let outside = super::plan(&orders, Kind::Client, &args("stripe", None)).unwrap();
        let yml = outside.edits.iter().find(|(f, _)| f.ends_with("application.yml")).unwrap();
        assert!(crate::yaml::flatten(&yml.1).contains_key("marlin.clients.stripe.url"), "{}", yml.1);
        // And an app's client named after itself isn't a sibling.
        let own = super::plan(&orders, Kind::Client, &args("orders", None)).unwrap();
        assert!(own.edits.iter().any(|(f, c)| f.ends_with("application.yml") && c.contains("url: ${ORDERS_URL")), "{:?}", own.edits);
    }

    #[test]
    fn with_postgres_an_entity_is_a_table_record_and_a_repository_its_interface() {
        let p = project_in("layer", "-pg-parts");
        std::fs::write(p.root.join("build.gradle.kts"), "dependencies {\n    implementation(\"dev.blackmarlin:marlin-data\")\n}\n").unwrap();
        let entity = super::plan(&p, Kind::Entity, &args("order", Some("orders"))).unwrap();
        let (path, source) = entity.files.first().unwrap();
        assert!(source.contains("@Table(\"orders\")\npublic record Order(@Id UUID id) {"), "{source}");
        assert!(source.contains("import dev.blackmarlin.data.Table;"), "{source}");

        // Without the record, the repository says what to run first.
        let error = super::plan(&p, Kind::Repository, &args("orders", Some("orders"))).err().unwrap().to_string();
        assert!(error.contains("no Order") && error.contains("`marlin g en order` first"), "{error}");

        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, source.replace("@Id UUID id", "@Id long id, String reference")).unwrap();
        std::fs::write(p.base_dir().join("orders/OrdersModule.java"), "package com.acme.shop.orders;\n\n@Module\npublic final class OrdersModule {}\n").unwrap();
        let planned = super::plan(&p, Kind::Repository, &args("orders", Some("orders"))).unwrap();
        let repository = file(&planned, &p, "orders/repository/OrdersRepository.java");
        assert!(repository.contains("@Repository\npublic interface OrdersRepository extends CrudRepository<Order, Long> {"), "{repository}");
        assert!(repository.contains("import com.acme.shop.orders.entity.Order;\nimport dev.blackmarlin.data.CrudRepository;"), "{repository}");
        assert!(!repository.contains("java.util.UUID") && !repository.contains("{{"), "{repository}");
        let keys: Vec<_> = planned.registrations.iter().map(|r| (r.key, r.class_simple.as_str())).collect();
        assert_eq!(keys, [("providers", "OrdersRepository"), ("imports", "DatabaseModule")]);
        file(&planned, &p, "database/DatabaseModule.java");

        // Without marlin-data, both stay plain.
        let plain = project_in("layer", "-no-pg-parts");
        let entity = super::plan(&plain, Kind::Entity, &args("order", None)).unwrap();
        assert!(!entity.files[0].1.contains("@Table"), "{}", entity.files[0].1);
        let repository = super::plan(&plain, Kind::Repository, &args("orders", None)).unwrap();
        assert!(repository.files[0].1.contains("public class OrdersRepository"), "{}", repository.files[0].1);
    }

    #[test]
    fn with_postgres_resources_get_a_generated_repository() {
        let p = project_in("layer", "-postgres");
        std::fs::write(p.root.join("build.gradle.kts"), "dependencies {\n    implementation(\"dev.blackmarlin:marlin-data\")\n}\n").unwrap();
        let planned = super::plan(&p, Kind::Resource, &args("payments", None)).unwrap();
        let repository = file(&planned, &p, "payments/repository/PaymentsRepository.java");
        assert!(repository.contains("@Repository\npublic interface PaymentsRepository extends CrudRepository<Payment, UUID>"), "{repository}");
        assert!(repository.contains("import com.acme.shop.payments.entity.Payment;"), "{repository}");
        let entity = file(&planned, &p, "payments/entity/Payment.java");
        assert!(entity.contains("@Table(\"payments\")") && entity.contains("@Version long version"), "{entity}");
        let module = file(&planned, &p, "payments/PaymentsModule.java");
        assert!(module.contains("imports = DatabaseModule.class"), "{module}");
        assert!(module.contains("import com.acme.shop.database.DatabaseModule;"), "{module}");
        assert!(module.contains("PaymentsRepository.class"), "{module}");
        file(&planned, &p, "database/DatabaseModule.java");
        let migration = planned.files.iter().find(|(f, _)| f.to_string_lossy().contains("__create_payments.sql")).unwrap();
        assert!(migration.1.contains("version     bigint not null default 0"), "{}", migration.1);

        // Hexagonal keeps its in-memory adapter.
        let hex = project_in("hexagonal", "-postgres");
        std::fs::write(hex.root.join("build.gradle.kts"), "implementation(\"dev.blackmarlin:marlin-data\")\n").unwrap();
        let planned = super::plan(&hex, Kind::Resource, &args("payments", None)).unwrap();
        assert!(!planned.files.iter().any(|(f, _)| f.ends_with("DatabaseModule.java")));
    }

    #[test]
    fn layer_resources_get_a_folder_per_kind_and_import_across_them() {
        let p = project("layer");
        let planned = super::plan(&p, Kind::Resource, &args("payments", None)).unwrap();
        let service = file(&planned, &p, "payments/service/PaymentsService.java");
        assert!(service.starts_with("package com.acme.shop.payments.service;"), "{service}");
        for import in ["dto.CreatePaymentRequest", "entity.Payment", "exception.PaymentNotFoundException", "repository.PaymentsRepository"] {
            assert!(service.contains(&format!("import com.acme.shop.payments.{import};")), "{service}");
        }
        let module = file(&planned, &p, "payments/PaymentsModule.java");
        assert!(module.contains("import com.acme.shop.payments.controller.PaymentsController;"), "{module}");
        assert!(planned.files.iter().any(|(f, _)| f.ends_with("src/test/java/com/acme/shop/payments/controller/PaymentsControllerTest.java")));
    }

    #[test]
    fn hexagonal_resources_inject_the_port_and_provide_the_adapter() {
        let p = project("hexagonal");
        let planned = super::plan(&p, Kind::Resource, &args("payments", None)).unwrap();
        let port = file(&planned, &p, "payments/domain/PaymentsRepository.java");
        assert!(port.contains("public interface PaymentsRepository"), "{port}");
        let adapter = file(&planned, &p, "payments/adapter/persistence/InMemoryPaymentsRepository.java");
        assert!(adapter.contains("import com.acme.shop.payments.domain.PaymentsRepository;"), "{adapter}");
        let service = file(&planned, &p, "payments/application/PaymentsService.java");
        assert!(!service.contains("import com.acme.shop.payments.adapter"), "the application must not depend on adapters: {service}");
        let module = file(&planned, &p, "payments/PaymentsModule.java");
        assert!(module.contains("providers = {PaymentsService.class, InMemoryPaymentsRepository.class}"), "{module}");
    }

    #[test]
    fn single_items_go_to_the_layout_folder_once() {
        let p = project_in("layer", "-paths");
        for path in [Some("payments"), Some("payments.service")] {
            let planned = super::plan(&p, Kind::Service, &args("refunds", path)).unwrap();
            file(&planned, &p, "payments/service/RefundsService.java");
        }
        let planned = super::plan(&p, Kind::Enum, &args("payment-status", Some("payments"))).unwrap();
        file(&planned, &p, "payments/enums/PaymentStatus.java");
        let modular = project("modular");
        let planned = super::plan(&modular, Kind::Controller, &args("refunds", Some("payments.api"))).unwrap();
        file(&planned, &modular, "payments/internal/RefundsController.java");
        let mut flat = args("refunds", Some("payments.web"));
        flat.flat = true;
        let planned = super::plan(&p, Kind::Controller, &flat).unwrap();
        file(&planned, &p, "payments/web/RefundsController.java");
    }

    #[test]
    fn events_and_consumers_follow_the_layout() {
        let p = project_in("layer", "-events");
        let base = p.root.join("src/main/java/com/acme/shop");
        std::fs::create_dir_all(base.join("orders")).unwrap();
        std::fs::write(base.join("orders/OrdersModule.java"), "package com.acme.shop.orders;\n\n@Module\npublic final class OrdersModule {}\n").unwrap();

        let event = super::plan(&p, Kind::Event, &args("order-placed", Some("orders"))).unwrap();
        let source = file(&event, &p, "orders/event/OrderPlaced.java");
        assert!(source.contains("package com.acme.shop.orders.event;") && source.contains("@Event(\"order.placed\")"), "{source}");
        assert!(source.contains("public record OrderPlaced(@Key UUID id)"), "{source}");
        let mut topic = args("order-placed", Some("orders"));
        topic.topic = Some("orders placed".into());
        assert!(super::plan(&p, Kind::Event, &topic).err().unwrap().to_string().contains("isn't a Kafka topic name"));

        // The consumer needs the event on disk.
        std::fs::create_dir_all(base.join("orders/event")).unwrap();
        std::fs::write(base.join("orders/event/OrderPlaced.java"),
            "package com.acme.shop.orders.event;\n\n@Event(\"orders.placed\")\npublic record OrderPlaced(@Key UUID orderId, @Email String email, long cents, Status status) {}\n").unwrap();
        let mut consumer = args("billing", Some("orders"));
        consumer.event = Some("OrderPlaced".into());
        let planned = super::plan(&p, Kind::Consumer, &consumer).unwrap();
        let source = file(&planned, &p, "orders/consumer/BillingConsumer.java");
        assert!(source.contains("import com.acme.shop.orders.event.OrderPlaced;") && source.contains("public void on(OrderPlaced event, EventContext context)"), "{source}");
        let test = planned.files.iter().find(|(path, _)| path.ends_with("BillingConsumerTest.java")).map(|(_, c)| c.as_str()).unwrap();
        assert!(test.contains("events.publish(new OrderPlaced(java.util.UUID.randomUUID(), \"ada@example.com\", 1L, null));"), "{test}");
        assert!(test.contains("import com.acme.shop.AppModule;") && test.contains("void handlesOrderPlaced()"), "{test}");
        assert_eq!(planned.registrations[0].key, "providers");
        assert!(planned.registrations[0].module_file.ends_with("orders/OrdersModule.java"));

        let mut missing = args("billing", Some("orders"));
        missing.event = Some("OrderShipped".into());
        assert!(super::plan(&p, Kind::Consumer, &missing).err().unwrap().to_string().contains("no @Event record named OrderShipped"));
        assert!(super::plan(&p, Kind::Consumer, &args("billing", Some("orders"))).err().unwrap().to_string().contains("--event OrderPlaced"));

        let hex = project_in("hexagonal", "-events");
        file(&super::plan(&hex, Kind::Event, &args("order-placed", Some("orders"))).unwrap(), &hex, "orders/domain/OrderPlaced.java");
    }

    #[test]
    fn a_consumer_finds_an_event_in_a_library_the_app_uses() {
        let root = std::env::temp_dir().join(format!("marlin-gen-test-lib-consumer-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("libs/events/src/main/java/com/acme/events/event")).unwrap();
        std::fs::create_dir_all(root.join("apps/billing/src/main/java/com/acme/billing")).unwrap();
        std::fs::write(root.join("marlin.yml"), "workspace: shop\nbase-package: com.acme\n").unwrap();
        std::fs::write(root.join("libs/events/src/main/java/com/acme/events/event/OrderPlaced.java"),
            "package com.acme.events.event;\n\n@Event(\"orders.placed\")\npublic record OrderPlaced(@Key UUID orderId, String sku) {}\n").unwrap();
        let app = root.join("apps/billing");
        std::fs::write(app.join("marlin.yml"), "name: billing\nbase-package: com.acme.billing\n").unwrap();
        std::fs::write(app.join("src/main/java/com/acme/billing/AppModule.java"), "package com.acme.billing;\n\n@Module\npublic final class AppModule {}\n").unwrap();
        let mut consumer = args("invoicing", None);
        consumer.event = Some("OrderPlaced".into());

        std::fs::write(app.join("build.gradle.kts"), "dependencies {\n    // marlin:dependencies-end\n}\n").unwrap();
        let alone = Project::load(&app).unwrap();
        let missing = super::plan(&alone, Kind::Consumer, &consumer).err().unwrap().to_string();
        assert!(missing.contains("no @Event record named OrderPlaced in src/main/java."), "{missing}");

        std::fs::write(app.join("build.gradle.kts"),
            "dependencies {\n    implementation(project(\":libs:events\")) // marlin:lib-events\n    // marlin:dependencies-end\n}\n").unwrap();
        let p = Project::load(&app).unwrap();
        let planned = super::plan(&p, Kind::Consumer, &consumer).unwrap();
        let source = planned.files.iter().find(|(f, _)| f.ends_with("InvoicingConsumer.java")).map(|(_, c)| c.as_str()).unwrap();
        assert!(source.contains("import com.acme.events.event.OrderPlaced;"), "{source}");
        let test = planned.files.iter().find(|(f, _)| f.ends_with("InvoicingConsumerTest.java")).map(|(_, c)| c.as_str()).unwrap();
        assert!(test.contains("import com.acme.events.event.OrderPlaced;"), "{test}");

        let mut other = args("invoicing", None);
        other.event = Some("OrderShipped".into());
        let missing = super::plan(&p, Kind::Consumer, &other).err().unwrap().to_string();
        assert!(missing.contains("or the libraries this app uses (libs/events)."), "{missing}");
    }

    #[test]
    fn an_event_in_a_library_compiles_against_marlin_kafka_without_a_broker() {
        let p = project_in("layer", "-library-event");
        std::fs::write(p.root.join("marlin.yml"), "name: events\nbase-package: com.acme.shop\nkind: library\n").unwrap();
        std::fs::write(p.root.join("build.gradle.kts"),
            "dependencies {\n    api(\"dev.blackmarlin:marlin-style-modules\")\n    // marlin:dependencies-end\n}\n").unwrap();
        let p = Project::load(&p.root).unwrap();
        let planned = super::plan(&p, Kind::Event, &args("order-placed", None)).unwrap();
        let build = planned.edits.iter().find(|(f, _)| f.ends_with("build.gradle.kts")).map(|(_, c)| c.as_str()).unwrap();
        assert!(build.contains("    compileOnly(\"dev.blackmarlin:marlin-kafka\") // marlin:kafka-events\n    // marlin:dependencies-end"), "{build}");
        assert!(planned.notes.iter().any(|n| n.contains("need `marlin add kafka`")), "{:?}", planned.notes);
        assert!(!planned.notes.iter().any(|n| n.starts_with("run `marlin add kafka`")), "a library can't add kafka: {:?}", planned.notes);
    }

    #[test]
    fn a_sealed_event_samples_its_first_record() {
        let source = "@Event(\"orders\")\npublic sealed interface OrderEvent permits OrderEvent.Placed {\n    record Placed(@Key UUID orderId, List<Map<String, Integer>> lines) implements OrderEvent {}\n}\n";
        assert_eq!(sample_event("OrderEvent", source).unwrap(), "OrderEvent.Placed(java.util.UUID.randomUUID(), java.util.List.of())");
    }

    #[test]
    fn projects_without_an_architecture_keep_flat_folders() {
        let p = project("feature");
        std::fs::write(p.root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        let old = Project::load(&p.root).unwrap();
        assert_eq!(old.architecture, Arch::Feature);
        let planned = super::plan(&old, Kind::Resource, &args("payments", None)).unwrap();
        file(&planned, &old, "payments/PaymentsService.java");
    }

    #[test]
    fn skips_classes_already_registered() {
        let src = "package a;\n@Module(providers = {S.class})\nfinal class M {}\n";
        assert!(register(src, "providers", "S", "a.S", "a").unwrap().is_none());
    }
}
