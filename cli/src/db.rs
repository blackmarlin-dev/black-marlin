//! `marlin db sync`: applies the migrations to a throwaway Postgres in Docker, the way Flyway does
//! at startup, and writes `db/schema.json`. The processor checks `@Table` records against that
//! file, so a column typo or a type that doesn't fit fails the build instead of the first query.
//! The file is committed: builds stay offline, and CI checks the same snapshot.

use std::cmp::Ordering;
use std::io::Write;
use std::path::Path;
use std::process::{Command, Stdio};
use std::time::Duration;

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::output::Output;
use crate::project::Project;

const SNAPSHOT_SQL: &str = include_str!("db_snapshot.sql");
pub const DEFAULT_IMAGE: &str = "postgres:17-alpine";
const BUILD_MARKER: &str = "// marlin:db-schema";
const BUILD_END: &str = "// marlin:db-schema:end";

/// The build lines that pass the snapshot and migrations to the processor. `marlin db sync`
/// compiles once with `-Pmarlin.sync=<file>`, which turns the checks off and writes the queries.
const BUILD_BLOCK: &str = r#"// marlin:db-schema: the build checks @Table records and @Query SQL against db/schema.json; `marlin db sync` updates it.
tasks.named<JavaCompile>("compileJava") {
    val schema = layout.projectDirectory.file("db/schema.json").asFile
    val migrations = layout.projectDirectory.dir("src/main/resources/db/migration").asFile
    options.compilerArgs.addAll(listOf("-Amarlin.schema=$schema", "-Amarlin.migrations=$migrations"))
    providers.gradleProperty("marlin.sync").orNull?.let { options.compilerArgs.add("-Amarlin.sync=$it") }
    providers.gradleProperty("marlin.draft").orNull?.let { options.compilerArgs.add("-Amarlin.draft=$it") }
    inputs.files(schema, fileTree(migrations)).withPropertyName("marlinSchema").optional()
}
// marlin:db-schema:end
"#;

/// A Flyway migration file: `V<version>__<description>.sql`, or `R__<description>.sql` (run last).
#[derive(Debug, Clone, PartialEq)]
pub struct Migration {
    pub file: String,
    /// Empty for repeatable migrations.
    pub version: Vec<u64>,
}

impl Migration {
    pub fn parse(file: &str) -> Option<Migration> {
        let stem = file.strip_suffix(".sql")?;
        if let Some(rest) = stem.strip_prefix("R__") {
            return (!rest.is_empty()).then(|| Migration { file: file.to_string(), version: vec![] });
        }
        let (version, description) = stem.strip_prefix('V')?.split_once("__")?;
        if description.is_empty() {
            return None;
        }
        let parts: Option<Vec<u64>> = version.split(['.', '_']).map(|p| p.parse().ok()).collect();
        parts.filter(|p| !p.is_empty()).map(|version| Migration { file: file.to_string(), version })
    }

    fn repeatable(&self) -> bool {
        self.version.is_empty()
    }
}

/// Versioned migrations in version order (1.10 after 1.9), then repeatable ones by name.
pub fn ordered(mut list: Vec<Migration>) -> Result<Vec<Migration>> {
    list.sort_by(|a, b| match (a.repeatable(), b.repeatable()) {
        (false, false) => compare_versions(&a.version, &b.version),
        (true, true) => a.file.cmp(&b.file),
        (false, true) => Ordering::Less,
        (true, false) => Ordering::Greater,
    });
    for pair in list.windows(2) {
        if !pair[0].repeatable() && compare_versions(&pair[0].version, &pair[1].version) == Ordering::Equal {
            bail!("{} and {} have the same version. Renumber one: Flyway refuses to start with both.", pair[0].file, pair[1].file);
        }
    }
    Ok(list)
}

fn compare_versions(a: &[u64], b: &[u64]) -> Ordering {
    let len = a.len().max(b.len());
    for i in 0..len {
        let (x, y) = (a.get(i).copied().unwrap_or(0), b.get(i).copied().unwrap_or(0));
        match x.cmp(&y) {
            Ordering::Equal => continue,
            other => return other,
        }
    }
    Ordering::Equal
}

fn read_migrations(dir: &Path) -> Result<Vec<Migration>> {
    let mut list = Vec::new();
    if let Ok(entries) = std::fs::read_dir(dir) {
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if let Some(m) = Migration::parse(&name) {
                list.push(m);
            }
        }
    }
    ordered(list)
}

