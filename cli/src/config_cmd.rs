//! `marlin config [profile]`: the files a profile loads and each key's effective value, with its
//! source, using the same precedence as the runtime: application.yml, profile files in order,
//! .env files, environment variables. Secret-looking values are masked.
//!
//! `marlin config check [--profile p]`: the same checks a `@Config` record runs at startup, for a
//! profile that isn't started here: unknown keys under a record's prefix, values that don't
//! convert, and required keys nothing sets.

use std::collections::BTreeMap;
use std::path::PathBuf;

use anyhow::{bail, Result};
use serde_json::json;

use crate::metadata::{self, ConfigKey, ConfigRecord};
use crate::output::Output;
use crate::project::Project;
use crate::yaml;

const SECRET_HINTS: [&str; 5] = ["secret", "password", "token", "key", "credential"];

/// The effective config for some profiles, as the runtime would load it.
struct Effective {
    profiles: Vec<String>,
    loaded: Vec<String>,
    values: BTreeMap<String, String>,
    sources: BTreeMap<String, String>,
    dotenv: BTreeMap<String, String>,
    /// Keys set by an encrypted secrets-<profile>.yml: present, but their values aren't known here.
    encrypted: std::collections::BTreeSet<String>,
}

impl Effective {
    /// A key's value, or the environment variable or .env entry named after it, with its source.
    fn lookup(&self, key: &str) -> Option<(String, String)> {
        if let Some(v) = self.values.get(key) {
            return Some((v.clone(), self.sources.get(key).cloned().unwrap_or_default()));
        }
        let name = env_name(key);
        if let Ok(v) = std::env::var(&name) {
            return Some((v, format!("environment {name}")));
        }
        self.dotenv.get(&name).map(|v| (v.clone(), format!(".env {name}")))
    }
}

/// The effective values of a profile, or of the base config when the profile has no file, for
/// commands that read a project's settings.
pub fn values(project: &Project, profile: &str) -> Result<BTreeMap<String, String>> {
    match load(project, parse_profiles(Some(profile))) {
        Ok(config) => Ok(config.values),
        Err(_) => Ok(load(project, Vec::new())?.values),
    }
}

fn parse_profiles(profile: Option<&str>) -> Vec<String> {
    profile
        .map(|p| p.split(',').map(str::trim).filter(|s| !s.is_empty()).map(str::to_string).collect())
        .unwrap_or_default()
}

fn env_name(key: &str) -> String {
    key.to_uppercase().replace(['.', '-'], "_").replace('[', "_").replace(']', "")
}

fn load(project: &Project, profiles: Vec<String>) -> Result<Effective> {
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
                merge(&mut values, &mut sources, yaml::flatten(&text), &project.relative(&candidate));
            }
        }
        if *required && !found {
            bail!("profile file {file} doesn't exist in src/main/resources or ./config; startup would fail.");
        }
    }

    // marlin.config.import: more YAML files after the profile files, as the app reads them.
    for entry in per_profile(setting("marlin.config.import", &values), &profiles) {
        let (optional, target) = match entry.strip_prefix("optional:") {
            Some(rest) => (true, rest.trim().to_string()),
            None => (false, entry.clone()),
        };
        let file = match target.strip_prefix("classpath:") {
            Some(name) => project.resources().join(name.trim_start_matches('/')),
            None => project.root.join(&target),
        };
        match std::fs::read_to_string(&file) {
            Ok(text) => {
                loaded.push(target.clone());
                merge(&mut values, &mut sources, yaml::flatten(&text), &target);
            }
            Err(_) if optional => {}
            Err(_) => bail!(
                "marlin.config.import lists {target}, which doesn't exist (looked for {}); startup would fail. Fix the path, or write optional:{target}.",
                file.display()
            ),
        }
    }

    let mut encrypted = std::collections::BTreeSet::new();
    for p in &profiles {
        let keys = crate::secrets::keys(project, p);
        if !keys.is_empty() {
            loaded.push(format!("src/main/resources/secrets-{p}.yml"));
        }
        for k in keys {
            values.insert(k.clone(), "******".into());
            sources.insert(k.clone(), format!("secrets-{p}.yml, encrypted"));
            encrypted.insert(k);
        }
    }

    let mut dotenv: BTreeMap<String, String> = BTreeMap::new();
    let env_setting = setting("marlin.config.env-files", &values).unwrap_or_else(|| ".env,.env.{profile}".into());
    for f in per_profile(Some(env_setting), &profiles).into_iter().map(PathBuf::from) {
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
        let env_name = env_name(key);
        if let Ok(v) = std::env::var(&env_name) {
            *value = v;
            sources.insert(key.clone(), format!("environment {env_name}"));
        } else if let Some(v) = dotenv.get(&env_name) {
            *value = v.clone();
            sources.insert(key.clone(), format!(".env {env_name}"));
        }
        *value = resolve(value, &dotenv);
    }
    Ok(Effective { profiles, loaded, values, sources, dotenv, encrypted })
}

