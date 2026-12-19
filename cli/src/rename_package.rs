//! `marlin package <new.package>`: renames the base package (ADR 0035). Moves the folders under
//! src/main/java and src/test/java, rewrites the old package wherever it stands as a whole name,
//! dotted or as a path, in the project's text files, then compiles to prove nothing broke.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::process::Command;

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

/// Folders never walked: version control, build output, dependencies and machine keys.
const SKIPPED_DIRS: [&str; 7] = [".git", "build", ".gradle", "node_modules", ".marlin", ".idea", "out"];

/// File types that can name a package. Anything else (images, jars) is left alone.
const TEXT_EXTENSIONS: [&str; 15] =
    ["java", "kt", "kts", "gradle", "yml", "yaml", "properties", "md", "json", "xml", "toml", "txt", "sh", "jte", "hbs"];

pub struct RenameArgs<'a> {
    pub new_package: &'a str,
    pub dry_run: bool,
    pub force: bool,
    pub build: bool,
}

pub fn run(project: &Project, args: &RenameArgs) -> Result<Output> {
    let old = project.base_package.clone();
    let new = args.new_package.trim().to_string();
    crate::new_project::validate_package(&new)?;
    if new == old {
        bail!("the base package is already {old}. Pass the package to rename it to, e.g. `marlin package com.acme.orders`.");
    }
    if !args.dry_run && !args.force {
        check_clean_tree(project)?;
    }

    let plan = plan(project, &old, &new)?;
    let moved: Vec<(String, String)> =
        plan.moves.iter().map(|(from, to)| (project.relative(from), project.relative(to))).collect();
    let edited: Vec<String> = plan.edits.keys().map(|p| project.relative(&plan.final_path(p))).collect();
    if moved.is_empty() && edited.is_empty() {
        bail!("nothing in this project names {old}. Check base-package in marlin.yml.");
    }

    if !args.dry_run {
        apply(project, &plan)?;
    }
    let built = !args.dry_run && args.build;
    if built {
        eprintln!("Compiling to check the rename…");
        // Gradle's output goes to stderr, so stdout stays clean for --json and the MCP server.
        let status = crate::run::gradle_command(project)
            .args(["clean", "compileJava", "compileTestJava"])
            .stdin(std::process::Stdio::null())
            .stdout(std::io::stderr())
            .status()
            .context("cannot run Gradle. Is the gradlew script present and executable?")?;
        if !status.success() {
            bail!(
                "the rename is done but doesn't compile. Fix what Gradle reports above, or undo it with \
                 `git checkout -- . && git clean -fd` (the tree was clean before)."
            );
        }
    }

    let verb = if args.dry_run { "Would rename" } else { "Renamed" };
    let mut text = format!("{verb} {old} to {new}: {} files moved, {} files edited.\n", moved.len(), edited.len());
    if args.dry_run {
        for (from, to) in &moved {
            text.push_str(&format!("  move  {from} -> {to}\n"));
        }
        for path in &edited {
            text.push_str(&format!("  edit  {path}\n"));
        }
        text.push_str("Nothing was changed. Run it without --dry-run to rename.\n");
    } else {
        if built {
            text.push_str("It compiles. ");
        }
        text.push_str("Review with `git status`, reload the project in your IDE, then commit.\n");
    }
    Ok(Output::new(
        json!({ "from": old, "to": new, "dryRun": args.dry_run, "built": built,
                "moved": moved.iter().map(|(f, t)| json!({ "from": f, "to": t })).collect::<Vec<_>>(), "edited": edited }),
        text,
    ))
}

struct Plan {
    /// Old path → new path for every file under the old package folders.
    moves: BTreeMap<PathBuf, PathBuf>,
    /// Old path → new contents for every file whose text names the old package.
    edits: BTreeMap<PathBuf, String>,
    /// The old package folders, removed once they're empty.
    old_dirs: Vec<PathBuf>,
}

impl Plan {
    fn final_path(&self, path: &Path) -> PathBuf {
        self.moves.get(path).cloned().unwrap_or_else(|| path.to_path_buf())
    }
}

