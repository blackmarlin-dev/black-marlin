//! `marlin remove <kind> <name>` (ADR 0058): takes out what `marlin g` wrote. The class and its
//! test, its entries in `@Module` lists, the settings a client added, or a whole feature package.
//! Code that stays is never edited: when it still uses what would go, nothing is removed.

use std::io::{BufRead, IsTerminal, Write};
use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::capabilities::{java_files, mentions, remove_empty_parents, strip_markers};
use crate::generate::{unregister, Kind};
use crate::names;
use crate::output::Output;
use crate::project::Project;

/// The `@Module` lists a removed class is taken out of.
const KEYS: [&str; 4] = ["imports", "controllers", "providers", "exports"];

pub struct Args<'a> {
    pub kind: &'a str,
    pub name: &'a str,
    pub path: Option<&'a str>,
    pub dry_run: bool,
    /// Remove even when code that stays still uses it.
    pub force: bool,
    /// Skip the clean-tree check: `--force` on the command line, always over MCP.
    pub allow_dirty: bool,
    pub yes: bool,
    pub check: bool,
}

/// Whether `marlin remove <words>` removes code: a generator kind, then one name that isn't a
/// capability. `marlin remove grpc kafka` still removes two capabilities.
pub fn is_code(words: &[String]) -> bool {
    matches!(words, [kind, name] if Kind::parse(kind).is_ok() && crate::capabilities::check_name(name).is_err())
}

/// The error for a kind used without exactly one name, such as `marlin remove co`. None when the
/// words read as capabilities.
pub fn misuse(words: &[String]) -> Option<String> {
    let first = words.first()?;
    if Kind::parse(first).is_err() || crate::capabilities::check_name(first).is_ok() {
        return None;
    }
    Some(format!(
        "`marlin remove {first}` removes code that marlin g wrote and takes one name, such as `marlin remove {first} {}`. \
         To remove a capability, name it: `marlin remove redis`.",
        example(Kind::parse(first).ok()?)
    ))
}

fn example(kind: Kind) -> &'static str {
    match kind {
        Kind::Module | Kind::Resource => "orders",
        Kind::Service => "OrdersService",
        Kind::Repository => "OrdersRepository",
        Kind::Client => "PaymentsClient",
        Kind::Grpc => "Greeter",
        Kind::GrpcClient => "Billing",
        Kind::Consumer => "OrderPlacedConsumer",
        _ => "OrdersController",
    }
}

