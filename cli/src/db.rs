//! `marlin db sync`: applies the migrations to a throwaway Postgres in Docker, the way Flyway does
//! at startup, and writes `db/schema.json`. The processor checks `@Table` records against that
//! file, so a column typo or a type that doesn't fit fails the build instead of the first query.
//! The file is committed: builds stay offline, and CI checks the same snapshot.

use std::cmp::Ordering;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::Duration;

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::output::Output;
use crate::project::Project;

const SNAPSHOT_SQL: &str = include_str!("db_snapshot.sql");
pub const DEFAULT_IMAGE: &str = "postgres:17-alpine";
const BUILD_MARKER: &str = "// marlin:db-schema";

/// The build lines that pass the snapshot and migrations to the processor.
const BUILD_BLOCK: &str = r#"
// marlin:db-schema: the build checks @Table records against db/schema.json; `marlin db sync` updates it.
tasks.withType<JavaCompile>().configureEach {
    val schema = layout.projectDirectory.file("db/schema.json").asFile
    val migrations = layout.projectDirectory.dir("src/main/resources/db/migration").asFile
    options.compilerArgs.addAll(listOf("-Amarlin.schema=$schema", "-Amarlin.migrations=$migrations"))
    inputs.files(schema, fileTree(migrations)).withPropertyName("marlinSchema").optional()
}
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
    let tables = snapshot["tables"].as_array().map(Vec::len).unwrap_or(0);
    let document = json!({
        "version": 1,
        "comment": "Written by marlin db sync from the migrations below; the build checks @Table records against it. Commit it, and don't edit it by hand.",
        "postgres": snapshot["postgres"],
        "migrations": checksums,
        "enums": snapshot["enums"],
        "tables": snapshot["tables"],
    });
    let file = project.root.join("db/schema.json");
    std::fs::create_dir_all(file.parent().unwrap())?;
    std::fs::write(&file, serde_json::to_string_pretty(&document)? + "\n")?;
    let wired = wire_build(&project.root.join("build.gradle.kts"))?;

    let mut text = format!(
        "Wrote {}: {tables} {} from {} {} ({image}).",
        project.relative(&file),
        plural(tables, "table"),
        migrations.len(),
        plural(migrations.len(), "migration")
    );
    if wired {
        text.push_str("\nbuild.gradle.kts now passes it to the processor, so the build checks @Table records against it.");
    }
    text.push_str("\nCommit db/schema.json. Run marlin db sync again after adding or changing a migration.");
    Ok(Output::new(
        json!({ "schema": project.relative(&file), "tables": tables, "migrations": migrations.len(), "wiredBuild": wired }),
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

/// Adds the processor options to build.gradle.kts once; true when it changed the file.
fn wire_build(build: &PathBuf) -> Result<bool> {
    let text = std::fs::read_to_string(build).with_context(|| format!("couldn't read {}", build.display()))?;
    if text.contains(BUILD_MARKER) {
        return Ok(false);
    }
    let mut out = text.trim_end().to_string();
    out.push('\n');
    out.push_str(BUILD_BLOCK);
    std::fs::write(build, out)?;
    Ok(true)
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
        assert_eq!(text.matches(BUILD_MARKER).count(), 1);
        assert!(text.contains("-Amarlin.schema=$schema"), "{text}");
        let _ = std::fs::remove_dir_all(&dir);
    }
}
