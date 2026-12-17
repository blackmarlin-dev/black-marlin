//! `marlin routes`, `graph` and `explain`, read from the `marlin-metadata.json` the annotation
//! processor writes at compile time. Nothing has to be running.

use std::path::{Path, PathBuf};
use std::time::SystemTime;

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::output::Output;
use crate::project::Project;

pub struct Metadata {
    pub value: Value,
    pub path: PathBuf,
    pub stale: bool,
}

pub fn load(project: &Project) -> Result<Metadata> {
    let candidates = [
        "build/classes/java/main/META-INF/marlin/marlin-metadata.json",
        "target/classes/META-INF/marlin/marlin-metadata.json",
    ];
    let path = candidates.iter().map(|c| project.root.join(c)).find(|p| p.is_file());
    let Some(path) = path else {
        bail!("no marlin-metadata.json yet. Compile the app first: `marlin build` or `./gradlew classes`.");
    };
    let text = std::fs::read_to_string(&path).with_context(|| format!("cannot read {}", path.display()))?;
    let value: Value = serde_json::from_str(&text).context("marlin-metadata.json isn't valid JSON; rebuild the app")?;
    let written = std::fs::metadata(&path).and_then(|m| m.modified()).unwrap_or(SystemTime::UNIX_EPOCH);
    let stale = newest_java(&project.java_main()) > written;
    Ok(Metadata { value, path, stale })
}

fn newest_java(dir: &Path) -> SystemTime {
    let mut newest = SystemTime::UNIX_EPOCH;
    let mut stack = vec![dir.to_path_buf()];
    while let Some(d) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&d) else { continue };
        for e in entries.flatten() {
            let p = e.path();
            if p.is_dir() {
                stack.push(p);
            } else if p.extension().is_some_and(|x| x == "java") {
                if let Ok(m) = e.metadata().and_then(|m| m.modified()) {
                    newest = newest.max(m);
                }
            }
        }
    }
    newest
}

/// Finds `.globalPrefix("/api")` in the app's sources, since the prefix is set at runtime.
fn global_prefix(project: &Project) -> String {
    let mut stack = vec![project.java_main()];
    while let Some(d) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&d) else { continue };
        for e in entries.flatten() {
            let p = e.path();
            if p.is_dir() {
                stack.push(p);
            } else if p.extension().is_some_and(|x| x == "java") {
                let text = std::fs::read_to_string(&p).unwrap_or_default();
                if let Some(i) = text.find(".globalPrefix(\"") {
                    let rest = &text[i + ".globalPrefix(\"".len()..];
                    if let Some(end) = rest.find('"') {
                        return rest[..end].trim_end_matches('/').to_string();
                    }
                }
            }
        }
    }
    String::new()
}

fn stale_note(m: &Metadata) -> &'static str {
    if m.stale {
        "Note: sources changed since the last build; rebuild for current results.\n"
    } else {
        ""
    }
}

fn simple(name: &str) -> &str {
    name.rsplit('.').next().unwrap_or(name)
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array().map(|a| a.iter().filter_map(|s| s.as_str().map(str::to_string)).collect()).unwrap_or_default()
}

pub fn routes(project: &Project) -> Result<Output> {
    let m = load(project)?;
    let prefix = global_prefix(project);
    let mut rows = Vec::new();
    let mut out = Vec::new();
    for r in m.value["routes"].as_array().cloned().unwrap_or_default() {
        let method = r["method"].as_str().unwrap_or_default().to_string();
        let path = format!("{prefix}{}", r["path"].as_str().unwrap_or_default());
        let handler = r["handler"].as_str().unwrap_or_default().to_string();
        let guards: Vec<String> = strings(&r["guards"]).iter().map(|g| simple(g).to_string()).collect();
        rows.push((method.clone(), path.clone(), simple_handler(&handler), guards.join(", ")));
        let mut entry = r.clone();
        entry["path"] = json!(path);
        out.push(entry);
    }
    let w_method = rows.iter().map(|r| r.0.len()).max().unwrap_or(6).max(6);
    let w_path = rows.iter().map(|r| r.1.len()).max().unwrap_or(4).max(4);
    let w_handler = rows.iter().map(|r| r.2.len()).max().unwrap_or(7).max(7);
    let mut text = format!("{:w_method$}  {:w_path$}  {:w_handler$}  GUARDS\n", "METHOD", "PATH", "HANDLER");
    for (method, path, handler, guards) in &rows {
        text.push_str(&format!("{method:w_method$}  {path:w_path$}  {handler:w_handler$}  {guards}\n"));
    }
    if rows.is_empty() {
        text = "No routes. Add a @Controller to a module's controllers.\n".into();
    }
    text.push_str(stale_note(&m));
    Ok(Output::new(json!({ "routes": out, "globalPrefix": prefix, "stale": m.stale }), text))
}