fn plan(project: &Project, old: &str, new: &str) -> Result<Plan> {
    let old_rel = old.replace('.', "/");
    let new_rel = new.replace('.', "/");
    let mut moves = BTreeMap::new();
    let mut old_dirs = Vec::new();
    for root in [project.java_main(), project.java_test()] {
        let from = root.join(&old_rel);
        if !from.is_dir() {
            continue;
        }
        let to = root.join(&new_rel);
        for file in files_under(&from)? {
            let rest = file.strip_prefix(&from).expect("walked from here");
            moves.insert(file.clone(), to.join(rest));
        }
        old_dirs.push(from);
    }
    for target in moves.values() {
        if target.exists() && !moves.contains_key(target) {
            bail!("{} already exists. Move it out of the way, or pick another package.", project.relative(target));
        }
    }

    let mut edits = BTreeMap::new();
    for file in project_text_files(&project.root)? {
        let Ok(text) = std::fs::read_to_string(&file) else { continue };
        let renamed = replace_name(&replace_name(&text, old, new, true), &old_rel, &new_rel, false);
        if renamed != text {
            edits.insert(file, renamed);
        }
    }
    Ok(Plan { moves, edits, old_dirs })
}

/// Reads everything first, then writes, so a package nested in the old one (or the reverse) works.
fn apply(project: &Project, plan: &Plan) -> Result<()> {
    let mut contents: BTreeMap<PathBuf, Vec<u8>> = BTreeMap::new();
    for from in plan.moves.keys() {
        let bytes = match plan.edits.get(from) {
            Some(text) => text.clone().into_bytes(),
            None => std::fs::read(from).with_context(|| format!("cannot read {}", project.relative(from)))?,
        };
        contents.insert(from.clone(), bytes);
    }
    for from in plan.moves.keys() {
        std::fs::remove_file(from).with_context(|| format!("cannot remove {}", project.relative(from)))?;
    }
    for (from, to) in &plan.moves {
        if let Some(parent) = to.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::write(to, &contents[from]).with_context(|| format!("cannot write {}", project.relative(to)))?;
    }
    for (path, text) in &plan.edits {
        if !plan.moves.contains_key(path) {
            std::fs::write(path, text).with_context(|| format!("cannot write {}", project.relative(path)))?;
        }
    }
    for dir in &plan.old_dirs {
        remove_empty_dirs(dir, &project.root);
    }
    Ok(())
}

/// Removes `dir` and the empty folders inside it, then its parents while they're empty, stopping
/// at src/main/java or src/test/java.
fn remove_empty_dirs(dir: &Path, root: &Path) {
    fn prune(dir: &Path) -> bool {
        let Ok(entries) = std::fs::read_dir(dir) else { return false };
        let mut empty = true;
        for entry in entries.flatten() {
            let path = entry.path();
            if !(path.is_dir() && prune(&path)) {
                empty = false;
            }
        }
        empty && std::fs::remove_dir(dir).is_ok()
    }
    prune(dir);
    let mut parent = dir.parent();
    while let Some(p) = parent {
        if p == root || p.ends_with("src/main/java") || p.ends_with("src/test/java") || std::fs::remove_dir(p).is_err() {
            break;
        }
        parent = p.parent();
    }
}

fn files_under(dir: &Path) -> Result<Vec<PathBuf>> {
    let mut out = Vec::new();
    for entry in std::fs::read_dir(dir).with_context(|| format!("cannot read {}", dir.display()))? {
        let path = entry?.path();
        if path.is_dir() {
            out.extend(files_under(&path)?);
        } else {
            out.push(path);
        }
    }
    Ok(out)
}

fn project_text_files(dir: &Path) -> Result<Vec<PathBuf>> {
    let mut out = Vec::new();
    for entry in std::fs::read_dir(dir).with_context(|| format!("cannot read {}", dir.display()))? {
        let path = entry?.path();
        let name = path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
        if path.is_dir() {
            if !SKIPPED_DIRS.contains(&name.as_str()) {
                out.extend(project_text_files(&path)?);
            }
        } else if is_text_file(&name) {
            out.push(path);
        }
    }
    Ok(out)
}

