//! `marlin identity check` (ADR 0065, I2): the OAuth settings of a workspace's apps, checked
//! together. Each app's access map says which permissions its routes check; each caller's
//! `marlin.clients.<name>.oauth2` block says which scopes and audience it asks for; each app's
//! `auth.audience` says which tokens it accepts. A scope no target checks, an audience the target
//! doesn't accept, or two apps accepting one audience fail the check, before a request does.

use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;

use anyhow::{bail, Result};
use serde_json::{json, Value};

use crate::output::Output;
use crate::services::{Member, Target};

/// Scopes identity providers define for sign-in, which no API checks.
const STANDARD_SCOPES: &[&str] = &["openid", "profile", "email", "address", "phone", "offline_access"];

/// What one app checks and accepts.
struct App {
    service: String,
    /// The folder, for messages: apps/orders.
    label: String,
    /// Every permission its routes and rpcs check, and its permission catalog.
    checked: BTreeSet<String>,
}

pub fn check(start: &Path) -> Result<Output> {
    let Some((root, dirs)) = crate::services::service_projects(start) else {
        bail!("no apps here. Run `marlin identity check` in a workspace, or in a folder of Black Marlin services.");
    };
    let members = crate::services::members_of(&dirs)?;
    let mut apps = Vec::new();
    for member in &members {
        apps.push(app(&root, member)?);
    }
    let mut problems: Vec<String> = Vec::new();
    let mut calls = 0;
    for profile in profiles(&members) {
        let label = if profile.is_empty() { String::new() } else { format!(" (profile {profile})") };
        let values: Vec<BTreeMap<String, String>> =
            members.iter().map(|m| crate::config_cmd::values(&m.project, &profile).unwrap_or_default()).collect();
        let audiences: Vec<Option<String>> = values.iter().map(|v| setting(v, "auth.audience")).collect();

        let mut accepting: BTreeMap<&str, Vec<&str>> = BTreeMap::new();
        for (app, audience) in apps.iter().zip(&audiences) {
            if let Some(audience) = audience {
                accepting.entry(audience.as_str()).or_default().push(app.service.as_str());
            }
        }
        for (audience, services) in &accepting {
            if services.len() > 1 {
                problems.push(format!(
                    "{} all accept tokens for audience {audience}{label}, so a token meant for one is accepted by the others. Give each \
                     its own auth.audience, such as its service name.",
                    list(services)
                ));
            }
        }

        for (caller, member) in members.iter().enumerate() {
            for call in member.calls.iter().filter(|c| !c.grpc) {
                let Target::Service(service) = &call.target else { continue };
                let Some(target) = apps.iter().position(|a| &a.service == service) else { continue };
                let key = format!("marlin.clients.{}.oauth2", call.client);
                let scopes = setting(&values[caller], &format!("{key}.scope")).unwrap_or_default();
                let audience = setting(&values[caller], &format!("{key}.audience"));
                if scopes.is_empty() && audience.is_none() {
                    continue;
                }
                calls += 1;
                let from = &apps[caller];
                let to = &apps[target];
                for scope in scopes.split_whitespace().filter(|s| !STANDARD_SCOPES.contains(s)) {
                    if !to.checked.contains(scope) {
                        let (hint, typo) = checks(&to.checked, scope);
                        let fix = if typo {
                            format!("Fix {key}.scope in {}.", from.label)
                        } else {
                            format!("Fix {key}.scope in {}, or check it with @Permission(\"{scope}\") on a route of {}.", from.label, to.label)
                        };
                        problems.push(format!(
                            "{} asks for scope {scope} to call {}{label}, but no route of {} checks it.{hint} {fix}",
                            from.service, to.service, to.service
                        ));
                    }
                }
                if let (Some(asked), Some(accepted)) = (&audience, &audiences[target]) {
                    if asked != accepted {
                        problems.push(format!(
                            "{} asks for tokens with audience {asked} to call {}{label}, but {} accepts audience {accepted}, so it \
                             will answer 401. Set {key}.audience to {accepted} in {}.",
                            from.service, to.service, to.service, from.label
                        ));
                    }
                }
            }
        }
    }
    problems.sort();
    problems.dedup();
    let json = json!({ "apps": apps.len(), "calls": calls, "problems": problems });
    if problems.is_empty() {
        return Ok(Output::new(
            json,
            format!(
                "The OAuth settings of {} agree: {calls} call{} with scopes or an audience, no shared audiences.\n",
                count(apps.len(), "app"),
                if calls == 1 { "" } else { "s" }
            ),
        ));
    }
    let mut text = format!("{} in the OAuth settings of {}:\n", count(problems.len(), "problem"), count(apps.len(), "app"));
    for p in &problems {
        text.push_str(&format!("  - {p}\n"));
    }
    Ok(Output::new(json, text).failing())
}

/// The app's service name, folder and the permissions it checks, from its compiled metadata.
fn app(root: &Path, member: &Member) -> Result<App> {
    let label = member.project.root.strip_prefix(root).unwrap_or(&member.project.root).display().to_string();
    let metadata = crate::metadata::load(&member.project)
        .map_err(|e| anyhow::anyhow!("{label}: {e}. Build the apps first: ./gradlew classes"))?;
    if metadata.stale {
        bail!("{label}: sources changed since the last build, so its access map is out of date. Run `./gradlew classes` first.");
    }
    let mut checked = BTreeSet::new();
    let routes = metadata.value["routes"].as_array().cloned().unwrap_or_default();
    for route in routes.into_iter().chain(crate::metadata::grpc_rpcs(&metadata.value)) {
        let access = &route["access"];
        checked.extend(strings(&access["permissions"]));
        for group in access["permissionGroups"].as_array().cloned().unwrap_or_default() {
            checked.extend(strings(&group["members"]));
        }
    }
    for entry in metadata.value["catalog"]["permissions"].as_array().cloned().unwrap_or_default() {
        match entry.as_str() {
            Some(name) => {
                checked.insert(name.to_string());
            }
            None => checked.extend(entry["name"].as_str().map(str::to_string)),
        }
    }
    Ok(App { service: member.service.clone(), label, checked })
}