/// What a removal does, worked out before anything changes.
#[derive(Default)]
struct Plan {
    /// Files to delete, in src/main and src/test.
    delete: Vec<PathBuf>,
    /// Of those, the ones `marlin g` didn't write: deleted only when the developer agrees.
    extra: Vec<PathBuf>,
    /// Module files and settings, with their new text.
    updates: Vec<(PathBuf, String)>,
    /// (class, module file, key) for each `@Module` entry taken out.
    unregistered: Vec<(String, String, &'static str)>,
    /// Files that stay on purpose, with why.
    kept: Vec<(String, String)>,
    notes: Vec<String>,
    /// Whether a module goes, so the AGENTS.md module list is refreshed.
    module: bool,
}

pub fn run(project: &Project, args: &Args) -> Result<Output> {
    let kind = Kind::parse(args.kind)?;
    if matches!(kind, Kind::Migration | Kind::MongoMigration) {
        bail!(
            "migrations aren't removed: an applied migration can't be unapplied, and its changes may hold data. Write a new \
             migration that undoes it instead, such as `marlin g migration drop_orders --empty`."
        );
    }
    if names::words(args.name).is_empty() {
        bail!("name what to remove, such as `marlin remove {} {}`", args.kind, example(kind));
    }
    if !args.dry_run && !args.allow_dirty {
        crate::generate::check_clean_tree(project)?;
    }

    let mut plan = Plan::default();
    let subject = match kind {
        Kind::Module | Kind::Resource => plan_module(project, args, &mut plan)?,
        _ => plan_class(project, kind, args, &mut plan)?,
    };
    let main = project.java_main();
    let classes: Vec<(String, PathBuf)> = plan
        .delete
        .iter()
        .filter(|p| p.starts_with(&main) && p.extension().is_some_and(|e| e == "java"))
        .map(|p| (stem(p), p.clone()))
        .collect();
    unregister_everywhere(project, &classes, &mut plan);
    settings(project, &mut plan);

    let used = still_used(project, &classes, &plan);
    let rel = |paths: &[PathBuf]| paths.iter().map(|p| project.relative(p)).collect::<Vec<_>>();
    let used_json: Vec<_> = used.iter().map(|(f, l, c)| json!({ "file": f, "line": l, "code": c })).collect();
    if !used.is_empty() && !args.force {
        let mut text = format!("{subject} still used, so nothing was removed:\n");
        push_lines(&mut text, &used);
        text.push_str("Change that code first, or pass --force to remove it anyway and fix these lines yourself.\n");
        return Ok(Output::new(
            json!({ "kind": format!("{kind:?}").to_lowercase(), "name": args.name, "removed": false, "stillUses": used_json }),
            text,
        )
        .failing());
    }

    if !plan.extra.is_empty() && !args.dry_run && !args.yes {
        confirm_extra(project, &plan.extra)?;
    }

    if !args.dry_run {
        for (path, text) in &plan.updates {
            std::fs::write(path, text).with_context(|| format!("cannot write {}", project.relative(path)))?;
        }
        for path in &plan.delete {
            std::fs::remove_file(path).with_context(|| format!("cannot delete {}", project.relative(path)))?;
            remove_empty_parents(project, path);
        }
        if plan.module {
            crate::generate::update_agents_md(project)?;
        }
    }
    let builds = if args.check && !args.dry_run { Some(compiles(project)?) } else { None };

    let (deleted, updated, took, kept) =
        if args.dry_run { ("Would delete", "Would update", "Would take", "Would keep") } else { ("Deleted", "Updated", "Took", "Kept") };
    let mut text = String::new();
    for path in &plan.delete {
        let mark = if plan.extra.contains(path) { " (not written by marlin g)" } else { "" };
        text.push_str(&format!("{deleted} {}{mark}\n", project.relative(path)));
    }
    for (class, module, key) in &plan.unregistered {
        text.push_str(&format!("{took} {class} out of {module} ({key})\n"));
    }
    let modules: Vec<&String> = plan.unregistered.iter().map(|(_, m, _)| m).collect();
    for (path, _) in &plan.updates {
        let path = project.relative(path);
        if !modules.contains(&&path) {
            text.push_str(&format!("{updated} {path}\n"));
        }
    }
    for (file, why) in &plan.kept {
        text.push_str(&format!("{kept} {file}: {why}\n"));
    }
    for note in &plan.notes {
        text.push_str(&format!("Note: {note}\n"));
    }
    if !used.is_empty() {
        text.push_str("Code that still uses it, which won't compile until you change it:\n");
        push_lines(&mut text, &used);
    }
    let mut failed = false;
    match &builds {
        Some(Compiled::Yes) => text.push_str("The app still compiles.\n"),
        Some(Compiled::No(errors)) => {
            failed = true;
            text.push_str(&format!(
                "The app doesn't compile now:\n{errors}\nFix those lines, or run `git restore .` to bring the files back.\n"
            ));
        }
        Some(Compiled::Unchecked(why)) => {
            // A framework version Gradle can't download: the fix is Maven Local, not the app.
            let advice = why
                .contains("Could not find dev.blackmarlin:")
                .then(|| crate::run::maven_local_advice(project.workspace.as_deref().unwrap_or(&project.root)))
                .flatten();
            match advice {
                Some(advice) => {
                    let first = why.lines().take(6).collect::<Vec<_>>().join("\n");
                    text.push_str(&format!(
                        "Couldn't check that the app still compiles, because Gradle couldn't download Black Marlin:\n{first}\n\
                         {advice}. Then run `./gradlew classes`.\n"
                    ));
                }
                None => text.push_str(&format!(
                    "Couldn't check that the app still compiles, because Gradle failed before compiling:\n{why}\nFix that, then run \
                     `./gradlew classes`.\n"
                )),
            }
        }
        None => {}
    }
    let out = Output::new(
        json!({
            "kind": format!("{kind:?}").to_lowercase(),
            "name": args.name,
            "dryRun": args.dry_run,
            "removed": !args.dry_run,
            "deleted": rel(&plan.delete),
            "notWrittenByMarlin": rel(&plan.extra),
            "updated": plan.updates.iter().map(|(p, _)| project.relative(p)).collect::<Vec<_>>(),
            "unregistered": plan.unregistered.iter().map(|(c, m, k)| json!({ "class": c, "module": m, "key": k })).collect::<Vec<_>>(),
            "kept": plan.kept.iter().map(|(f, w)| json!({ "file": f, "reason": w })).collect::<Vec<_>>(),
            "stillUses": used_json,
            "compiles": match &builds { Some(Compiled::Yes) => json!(true), Some(Compiled::No(_)) => json!(false), _ => json!(null) },
        }),
        text,
    );
    Ok(if failed { out.failing() } else { out })
}

/// One class and its test, and for gRPC services their .proto file. Returns how to name it in
/// messages ("OrdersService is").
fn plan_class(project: &Project, kind: Kind, args: &Args, plan: &mut Plan) -> Result<String> {
    let suffix = kind.suffix();
    let mut simple = names::pascal(args.name);
    if !suffix.is_empty() && simple.ends_with(suffix) && simple != suffix {
        simple.truncate(simple.len() - suffix.len());
    }
    let class = format!("{simple}{suffix}");
    let file = find_one(project, &[class.clone()], args, false, &format!("no class {class} under src/main/java"))?;
    let dir = file.parent().map(Path::to_path_buf).unwrap_or_default();
    plan.delete.push(file);
    let test = project.test_dir_for(&dir).join(format!("{class}Test.java"));
    if test.is_file() {
        plan.delete.push(test);
    }
    match kind {
        Kind::Grpc => grpc_proto(project, &simple, plan),
        Kind::Client => plan.notes.push("marlin-client stays in the build; `marlin remove http-client` takes it out if no other client needs it.".into()),
        Kind::GrpcClient => plan.kept.push((
            "its .proto file under src/main/proto".into(),
            "the other service owns that contract. Delete it if nothing else uses it.".into(),
        )),
        _ => {}
    }
    if kind == Kind::Module {
        plan.module = true;
    }
    Ok(format!("{class} is"))
}

/// A module and its whole package: `marlin remove res orders` or `marlin remove m orders`.
fn plan_module(project: &Project, args: &Args, plan: &mut Plan) -> Result<String> {
    let mut simple = names::pascal(args.name);
    if simple.ends_with("Module") && simple != "Module" {
        simple.truncate(simple.len() - "Module".len());
    }
    let mut candidates = vec![format!("{simple}Module")];
    let plural = format!("{}Module", names::pascal(&names::plural(&names::singular(&simple))));
    if !candidates.contains(&plural) {
        candidates.push(plural);
    }
    let file = find_one(project, &candidates, args, true, &format!("no module {} under src/main/java", candidates.join(" or ")))?;
    let module = stem(&file);
    let dir = file.parent().map(Path::to_path_buf).unwrap_or_default();
    if dir == project.base_dir() || module == project.root_module() {
        bail!("{module} is the app's root module, so it can't be removed. Remove the features it imports instead, such as `marlin remove res orders`.");
    }
    let package = project.package_of(&dir);
    let mut files = files_under(&dir);
    for other in files.iter().filter(|p| **p != file && p.extension().is_some_and(|e| e == "java")) {
        if std::fs::read_to_string(other).is_ok_and(|s| declares_module(&s)) {
            bail!(
                "{package} holds another module, {}, so removing the package would take that feature with it. Remove it first with \
                 `marlin remove m {}`, then run this again.",
                stem(other),
                stem(other)
            );
        }
    }
    files.extend(files_under(&project.test_dir_for(&dir)));

    // What `marlin g res` and `marlin g m` write for this name; anything else was added later.
    let base = module.trim_end_matches("Module").to_string();
    let singular = names::pascal(&names::singular(&base));
    let written: Vec<String> = vec![
        module.clone(),
        singular.clone(),
        format!("Create{singular}Request"),
        format!("Update{singular}Request"),
        format!("{singular}NotFoundException"),
        format!("{base}Repository"),
        format!("InMemory{base}Repository"),
        format!("{base}Service"),
        format!("{base}Controller"),
        format!("{base}ControllerTest"),
    ];
    for f in &files {
        if !written.contains(&stem(f)) {
            plan.extra.push(f.clone());
        }
    }
    plan.delete = files;
    plan.module = true;

    let table = names::snake(&base);
    let migrations = project.resources().join("db/migration");
    let mut found: Vec<String> = std::fs::read_dir(&migrations)
        .map(|entries| {
            entries
                .flatten()
                .map(|e| e.file_name().to_string_lossy().to_string())
                .filter(|f| f.starts_with('V') && f.ends_with(&format!("__create_{table}.sql")))
                .collect()
        })
        .unwrap_or_default();
    found.sort();
    for f in found {
        plan.kept.push((
            format!("src/main/resources/db/migration/{f}"),
            format!("the {table} table stays, since it may hold data. Drop it in a new migration if you want it gone: `marlin g migration drop_{table} --empty`."),
        ));
    }
    Ok(format!("Classes in {package} are"))
}

/// The one file named `<candidate>.java` under src/main/java (with `@Module` when `module`),
/// narrowed by `--path` when several match.
fn find_one(project: &Project, candidates: &[String], args: &Args, module: bool, missing: &str) -> Result<PathBuf> {
    let mut found: Vec<PathBuf> = java_files(project)
        .into_iter()
        .filter(|p| p.starts_with(project.java_main()))
        .filter(|p| candidates.contains(&stem(p)))
        .filter(|p| !module || std::fs::read_to_string(p).is_ok_and(|s| declares_module(&s)))
        .collect();
    if let Some(path) = args.path {
        let dir = crate::generate::resolve_path(project, path)?;
        found.retain(|p| p.starts_with(&dir));
    }
    match found.len() {
        0 => bail!(
            "{missing}{}. Give the class name, such as `marlin remove {} {}`, or the name you gave marlin g.",
            args.path.map(|p| format!(" in {p}")).unwrap_or_default(),
            args.kind,
            candidates[0]
        ),
        1 => Ok(found.remove(0)),
        _ => {
            let packages: Vec<String> = found.iter().map(|p| project.package_of(p.parent().unwrap_or(p))).collect();
            let short = packages[0].strip_prefix(&format!("{}.", project.base_package)).unwrap_or(&packages[0]).to_string();
            bail!(
                "several classes are named {}: in {}. Pass the package with --path, such as --path {short}.",
                stem(&found[0]),
                packages.join(", ")
            )
        }
    }
}

/// Takes every class that goes out of every `@Module` list in the files that stay.
fn unregister_everywhere(project: &Project, classes: &[(String, PathBuf)], plan: &mut Plan) {
    for module in java_files(project).into_iter().filter(|p| p.starts_with(project.java_main()) && !plan.delete.contains(p)) {
        let Ok(original) = std::fs::read_to_string(&module) else { continue };
        if !declares_module(&original) {
            continue;
        }
        let mut text = original.clone();
        for (class, file) in classes {
            let package = project.package_of(file.parent().unwrap_or(file));
            for key in KEYS {
                while let Some(updated) = unregister(&text, key, class, &format!("{package}.{class}")) {
                    text = updated;
                    let entry = (class.clone(), project.relative(&module), key);
                    if !plan.unregistered.contains(&entry) {
                        plan.unregistered.push(entry);
                    }
                }
            }
        }
        if text != original {
            plan.updates.push((module, text));
        }
    }
}

/// The settings `marlin g client` and `marlin g grpc-client` added, for the clients that go.
fn settings(project: &Project, plan: &mut Plan) {
    let mut markers = Vec::new();
    for path in plan.delete.iter().filter(|p| p.starts_with(project.java_main())) {
        let class = stem(path);
        let source = std::fs::read_to_string(path).unwrap_or_default();
        if let Some(name) = class.strip_suffix("GrpcClientModule") {
            markers.push(format!("grpc-client-{}", names::kebab(name)));
        } else if let Some(name) = class.strip_suffix("Client").filter(|_| source.contains("@HttpClient")) {
            markers.push(format!("client-{}", names::kebab(name)));
        }
    }
    if markers.is_empty() {
        return;
    }
    let mut files: Vec<PathBuf> = std::fs::read_dir(project.resources())
        .map(|entries| {
            entries
                .flatten()
                .map(|e| e.path())
                .filter(|p| p.file_name().is_some_and(|n| {
                    let n = n.to_string_lossy();
                    n.starts_with("application") && (n.ends_with(".yml") || n.ends_with(".yaml"))
                }))
                .collect()
        })
        .unwrap_or_default();
    files.sort();
    files.push(project.root.join(".env.example"));
    for file in files {
        let Ok(original) = std::fs::read_to_string(&file) else { continue };
        let text = markers.iter().fold(original.clone(), |t, m| strip_markers(&t, m));
        if text != original {
            plan.updates.push((file, text));
        }
    }
}

/// The .proto file `marlin g grpc` wrote, unless code that stays uses its classes or another
/// .proto file imports it.
fn grpc_proto(project: &Project, simple: &str, plan: &mut Plan) {
    let snake = names::snake(simple);
    let proto_root = project.root.join("src/main/proto");
    let proto = proto_root.join(project.base_package.replace('.', "/")).join(&snake).join(format!("{snake}.proto"));
    if !proto.is_file() {
        return;
    }
    let stub = format!("{simple}Grpc");
    let import = proto.strip_prefix(&proto_root).map(|p| p.to_string_lossy().replace('\\', "/")).unwrap_or_default();
    let java_user = java_files(project)
        .into_iter()
        .filter(|p| !plan.delete.contains(p))
        .find(|p| std::fs::read_to_string(p).is_ok_and(|s| mentions(&s, &stub)));
    let proto_user = files_under(&proto_root)
        .into_iter()
        .filter(|p| *p != proto)
        .find(|p| std::fs::read_to_string(p).is_ok_and(|s| s.contains(&format!("import \"{import}\""))));
    match java_user.or(proto_user) {
        Some(user) => plan.kept.push((project.relative(&proto), format!("{} uses it.", project.relative(&user)))),
        None => plan.delete.push(proto),
    }
}

/// Lines in code that stays which use a class that goes: file, line number, the line. Module
/// files are read as they'll be once their entries are taken out.
fn still_used(project: &Project, classes: &[(String, PathBuf)], plan: &Plan) -> Vec<(String, usize, String)> {
    let mut lines = Vec::new();
    for path in java_files(project) {
        if plan.delete.contains(&path) {
            continue;
        }
        let text = match plan.updates.iter().find(|(p, _)| *p == path) {
            Some((_, updated)) => updated.clone(),
            None => std::fs::read_to_string(&path).unwrap_or_default(),
        };
        for (i, line) in text.lines().enumerate() {
            if classes.iter().any(|(class, _)| mentions(line, class)) {
                lines.push((project.relative(&path), i + 1, line.trim().to_string()));
            }
        }
    }
    lines
}

fn push_lines(text: &mut String, lines: &[(String, usize, String)]) {
    for (file, line, code) in lines.iter().take(15) {
        text.push_str(&format!("  {file}:{line}  {code}\n"));
    }
    if lines.len() > 15 {
        text.push_str(&format!("  and {} more lines\n", lines.len() - 15));
    }
}

/// Asks before deleting files `marlin g` didn't write; without a terminal, says to pass --yes.
fn confirm_extra(project: &Project, extra: &[PathBuf]) -> Result<()> {
    let listed: Vec<String> = extra.iter().map(|p| project.relative(p)).collect();
    if !(std::io::stdin().is_terminal() && std::io::stderr().is_terminal()) {
        bail!(
            "{} file{} in the package weren't written by marlin g: {}. Pass --yes to delete them too, or move them out of the \
             package first. Nothing was removed.",
            listed.len(),
            if listed.len() == 1 { "" } else { "s" },
            listed.join(", ")
        );
    }
    eprintln!("These files weren't written by marlin g:");
    for l in &listed {
        eprintln!("  {l}");
    }
    eprint!("Delete them too? [y/N] ");
    std::io::stderr().flush().ok();
    let mut answer = String::new();
    std::io::stdin().lock().read_line(&mut answer)?;
    if !matches!(answer.trim().to_lowercase().as_str(), "y" | "yes") {
        bail!("nothing was removed. Move those files out of the package, or answer y.");
    }
    Ok(())
}

/// Whether the app compiles after the removal.
enum Compiled {
    Yes,
    /// The compiler's error lines.
    No(String),
    /// Gradle failed before compiling, such as a dependency it couldn't download: its first lines.
    Unchecked(String),
}

/// Compiles main and test code.
fn compiles(project: &Project) -> Result<Compiled> {
    let out = crate::run::gradle_command(project)
        .args(["-q", "testClasses"])
        .output()
        .context("cannot run Gradle to check the app still compiles. Pass --no-check to skip that step.")?;
    if out.status.success() {
        return Ok(Compiled::Yes);
    }
    let stderr = String::from_utf8_lossy(&out.stderr);
    let indented = |lines: Vec<&str>| lines.iter().map(|l| format!("  {}", l.trim_end())).collect::<Vec<_>>().join("\n");
    let root = format!("{}/", project.root.display());
    let errors: Vec<String> = stderr.lines().filter(|l| l.contains("error:")).map(|l| l.trim().replace(&root, "")).take(15).collect();
    if errors.is_empty() {
        return Ok(Compiled::Unchecked(indented(stderr.lines().filter(|l| !l.trim().is_empty()).take(8).collect())));
    }
    Ok(Compiled::No(indented(errors.iter().map(String::as_str).collect())))
}

/// Every file under `dir`, sorted.
fn files_under(dir: &Path) -> Vec<PathBuf> {
    let mut files = Vec::new();
    let mut stack = vec![dir.to_path_buf()];
    while let Some(d) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&d) else { continue };
        for e in entries.flatten() {
            let path = e.path();
            if path.is_dir() {
                stack.push(path);
            } else {
                files.push(path);
            }
        }
    }
    files.sort();
    files
}

