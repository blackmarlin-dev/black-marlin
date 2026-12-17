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

use std::collections::VecDeque;
use std::io::{BufRead, IsTerminal, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::names;
use crate::output::Output;
use crate::project::Project;
use crate::templates::{self as t, fill};

#[derive(clap::Args, Clone)]
pub struct GenerateArgs {
    /// module (m, mo), controller (co), service (s), repository (repo), guard (gu), interceptor (itc),
    /// middleware (mi), entity (en), dto, exception (ex), validator (va), migration (mig), resource (res).
    pub kind: String,

    /// Name, e.g. `payments`, `user-service`, `create-payment`.
    pub name: String,

    /// Target package: `user.service` (exact) or `user` (nearest folder with that name).
    #[arg(short = 'p', long)]
    pub path: Option<String>,

    /// Don't create a folder for the item.
    #[arg(long)]
    pub flat: bool,

    /// Show what would be written, without writing.
    #[arg(long)]
    pub dry_run: bool,

    /// Run even if the git working tree has uncommitted changes.
    #[arg(long)]
    pub force: bool,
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
    Dto,
    Exception,
    Validator,
    Migration,
    Resource,
}

impl Kind {
    pub fn parse(s: &str) -> Result<Kind> {
        Ok(match s.to_lowercase().as_str() {
            "module" | "m" | "mo" => Kind::Module,
            "controller" | "co" => Kind::Controller,
            "service" | "s" => Kind::Service,
            "repository" | "repo" => Kind::Repository,
            "guard" | "gu" => Kind::Guard,
            "interceptor" | "itc" => Kind::Interceptor,
            "middleware" | "mi" => Kind::Middleware,
            "entity" | "en" => Kind::Entity,
            "dto" => Kind::Dto,
            "exception" | "ex" => Kind::Exception,
            "validator" | "va" => Kind::Validator,
            "migration" | "mig" => Kind::Migration,
            "resource" | "res" => Kind::Resource,
            other => bail!(
                "unknown kind '{other}'. Use module (m), controller (co), service (s), repository (repo), guard (gu), \
                 interceptor (itc), middleware (mi), entity (en), dto, exception (ex), validator (va), migration (mig) \
                 or resource (res)."
            ),
        })
    }

    fn suffix(self) -> &'static str {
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
            _ => "",
        }
    }

    /// Kinds that don't get their own folder by default.
    fn is_part(self) -> bool {
        matches!(self, Kind::Entity | Kind::Dto | Kind::Exception | Kind::Validator)
    }
}

struct Registration {
    module_file: PathBuf,
    key: &'static str,
    class_simple: String,
    class_fqn: String,
}

#[derive(Default)]
struct Plan {
    files: Vec<(PathBuf, String)>,
    registrations: Vec<Registration>,
    notes: Vec<String>,
}

pub fn run(project: &Project, args: &GenerateArgs) -> Result<Output> {
    let kind = Kind::parse(&args.kind)?;
    if names::words(&args.name).is_empty() {
        bail!("give the item a name, for example `marlin g {} payments`", args.kind);
    }
    if !args.dry_run && !args.force {
        check_clean_tree(project)?;
    }
    let plan = plan(project, kind, args)?;

    for (path, _) in &plan.files {
        if path.exists() {
            bail!("{} already exists. Pick another name or path; marlin never overwrites files.", project.relative(path));
        }
    }

    let mut registered = Vec::new();
    let mut notes = plan.notes.clone();
    if !args.dry_run {
        for (path, content) in &plan.files {
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?;
            }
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
    let mut text = String::new();
    let verb = if args.dry_run { "Would create" } else { "Created" };
    for f in &files {
        text.push_str(&format!("{verb} {f}\n"));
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
                "files": files, "registered": registered, "notes": notes }),
        text,
    ))
}