/// Merges a file's keys over the values so far: a list it sets replaces the earlier list.
fn merge(values: &mut BTreeMap<String, String>, sources: &mut BTreeMap<String, String>, add: BTreeMap<String, String>, source: &str) {
    for key in add.keys() {
        let (base, is_item) = match key.find('[') {
            Some(i) => (&key[..i], true),
            None => (key.as_str(), false),
        };
        let replaced = |k: &String| k.starts_with(&format!("{base}[")) || (is_item && k == base);
        values.retain(|k, _| !replaced(k));
        sources.retain(|k, _| !replaced(k));
    }
    for (k, v) in add {
        sources.insert(k.clone(), source.to_string());
        values.insert(k, v);
    }
}

/// A setting from the environment or the YAML read so far, with a YAML list as comma-separated.
fn setting(key: &str, values: &BTreeMap<String, String>) -> Option<String> {
    if let Ok(v) = std::env::var(env_name(key)) {
        return Some(v);
    }
    if let Some(v) = values.get(key) {
        return Some(v.clone());
    }
    let items: Vec<&str> = (0..).map_while(|i| values.get(&format!("{key}[{i}]")).map(String::as_str)).collect();
    (!items.is_empty()).then(|| items.join(","))
}

/// The entries of a comma-separated setting, with `{profile}` repeated for each active profile.
fn per_profile(setting: Option<String>, profiles: &[String]) -> Vec<String> {
    let mut out = Vec::new();
    for item in setting.unwrap_or_default().split(',').map(str::trim).filter(|i| !i.is_empty()) {
        if item.contains("{profile}") {
            out.extend(profiles.iter().map(|p| item.replace("{profile}", p)));
        } else {
            out.push(item.to_string());
        }
    }
    out
}

fn masked(key: &str, value: &str) -> String {
    if SECRET_HINTS.iter().any(|h| key.to_lowercase().contains(h)) && !value.starts_with("<unset") {
        "******".to_string()
    } else {
        value.to_string()
    }
}