fn declares_module(source: &str) -> bool {
    source.lines().any(|l| l.trim_start().starts_with("@Module"))
}

fn stem(path: &Path) -> String {
    path.file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::{is_code, misuse, run, Args};
    use crate::generate::GenerateArgs;
    use crate::project::Project;

    fn app(tag: &str, arch: Option<&str>) -> Project {
        let root = std::env::temp_dir().join(format!("marlin-rm-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("src/main/resources")).unwrap();
        let arch = arch.map(|a| format!("architecture: {a}\n")).unwrap_or_default();
        std::fs::write(root.join("marlin.yml"), format!("name: shop\nbase-package: com.acme.shop\n{arch}")).unwrap();
        std::fs::write(root.join("build.gradle.kts"), "plugins {\n    // marlin:plugins-end\n}\n\ndependencies {\n    // marlin:dependencies-end\n}\n").unwrap();
        let main = root.join("src/main/java/com/acme/shop");
        std::fs::create_dir_all(&main).unwrap();
        std::fs::write(main.join("AppModule.java"), "package com.acme.shop;\n\nimport dev.blackmarlin.annotations.Module;\n\n@Module(imports = {})\npublic final class AppModule {\n}\n").unwrap();
        std::fs::write(root.join("src/main/resources/application.yml"), "marlin:\n  server:\n    port: 8080\n").unwrap();
        Project::load(&root).unwrap()
    }

    fn g(project: &Project, kind: &str, name: &str, path: Option<&str>) {
        let args = GenerateArgs { kind: kind.into(), name: name.into(), target: None, path: path.map(Into::into), flat: false,
            dry_run: false, force: true, empty: false, list_undeclared: false, log: false, topic: None, event: None, proto: None,
            encrypt: None, with: false, workspace: Default::default() };
        crate::generate::run(project, &args).unwrap();
    }

    fn remove<'a>(kind: &'a str, name: &'a str) -> Args<'a> {
        Args { kind, name, path: None, dry_run: false, force: true, allow_dirty: true, yes: false, check: false }
    }

    fn err(result: anyhow::Result<crate::output::Output>) -> String {
        match result {
            Ok(out) => panic!("expected an error, got: {}", out.text),
            Err(e) => e.to_string(),
        }
    }

    fn exists(project: &Project, rel: &str) -> bool {
        project.root.join(rel).exists()
    }

    fn read(project: &Project, rel: &str) -> String {
        std::fs::read_to_string(project.root.join(rel)).unwrap_or_else(|_| panic!("{rel} is missing"))
    }

    const MAIN: &str = "src/main/java/com/acme/shop";
    const TEST: &str = "src/test/java/com/acme/shop";

    #[test]
    fn code_is_a_kind_then_one_name_that_isnt_a_capability() {
        let words = |w: &[&str]| w.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        assert!(is_code(&words(&["co", "OrdersController"])));
        assert!(is_code(&words(&["c", "OrdersController"])));
        assert!(is_code(&words(&["res", "orders"])));
        assert!(is_code(&words(&["grpc", "Stock"])));
        assert!(!is_code(&words(&["grpc", "kafka"])), "two capabilities");
        assert!(!is_code(&words(&["redis", "cache"])));
        assert!(!is_code(&words(&["grpc"])));
        assert!(misuse(&words(&["co"])).unwrap().contains("marlin remove co OrdersController"));
        assert!(misuse(&words(&["s", "A", "B"])).is_some());
        assert!(misuse(&words(&["redis"])).is_none());
        assert!(misuse(&words(&["grpc"])).is_none(), "grpc alone is the capability");
    }

    #[test]
    fn a_controller_goes_with_its_test_and_its_entry_in_the_module() {
        let project = app("controller", None);
        g(&project, "m", "orders", None);
        g(&project, "co", "orders", Some("orders"));
        assert!(read(&project, &format!("{MAIN}/orders/OrdersModule.java")).contains("OrdersController"));

        let out = run(&project, &remove("c", "OrdersController")).unwrap();
        assert!(!out.failed, "{}", out.text);
        assert!(!exists(&project, &format!("{MAIN}/orders/OrdersController.java")));
        assert!(!exists(&project, &format!("{TEST}/orders/OrdersControllerTest.java")));
        let module = read(&project, &format!("{MAIN}/orders/OrdersModule.java"));
        assert!(!module.contains("OrdersController"), "{module}");
        assert!(out.text.contains("Took OrdersController out of src/main/java/com/acme/shop/orders/OrdersModule.java (controllers)"), "{}", out.text);
    }

    #[test]
    fn a_service_still_in_use_stops_the_command_unless_forced() {
        let project = app("used", None);
        g(&project, "res", "orders", None);
        let service = format!("{MAIN}/orders/OrdersService.java");

        let refused = run(&project, &Args { force: false, allow_dirty: false, ..remove("s", "OrdersService") });
        // Without --force the clean-tree check runs first; outside git it passes.
        let refused = refused.unwrap();
        assert!(refused.failed);
        assert!(refused.text.starts_with("OrdersService is still used, so nothing was removed:"), "{}", refused.text);
        assert!(refused.text.contains("OrdersController.java:"), "{}", refused.text);
        assert!(exists(&project, &service), "nothing is removed");

        let forced = run(&project, &remove("s", "OrdersService")).unwrap();
        assert!(!exists(&project, &service));
        assert!(forced.text.contains("Code that still uses it"), "{}", forced.text);
        assert!(exists(&project, &format!("{MAIN}/orders/OrdersController.java")), "code that stays is never touched");
    }

    #[test]
    fn a_resource_goes_as_a_package_in_every_layout_and_its_migration_stays() {
        for arch in ["feature", "layer", "hexagonal", "modular"] {
            let project = app(&format!("res-{arch}"), Some(arch));
            g(&project, "res", "orders", None);
            assert!(read(&project, &format!("{MAIN}/AppModule.java")).contains("OrdersModule"));

            let out = run(&project, &remove("res", "orders")).unwrap();
            assert!(!out.failed, "{arch}: {}", out.text);
            assert!(!exists(&project, &format!("{MAIN}/orders")), "{arch}: the package goes");
            assert!(!exists(&project, &format!("{TEST}/orders")), "{arch}: its tests go");
            let app_module = read(&project, &format!("{MAIN}/AppModule.java"));
            assert!(!app_module.contains("OrdersModule"), "{arch}: {app_module}");
            assert!(out.json["notWrittenByMarlin"].as_array().unwrap().is_empty(), "{arch}: {}", out.json);
            let kept = out.json["kept"].to_string();
            assert!(kept.contains("__create_orders.sql") && kept.contains("drop_orders"), "{arch}: {kept}");
            let migrations = std::fs::read_dir(project.resources().join("db/migration")).unwrap().count();
            assert_eq!(migrations, 1, "{arch}: the migration stays");
        }
    }

    #[test]
    fn files_marlin_g_didnt_write_need_yes() {
        let project = app("extra", None);
        g(&project, "res", "orders", None);
        let extra = format!("{MAIN}/orders/OrderEvents.java");
        std::fs::write(project.root.join(&extra), "package com.acme.shop.orders;\n\nclass OrderEvents {}\n").unwrap();

        let error = err(run(&project, &remove("res", "orders")));
        assert!(error.contains("OrderEvents.java") && error.contains("--yes") && error.contains("Nothing was removed"), "{error}");
        assert!(exists(&project, &extra));

        let out = run(&project, &Args { yes: true, ..remove("res", "orders") }).unwrap();
        assert!(!exists(&project, &format!("{MAIN}/orders")));
        assert!(out.text.contains("OrderEvents.java (not written by marlin g)"), "{}", out.text);
    }

    #[test]
    fn a_package_with_another_module_inside_is_refused() {
        let project = app("nested", None);
        g(&project, "res", "orders", None);
        g(&project, "m", "items", Some("orders"));
        let error = err(run(&project, &remove("res", "orders")));
        assert!(error.contains("holds another module, ItemsModule") && error.contains("marlin remove m ItemsModule"), "{error}");
        assert!(exists(&project, &format!("{MAIN}/orders/OrdersModule.java")));
    }

    #[test]
    fn a_client_takes_its_settings_with_it() {
        let project = app("client", None);
        g(&project, "cl", "payments", None);
        assert!(read(&project, "src/main/resources/application.yml").contains("payments:"));
        assert!(read(&project, ".env.example").contains("PAYMENTS_URL="));

        let out = run(&project, &remove("cl", "payments")).unwrap();
        assert!(!out.failed, "{}", out.text);
        let yml = read(&project, "src/main/resources/application.yml");
        assert!(!yml.contains("payments"), "{yml}");
        assert!(yml.contains("port: 8080"), "other settings stay: {yml}");
        assert!(!read(&project, ".env.example").contains("PAYMENTS_URL"));
        assert!(out.text.contains("marlin remove http-client"), "{}", out.text);
    }

    #[test]
    fn the_root_module_and_migrations_are_refused() {
        let project = app("refused", None);
        let error = err(run(&project, &remove("m", "AppModule")));
        assert!(error.contains("root module"), "{error}");
        let error = err(run(&project, &remove("mig", "create_orders")));
        assert!(error.contains("marlin g migration drop_orders"), "{error}");
    }

    #[test]
    fn several_classes_with_one_name_need_a_path() {
        let project = app("path", None);
        g(&project, "m", "orders", None);
        g(&project, "m", "billing", None);
        g(&project, "s", "audit", Some("orders"));
        g(&project, "s", "audit", Some("billing"));
        let error = err(run(&project, &remove("s", "AuditService")));
        assert!(error.contains("several classes are named AuditService") && error.contains("--path"), "{error}");

        run(&project, &Args { path: Some("billing"), ..remove("s", "audit") }).unwrap();
        assert!(!exists(&project, &format!("{MAIN}/billing/AuditService.java")));
        assert!(exists(&project, &format!("{MAIN}/orders/AuditService.java")));
    }

    #[test]
    fn a_grpc_service_takes_its_proto_unless_code_still_uses_it() {
        let project = app("grpc", None);
        g(&project, "grpc", "greeter", None);
        let proto = "src/main/proto/com/acme/shop/greeter/greeter.proto";
        assert!(exists(&project, proto));
        let user = format!("{MAIN}/Caller.java");
        std::fs::write(project.root.join(&user), "package com.acme.shop;\n\nclass Caller { GreeterGrpc.GreeterBlockingStub stub; }\n").unwrap();

        let out = run(&project, &remove("grpc", "Greeter")).unwrap();
        assert!(!exists(&project, &format!("{MAIN}/greeter/GreeterGrpcService.java")));
        assert!(exists(&project, proto), "Caller uses its classes: {}", out.text);
        assert!(out.text.contains("Caller.java uses it"), "{}", out.text);

        std::fs::remove_file(project.root.join(&user)).unwrap();
        g(&project, "grpc", "hello", None);
        run(&project, &remove("grpc", "Hello")).unwrap();
        assert!(!exists(&project, "src/main/proto/com/acme/shop/hello/hello.proto"));
    }

    #[test]
    fn a_dry_run_changes_nothing() {
        let project = app("dry", None);
        g(&project, "res", "orders", None);
        let out = run(&project, &Args { dry_run: true, ..remove("res", "orders") }).unwrap();
        assert!(out.text.contains("Would delete"), "{}", out.text);
        assert!(exists(&project, &format!("{MAIN}/orders/OrdersModule.java")));
        assert!(read(&project, &format!("{MAIN}/AppModule.java")).contains("OrdersModule"));
    }
}
