//! `marlin security lock` and `marlin security diff`: who may call each route, recorded in
//! `access.lock.json` and compared in review, so a route that becomes more open fails CI.

use std::collections::{BTreeMap, BTreeSet};
use std::process::Command;

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::metadata;
use crate::output::Output;
use crate::project::Project;

pub const LOCK_FILE: &str = "access.lock.json";

/// Names a caller must hold: one of them (`all == false`) or every one. Empty means no requirement.
#[derive(Clone, Debug, PartialEq)]
struct Requirement {
    names: BTreeSet<String>,
    all: bool,
}

impl Requirement {
    /// True when every caller who meets `self` also meets `old`, so `self` is at least as strict.
    fn implies(&self, old: &Requirement) -> bool {
        if old.names.is_empty() {
            return true;
        }
        if self.names.is_empty() {
            return false;
        }
        // With one name, "any" and "all" mean the same.
        let all = self.all || self.names.len() == 1;
        let old_all = old.all || old.names.len() == 1;
        match (all, old_all) {
            (true, true) => old.names.is_subset(&self.names),
            (true, false) => !self.names.is_disjoint(&old.names),
            (false, false) => self.names.is_subset(&old.names),
            // Holding any one of several names never guarantees holding all of `old`.
            (false, true) => false,
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
struct Access {
    public: bool,
    roles: Requirement,
    /// Permission names and typed rules (as `rule:<class>`), which share @Permission's match.
    permissions: Requirement,
}

impl Access {
    fn from_json(v: &Value) -> Access {
        let names = |key: &str| -> BTreeSet<String> {
            v[key].as_array().map(|a| a.iter().filter_map(|s| s.as_str().map(str::to_string)).collect()).unwrap_or_default()
        };
        let mut permissions = names("permissions");
        permissions.extend(names("rules").into_iter().map(|r| format!("rule:{r}")));
        Access {
            public: v["public"].as_bool().unwrap_or(false),
            roles: Requirement { names: names("roles"), all: v["rolesMatch"] == "ALL" },
            permissions: Requirement { names: permissions, all: v["permissionsMatch"] == "ALL" },
        }
    }

    /// True when some caller could call the route under `self` but not under `old`.
    fn more_open_than(&self, old: &Access) -> bool {
        if old.public {
            return false;
        }
        self.public || !self.roles.implies(&old.roles) || !self.permissions.implies(&old.permissions)
    }
}

/// Each route's access from the compiled app, keyed "METHOD /path".
fn current(project: &Project) -> Result<BTreeMap<String, Value>> {
    let m = metadata::load(project)?;
    if m.stale {
        bail!("sources changed since the last build, so the access map is out of date. Run `./gradlew classes` first.");
    }
    let mut routes = BTreeMap::new();
    for r in m.value["routes"].as_array().cloned().unwrap_or_default() {
        let key = format!("{} {}", r["method"].as_str().unwrap_or_default(), r["path"].as_str().unwrap_or_default());
        let access = &r["access"];
        if !access.is_object() {
            bail!("{key} has no access information. Rebuild with the current marlin-processor.");
        }
        routes.insert(key, json!({
            "public": access["public"],
            "roles": access["roles"],
            "rolesMatch": access["rolesMatch"],
            "permissions": access["permissions"],
            "permissionsMatch": access["permissionsMatch"],
            "rules": access.get("rules").cloned().unwrap_or_else(|| json!([])),
            "summary": access["summary"],
        }));
    }
    Ok(routes)
}

pub fn lock(project: &Project) -> Result<Output> {
    let routes = current(project)?;
    let public = routes.values().filter(|a| a["public"] == true).count();
    let document = json!({ "version": 1, "routes": routes });
    let text = serde_json::to_string_pretty(&document)? + "\n";
    let path = project.root.join(LOCK_FILE);
    std::fs::write(&path, text).with_context(|| format!("cannot write {}", path.display()))?;
    Ok(Output::new(
        json!({ "file": LOCK_FILE, "routes": routes.len(), "public": public }),
        format!(
            "Wrote {LOCK_FILE}: {} routes, {public} public. Commit it; `marlin security diff` then fails when a route becomes more open.\n",
            routes.len()
        ),
    ))
}

/// The locked routes: from the working tree, or from `git show <ref>:access.lock.json`.
fn locked(project: &Project, against: Option<&str>) -> Result<(BTreeMap<String, Value>, String)> {
    let (text, source) = match against {
        Some(reference) => {
            let out = Command::new("git")
                .args(["show", &format!("{reference}:./{LOCK_FILE}")])
                .current_dir(&project.root)
                .output()
                .context("cannot run git")?;
            if !out.status.success() {
                bail!(
                    "{reference} has no {LOCK_FILE} ({}). Run `marlin security lock` and commit the file on {reference} first.",
                    String::from_utf8_lossy(&out.stderr).trim()
                );
            }
            (String::from_utf8_lossy(&out.stdout).into_owned(), format!("{LOCK_FILE} on {reference}"))
        }
        None => {
            let path = project.root.join(LOCK_FILE);
            if !path.is_file() {
                bail!("no {LOCK_FILE} yet. Run `marlin security lock` and commit it.");
            }
            (std::fs::read_to_string(&path)?, LOCK_FILE.to_string())
        }
    };
    let value: Value = serde_json::from_str(&text).with_context(|| format!("{source} isn't valid JSON. Run `marlin security lock` again."))?;
    let routes = value["routes"].as_object().cloned().unwrap_or_default().into_iter().collect();
    Ok((routes, source))
}

#[derive(Debug, PartialEq)]
enum Change {
    MoreOpen,
    NewPublic,
    New,
    Tighter,
    Removed,
}

impl Change {
    fn label(&self) -> &'static str {
        match self {
            Change::MoreOpen => "MORE OPEN",
            Change::NewPublic => "NEW PUBLIC",
            Change::New => "NEW",
            Change::Tighter => "TIGHTER",
            Change::Removed => "REMOVED",
        }
    }

    fn fails(&self) -> bool {
        matches!(self, Change::MoreOpen | Change::NewPublic)
    }
}

fn compare(old: &BTreeMap<String, Value>, new: &BTreeMap<String, Value>) -> Vec<(Change, String, String)> {
    let shown = |v: &Value| {
        if v["public"] == true {
            "PUBLIC".to_string()
        } else {
            v["summary"].as_str().unwrap_or("?").to_string()
        }
    };
    let mut changes = Vec::new();
    for (route, now) in new {
        let now_access = Access::from_json(now);
        match old.get(route) {
            None if now_access.public => changes.push((Change::NewPublic, route.clone(), "PUBLIC".to_string())),
            None => changes.push((Change::New, route.clone(), shown(now))),
            Some(was) => {
                let was_access = Access::from_json(was);
                if was_access == now_access {
                    continue;
                }
                let kind = if now_access.more_open_than(&was_access) { Change::MoreOpen } else { Change::Tighter };
                changes.push((kind, route.clone(), format!("was {}, now {}", shown(was), shown(now))));
            }
        }
    }
    for (route, was) in old {
        if !new.contains_key(route) {
            changes.push((Change::Removed, route.clone(), format!("was {}", shown(was))));
        }
    }
    changes.sort_by_key(|(kind, route, _)| (!kind.fails(), route.clone()));
    changes
}

pub fn diff(project: &Project, against: Option<&str>) -> Result<Output> {
    let new = current(project)?;
    let (old, source) = locked(project, against)?;
    let changes = compare(&old, &new);
    let failing = changes.iter().filter(|(kind, _, _)| kind.fails()).count();
    let json_changes: Vec<Value> = changes
        .iter()
        .map(|(kind, route, detail)| json!({ "change": kind.label(), "route": route, "detail": detail }))
        .collect();
    let json = json!({ "against": source, "changes": json_changes, "moreOpen": failing, "ok": failing == 0 });
    if changes.is_empty() {
        return Ok(Output::new(json, format!("No access changes against {source} ({} routes).\n", new.len())));
    }
    let width = changes.iter().map(|(_, route, _)| route.len()).max().unwrap_or(0);
    let mut text = format!("Access changes against {source}:\n");
    for (kind, route, detail) in &changes {
        text.push_str(&format!("  {:<10}  {route:<width$}  {detail}\n", kind.label()));
    }
    if failing > 0 {
        text.push_str(&format!(
            "{failing} route{} more open. If that's intended, run `marlin security lock` and commit {LOCK_FILE}.\n",
            if failing == 1 { " is" } else { "s are" }
        ));
        Ok(Output::new(json, text).failing())
    } else {
        text.push_str("Nothing is more open. Run `marlin security lock` to record these changes.\n");
        Ok(Output::new(json, text))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn access(public: bool, roles: &[&str], roles_all: bool, permissions: &[&str], all: bool, rules: &[&str]) -> Value {
        json!({ "public": public, "roles": roles, "rolesMatch": if roles_all { "ALL" } else { "ANY" },
                "permissions": permissions, "permissionsMatch": if all { "ALL" } else { "ANY" }, "rules": rules,
                "summary": "s" })
    }

    fn opened(old: Value, new: Value) -> bool {
        Access::from_json(&new).more_open_than(&Access::from_json(&old))
    }

    #[test]
    fn becoming_public_or_dropping_a_requirement_opens_a_route() {
        let admin = access(false, &["ADMIN"], false, &[], false, &[]);
        assert!(opened(admin.clone(), access(true, &[], false, &[], false, &[])));
        assert!(opened(admin.clone(), access(false, &[], false, &[], false, &[])));
        assert!(!opened(access(true, &[], false, &[], false, &[]), admin.clone()));
        assert!(!opened(access(false, &[], false, &[], false, &[]), admin));
    }

    #[test]
    fn any_lists_open_when_they_gain_a_name() {
        let either = access(false, &["ADMIN", "SUPPORT"], false, &[], false, &[]);
        assert!(opened(either.clone(), access(false, &["ADMIN", "SUPPORT", "USER"], false, &[], false, &[])));
        assert!(!opened(either.clone(), access(false, &["ADMIN"], false, &[], false, &[])));
        // ANY -> ALL is stricter when the new list shares a name with the old one.
        assert!(!opened(either.clone(), access(false, &["ADMIN", "AUDITOR"], true, &[], false, &[])));
        assert!(opened(either, access(false, &["AUDITOR", "USER"], true, &[], false, &[])));
    }

    #[test]
    fn all_lists_open_when_they_lose_a_name() {
        let both = access(false, &[], false, &["orders:read", "orders:refund"], true, &[]);
        assert!(opened(both.clone(), access(false, &[], false, &["orders:read"], true, &[])));
        assert!(!opened(both.clone(), access(false, &[], false, &["orders:read", "orders:refund", "x"], true, &[])));
        // ALL -> ANY with several names: holding one no longer means holding both.
        assert!(opened(both, access(false, &[], false, &["orders:read", "orders:refund"], false, &[])));
        assert!(!opened(access(false, &["A"], true, &[], false, &[]), access(false, &["A"], false, &[], false, &[])));
    }

    #[test]
    fn rules_count_as_names_of_their_permission_requirement() {
        let owner = access(false, &[], false, &[], false, &["shop.OwnsOrder"]);
        // Adding a permission that can stand in for the rule (match ANY) opens the route.
        assert!(opened(owner.clone(), access(false, &[], false, &["orders:read-any"], false, &["shop.OwnsOrder"])));
        assert!(!opened(owner.clone(), access(false, &[], false, &["orders:cancel"], true, &["shop.OwnsOrder"])));
        assert!(opened(owner, access(false, &[], false, &[], false, &[])));
    }

    #[test]
    fn changes_are_listed_with_failures_first() {
        let mut old = BTreeMap::new();
        old.insert("DELETE /orders/{id}".to_string(), access(false, &["ADMIN"], false, &[], false, &[]));
        old.insert("GET /orders".to_string(), access(false, &[], false, &[], false, &[]));
        old.insert("GET /legacy".to_string(), access(true, &[], false, &[], false, &[]));
        let mut new = BTreeMap::new();
        new.insert("DELETE /orders/{id}".to_string(), access(false, &[], false, &[], false, &[]));
        new.insert("GET /orders".to_string(), access(false, &["USER"], false, &[], false, &[]));
        new.insert("GET /reports".to_string(), access(true, &[], false, &[], false, &[]));
        new.insert("POST /orders".to_string(), access(false, &[], false, &[], false, &[]));
        let kinds: Vec<(Change, String)> = compare(&old, &new).into_iter().map(|(k, r, _)| (k, r)).collect();
        assert_eq!(
            kinds,
            vec![
                (Change::MoreOpen, "DELETE /orders/{id}".to_string()),
                (Change::NewPublic, "GET /reports".to_string()),
                (Change::Removed, "GET /legacy".to_string()),
                (Change::Tighter, "GET /orders".to_string()),
                (Change::New, "POST /orders".to_string()),
            ]
        );
    }
}