/// Text files that may name the package. `.env` holds secrets and `secrets-*.yml` is encrypted, so
/// neither is opened.
fn is_text_file(name: &str) -> bool {
    if name == ".env" || (name.starts_with(".env.") && name != ".env.example") {
        return false;
    }
    if name.starts_with("secrets-") {
        return false;
    }
    if name == "Dockerfile" || name.starts_with("Dockerfile.") || name == ".env.example" {
        return true;
    }
    name.rsplit_once('.').is_some_and(|(_, ext)| TEXT_EXTENSIONS.contains(&ext))
}

/// Replaces `old` where it stands as a whole name: not inside a longer identifier, and (for the
/// dotted form) not the tail of a longer package. A `.` or `/` after it is fine: sub-packages and
/// class names follow.
fn replace_name(text: &str, old: &str, new: &str, dotted: bool) -> String {
    let ident = |c: char| c.is_ascii_alphanumeric() || c == '_' || c == '$';
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    let mut prev: Option<char> = None;
    while let Some(at) = rest.find(old) {
        let before = rest[..at].chars().last().or(prev);
        let after = rest[at + old.len()..].chars().next();
        let starts = before.map_or(true, |c| !(ident(c) || (dotted && c == '.')));
        let ends = after.map_or(true, |c| !ident(c));
        out.push_str(&rest[..at]);
        if starts && ends {
            out.push_str(new);
        } else {
            out.push_str(old);
        }
        prev = old.chars().last();
        rest = &rest[at + old.len()..];
    }
    out.push_str(rest);
    out
}

