//! `marlin security lock` and `marlin security diff`: who may call each route and gRPC rpc,
//! recorded in `access.lock.json` and compared in review, so a route that becomes more open fails CI.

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
    role_groups: Requirement,
    permission_groups: Requirement,
    /// Members of the groups listed in code, by group name; stored groups have none here.
    members: BTreeMap<String, BTreeSet<String>>,
    /// `@SecondFactor`: None without one, Some(None) at any time, Some(Some(seconds)) within that long.
    second_factor: Option<Option<u64>>,
    /// The rule is the root module's `@Authenticated` (ADR 0034), not the route's or controller's own.
    from_default: bool,
}

/// Seconds in an ISO-8601 duration as `@SecondFactor(within)` takes it: `PT10M`, `PT1H30M`, `P1D`.
fn iso_seconds(text: &str) -> Option<u64> {
    let rest = text.strip_prefix('P')?;
    let (days, time) = match rest.split_once('T') {
        Some((d, t)) => (d, t),
        None => (rest, ""),
    };
    let mut total = 0u64;
    if !days.is_empty() {
        total += days.strip_suffix('D')?.parse::<u64>().ok()? * 86400;
    }
    let mut number = String::new();
    for c in time.chars() {
        match c {
            '0'..='9' => number.push(c),
            'H' | 'M' | 'S' => {
                let n: u64 = std::mem::take(&mut number).parse().ok()?;
                total += n * match c { 'H' => 3600, 'M' => 60, _ => 1 };
            }
            _ => return None,
        }
    }
    number.is_empty().then_some(total)
}

impl Access {
    fn from_json(v: &Value) -> Access {
        let names = |key: &str| -> BTreeSet<String> {
            v[key].as_array().map(|a| a.iter().filter_map(|s| s.as_str().map(str::to_string)).collect()).unwrap_or_default()
        };
        let mut permissions = names("permissions");
        permissions.extend(names("rules").into_iter().map(|r| format!("rule:{r}")));
        let mut members = BTreeMap::new();
        let mut groups = |key: &str| -> BTreeSet<String> {
            let mut found = BTreeSet::new();
            for g in v[key].as_array().cloned().unwrap_or_default() {
                let name = g["name"].as_str().unwrap_or_default().to_string();
                if g["stored"] != true {
                    let listed = g["members"].as_array().map(|a| a.iter().filter_map(|m| m.as_str().map(str::to_string)).collect());
                    members.insert(format!("{key}:{name}"), listed.unwrap_or_default());
                }
                found.insert(name);
            }
            found
        };
        let role_groups = groups("roleGroups");
        let permission_groups = groups("permissionGroups");
        Access {
            public: v["public"].as_bool().unwrap_or(false),
            roles: Requirement { names: names("roles"), all: v["rolesMatch"] == "ALL" },
            permissions: Requirement { names: permissions, all: v["permissionsMatch"] == "ALL" },
            role_groups: Requirement { names: role_groups, all: v["roleGroupsMatch"] == "ALL" },
            permission_groups: Requirement { names: permission_groups, all: v["permissionGroupsMatch"] == "ALL" },
            members,
            second_factor: match v["secondFactor"].as_str() {
                None => None,
                Some("any") => Some(None),
                // A duration this build can't read counts as "any time", the most open reading.
                Some(within) => Some(iso_seconds(within)),
            },
            from_default: v["from"] == "app default",
        }
    }

    /// A route that said who may call it now relies on the app default: a forgotten `@Roles` looks
    /// like this, so it fails the diff until reviewed, even when it's no more open.
    fn fell_back_to_default(&self, old: &Access) -> bool {
        self.from_default && !old.from_default
    }

    /// True when some caller could call the route under `self` but not under `old`.
    fn more_open_than(&self, old: &Access) -> bool {
        if old.public {
            return false;
        }
        self.public
            || !self.roles.implies(&old.roles)
            || !self.permissions.implies(&old.permissions)
            || !self.role_groups.implies(&old.role_groups)
            || !self.permission_groups.implies(&old.permission_groups)
            || self.groups_opened(old)
            || self.second_factor_opened(old)
    }

    /// Dropping `@SecondFactor`, or allowing an older one, lets in callers who were turned away.
    fn second_factor_opened(&self, old: &Access) -> bool {
        match (old.second_factor, self.second_factor) {
            (None, _) => false,
            (Some(_), None) => true,
            (Some(None), Some(_)) => false,
            (Some(Some(_)), Some(None)) => true,
            (Some(Some(was)), Some(Some(now))) => now > was,
        }
    }

