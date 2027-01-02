//! `.marlin/generated.json`: the files `marlin add` created, each with a fingerprint of what it
//! wrote, so `marlin remove` deletes the ones still as written and keeps the ones you've edited.
//! It's committed with the project, so teammates' removes know the files too. Paths and contents
//! are kept with the base package written as `{{basePkg}}`, so the record survives `marlin package`.

use std::path::{Path, PathBuf};

use anyhow::{Context, Result};
use serde_json::{json, Map, Value};

use crate::project::Project;

const FILE: &str = ".marlin/generated.json";
const PKG: &str = "{{basePkg}}";

pub struct Record {
    files: Map<String, Value>,
    loaded: bool,
}

/// The record, or an empty one for apps that don't have it yet.
pub fn load(project: &Project) -> Record {
    let text = std::fs::read_to_string(project.root.join(FILE)).ok();
    let files = text
        .and_then(|t| serde_json::from_str::<Value>(&t).ok())
        .and_then(|v| v.get("files").and_then(Value::as_object).cloned())
        .unwrap_or_default();
    Record { loaded: !files.is_empty(), files }
}

/// Whether `marlin add` records a file it creates: sources and templates, not migrations (they're
/// never deleted) or files that are edited in place.
pub fn recorded_kind(path: &Path) -> bool {
    path.extension().is_some_and(|e| e == "java" || e == "hbs" || e == "jte")
}

/// The capability a file belongs to, whichever capability's `add` wrote it: `marlin add queue`
/// writes RedisModule when the app has none, but it stays until `marlin remove redis`.
pub fn owner<'a>(capability: &'a str, path: &Path) -> &'a str {
    let file = path.file_name().map(|f| f.to_string_lossy().to_string()).unwrap_or_default();
    match file.as_str() {
        "RedisModule.java" => "redis",
        "DatabaseModule.java" => "postgres",
        // They need notifications and stay until `marlin remove notifications`, whichever add wrote them.
        "ChatNotices.java" | "ChatMessageNotice.java" | "ChatMention.java" => "notifications",
        // It needs admin; `marlin remove chat` takes it too.
        "ChatReportsAdmin.java" => "admin",
        _ => capability,
    }
}

/// The fingerprint of `content` as it's recorded: with the base package written as `{{basePkg}}`.
pub fn fingerprint(project: &Project, content: &str) -> String {
    crate::deploy::hash(&content.replace(&project.base_package, PKG))
}

fn key(project: &Project, path: &Path) -> String {
    let pkg = format!("/{}/", project.base_package.replace('.', "/"));
    project.relative(path).replacen(&pkg, &format!("/{PKG}/"), 1)
}

impl Record {
    /// Records that `capability`'s `add` created `path` with `content`.
    pub fn put(&mut self, project: &Project, capability: &str, path: &Path, content: &str) {
        let owner = owner(capability, path);
        self.files.insert(key(project, path), json!({ "capability": owner, "fingerprint": fingerprint(project, content) }));
    }

    /// The files recorded for `capability`, with the fingerprint each was written with.
    pub fn files_of(&self, project: &Project, capability: &str) -> Vec<(PathBuf, String)> {
        let pkg = format!("/{}/", project.base_package.replace('.', "/"));
        self.files
            .iter()
            .filter(|(_, v)| v.get("capability").and_then(Value::as_str) == Some(capability))
            .filter_map(|(k, v)| {
                let path = project.root.join(k.replacen(&format!("/{PKG}/"), &pkg, 1));
                Some((path, v.get("fingerprint")?.as_str()?.to_string()))
            })
            .collect()
    }

    /// Keeps a recorded file's fingerprint current when the CLI itself changes it, such as `marlin
    /// add admin` listing ChatReportsAdmin in ChatModule. A file the developer edited (`before`
    /// isn't what was recorded) keeps its old fingerprint, so `remove` still keeps it.
    pub fn follow(&mut self, project: &Project, path: &Path, before: &str, after: &str) {
        let recorded = fingerprint(project, before);
        if let Some(entry) = self.files.get_mut(&key(project, path)) {
            if entry.get("fingerprint").and_then(Value::as_str) == Some(recorded.as_str()) {
                entry["fingerprint"] = json!(fingerprint(project, after));
            }
        }
    }

    pub fn forget(&mut self, project: &Project, path: &Path) {
        self.files.remove(&key(project, path));
    }

    /// Writes the record, unless there's nothing in it and there was no file before.
    pub fn save(&self, project: &Project) -> Result<()> {
        let path = project.root.join(FILE);
        if self.files.is_empty() && !self.loaded && !path.exists() {
            return Ok(());
        }
        let value = json!({
            "about": "Files `marlin add` created. `marlin remove` deletes the ones you haven't edited. Commit this file.",
            "version": 1,
            "files": self.files,
        });
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir)?;
        }
        std::fs::write(&path, format!("{}\n", serde_json::to_string_pretty(&value)?)).with_context(|| format!("cannot write {FILE}"))
    }
}