fn simple_handler(handler: &str) -> String {
    match handler.split_once('#') {
        Some((class, method)) => format!("{}.{method}", simple(class)),
        None => handler.to_string(),
    }
}

pub fn graph(project: &Project, format: &str) -> Result<Output> {
    let m = load(project)?;
    let modules = m.value["modules"].as_array().cloned().unwrap_or_default();
    let text = match format {
        "mermaid" => {
            let mut s = String::from("graph LR\n");
            for module in &modules {
                let name = module["name"].as_str().unwrap_or_default();
                let imports = strings(&module["imports"]);
                if imports.is_empty() {
                    s.push_str(&format!("  {name}\n"));
                }
                for import in imports {
                    s.push_str(&format!("  {name} --> {}\n", simple(&import)));
                }
            }
            s
        }
        "text" | "json" => {
            let mut s = String::new();
            for module in &modules {
                s.push_str(&format!("{}\n", module["name"].as_str().unwrap_or_default()));
                for (label, key) in [("imports", "imports"), ("providers", "providers"), ("controllers", "controllers"), ("exports", "exports")] {
                    let items: Vec<String> = strings(&module[key]).iter().map(|i| simple(i).to_string()).collect();
                    if !items.is_empty() {
                        s.push_str(&format!("  {label:<12} {}\n", items.join(", ")));
                    }
                }
            }
            s.push_str(stale_note(&m));
            s
        }
        other => bail!("unknown format '{other}'. Use text, mermaid or json."),
    };
    Ok(Output::new(json!({ "modules": modules, "stale": m.stale }), text))
}

pub fn explain(project: &Project, query: &str) -> Result<Output> {
    let m = load(project)?;
    let modules = m.value["modules"].as_array().cloned().unwrap_or_default();
    let wanted = query.to_lowercase().replace(['-', '_'], "");
    let module = modules
        .iter()
        .find(|mo| {
            let name = mo["name"].as_str().unwrap_or_default().to_lowercase();
            name == wanted || name == format!("{wanted}module")
        })
        .cloned();
    let Some(module) = module else {
        let names: Vec<&str> = modules.iter().filter_map(|mo| mo["name"].as_str()).collect();
        bail!("no module named '{query}'. Modules: {}.", names.join(", "));
    };
    let type_name = module["type"].as_str().unwrap_or_default().to_string();
    let name = module["name"].as_str().unwrap_or_default().to_string();
    let imported_by: Vec<String> = modules
        .iter()
        .filter(|mo| strings(&mo["imports"]).contains(&type_name))
        .filter_map(|mo| mo["name"].as_str().map(str::to_string))
        .collect();
    let routes: Vec<Value> = m.value["routes"]
        .as_array()
        .cloned()
        .unwrap_or_default()
        .into_iter()
        .filter(|r| r["module"].as_str() == Some(type_name.as_str()))
        .collect();

    let list = |key: &str| -> String {
        let items: Vec<String> = strings(&module[key]).iter().map(|i| simple(i).to_string()).collect();
        if items.is_empty() { "none".into() } else { items.join(", ") }
    };
    let mut text = format!("{name} ({type_name})\n");
    text.push_str(&format!("  Owns providers:   {}\n", list("providers")));
    text.push_str(&format!("  Controllers:      {}\n", list("controllers")));
    text.push_str(&format!("  Exports:          {}\n", list("exports")));
    text.push_str(&format!("  Imports:          {}\n", list("imports")));
    text.push_str(&format!(
        "  Imported by:      {}\n",
        if imported_by.is_empty() { "none".to_string() } else { imported_by.join(", ") }
    ));
    if routes.is_empty() {
        text.push_str("  Serves:           no routes\n");
    } else {
        text.push_str("  Serves:\n");
        for r in &routes {
            text.push_str(&format!(
                "    {} {} -> {}\n",
                r["method"].as_str().unwrap_or_default(),
                r["path"].as_str().unwrap_or_default(),
                simple_handler(r["handler"].as_str().unwrap_or_default())
            ));
        }
    }
    text.push_str(stale_note(&m));
    Ok(Output::new(
        json!({ "module": module, "importedBy": imported_by, "routes": routes, "stale": m.stale }),
        text,
    ))
}

#[allow(dead_code)]
pub fn metadata_path(project: &Project) -> Option<PathBuf> {
    load(project).ok().map(|m| m.path)
}