    /**
     * A group kept by name but whose members changed so more callers qualify: a role group that
     * gained a role (any one is enough), a permission group that lost a permission (all are
     * needed), or a group moved from code to the database, whose members the build can't see.
     */
    fn groups_opened(&self, old: &Access) -> bool {
        let kinds = [("roleGroups", &self.role_groups), ("permissionGroups", &self.permission_groups)];
        kinds.iter().any(|(kind, requirement)| {
            requirement.names.iter().any(|name| {
                let key = format!("{kind}:{name}");
                match (old.members.get(&key), self.members.get(&key)) {
                    (Some(was), Some(now)) if *kind == "roleGroups" => !now.is_subset(was),
                    (Some(was), Some(now)) => !was.is_subset(now),
                    (Some(_), None) => true,
                    _ => false,
                }
            })
        })
    }
}

/// Each route's access from the compiled app, keyed "METHOD /path".
fn current(project: &Project) -> Result<BTreeMap<String, Value>> {
    let m = metadata::load(project)?;
    if m.stale {
        bail!("sources changed since the last build, so the access map is out of date. Run `./gradlew classes` first.");
    }
    let mut routes = BTreeMap::new();
    // gRPC rpcs (ADR 0037) are keyed "GRPC shop.Greeter/SayHello", next to the HTTP routes.
    let all = m.value["routes"].as_array().cloned().unwrap_or_default().into_iter().chain(metadata::grpc_rpcs(&m.value));
    for r in all {
        let key = format!("{} {}", r["method"].as_str().unwrap_or_default(), r["path"].as_str().unwrap_or_default());
        let access = &r["access"];
        if !access.is_object() {
            bail!("{key} has no access information. Rebuild with the current marlin-processor.");
        }
        let mut entry = json!({
            "public": access["public"],
            "roles": access["roles"],
            "rolesMatch": access["rolesMatch"],
            "permissions": access["permissions"],
            "permissionsMatch": access["permissionsMatch"],
            "rules": access.get("rules").cloned().unwrap_or_else(|| json!([])),
            "roleGroups": access.get("roleGroups").cloned().unwrap_or_else(|| json!([])),
            "roleGroupsMatch": access.get("roleGroupsMatch").cloned().unwrap_or_else(|| json!("ANY")),
            "permissionGroups": access.get("permissionGroups").cloned().unwrap_or_else(|| json!([])),
            "permissionGroupsMatch": access.get("permissionGroupsMatch").cloned().unwrap_or_else(|| json!("ANY")),
            "summary": access["summary"],
        });
        // Only routes with @SecondFactor carry the key, so lock files from before it don't change.
        if let Some(second) = access.get("secondFactor") {
            entry["secondFactor"] = second.clone();
        }
        // Likewise only routes on the app default (ADR 0034).
        if access["from"] == "app default" {
            entry["from"] = json!("app default");
        }
        routes.insert(key, entry);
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
    /// Now on the app default instead of its own rule (ADR 0034).
    OnDefault,
    /// Off the app default, with a rule of its own that's no more open.
    OwnRule,
    NewPublic,
    New,
    Tighter,
    Removed,
}

impl Change {
    fn label(&self) -> &'static str {
        match self {
            Change::MoreOpen => "MORE OPEN",
            Change::OnDefault => "ON DEFAULT",
            Change::OwnRule => "OWN RULE",
            Change::NewPublic => "NEW PUBLIC",
            Change::New => "NEW",
            Change::Tighter => "TIGHTER",
            Change::Removed => "REMOVED",
        }
    }

    fn fails(&self) -> bool {
        matches!(self, Change::MoreOpen | Change::OnDefault | Change::NewPublic)
    }
}