fn plan(project: &Project, kind: Kind, args: &GenerateArgs) -> Result<Plan> {
    let mut plan = Plan::default();
    let base_pkg = project.base_package.clone();

    if kind == Kind::Migration {
        let dir = project.resources().join("db/migration");
        let next = next_migration_version(&dir);
        let file = dir.join(format!("V{next}__{}.sql", names::snake(&args.name)));
        plan.files.push((file, fill(t::MIGRATION, &[("name", &names::snake(&args.name))])));
        return Ok(plan);
    }

    if kind == Kind::Resource {
        let parent = match &args.path {
            Some(p) => resolve_path(project, p)?,
            None => current_package_dir(project).unwrap_or_else(|| project.base_dir()),
        };
        let dir = parent.join(names::package_segment(&args.name));
        let pkg = project.package_of(&dir);
        let plural_name = names::plural(&names::singular(&args.name));
        let plural = names::pascal(&plural_name);
        let singular = names::pascal(&names::singular(&args.name));
        let path = names::kebab(&args.name);
        let table = names::snake(&plural_name);
        let plural_lower = names::kebab(&plural_name).replace('-', " ");
        let values = [
            ("pkg", pkg.as_str()),
            ("basePkg", base_pkg.as_str()),
            ("Plural", plural.as_str()),
            ("Singular", singular.as_str()),
            ("plural", plural_lower.as_str()),
            ("path", path.as_str()),
            ("table", table.as_str()),
        ];
        for (file, tpl) in [
            (format!("{plural}Module.java"), t::RES_MODULE),
            (format!("{singular}.java"), t::RES_ENTITY),
            (format!("Create{singular}Request.java"), t::RES_CREATE),
            (format!("Update{singular}Request.java"), t::RES_UPDATE),
            (format!("{singular}NotFoundException.java"), t::RES_NOT_FOUND),
            (format!("{plural}Repository.java"), t::RES_REPOSITORY),
            (format!("{plural}Service.java"), t::RES_SERVICE),
            (format!("{plural}Controller.java"), t::RES_CONTROLLER),
        ] {
            plan.files.push((dir.join(file), fill(tpl, &values)));
        }
        plan.files.push((
            project.test_dir_for(&dir).join(format!("{plural}ControllerTest.java")),
            fill(t::RES_CONTROLLER_TEST, &values),
        ));
        let migrations = project.resources().join("db/migration");
        plan.files.push((
            migrations.join(format!("V{}__create_{table}.sql", next_migration_version(&migrations))),
            fill(t::RES_MIGRATION, &values),
        ));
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
        return Ok(plan);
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
    let values = [
        ("pkg", pkg.as_str()),
        ("basePkg", base_pkg.as_str()),
        ("Name", simple.as_str()),
        ("name", lower.as_str()),
        ("path", path.as_str()),
        ("status", status),
    ];
    let template = match kind {
        Kind::Module => t::MODULE,
        Kind::Controller => t::CONTROLLER,
        Kind::Service => t::SERVICE,
        Kind::Repository => t::REPOSITORY,
        Kind::Guard => t::GUARD,
        Kind::Interceptor => t::INTERCEPTOR,
        Kind::Middleware => t::MIDDLEWARE,
        Kind::Entity => t::ENTITY,
        Kind::Dto => t::DTO,
        Kind::Exception => t::EXCEPTION,
        Kind::Validator => t::VALIDATOR,
        Kind::Migration | Kind::Resource => unreachable!(),
    };
    plan.files.push((dir.join(format!("{class}.java")), fill(template, &values)));
    match kind {
        Kind::Controller => plan.files.push((
            project.test_dir_for(&dir).join(format!("{class}Test.java")),
            fill(t::CONTROLLER_TEST, &values),
        )),
        Kind::Service => plan.files.push((
            project.test_dir_for(&dir).join(format!("{class}Test.java")),
            fill(t::SERVICE_TEST, &values),
        )),
        _ => {}
    }

    let key = match kind {
        Kind::Module => Some("imports"),
        Kind::Controller => Some("controllers"),
        Kind::Service | Kind::Repository | Kind::Guard | Kind::Validator => Some("providers"),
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
    if matches!(kind, Kind::Interceptor | Kind::Middleware) {
        plan.notes.push(format!("register it in Main with .use(new {class}())"));
    }
    if kind.is_part() && args.path.is_none() {
        plan.notes.push(format!("placed in {pkg}; use -p to put it next to its feature"));
    }
    Ok(plan)
}

// ---------------------------------------------------------------- path rules

fn target_dir(project: &Project, kind: Kind, args: &GenerateArgs) -> Result<PathBuf> {
    if let Some(p) = &args.path {
        return resolve_path(project, p);
    }
    if let Some(current) = current_package_dir(project) {
        return Ok(current);
    }
    if args.flat || kind.is_part() {
        return Ok(project.base_dir());
    }
    let mut simple = names::pascal(&args.name);
    let suffix = kind.suffix();
    if !suffix.is_empty() && simple.ends_with(suffix) && simple != suffix {
        simple.truncate(simple.len() - suffix.len());
    }
    Ok(project.base_dir().join(names::package_segment(&simple)))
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
fn nearest_module(project: &Project, start: &Path) -> Option<PathBuf> {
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
    let app = base.join("AppModule.java");
    app.is_file().then_some(app)
}

fn next_migration_version(dir: &Path) -> u32 {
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

fn check_clean_tree(project: &Project) -> Result<()> {
    let Ok(out) = Command::new("git").arg("status").arg("--porcelain").current_dir(&project.root).output() else {
        return Ok(());
    };
    if out.status.success() && !out.stdout.is_empty() {
        bail!("the git working tree has uncommitted changes. Commit or stash them so this change is easy to review, or pass --force.");
    }
    Ok(())
}

// ---------------------------------------------------------------- editing @Module

fn package_line(source: &str) -> Option<String> {
    source.lines().find_map(|l| l.trim().strip_prefix("package ").map(|p| p.trim_end_matches(';').trim().to_string()))
}

/// Adds `Class.class` to `key` in the file's @Module annotation, plus an import if needed.
/// Returns `None` when it's already there.
pub fn register(source: &str, key: &str, simple: &str, fqn: &str, module_pkg: &str) -> Result<Option<String>> {
    let Some(at) = source.find("@Module") else { bail!("no @Module annotation found") };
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
    let class_pkg = fqn.rsplit_once('.').map(|(p, _)| p).unwrap_or("");
    if class_pkg != module_pkg && !updated.contains(&format!("import {fqn};")) {
        updated = add_import(&updated, fqn);
    }
    Ok(Some(updated))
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
                        let insert = if inner.trim().is_empty() {
                            entry.to_string()
                        } else {
                            format!("{}, {entry}", inner.trim_end())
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

fn add_import(source: &str, fqn: &str) -> String {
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

    #[test]
    fn skips_classes_already_registered() {
        let src = "package a;\n@Module(providers = {S.class})\nfinal class M {}\n";
        assert!(register(src, "providers", "S", "a.S", "a").unwrap().is_none());
    }
}
