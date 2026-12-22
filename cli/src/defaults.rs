//! `marlin defaults`: choices saved on this machine for `marlin new` (ADR 0035) and the CLI's
//! colour theme. Kept in
//! `defaults.yml` under the user's config folder; environment variables win over it.

use std::collections::BTreeMap;
use std::path::PathBuf;

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::output::Output;

/// Each key, the environment variable that wins over it, and what it does.
const KEYS: [(&str, &str, &str); 2] = [
    ("package-prefix", "MARLIN_PACKAGE_PREFIX", "the package `marlin new <name>` puts the app under, e.g. com.acme"),
    ("theme", "MARLIN_THEME", "dark or light colours for this CLI's output; without it, marlin asks the terminal"),
];

/// The prefix new apps use when none is set: a placeholder, called out by `marlin new`.
pub const PLACEHOLDER_PREFIX: &str = "com.example";

/// `$XDG_CONFIG_HOME/marlin/defaults.yml`, `~/.config/marlin/defaults.yml`, or on Windows
/// `%APPDATA%\marlin\defaults.yml`. `MARLIN_CONFIG_HOME` replaces the folder (used by tests).
pub fn file() -> Option<PathBuf> {
    if let Some(dir) = env("MARLIN_CONFIG_HOME") {
        return Some(PathBuf::from(dir).join("defaults.yml"));
    }
    let base = if cfg!(windows) {
        env("APPDATA").map(PathBuf::from)
    } else {
        env("XDG_CONFIG_HOME").map(PathBuf::from).or_else(|| env("HOME").map(|h| PathBuf::from(h).join(".config")))
    }?;
    Some(base.join("marlin").join("defaults.yml"))
}

fn env(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|v| !v.trim().is_empty())
}

fn saved() -> BTreeMap<String, String> {
    file()
        .and_then(|f| std::fs::read_to_string(f).ok())
        .map(|text| crate::yaml::flatten(&text).into_iter().collect())
        .unwrap_or_default()
}

/// A default's value and where it came from: the environment variable, then the file.
pub fn get(key: &str) -> Option<(String, String)> {
    let (_, var, _) = KEYS.iter().find(|(k, _, _)| *k == key)?;
    if let Some(value) = env(var) {
        return Some((value.trim().to_string(), (*var).to_string()));
    }
    let path = file()?;
    saved().get(key).map(|v| (v.clone(), path.display().to_string()))
}

/// The package prefix for new apps, and whether it's the com.example placeholder.
pub fn package_prefix() -> (String, bool) {
    match get("package-prefix") {
        Some((value, _)) => (value, false),
        None => (PLACEHOLDER_PREFIX.to_string(), true),
    }
}

pub fn list() -> Result<Output> {
    let mut text = String::new();
    let mut values = serde_json::Map::new();
    for (key, var, about) in KEYS {
        match get(key) {
            Some((value, source)) => {
                text.push_str(&format!("{key}: {value}   (from {source})\n"));
                values.insert(key.into(), json!({ "value": value, "source": source }));
            }
            None => {
                text.push_str(&format!("{key}: not set: {about}. Set it with `marlin defaults set {key} <value>` or {var}.\n"));
                values.insert(key.into(), serde_json::Value::Null);
            }
        }
    }
    let path = file().map(|f| f.display().to_string()).unwrap_or_default();
    text.push_str(&format!("Saved in {path}\n"));
    Ok(Output::new(json!({ "file": path, "defaults": values }), text))
}

pub fn set(key: &str, value: &str) -> Result<Output> {
    known(key)?;
    let value = value.trim();
    if key == "package-prefix" {
        crate::new_project::validate_package(value)?;
    }
    if key == "theme" && value != "dark" && value != "light" {
        bail!("theme '{value}' isn't one marlin has: use dark or light (or `marlin defaults unset theme` to follow the terminal).");
    }
    let mut values = saved();
    values.insert(key.to_string(), value.to_string());
    let path = save(&values)?;
    if key == "theme" {
        return Ok(Output::new(
            json!({ "key": key, "value": value, "file": path }),
            format!("Saved {key}: {value} in {path}. marlin now prints {value}-theme colours in a terminal.\n"),
        ));
    }
    let example = format!("{value}.orders");
    Ok(Output::new(
        json!({ "key": key, "value": value, "file": path }),
        format!("Saved {key}: {value} in {path}. `marlin new orders` now uses {example}.\n"),
    ))
}

pub fn unset(key: &str) -> Result<Output> {
    known(key)?;
    let mut values = saved();
    let removed = values.remove(key).is_some();
    let path = save(&values)?;
    let text = if removed { format!("Removed {key} from {path}.\n") } else { format!("{key} wasn't set in {path}.\n") };
    Ok(Output::new(json!({ "key": key, "removed": removed, "file": path }), text))
}

fn known(key: &str) -> Result<()> {
    if KEYS.iter().any(|(k, _, _)| *k == key) {
        return Ok(());
    }
    let names: Vec<&str> = KEYS.iter().map(|(k, _, _)| *k).collect();
    bail!("unknown default '{key}'. Known: {}.", names.join(", "))
}

fn save(values: &BTreeMap<String, String>) -> Result<String> {
    let Some(path) = file() else {
        bail!("can't find your config folder: set HOME (or APPDATA on Windows), or use the MARLIN_PACKAGE_PREFIX variable instead.");
    };
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).with_context(|| format!("cannot create {}", dir.display()))?;
    }
    let mut text = String::from("# Saved by `marlin defaults set`. Used by `marlin new`.\n");
    for (k, v) in values {
        text.push_str(&format!("{k}: {v}\n"));
    }
    std::fs::write(&path, text).with_context(|| format!("cannot write {}", path.display()))?;
    Ok(path.display().to_string())
}