pub fn run(project: &Project, profile: Option<&str>) -> Result<Output> {
    let config = load(project, parse_profiles(profile))?;
    let mut rows = Vec::new();
    let mut text = format!(
        "Profiles: {}\nLoaded:   {}\n\n",
        if config.profiles.is_empty() { "none".into() } else { config.profiles.join(", ") },
        config.loaded.join(", ")
    );
    let width = config.values.keys().map(String::len).max().unwrap_or(10);
    for (key, value) in &config.values {
        let shown = masked(key, value);
        let source = config.sources.get(key).cloned().unwrap_or_default();
        text.push_str(&format!("{key:width$}  {shown}  ({source})\n"));
        rows.push(json!({ "key": key, "value": shown, "source": source }));
    }

    // Typed keys, when the app has been compiled: what each @Config record will read.
    let records = metadata::load(project).map(|m| metadata::config_records(&m.value)).unwrap_or_default();
    let mut typed = Vec::new();
    if !records.is_empty() {
        text.push_str("\nTyped config (@Config records):\n");
        for record in &records {
            let scope = record.module.as_deref().map(|m| format!(", scoped to {}", metadata::simple(m))).unwrap_or_default();
            text.push_str(&format!("\n{} ({}.*{scope})\n", record.simple_name(), record.prefix));
            let width = record.keys.iter().map(|k| k.key.len()).max().unwrap_or(10);
            for k in &record.keys {
                let (shown, source) = match config.lookup(&k.key) {
                    Some((v, s)) => (if k.secret { "******".to_string() } else { masked(&k.key, &v) }, s),
                    None if config.values.keys().any(|c| k.covers(c)) => ("(set)".into(), "files".into()),
                    None => match &k.default {
                        Some(d) => (d.clone(), "@Default".into()),
                        None if k.required => (format!("MISSING: set {} or {}", k.key, env_name(&k.key)), String::new()),
                        None => ("(not set)".into(), String::new()),
                    },
                };
                let note = match (source.as_str(), k.live) {
                    ("", false) => String::new(),
                    ("", true) => "  (live)".into(),
                    (s, false) => format!("  ({s})"),
                    (s, true) => format!("  ({s}, live)"),
                };
                text.push_str(&format!("  {:width$}  {:<14}  {shown}{note}\n", k.key, k.type_name));
                typed.push(json!({ "record": record.record, "module": record.module, "key": k.key, "type": k.type_name, "value": shown,
                    "source": source, "description": k.description, "live": k.live }));
            }
        }
    }
    Ok(Output::new(json!({ "profiles": config.profiles, "loaded": config.loaded, "values": rows, "typed": typed }), text))
}

/// A problem `check` found: errors fail it, notes don't.
#[derive(Debug, PartialEq)]
struct Finding {
    error: bool,
    text: String,
}

/// The checks for one set of profiles. With `require_all`, a required key that nothing sets
/// here is an error; otherwise it's a note, since the deployment may set it.
fn findings(config: &Effective, records: &[ConfigRecord], require_all: bool) -> Vec<Finding> {
    let mut out = Vec::new();
    for record in records {
        for k in &record.keys {
            match config.lookup(&k.key) {
                Some((value, source)) if k.shape == "value" && !value.contains("<unset") && !config.encrypted.contains(&k.key) => {
                    if let Some(expected) = invalid(k, &value) {
                        let shown = if k.secret { "******".to_string() } else { masked(&k.key, &value) };
                        out.push(Finding { error: true, text: format!("{} must be {expected}, but is '{shown}' (from {source}).", k.key) });
                    }
                }
                None if k.required && !config.values.keys().any(|c| k.covers(c)) => out.push(Finding {
                    error: require_all,
                    text: format!("{} isn't set here; the deployment must set {}.", k.key, env_name(&k.key)),
                }),
                _ => {}
            }
        }
        for key in config.values.keys().filter(|key| record.owns(key)) {
            if !record.keys.iter().any(|k| k.covers(key)) {
                let source = config.sources.get(key).cloned().unwrap_or_default();
                out.push(Finding {
                    error: true,
                    text: format!("{key} isn't a key of {} (from {source}). {}", record.simple_name(), suggestion(key, record)),
                });
            }
        }
    }
    out
}