/// Removes the container when sync ends, however it ends.
struct Container(String);

impl Drop for Container {
    fn drop(&mut self) {
        let _ = Command::new("docker").args(["rm", "-f", &self.0]).stdout(Stdio::null()).stderr(Stdio::null()).status();
    }
}

fn docker(args: &[&str]) -> Result<std::process::Output> {
    Command::new("docker").args(args).output().context("couldn't run docker. Install Docker, or put it on PATH")
}

pub fn sync(project: &Project, image: &str) -> Result<Output> {
    let dir = project.resources().join("db/migration");
    let migrations = read_migrations(&dir)?;
    if migrations.is_empty() {
        bail!(
            "there are no migrations in {}. Add one with `marlin g migration <name>` (marlin g res writes one too), then run marlin db sync.",
            project.relative(&dir)
        );
    }
    let wired = wire_build(&project.root.join("build.gradle.kts"))?;
    let queries = compiled_queries(project)?;
    if !docker(&["info"]).is_ok_and(|o| o.status.success()) {
        bail!("Docker isn't running. marlin db sync applies the migrations to a throwaway Postgres in Docker; start Docker and run it again.");
    }

    let name = format!("marlin-db-sync-{}", std::process::id());
    let started = docker(&[
        "run", "-d", "--rm", "--name", &name, "--label", "dev.blackmarlin.db-sync=true",
        "-e", "POSTGRES_PASSWORD=sync", "-e", "POSTGRES_DB=app", image,
    ])?;
    if !started.status.success() {
        bail!("couldn't start {image}: {}", String::from_utf8_lossy(&started.stderr).trim());
    }
    let _container = Container(name.clone());
    wait_for_postgres(&name)?;

    let dir_arg = dir.to_string_lossy().to_string();
    let copied = docker(&["cp", &dir_arg, &format!("{name}:/migrations")])?;
    if !copied.status.success() {
        bail!("couldn't copy the migrations into the container: {}", String::from_utf8_lossy(&copied.stderr).trim());
    }
    for m in &migrations {
        let path = format!("/migrations/{}", m.file);
        let out = docker(&["exec", &name, "psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-1", "-U", "postgres", "-d", "app", "-f", &path])?;
        if !out.status.success() {
            bail!(
                "{} failed on a fresh database:\n{}\nFix the SQL in {}/{}, then run marlin db sync again.",
                m.file,
                String::from_utf8_lossy(&out.stderr).trim(),
                project.relative(&dir),
                m.file
            );
        }
    }

    let mut checksums = Vec::new();
    for m in &migrations {
        checksums.push(json!({ "file": m.file, "sha256": sha256_in(&name, &format!("/migrations/{}", m.file))? }));
    }
    let snapshot = describe(&name)?;
    let mut described = Vec::new();
    for query in &queries {
        described.push(describe_query(&name, query)?);
    }
    let failing: Vec<String> = described
        .iter()
        .filter(|q| !q["error"].is_null() || !q["nullError"].is_null())
        .map(|q| q["method"].as_str().unwrap_or_default().to_string())
        .collect();
    let tables = snapshot["tables"].as_array().map(Vec::len).unwrap_or(0);
    let document = json!({
        "version": 1,
        "comment": "Written by marlin db sync from the migrations below; the build checks @Table records against it. Commit it, and don't edit it by hand.",
        "postgres": snapshot["postgres"],
        "migrations": checksums,
        "enums": snapshot["enums"],
        "tables": snapshot["tables"],
        "queries": described,
    });
    let file = project.root.join("db/schema.json");
    std::fs::create_dir_all(file.parent().unwrap())?;
    std::fs::write(&file, serde_json::to_string_pretty(&document)? + "\n")?;
    let mut text = format!(
        "Wrote {}: {tables} {} from {} {} ({image}).",
        project.relative(&file),
        plural(tables, "table"),
        migrations.len(),
        plural(migrations.len(), "migration")
    );
    if !queries.is_empty() {
        text.push_str(&format!("\nPostgres described {} @Query {}.", queries.len(), if queries.len() == 1 { "method" } else { "methods" }));
    }
    if !failing.is_empty() {
        text.push_str(&format!("\nThese fail in Postgres, and the build will say why: {}.", failing.join(", ")));
    }
    if wired {
        text.push_str("\nbuild.gradle.kts now passes it to the processor, so the build checks @Table records and @Query SQL against it.");
    }
    text.push_str("\nCommit db/schema.json. Run marlin db sync again after changing a migration or a @Query.");
    Ok(Output::new(
        json!({ "schema": project.relative(&file), "tables": tables, "migrations": migrations.len(), "queries": queries.len(), "failingQueries": failing, "wiredBuild": wired }),
        text,
    ))
}