/// The base config, then each profile an app has a file for, except test.
fn profiles(members: &[Member]) -> Vec<String> {
    let mut found = BTreeSet::new();
    for member in members {
        let Ok(entries) = std::fs::read_dir(member.project.resources()) else { continue };
        for entry in entries.flatten() {
            let name = entry.file_name().to_string_lossy().to_string();
            if let Some(profile) = name.strip_prefix("application-").and_then(|n| n.strip_suffix(".yml")) {
                if profile != "test" {
                    found.insert(profile.to_string());
                }
            }
        }
    }
    std::iter::once(String::new()).chain(found).collect()
}

fn setting(values: &BTreeMap<String, String>, key: &str) -> Option<String> {
    values.get(key).map(|v| v.trim().trim_matches('"').to_string()).filter(|v| !v.is_empty())
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array().map(|a| a.iter().filter_map(|s| s.as_str().map(str::to_string)).collect()).unwrap_or_default()
}

/// " It checks a, b and c.", or the closest one and true when the scope looks like a typo of it.
fn checks(checked: &BTreeSet<String>, scope: &str) -> (String, bool) {
    if checked.is_empty() {
        return (" It checks no permissions.".to_string(), false);
    }
    let close = checked.iter().find(|c| crate::config_cmd::distance(c, scope) <= 2);
    match close {
        Some(c) => (format!(" Did you mean {c}?"), true),
        None => (format!(" It checks {}.", list(&checked.iter().map(String::as_str).collect::<Vec<_>>())), false),
    }
}

fn list(items: &[&str]) -> String {
    match items {
        [] => String::new(),
        [one] => one.to_string(),
        [rest @ .., last] => format!("{} and {last}", rest.join(", ")),
    }
}

fn count(n: usize, word: &str) -> String {
    format!("{n} {word}{}", if n == 1 { "" } else { "s" })
}

#[cfg(test)]
mod tests {
    use std::path::{Path, PathBuf};

    fn app(dir: &Path, name: &str, config: &str, permissions: &[&str]) {
        let root = dir.join(name);
        std::fs::create_dir_all(root.join("src/main/resources")).unwrap();
        std::fs::create_dir_all(root.join("build/classes/java/main/META-INF/marlin")).unwrap();
        std::fs::write(root.join("marlin.yml"), format!("name: {name}\nbase-package: com.acme.{name}\n")).unwrap();
        std::fs::write(root.join("src/main/resources/application.yml"), config).unwrap();
        let routes: Vec<serde_json::Value> = permissions
            .iter()
            .map(|p| serde_json::json!({"method": "GET", "path": format!("/{p}"), "access": {"public": false, "permissions": [p]}}))
            .collect();
        std::fs::write(
            root.join("build/classes/java/main/META-INF/marlin/marlin-metadata.json"),
            serde_json::json!({"version": 1, "routes": routes, "catalog": {"roles": null, "permissions": null}}).to_string(),
        )
        .unwrap();
    }

    fn folder(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("marlin-identity-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn agreeing_settings_pass() {
        let dir = folder("ok");
        app(&dir, "billing", "app:\n  name: billing\nauth:\n  audience: billing\n", &["invoices:read", "invoices:write"]);
        app(
            &dir,
            "orders",
            "app:\n  name: orders\nauth:\n  audience: orders\nmarlin:\n  server:\n    port: 6280\n  clients:\n    billing:\n      service: billing\n      oauth2:\n        scope: openid invoices:read\n        audience: billing\n",
            &[],
        );
        let out = super::check(&dir).unwrap();
        assert!(!out.failed, "{}", out.text.clone());
        assert!(out.text.clone().contains("The OAuth settings of 2 apps agree: 1 call with scopes or an audience"), "{}", out.text.clone());
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn a_stale_scope_a_wrong_audience_and_a_shared_audience_fail() {
        let dir = folder("bad");
        app(&dir, "billing", "app:\n  name: billing\nauth:\n  audience: api\n", &["invoices:read", "invoices:write"]);
        app(&dir, "stock", "app:\n  name: stock\nauth:\n  audience: api\n", &[]);
        app(
            &dir,
            "orders",
            "app:\n  name: orders\nmarlin:\n  server:\n    port: 6281\n  clients:\n    billing:\n      service: billing\n      oauth2:\n        scope: invoices:wirte\n        audience: billing\n",
            &[],
        );
        let out = super::check(&dir).unwrap();
        assert!(out.failed);
        let text = out.text.clone();
        assert!(text.starts_with("3 problems in the OAuth settings of 3 apps:"), "{text}");
        assert!(text.contains("orders asks for scope invoices:wirte to call billing, but no route of billing checks it. Did you mean invoices:write? Fix marlin.clients.billing.oauth2.scope in orders."), "{text}");
        assert!(text.contains("orders asks for tokens with audience billing to call billing, but billing accepts audience api"), "{text}");
        assert!(text.contains("billing and stock all accept tokens for audience api"), "{text}");
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