/// What a valid value looks like, when `value` isn't one; None when it converts (or the CLI can't tell).
fn invalid(k: &ConfigKey, value: &str) -> Option<String> {
    let v = value.trim();
    let ok = match k.type_name.as_str() {
        "int" => v.parse::<i32>().is_ok(),
        "long" => v.parse::<i64>().is_ok(),
        "double" | "BigDecimal" => v.parse::<f64>().is_ok(),
        "boolean" => matches!(v.to_lowercase().as_str(), "true" | "false" | "yes" | "no" | "on" | "off"),
        "Duration" => {
            let lower = v.to_lowercase();
            let digits = lower.trim_end_matches(|c: char| c.is_ascii_alphabetic()).trim();
            let unit = lower[digits.len()..].trim();
            (!digits.is_empty() && digits.chars().all(|c| c.is_ascii_digit()) && matches!(unit, "ms" | "s" | "m" | "h"))
                || lower.starts_with("pt")
                || lower.starts_with('p')
        }
        // Enums are written as their choices: "live | test-only".
        t if t.contains(" | ") => t.split(" | ").any(|choice| choice == v.to_lowercase().replace('_', "-")),
        _ => true,
    };
    if ok {
        return None;
    }
    Some(match k.type_name.as_str() {
        "int" | "long" => "a whole number".into(),
        "double" | "BigDecimal" => "a number".into(),
        "boolean" => "true or false".into(),
        "Duration" => "a duration such as 500ms, 10s, 2m or PT10S".into(),
        t => format!("one of {}", t.replace(" | ", ", ")),
    })
}

fn suggestion(unknown: &str, record: &ConfigRecord) -> String {
    let bare = unknown.split('[').next().unwrap_or(unknown);
    let kebab = kebab(bare);
    let best = record
        .keys
        .iter()
        .map(|k| (if kebab == k.key { 0 } else { distance(bare, &k.key) }, &k.key))
        .min_by_key(|(d, _)| *d);
    match best {
        Some((d, key)) if d <= 2.max(key.len() / 4) => format!("Did you mean {key}?"),
        _ => format!("Remove it, or add a component for it to {}.", record.simple_name()),
    }
}

/// `maxUsers` → `max-users`, for keys written in camel case.
fn kebab(key: &str) -> String {
    let mut out = String::new();
    let mut previous: Option<char> = None;
    for c in key.chars() {
        if c.is_ascii_uppercase() && previous.is_some_and(|p| p.is_ascii_lowercase() || p.is_ascii_digit()) {
            out.push('-');
        }
        out.push(c.to_ascii_lowercase());
        previous = Some(c);
    }
    out
}

pub(crate) fn distance(a: &str, b: &str) -> usize {
    let b: Vec<char> = b.chars().collect();
    let mut previous: Vec<usize> = (0..=b.len()).collect();
    for (i, ca) in a.chars().enumerate() {
        let mut current = vec![i + 1];
        for (j, cb) in b.iter().enumerate() {
            let cost = usize::from(ca != *cb);
            current.push((current[j] + 1).min(previous[j + 1] + 1).min(previous[j] + cost));
        }
        previous = current;
    }
    previous[b.len()]
}

/// `marlin config check`: fails on unknown keys and values that don't convert. With `--strict` it
/// then builds the app and starts it with `--marlin.config.check=true`, which reads the secret
/// stores and every @Config record as startup would and exits before migrations and the port; a
/// required key nothing sets fails there, wherever the stores would have set it.
pub fn check(project: &Project, profile: Option<&str>, strict: bool, env_file: Option<&std::path::Path>) -> Result<Output> {
    let env = match env_file {
        Some(f) => read_env_file(f)?,
        None => BTreeMap::new(),
    };
    for (k, v) in &env {
        // The static checks below and the app started by --strict both read them as the environment.
        std::env::set_var(k, v);
    }
    let meta = metadata::load(project)?;
    let records = metadata::config_records(&meta.value);
    let config = load(project, parse_profiles(profile))?;
    let found = findings(&config, &records, false);
    let keys: usize = records.iter().map(|r| r.keys.len()).sum();
    let shown = if config.profiles.is_empty() { "the base config".to_string() } else { format!("profile {}", config.profiles.join(", ")) };
    let errors: Vec<&Finding> = found.iter().filter(|f| f.error).collect();
    let notes: Vec<&Finding> = found.iter().filter(|f| !f.error).collect();
    let mut text = format!("Checked {} @Config record(s), {keys} keys, for {shown} ({}).\n", records.len(), config.loaded.join(", "));
    for f in &notes {
        text.push_str(&format!("  note: {}\n", f.text));
    }
    if !errors.is_empty() {
        let list: Vec<String> = errors.iter().chain(notes.iter()).map(|f| format!("  - {}", f.text)).collect();
        bail!("config check failed for {shown} ({}): startup would fail.\n{}", config.loaded.join(", "), list.join("\n"));
    }
    let started = if strict { Some(start_checking(project, &config.profiles)?) } else { None };
    if let Some(report) = &started {
        text.push_str(report);
        text.push('\n');
    } else if records.is_empty() {
        text.push_str("No @Config records yet, so there's nothing to check.\n");
    } else {
        text.push_str("OK. Run with --strict to also start the app in check-only mode, with its secret stores.\n");
    }
    Ok(Output::new(
        json!({ "profiles": config.profiles, "records": records.len(), "keys": keys,
            "notes": notes.iter().map(|f| f.text.clone()).collect::<Vec<_>>(), "started": started }),
        text,
    ))
}

