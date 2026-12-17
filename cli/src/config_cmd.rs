//! `marlin config [profile]`: the files a profile loads and each key's effective value, with its
//! source, using the same precedence as the runtime: application.yml, profile files in order,
//! .env files, environment variables. Secret-looking values are masked.

use std::collections::BTreeMap;
use std::path::PathBuf;

use anyhow::{bail, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;
use crate::yaml;

const SECRET_HINTS: [&str; 5] = ["secret", "password", "token", "key", "credential"];

pub fn run(project: &Project, profile: Option<&str>) -> Result<Output> {
    let profiles: Vec<String> = profile
        .map(|p| p.split(',').map(str::trim).filter(|s| !s.is_empty()).map(str::to_string).collect())
        .unwrap_or_default();

    let mut values: BTreeMap<String, String> = BTreeMap::new();
    let mut sources: BTreeMap<String, String> = BTreeMap::new();
    let mut loaded = Vec::new();

    let mut files = vec![("application.yml".to_string(), false)];
    files.extend(profiles.iter().map(|p| (format!("application-{p}.yml"), true)));
    for (file, required) in &files {
        let mut found = false;
        for candidate in [project.resources().join(file), project.root.join("config").join(file)] {
            if let Ok(text) = std::fs::read_to_string(&candidate) {
                found = true;
                loaded.push(project.relative(&candidate));
                for (k, v) in yaml::flatten(&text) {
                    sources.insert(k.clone(), project.relative(&candidate));
                    values.insert(k, v);
                }
            }
        }
        if *required && !found {
            bail!("profile file {file} doesn't exist in src/main/resources or ./config; startup would fail.");
        }
    }

    let mut dotenv: BTreeMap<String, String> = BTreeMap::new();
    let mut env_files = vec![PathBuf::from(".env")];
    env_files.extend(profiles.iter().map(|p| PathBuf::from(format!(".env.{p}"))));
    for f in env_files {
        if let Ok(text) = std::fs::read_to_string(project.root.join(&f)) {
            loaded.push(f.display().to_string());
            for line in text.lines() {
                let line = line.trim();
                let line = line.strip_prefix("export ").unwrap_or(line);
                if line.is_empty() || line.starts_with('#') {
                    continue;
                }
                if let Some((k, v)) = line.split_once('=') {
                    dotenv.insert(k.trim().to_string(), v.trim().trim_matches('"').trim_matches('\'').to_string());
                }
            }
        }
    }

    for (key, value) in values.iter_mut() {
        let env_name = key.to_uppercase().replace(['.', '-'], "_").replace('[', "_").replace(']', "");
        if let Ok(v) = std::env::var(&env_name) {
            *value = v;
            sources.insert(key.clone(), format!("environment {env_name}"));
        } else if let Some(v) = dotenv.get(&env_name) {
            *value = v.clone();
            sources.insert(key.clone(), format!(".env {env_name}"));
        }
        *value = resolve(value, &dotenv);
    }

    let mut rows = Vec::new();
    let mut text = format!(
        "Profiles: {}\nLoaded:   {}\n\n",
        if profiles.is_empty() { "none".into() } else { profiles.join(", ") },
        loaded.join(", ")
    );
    let width = values.keys().map(String::len).max().unwrap_or(10);
    for (key, value) in &values {
        let shown = if SECRET_HINTS.iter().any(|h| key.to_lowercase().contains(h)) && !value.starts_with("<unset") {
            "******".to_string()
        } else {
            value.clone()
        };
        let source = sources.get(key).cloned().unwrap_or_default();
        text.push_str(&format!("{key:width$}  {shown}  ({source})\n"));
        rows.push(json!({ "key": key, "value": shown, "source": source }));
    }
    Ok(Output::new(json!({ "profiles": profiles, "loaded": loaded, "values": rows }), text))
}

/// Resolves `${NAME}` and `${NAME:default}` from the environment, then .env.
fn resolve(value: &str, dotenv: &BTreeMap<String, String>) -> String {
    let mut out = String::new();
    let mut rest = value;
    while let Some(start) = rest.find("${") {
        out.push_str(&rest[..start]);
        let Some(end) = rest[start..].find('}') else {
            out.push_str(&rest[start..]);
            return out;
        };
        let inner = &rest[start + 2..start + end];
        let (name, default) = match inner.split_once(':') {
            Some((n, d)) => (n, Some(d)),
            None => (inner, None),
        };
        let resolved = std::env::var(name).ok().or_else(|| dotenv.get(name).cloned());
        match (resolved, default) {
            (Some(v), _) => out.push_str(&v),
            (None, Some(d)) => out.push_str(d),
            (None, None) => out.push_str(&format!("<unset: {name}>")),
        }
        rest = &rest[start + end + 1..];
    }
    out.push_str(rest);
    out
}