fn check_clean_tree(project: &Project) -> Result<()> {
    let out = Command::new("git").args(["status", "--porcelain"]).current_dir(&project.root).output();
    match out {
        Ok(o) if o.status.success() => {
            if !o.stdout.is_empty() {
                bail!("the git working tree has uncommitted changes. Commit or stash them first, so `git` can undo the rename, or pass --force.");
            }
            Ok(())
        }
        _ => bail!("this project isn't in a git repository, so the rename couldn't be undone. Run `git init` and commit first, or pass --force."),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn replaces_whole_names_only() {
        let text = "package com.example.orders;\nimport com.example.orders.dto.X;\nimport com.example.ordersapi.Y;\n\
                    import xcom.example.orders.Z;\nimport org.com.example.orders.W;\nmainClass = \"com.example.orders.Main\"\n";
        let out = replace_name(text, "com.example.orders", "com.acme.shop", true);
        assert!(out.contains("package com.acme.shop;"));
        assert!(out.contains("import com.acme.shop.dto.X;"));
        assert!(out.contains("import com.example.ordersapi.Y;"));
        assert!(out.contains("import xcom.example.orders.Z;"));
        assert!(out.contains("import org.com.example.orders.W;"));
        assert!(out.contains("\"com.acme.shop.Main\""));

        let paths = replace_name("src/main/java/com/example/orders/Main.java and com/example/ordersx", "com/example/orders", "com/acme/shop", false);
        assert_eq!(paths, "src/main/java/com/acme/shop/Main.java and com/example/ordersx");
    }

    #[test]
    fn skips_secrets_and_binaries() {
        assert!(is_text_file("AppModule.java") && is_text_file("build.gradle.kts") && is_text_file("Dockerfile"));
        assert!(is_text_file(".env.example") && is_text_file("application.yml"));
        assert!(!is_text_file(".env") && !is_text_file(".env.local") && !is_text_file("secrets-prod.yml"));
        assert!(!is_text_file("logo.png") && !is_text_file("gradle-wrapper.jar"));
    }

    fn write(path: &Path, text: &str) {
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(path, text).unwrap();
    }

    fn scratch(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("marlin-rename-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    fn app(dir: &Path, package: &str) -> Project {
        let p = package.replace('.', "/");
        write(&dir.join("marlin.yml"), &format!("name: orders\nbase-package: {package}\narchitecture: layer\n"));
        write(&dir.join("build.gradle.kts"), &format!("group = \"{package}\"\napplication {{ mainClass = \"{package}.Main\" }}\n"));
        write(&dir.join(format!("src/main/java/{p}/Main.java")), &format!("package {package};\n\nimport {package}.orders.controller.OrdersController;\n"));
        write(&dir.join(format!("src/main/java/{p}/orders/controller/OrdersController.java")), &format!("package {package}.orders.controller;\n"));
        write(&dir.join(format!("src/test/java/{p}/orders/OrdersTest.java")), &format!("package {package}.orders;\n"));
        write(&dir.join("src/main/resources/application.yml"), &format!("marlin:\n  log:\n    levels:\n      {package}: debug\n"));
        write(&dir.join(".env"), &format!("SECRET=1 {package}\n"));
        Project::load(dir).unwrap()
    }

    #[test]
    fn renames_folders_and_text() {
        let dir = scratch("plain");
        let project = app(&dir, "com.example.orders");
        let args = RenameArgs { new_package: "com.acme.shop", dry_run: false, force: true, build: false };
        let out = run(&project, &args).unwrap();
        assert_eq!(out.json["moved"].as_array().unwrap().len(), 3);

        let main = std::fs::read_to_string(dir.join("src/main/java/com/acme/shop/Main.java")).unwrap();
        assert!(main.starts_with("package com.acme.shop;") && main.contains("import com.acme.shop.orders.controller.OrdersController;"));
        assert!(dir.join("src/main/java/com/acme/shop/orders/controller/OrdersController.java").is_file());
        assert!(dir.join("src/test/java/com/acme/shop/orders/OrdersTest.java").is_file());
        assert!(!dir.join("src/main/java/com").join("example").exists(), "the emptied folders are removed");
        assert!(std::fs::read_to_string(dir.join("marlin.yml")).unwrap().contains("base-package: com.acme.shop"));
        let build = std::fs::read_to_string(dir.join("build.gradle.kts")).unwrap();
        assert!(build.contains("group = \"com.acme.shop\"") && build.contains("\"com.acme.shop.Main\""));
        assert!(std::fs::read_to_string(dir.join("src/main/resources/application.yml")).unwrap().contains("com.acme.shop: debug"));
        assert!(std::fs::read_to_string(dir.join(".env")).unwrap().contains("com.example.orders"), ".env is never opened");
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn renames_into_a_nested_package_and_dry_runs() {
        let dir = scratch("nested");
        let project = app(&dir, "com.acme");
        let dry = run(&project, &RenameArgs { new_package: "com.acme.shop", dry_run: true, force: false, build: false }).unwrap();
        assert!(dry.text.contains("Would rename com.acme to com.acme.shop") && dir.join("src/main/java/com/acme/Main.java").is_file());

        run(&project, &RenameArgs { new_package: "com.acme.shop", dry_run: false, force: true, build: false }).unwrap();
        let main = std::fs::read_to_string(dir.join("src/main/java/com/acme/shop/Main.java")).unwrap();
        assert!(main.contains("import com.acme.shop.orders.controller.OrdersController;"));
        assert!(dir.join("src/main/java/com/acme/shop/orders/controller/OrdersController.java").is_file());
        assert!(!dir.join("src/main/java/com/acme/Main.java").exists());
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn refuses_without_git_unless_forced() {
        let dir = scratch("nogit");
        let project = app(&dir, "com.example.orders");
        let err = run(&project, &RenameArgs { new_package: "com.acme.shop", dry_run: false, force: false, build: false }).err().expect("refused");
        assert!(err.to_string().contains("--force"));
        let same = run(&project, &RenameArgs { new_package: "com.example.orders", dry_run: true, force: true, build: false }).err().expect("refused");
        assert!(same.to_string().contains("already"));
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