/// KEY=value lines, as a deployment's environment: `export`, quotes and comments as in .env.
fn read_env_file(path: &std::path::Path) -> Result<BTreeMap<String, String>> {
    let text = std::fs::read_to_string(path)
        .map_err(|e| anyhow::anyhow!("cannot read --env-file {}: {e}. Pass a file of KEY=value lines.", path.display()))?;
    let mut env = BTreeMap::new();
    for (n, line) in text.lines().enumerate() {
        let line = line.trim();
        let line = line.strip_prefix("export ").unwrap_or(line);
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some((k, v)) = line.split_once('=') else {
            bail!("{} line {} isn't KEY=value. Fix it, or start it with # to skip it.", path.display(), n + 1);
        };
        let v = v.trim();
        let v = v.strip_prefix('"').and_then(|x| x.strip_suffix('"'))
            .or_else(|| v.strip_prefix('\'').and_then(|x| x.strip_suffix('\'')))
            .unwrap_or(v);
        env.insert(k.trim().to_string(), v.to_string());
    }
    Ok(env)
}

/// Builds the distribution and starts it in check-only mode; returns its report.
fn start_checking(project: &Project, profiles: &[String]) -> Result<String> {
    let status = crate::run::gradle_command(project)
        .args(["-q", "installDist"])
        .stdin(std::process::Stdio::null())
        // Build output goes to stderr, so --json output stays parseable.
        .stdout(std::io::stderr())
        .status()
        .map_err(|e| anyhow::anyhow!("cannot run Gradle: {e}. Is the gradlew script present and executable?"))?;
    if !status.success() {
        bail!("the app doesn't build, so it can't be started to check its config. Fix the build (`marlin build`), then check again.");
    }
    crate::metadata::mark_built(project);
    let launcher = crate::run::launcher_path(project);
    let mut cmd = std::process::Command::new(&launcher);
    cmd.current_dir(&project.root).stdin(std::process::Stdio::null()).arg("--marlin.config.check=true");
    if !profiles.is_empty() {
        let p = profiles.join(",");
        cmd.env("MARLIN_PROFILE", &p).arg(format!("--profile={p}"));
    }
    let out = cmd.output().map_err(|e| anyhow::anyhow!("cannot start {}: {e}", launcher.display()))?;
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);
    if out.status.success() {
        if let Some(at) = stdout.find("Config check passed") {
            return Ok(stdout[at..].trim_end().to_string());
        }
        bail!("the app exited without checking its config. It needs Black Marlin with check-only startup; update the marlin version in build.gradle.kts.");
    }
    if let Some(at) = stderr.find("Config check failed:") {
        bail!("{}", stderr[at..].trim_end());
    }
    let tail: Vec<&str> = stderr.lines().rev().take(20).collect::<Vec<_>>().into_iter().rev().collect();
    bail!("the app stopped before its config check finished (exit {}):\n{}", out.status.code().unwrap_or(-1), tail.join("\n"))
}