fn plural(n: usize, word: &str) -> String {
    if n == 1 { word.to_string() } else { format!("{word}s") }
}

fn wait_for_postgres(name: &str) -> Result<()> {
    // The image's init runs a socket-only server first; TCP answers once the real one is up.
    for _ in 0..240 {
        if docker(&["exec", name, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"]).is_ok_and(|o| o.status.success()) {
            return Ok(());
        }
        std::thread::sleep(Duration::from_millis(250));
    }
    bail!("Postgres in {name} didn't start within 60 s. Check `docker logs {name}`.")
}

fn sha256_in(container: &str, path: &str) -> Result<String> {
    let out = docker(&["exec", container, "sha256sum", path])?;
    let text = String::from_utf8_lossy(&out.stdout);
    text.split_whitespace().next().map(str::to_string).filter(|h| h.len() == 64).with_context(|| format!("couldn't checksum {path}"))
}

fn describe(container: &str) -> Result<Value> {
    let mut child = Command::new("docker")
        .args(["exec", "-i", container, "psql", "-X", "-At", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "app"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .context("couldn't run docker")?;
    child.stdin.take().unwrap().write_all(SNAPSHOT_SQL.as_bytes())?;
    let out = child.wait_with_output()?;
    if !out.status.success() {
        bail!("reading the schema failed: {}", String::from_utf8_lossy(&out.stderr).trim());
    }
    serde_json::from_slice(&out.stdout).context("the schema query didn't return JSON")
}

/// Adds the processor options to build.gradle.kts, or brings an older block up to date; true
/// when it changed the file.
fn wire_build(build: &Path) -> Result<bool> {
    let text = std::fs::read_to_string(build).with_context(|| format!("couldn't read {}", build.display()))?;
    if text.contains(BUILD_BLOCK) {
        return Ok(false);
    }
    let mut kept = String::new();
    let mut lines = text.lines();
    while let Some(line) = lines.next() {
        if !line.starts_with(BUILD_MARKER) {
            kept.push_str(line);
            kept.push('\n');
            continue;
        }
        // An older block: skip to its end marker, or to the closing brace the first version ended with.
        for rest in lines.by_ref() {
            if rest == BUILD_END || rest == "}" {
                break;
            }
        }
    }
    let mut out = kept.trim_end().to_string();
    out.push_str("\n\n");
    out.push_str(BUILD_BLOCK);
    std::fs::write(build, out)?;
    Ok(true)
}

/// The SQL that makes db/schema.json match the app's `@Table` records, drafted by the processor
/// from the same checks the build runs. None when the project has no snapshot to compare with.
pub fn draft(project: &Project) -> Result<Option<String>> {
    if !project.root.join("db/schema.json").is_file() {
        return Ok(None);
    }
    wire_build(&project.root.join("build.gradle.kts"))?;
    let file = project.root.join("build/marlin/draft.sql");
    let _ = std::fs::remove_file(&file);
    let out = crate::run::gradle_command(project)
        .args(["-q", "compileJava", "--rerun", &format!("-Pmarlin.draft={}", file.display())])
        .output()
        .context("couldn't run Gradle. Is the gradlew script present and executable?")?;
    if !out.status.success() {
        bail!(
            "the app doesn't compile, so there's nothing to draft from:\n{}\nFix these, then run marlin g migration again.",
            String::from_utf8_lossy(&out.stderr).trim()
        );
    }
    // A framework older than drafting writes nothing: treat it as nothing to draft.
    Ok(Some(std::fs::read_to_string(&file).unwrap_or_default()))
}

/// The indexes in db/schema.json that no `@Index` or `@Unique` declares, from a draft build.
pub fn undeclared(project: &Project) -> Result<Output> {
    if !project.root.join("db/schema.json").is_file() {
        bail!("there's no db/schema.json to list indexes from. Run `marlin db sync` first.");
    }
    crate::db::draft(project)?;
    let file = project.root.join("build/marlin/draft.sql.undeclared");
    let Ok(text) = std::fs::read_to_string(&file) else {
        bail!("this version of the framework doesn't list indexes. Upgrade dev.blackmarlin to the CLI's version, {}.",
            env!("CARGO_PKG_VERSION"));
    };
    let lines: Vec<&str> = text.lines().filter(|l| !l.is_empty()).collect();
    let data = json!({ "undeclared": lines });
    if lines.is_empty() {
        return Ok(Output::new(data, "Every index on the @Table records' tables is declared with @Index or @Unique."));
    }
    Ok(Output::new(
        data,
        format!(
            "Indexes no @Index or @Unique declares ({}). They're fine to keep; declare the ones queries rely on, so the build checks them:\n  {}",
            lines.len(),
            lines.join("\n  ")
        ),
    ))
}

/// Compiles once in sync mode and reads the queries the processor wrote.
fn compiled_queries(project: &Project) -> Result<Vec<Value>> {
    let sources = project.root.join("src/main/java");
    if !mentions_query(&sources) {
        return Ok(vec![]);
    }
    let file = project.root.join("build/marlin/queries.json");
    let _ = std::fs::remove_file(&file);
    let out = crate::run::gradle_command(project)
        .args(["-q", "compileJava", "--rerun", &format!("-Pmarlin.sync={}", file.display())])
        .output()
        .context("couldn't run Gradle. Is the gradlew script present and executable?")?;
    if !out.status.success() {
        bail!(
            "the app doesn't compile, so marlin db sync can't read its @Query methods:\n{}\nFix the build, then run marlin db sync again.",
            String::from_utf8_lossy(&out.stderr).trim()
        );
    }
    let Ok(text) = std::fs::read_to_string(&file) else {
        // A framework older than the query checks writes nothing.
        return Ok(vec![]);
    };
    let parsed: Value = serde_json::from_str(&text).with_context(|| format!("{} isn't valid JSON", file.display()))?;
    Ok(parsed["queries"].as_array().cloned().unwrap_or_default())
}

/// Whether any source file has a @Query; without one, sync skips compiling.
fn mentions_query(dir: &Path) -> bool {
    let Ok(entries) = std::fs::read_dir(dir) else { return false };
    entries.flatten().any(|entry| {
        let path = entry.path();
        if path.is_dir() {
            mentions_query(&path)
        } else {
            path.extension().is_some_and(|e| e == "java")
                && std::fs::read_to_string(&path).is_ok_and(|t| t.contains("@Query"))
        }
    })
}

/// Asks Postgres to prepare a query with the types the app sends, and describe its result.
fn describe_query(container: &str, query: &Value) -> Result<Value> {
    let sql = query["sql"].as_str().unwrap_or_default();
    let params: Vec<&Value> = query["params"].as_array().map(|p| p.iter().collect()).unwrap_or_default();
    let typed: Vec<String> = params.iter().map(|p| p["type"].as_str().unwrap_or("unknown").to_string()).collect();
    let mut described = query.clone();
    let (columns, error) = prepare(container, sql, &typed, true)?;
    described["columns"] = columns.map(Value::Array).unwrap_or(Value::Null);
    described["error"] = error.clone().unwrap_or(Value::Null);
    described["nullError"] = Value::Null;
    if error.is_none() && params.iter().any(|p| p["nullable"].as_bool() == Some(true)) {
        // A null is bound without a type, so Postgres has to infer it from the SQL.
        let untyped: Vec<String> = params
            .iter()
            .zip(&typed)
            .map(|(p, t)| if p["nullable"].as_bool() == Some(true) { "unknown".into() } else { t.clone() })
            .collect();
        let (_, null_error) = prepare(container, sql, &untyped, false)?;
        described["nullError"] = null_error.unwrap_or(Value::Null);
    }
    Ok(described)
}

/// PREPAREs the statement; returns its result columns (None when it returns no rows) or the error.
fn prepare(container: &str, sql: &str, types: &[String], describe: bool) -> Result<(Option<Vec<Value>>, Option<Value>)> {
    let mut script = if types.is_empty() {
        format!("PREPARE marlin_q AS {sql};\n")
    } else {
        format!("PREPARE marlin_q ({}) AS {sql};\n", types.join(", "))
    };
    if describe {
        let nulls = vec!["NULL"; types.len()].join(", ");
        script.push_str(&if types.is_empty() { "EXECUTE marlin_q \\gdesc\n".to_string() } else { format!("EXECUTE marlin_q ({nulls}) \\gdesc\n") });
    }
    let mut child = Command::new("docker")
        .args(["exec", "-i", container, "psql", "-X", "-q", "-At", "-F", "\u{1f}", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "app"])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .context("couldn't run docker")?;
    child.stdin.take().unwrap().write_all(script.as_bytes())?;
    let out = child.wait_with_output()?;
    if !out.status.success() {
        return Ok((None, Some(postgres_error(&String::from_utf8_lossy(&out.stderr)))));
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let columns: Vec<Value> = text
        .lines()
        .filter_map(|line| line.split_once('\u{1f}'))
        .map(|(name, ty)| json!({ "name": name, "type": ty }))
        .collect();
    Ok((if columns.is_empty() { None } else { Some(columns) }, None))
}

/// The ERROR and HINT lines of psql's stderr.
fn postgres_error(stderr: &str) -> Value {
    let field = |label: &str| {
        stderr
            .lines()
            .find_map(|l| l.find(label).map(|at| l[at + label.len()..].trim().to_string()))
    };
    json!({
        "message": field("ERROR:").unwrap_or_else(|| stderr.trim().to_string()),
        "hint": field("HINT:"),
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn files(list: &[Migration]) -> Vec<&str> {
        list.iter().map(|m| m.file.as_str()).collect()
    }

    #[test]
    fn orders_migrations_as_flyway_does() {
        let names = ["V10__c.sql", "V2__b.sql", "R__views.sql", "V1_1__a2.sql", "V1__a.sql", "notes.txt", "V3.sql", "R__a.sql"];
        let parsed: Vec<Migration> = names.iter().filter_map(|n| Migration::parse(n)).collect();
        let list = ordered(parsed).unwrap();
        assert_eq!(files(&list), ["V1__a.sql", "V1_1__a2.sql", "V2__b.sql", "V10__c.sql", "R__a.sql", "R__views.sql"]);
    }

    #[test]
    fn duplicate_versions_are_an_error() {
        let parsed = vec![Migration::parse("V1__a.sql").unwrap(), Migration::parse("V1.0__b.sql").unwrap()];
        let error = ordered(parsed).unwrap_err().to_string();
        assert!(error.contains("have the same version"), "{error}");
    }

    #[test]
    fn wires_the_build_once() {
        let dir = std::env::temp_dir().join(format!("marlin-db-wire-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let build = dir.join("build.gradle.kts");
        std::fs::write(&build, "plugins {\n    application\n}\n").unwrap();
        assert!(wire_build(&build).unwrap());
        assert!(!wire_build(&build).unwrap());
        let text = std::fs::read_to_string(&build).unwrap();
        assert_eq!(text.matches("// marlin:db-schema: ").count(), 1);
        assert_eq!(text.matches(BUILD_END).count(), 1);
        assert!(text.contains("-Amarlin.schema=$schema"), "{text}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn replaces_the_first_version_of_the_block() {
        let dir = std::env::temp_dir().join(format!("marlin-db-upgrade-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let build = dir.join("build.gradle.kts");
        let old = "plugins {\n    application\n}\n\n// marlin:db-schema: the build checks @Table records against db/schema.json.\ntasks.withType<JavaCompile>().configureEach {\n    val schema = 1\n}\n\napplication {\n    mainClass = \"x\"\n}\n";
        std::fs::write(&build, old).unwrap();
        assert!(wire_build(&build).unwrap());
        let text = std::fs::read_to_string(&build).unwrap();
        assert!(!text.contains("withType<JavaCompile>"), "{text}");
        assert!(text.contains("application {\n    mainClass"), "{text}");
        assert!(text.contains("-Amarlin.sync=$it") && text.contains("-Amarlin.draft=$it"), "{text}");
        assert!(text.trim_end().ends_with(BUILD_END), "{text}");
        assert!(!wire_build(&build).unwrap());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn reads_the_error_and_hint_from_psql() {
        let error = postgres_error("psql:<stdin>:1: ERROR:  column \"nmae\" does not exist\nLINE 1: PREPARE marlin_q AS select nmae\n                                   ^\nHINT:  Perhaps you meant to reference the column \"orders.name\".\n");
        assert_eq!(error["message"], "column \"nmae\" does not exist");
        assert_eq!(error["hint"], "Perhaps you meant to reference the column \"orders.name\".");
    }
}