fn compare(old: &BTreeMap<String, Value>, new: &BTreeMap<String, Value>) -> Vec<(Change, String, String)> {
    let shown = |v: &Value| {
        if v["public"] == true {
            "PUBLIC".to_string()
        } else if v["from"] == "app default" {
            format!("{} (app default)", v["summary"].as_str().unwrap_or("?"))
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
                let same_rule = Access { from_default: false, ..now_access.clone() } == Access { from_default: false, ..was_access.clone() };
                let kind = if now_access.more_open_than(&was_access) {
                    Change::MoreOpen
                } else if now_access.fell_back_to_default(&was_access) {
                    Change::OnDefault
                } else if same_rule {
                    Change::OwnRule
                } else {
                    Change::Tighter
                };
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
        let on_default = changes.iter().filter(|(kind, _, _)| *kind == Change::OnDefault).count();
        let opened = failing - on_default;
        if opened > 0 {
            text.push_str(&format!("{opened} route{} more open. ", if opened == 1 { " is" } else { "s are" }));
        }
        if on_default > 0 {
            text.push_str(&format!(
                "{on_default} route{} on the app default (@Authenticated on the root module) instead of {} own rule: check none \
                 needed @Roles or @Permission. ",
                if on_default == 1 { " is now" } else { "s are now" },
                if on_default == 1 { "its" } else { "their" }
            ));
        }
        text.push_str(&format!("If that's intended, run `marlin security lock` and commit {LOCK_FILE}.\n"));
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

    fn grouped(role_groups: Value, permission_groups: Value) -> Value {
        json!({ "public": false, "roles": [], "permissions": [], "rules": [], "roleGroups": role_groups, "roleGroupsMatch": "ANY",
                "permissionGroups": permission_groups, "permissionGroupsMatch": "ANY", "summary": "s" })
    }

    #[test]
    fn groups_open_when_their_members_let_more_callers_in() {
        let engineering = |members: &[&str]| json!([{ "name": "ENGINEERING", "members": members, "stored": false }]);
        let editor = |members: &[&str]| json!([{ "name": "EDITOR", "members": members, "stored": false }]);
        let base = grouped(engineering(&["BACKEND", "FRONTEND"]), editor(&["posts:write", "posts:publish"]));
        // A role group with one more role admits more callers; with one fewer, fewer.
        assert!(opened(base.clone(), grouped(engineering(&["BACKEND", "FRONTEND", "SALES"]), editor(&["posts:write", "posts:publish"]))));
        assert!(!opened(base.clone(), grouped(engineering(&["BACKEND"]), editor(&["posts:write", "posts:publish"]))));
        // A permission group needs all its permissions, so dropping one opens the route.
        assert!(opened(base.clone(), grouped(engineering(&["BACKEND", "FRONTEND"]), editor(&["posts:write"]))));
        // Moving members to the database hides them from review.
        let stored = json!([{ "name": "ENGINEERING", "members": [], "stored": true }]);
        assert!(opened(base.clone(), grouped(stored, editor(&["posts:write", "posts:publish"]))));
        assert!(opened(base, grouped(json!([]), editor(&["posts:write", "posts:publish"]))));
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

    #[test]
    fn falling_back_to_the_app_default_fails_until_reviewed() {
        let signed_in = access(false, &[], false, &[], false, &[]);
        let mut on_default = signed_in.clone();
        on_default["from"] = json!("app default");
        let admin = access(false, &["ADMIN"], false, &[], false, &[]);
        let route = |v: &Value| BTreeMap::from([("GET /orders".to_string(), v.clone())]);

        // Removing a controller's @Authenticated once the root has it: no more open, but now on the default.
        let changes = compare(&route(&signed_in), &route(&on_default));
        assert_eq!(changes.len(), 1);
        assert_eq!(changes[0].0, Change::OnDefault);
        assert!(changes[0].0.fails());
        assert_eq!(changes[0].2, "was s, now s (app default)");
        // Removing @Roles so the route falls back: more open, which wins.
        assert_eq!(compare(&route(&admin), &route(&on_default))[0].0, Change::MoreOpen);
        // Back to a rule of its own: listed, not failing.
        let back = compare(&route(&on_default), &route(&signed_in));
        assert_eq!(back[0].0, Change::OwnRule);
        assert!(!back[0].0.fails());
        assert_eq!(compare(&route(&on_default), &route(&admin))[0].0, Change::Tighter);
        // A new route on the default is new, like any other protected route.
        assert_eq!(compare(&BTreeMap::new(), &route(&on_default))[0].0, Change::New);
    }

    #[test]
    fn dropping_or_loosening_a_second_factor_opens_a_route() {
        let with = |second: Option<&str>| {
            let mut v = access(false, &[], false, &[], false, &[]);
            if let Some(s) = second {
                v["secondFactor"] = json!(s);
            }
            v
        };
        assert!(opened(with(Some("PT10M")), with(None)));
        assert!(opened(with(Some("PT10M")), with(Some("any"))));
        assert!(opened(with(Some("PT10M")), with(Some("PT1H"))));
        assert!(!opened(with(Some("PT1H")), with(Some("PT10M"))));
        assert!(!opened(with(None), with(Some("any"))));
        assert!(!opened(with(Some("any")), with(Some("P1D"))));
        assert_eq!(iso_seconds("PT1H30M"), Some(5400));
        assert_eq!(iso_seconds("P1DT1S"), Some(86401));
        assert_eq!(iso_seconds("10m"), None);
    }
}