/// After `marlin build`: unknown keys and values that don't convert, in application.yml and each
/// profile file on its own. Required keys aren't checked, since deployments set them.
pub fn check_after_build(project: &Project) -> Result<()> {
    let Ok(meta) = metadata::load(project) else { return Ok(()) };
    let records = metadata::config_records(&meta.value);
    if records.is_empty() {
        return Ok(());
    }
    let mut profiles = vec![None];
    for dir in [project.resources(), project.root.join("config")] {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        let mut names: Vec<String> = entries
            .flatten()
            .filter_map(|e| e.file_name().to_str().map(str::to_string))
            .filter_map(|n| n.strip_prefix("application-").and_then(|r| r.strip_suffix(".yml")).map(str::to_string))
            .collect();
        names.sort();
        profiles.extend(names.into_iter().map(Some));
    }
    profiles.dedup();
    let mut problems = Vec::new();
    for profile in profiles {
        let config = load(project, profile.iter().cloned().collect())?;
        for f in findings(&config, &records, false).into_iter().filter(|f| f.error) {
            if !problems.contains(&f.text) {
                problems.push(f.text);
            }
        }
    }
    if !problems.is_empty() {
        bail!(
            "the config files don't match the @Config records, so starting with them would fail:\n{}",
            problems.iter().map(|p| format!("  - {p}")).collect::<Vec<_>>().join("\n")
        );
    }
    Ok(())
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

#[cfg(test)]
mod tests {
    use super::*;

    fn key(key: &str, type_name: &str, shape: &str, default: Option<&str>, required: bool) -> ConfigKey {
        ConfigKey {
            key: key.into(),
            type_name: type_name.into(),
            shape: shape.into(),
            default: default.map(str::to_string),
            required,
            description: String::new(),
            live: false,
            secret: false,
        }
    }

    fn payments() -> Vec<ConfigRecord> {
        vec![ConfigRecord {
            record: "shop.PaymentsConfig".into(),
            prefix: "payments".into(),
            module: None,
            keys: vec![
                key("payments.gateway-url", "URI", "value", None, true),
                key("payments.timeout", "Duration", "value", Some("10s"), false),
                key("payments.retries", "int", "value", Some("3"), false),
                key("payments.mode", "live | test-only", "value", None, true),
                key("payments.currencies", "List<String>", "list", None, false),
                key("payments.headers", "Map<String, String>", "map", None, false),
            ],
        }]
    }

    fn config(values: &[(&str, &str)]) -> Effective {
        Effective {
            profiles: vec!["prod".into()],
            loaded: vec!["application.yml".into()],
            values: values.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect(),
            sources: values.iter().map(|(k, _)| (k.to_string(), "application-prod.yml".to_string())).collect(),
            dotenv: BTreeMap::new(),
            encrypted: Default::default(),
        }
    }

    #[test]
    fn reports_unknown_keys_bad_values_and_missing_required_keys() {
        let c = config(&[
            ("payments.gatway-url", "https://x"),
            ("payments.timeout", "soon"),
            ("payments.retries", "three"),
            ("payments.mode", "TEST_ONLY"),
            ("payments.currencies[0]", "EUR"),
            ("payments.headers.X-Shop", "north"),
            ("payments.colour", "blue"),
            ("other.thing", "ignored"),
        ]);
        let texts: Vec<(bool, String)> = findings(&c, &payments(), false).into_iter().map(|f| (f.error, f.text)).collect();
        assert_eq!(
            texts,
            vec![
                (false, "payments.gateway-url isn't set here; the deployment must set PAYMENTS_GATEWAY_URL.".to_string()),
                (true, "payments.timeout must be a duration such as 500ms, 10s, 2m or PT10S, but is 'soon' (from application-prod.yml).".into()),
                (true, "payments.retries must be a whole number, but is 'three' (from application-prod.yml).".into()),
                (true, "payments.colour isn't a key of PaymentsConfig (from application-prod.yml). Remove it, or add a component for it to PaymentsConfig.".into()),
                (true, "payments.gatway-url isn't a key of PaymentsConfig (from application-prod.yml). Did you mean payments.gateway-url?".into()),
            ]
        );
    }

    #[test]
    fn imports_env_files_and_lists_load_as_the_app_loads_them() {
        let dir = std::env::temp_dir().join(format!("marlin-config-sources-{}", std::process::id()));
        let res = dir.join("src/main/resources");
        std::fs::create_dir_all(&res).unwrap();
        std::fs::create_dir_all(dir.join("config")).unwrap();
        std::fs::write(dir.join("marlin.yml"), "name: shop\nbase-package: com.example.shop\n").unwrap();
        std::fs::write(
            res.join("application.yml"),
            "shop:\n  currencies: [EUR, USD]\n  name: ${SHOP_NAME:none}\nmarlin:\n  config:\n    import: [config/shop.yml, \"optional:config/shop-{profile}.yml\"]\n",
        )
        .unwrap();
        std::fs::write(res.join("application-prod.yml"), "marlin:\n  config:\n    env-files: []\n").unwrap();
        std::fs::write(dir.join("config/shop.yml"), "shop:\n  currencies:\n    - NGN\n").unwrap();
        std::fs::write(dir.join(".env"), "SHOP_NAME=from-env-file\n").unwrap();
        let project = crate::project::Project::load(&dir).unwrap();

        let dev = super::load(&project, vec![]).unwrap();
        assert_eq!(dev.values.get("shop.currencies[0]").map(String::as_str), Some("NGN"));
        assert_eq!(dev.values.get("shop.currencies[1]"), None);
        assert_eq!(dev.sources.get("shop.currencies[0]").map(String::as_str), Some("config/shop.yml"));
        assert_eq!(dev.values.get("shop.name").map(String::as_str), Some("from-env-file"));
        let prod = super::load(&project, vec!["prod".into()]).unwrap();
        assert_eq!(prod.values.get("shop.name").map(String::as_str), Some("none"));

        std::fs::remove_file(dir.join("config/shop.yml")).unwrap();
        let err = super::load(&project, vec![]).err().unwrap().to_string();
        assert!(err.contains("marlin.config.import lists config/shop.yml, which doesn't exist"), "{err}");
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn env_files_read_like_a_deployments_variables() {
        let dir = std::env::temp_dir().join(format!("marlin-env-file-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let file = dir.join("deploy.env");
        std::fs::write(&file, "# prod\nexport DB_URL=\"postgres://db/app\"\nTOKEN='a=b'\n\nPLAIN=x\n").unwrap();
        let env = super::read_env_file(&file).unwrap();
        assert_eq!(env.get("DB_URL").map(String::as_str), Some("postgres://db/app"));
        assert_eq!(env.get("TOKEN").map(String::as_str), Some("a=b"));
        assert_eq!(env.get("PLAIN").map(String::as_str), Some("x"));
        std::fs::write(&file, "NOT A LINE\n").unwrap();
        let err = super::read_env_file(&file).unwrap_err().to_string();
        assert!(err.contains("line 1 isn't KEY=value"), "{err}");
        std::fs::remove_file(&file).unwrap();
        std::fs::remove_dir(&dir).unwrap();
    }

    #[test]
    fn strict_makes_missing_required_keys_errors() {
        let c = config(&[("payments.mode", "live")]);
        let found = findings(&c, &payments(), true);
        assert_eq!(found.len(), 1);
        assert!(found[0].error);
    }

    #[test]
    fn camel_case_keys_point_to_their_kebab_form() {
        let c = config(&[("payments.gatewayUrl", "https://x"), ("payments.mode", "live")]);
        let found = findings(&c, &payments(), false);
        assert!(found.iter().any(|f| f.text.ends_with("Did you mean payments.gateway-url?")), "{found:?}");
    }

    #[test]
    fn durations_take_short_forms_and_iso() {
        let k = key("t", "Duration", "value", None, true);
        for ok in ["500ms", "10s", "2m", "1h", "PT10S", "10 s"] {
            assert_eq!(invalid(&k, ok), None, "{ok}");
        }
        assert!(invalid(&k, "ten").is_some());
    }
}
