//! `marlin add gateway --routes-to all|orders,payment` and `marlin g app edge --features gateway
//! --routes-to ...` (ADR 0066, GW2): the gateway's routes, written from the routes of the apps it
//! sends to, with the access each app asks for.
//!
//! Every endpoint of the apps goes into one tree of path segments. A part of the tree that belongs
//! to one app and has one access becomes a single `/**` route; elsewhere each path gets a route
//! per access, with its methods. The routes are written once and are yours to edit: running it
//! again adds routes for new endpoints and apps, and reports the routes that no longer agree with
//! their app, without changing them.

use anyhow::{bail, Result};
use serde_json::Value;
use std::collections::{BTreeMap, BTreeSet};
use std::path::Path;

use crate::output::Output;
use crate::project::Project;

/// Who may call a route, as the gateway can check it.
#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub enum Access {
    Public,
    Authenticated,
    Roles(Vec<String>),
    Permissions(Vec<String>),
}

impl Access {
    fn describe(&self) -> String {
        match self {
            Access::Public => "public".into(),
            Access::Authenticated => "signed in".into(),
            Access::Roles(r) => format!("role {}", r.join(" or ")),
            Access::Permissions(p) => format!("permission {}", p.join(" or ")),
        }
    }

    fn yaml(&self, pad: &str) -> String {
        match self {
            Access::Public => format!("{pad}access: public\n"),
            Access::Authenticated => format!("{pad}access: authenticated\n"),
            Access::Roles(r) => format!("{pad}access:\n{pad}  roles: [{}]\n", r.join(", ")),
            Access::Permissions(p) => format!("{pad}access:\n{pad}  permissions: [{}]\n", p.join(", ")),
        }
    }
}

/// An endpoint's access as the gateway can check it, and what the app checks beyond that, if
/// anything: rules, groups, or roles and permissions together stay with the app.
pub fn access_of(access: &Value) -> (Access, Option<String>) {
    let list = |key: &str| -> Vec<String> {
        access.get(key).and_then(Value::as_array).map(|a| a.iter().filter_map(|v| v.as_str().map(str::to_string)).collect()).unwrap_or_default()
    };
    let any = |key: &str| access.get(key).and_then(Value::as_str).is_none_or(|m| m == "ANY");
    if access.get("public").and_then(Value::as_bool) == Some(true) {
        return (Access::Public, None);
    }
    let (roles, permissions) = (list("roles"), list("permissions"));
    let more = !list("rules").is_empty() || !list("roleGroups").is_empty() || !list("permissionGroups").is_empty();
    let summary = access.get("summary").and_then(Value::as_str).unwrap_or("signed in").to_string();
    if !more && permissions.is_empty() && !roles.is_empty() && (roles.len() == 1 || any("rolesMatch")) {
        return (Access::Roles(roles), None);
    }
    if !more && roles.is_empty() && !permissions.is_empty() && (permissions.len() == 1 || any("permissionsMatch")) {
        return (Access::Permissions(permissions), None);
    }
    if !more && roles.is_empty() && permissions.is_empty() {
        return (Access::Authenticated, None);
    }
    (Access::Authenticated, Some(summary))
}

/// One endpoint of one app.
#[derive(Debug, Clone)]
pub struct Endpoint {
    pub app: String,
    pub method: String,
    pub path: String,
    pub access: Access,
    pub note: Option<String>,
}

/// A route to write.
#[derive(Debug, Clone, PartialEq)]
pub struct Route {
    pub name: String,
    pub path: String,
    pub methods: Vec<String>,
    pub to: String,
    pub access: Access,
    pub comment: String,
}

impl Route {
    fn yaml(&self, indent: usize) -> String {
        let pad = " ".repeat(indent);
        let inner = " ".repeat(indent + 2);
        let mut s = format!("{pad}# {}\n{pad}{}:\n{inner}path: {}\n", self.comment, self.name, self.path);
        if !self.methods.is_empty() {
            s.push_str(&format!("{inner}methods: [{}]\n", self.methods.join(", ")));
        }
        s.push_str(&format!("{inner}to: {}\n", self.to));
        s.push_str(&self.access.yaml(&inner));
        s
    }
}

/// Paths a gateway always keeps for itself.
fn own(path: &str) -> bool {
    ["/health", "/_marlin"].iter().any(|p| path == *p || path.starts_with(&format!("{p}/")))
}

/// The endpoints in an app's metadata.
pub fn endpoints(app: &str, metadata: &Value) -> Vec<Endpoint> {
    let mut out = Vec::new();
    for route in metadata.get("routes").and_then(Value::as_array).into_iter().flatten() {
        let (Some(method), Some(path)) = (route.get("method").and_then(Value::as_str), route.get("path").and_then(Value::as_str)) else {
            continue;
        };
        if own(path) {
            continue;
        }
        let (access, note) = access_of(route.get("access").unwrap_or(&Value::Null));
        out.push(Endpoint { app: app.to_string(), method: method.to_uppercase(), path: path.to_string(), access, note });
    }
    out
}

#[derive(Default)]
struct Node {
    /// Fixed segments, and `{}` for one that takes any value, with the first name seen for it.
    children: BTreeMap<String, Node>,
    wildcard_name: Option<String>,
    here: Vec<Endpoint>,
}

impl Node {
    fn all(&self) -> Vec<&Endpoint> {
        let mut out: Vec<&Endpoint> = self.here.iter().collect();
        for child in self.children.values() {
            out.extend(child.all());
        }
        out
    }
}

fn segments(path: &str) -> Vec<String> {
    path.split('/').filter(|s| !s.is_empty()).map(str::to_string).collect()
}

fn is_param(segment: &str) -> bool {
    segment.starts_with('{') && segment.ends_with('}')
}

/// The routes for some endpoints, and the endpoints left out because two apps have them.
#[derive(Debug, Default)]
pub struct Plan {
    pub routes: Vec<Route>,
    pub shared: Vec<String>,
}

/// The routes for these endpoints, most general first, as they'd read in the file.
pub fn plan(endpoints: &[Endpoint]) -> Result<Plan> {
    let mut root = Node::default();
    for e in endpoints {
        let mut node = &mut root;
        for segment in segments(&e.path) {
            if is_param(&segment) {
                let child = node.children.entry("{}".into()).or_default();
                child.wildcard_name.get_or_insert(segment);
                node = child;
            } else {
                node = node.children.entry(segment).or_default();
            }
        }
        node.here.push(e.clone());
    }
    let mut plan = Plan::default();
    // The root is never one route: each app keeps its own top-level paths.
    emit_here(&root, "", &mut plan);
    for (segment, child) in &root.children {
        walk(child, &format!("/{}", shown(segment, child)), &mut plan);
    }
    name_routes(&mut plan.routes);
    Ok(plan)
}

fn shown<'a>(segment: &'a str, node: &'a Node) -> &'a str {
    if segment == "{}" {
        node.wildcard_name.as_deref().unwrap_or("{id}")
    } else {
        segment
    }
}

fn walk(node: &Node, path: &str, plan: &mut Plan) {
    let all = node.all();
    let apps: BTreeSet<&str> = all.iter().map(|e| e.app.as_str()).collect();
    let rules: BTreeSet<(&Access, &Option<String>)> = all.iter().map(|e| (&e.access, &e.note)).collect();
    if apps.len() == 1 && rules.len() == 1 {
        let e = all[0];
        let count = all.len();
        let what = if count == 1 { format!("{} {}", e.method, e.path) } else { format!("{count} endpoints under {path}") };
        plan.routes.push(Route {
            name: String::new(),
            path: if count == 1 && node.children.is_empty() { path.to_string() } else { format!("{path}/**") },
            methods: if count == 1 && node.children.is_empty() { vec![e.method.clone()] } else { vec![] },
            to: e.app.clone(),
            access: e.access.clone(),
            comment: comment(&e.app, &what, &e.access, &e.note),
        });
        return;
    }
    emit_here(node, path, plan);
    for (segment, child) in &node.children {
        walk(child, &format!("{path}/{}", shown(segment, child)), plan);
    }
}

/// Routes for the endpoints at exactly this path: one per app and access, with their methods. A
/// method two apps have at this path is left out, since the gateway can't tell which it goes to.
fn emit_here(node: &Node, path: &str, plan: &mut Plan) {
    let path = if path.is_empty() { "/" } else { path };
    let mut owners: BTreeMap<&str, BTreeSet<&str>> = BTreeMap::new();
    for e in &node.here {
        owners.entry(e.method.as_str()).or_default().insert(e.app.as_str());
    }
    let mut groups: BTreeMap<(String, Access, Option<String>), Vec<String>> = BTreeMap::new();
    for (method, apps) in &owners {
        if apps.len() > 1 {
            let apps: Vec<String> = apps.iter().map(|a| a.to_string()).collect();
            plan.shared.push(format!("{method} {path} is in {}", and_list(&apps)));
        }
    }
    for e in &node.here {
        if owners[e.method.as_str()].len() > 1 {
            continue;
        }
        groups.entry((e.app.clone(), e.access.clone(), e.note.clone())).or_default().push(e.method.clone());
    }
    for ((app, access, note), mut methods) in groups {
        methods.sort();
        methods.dedup();
        plan.routes.push(Route {
            name: String::new(),
            path: path.to_string(),
            methods: methods.clone(),
            to: app.clone(),
            access: access.clone(),
            comment: comment(&app, &format!("{} {path}", methods.join(", ")), &access, &note),
        });
    }
}

fn comment(app: &str, what: &str, access: &Access, note: &Option<String>) -> String {
    match note {
        Some(more) => format!("from {app}: {what}, {}; {app} also checks: {more}", access.describe()),
        None => format!("from {app}: {what}, {}", access.describe()),
    }
}

/// Names from the paths: `orders` for /orders/**, `orders-id` for /orders/{id}, with the app's
/// name in front when the path doesn't start with it, and the methods after when one path has
/// several routes.
fn name_routes(routes: &mut [Route]) {
    let base: Vec<String> = routes
        .iter()
        .map(|r| {
            let parts: Vec<String> = segments(&r.path)
                .iter()
                .filter(|s| *s != "**")
                .map(|s| crate::names::kebab(s.trim_start_matches('{').trim_end_matches('}')))
                .filter(|s| !s.is_empty())
                .collect();
            let app = crate::names::kebab(&r.to);
            let joined = parts.join("-");
            if joined.is_empty() {
                app
            } else if parts.first() == Some(&app) {
                joined
            } else {
                format!("{app}-{joined}")
            }
        })
        .collect();
    let mut seen: BTreeMap<String, usize> = BTreeMap::new();
    for name in &base {
        *seen.entry(name.clone()).or_default() += 1;
    }
    let mut used = BTreeSet::new();
    for (route, name) in routes.iter_mut().zip(base) {
        let mut chosen = if seen[&name] > 1 && !route.methods.is_empty() {
            format!("{name}-{}", route.methods.join("-").to_lowercase())
        } else {
            name
        };
        if used.contains(&chosen) {
            let mut n = 2;
            while used.contains(&format!("{chosen}-{n}")) {
                n += 1;
            }
            chosen = format!("{chosen}-{n}");
        }
        used.insert(chosen.clone());
        route.name = chosen;
    }
}

// ---------------------------------------------------------------- the gateway's application.yml

/// A route already in the file, as far as the gateway reads it.
#[derive(Debug, Default, PartialEq)]
struct Existing {
    path: String,
    methods: Vec<String>,
    to: String,
    access: Option<Access>,
}

fn existing(text: &str) -> BTreeMap<String, Existing> {
    let flat = crate::yaml::flatten(text);
    let mut out: BTreeMap<String, Existing> = BTreeMap::new();
    let prefix = "marlin.gateway.routes.";
    let list = |v: &str| -> Vec<String> {
        v.trim_matches(|c| c == '[' || c == ']').split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect()
    };
    for (key, value) in &flat {
        let Some(rest) = key.strip_prefix(prefix) else { continue };
        let Some((name, field)) = rest.split_once('.') else { continue };
        let route = out.entry(name.to_string()).or_default();
        match field {
            "path" => route.path = value.clone(),
            "to" => route.to = value.clone(),
            "methods" => route.methods = list(value),
            "access" if value == "public" => route.access = Some(Access::Public),
            "access" if value == "authenticated" => route.access = Some(Access::Authenticated),
            "access.roles" => route.access = Some(Access::Roles(list(value))),
            "access.permissions" => route.access = Some(Access::Permissions(list(value))),
            _ => {}
        }
    }
    // flatten lists keys of lists as name[0], name[1]: gather those too.
    for (key, value) in &flat {
        let Some(rest) = key.strip_prefix(prefix) else { continue };
        let Some((name, field)) = rest.split_once('.') else { continue };
        let Some((field, _)) = field.split_once('[') else { continue };
        let route = out.entry(name.to_string()).or_default();
        match field {
            "methods" => route.methods.push(value.clone()),
            "access.roles" => match &mut route.access {
                Some(Access::Roles(r)) => r.push(value.clone()),
                _ => route.access = Some(Access::Roles(vec![value.clone()])),
            },
            "access.permissions" => match &mut route.access {
                Some(Access::Permissions(p)) => p.push(value.clone()),
                _ => route.access = Some(Access::Permissions(vec![value.clone()])),
            },
            _ => {}
        }
    }
    out
}

/// Routes the file says were written from an app (`# from orders: ...` above the name).
fn written_from(text: &str) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    let lines: Vec<&str> = text.lines().collect();
    for pair in lines.windows(2) {
        let comment = pair[0].trim();
        let Some(rest) = comment.strip_prefix("# from ") else { continue };
        let Some((app, _)) = rest.split_once(':') else { continue };
        let key = pair[1].trim();
        if let Some(name) = key.strip_suffix(':') {
            if !name.contains(' ') {
                out.insert(name.to_string(), app.to_string());
            }
        }
    }
    out
}

/// Where new routes go in the file: before the end marker of the routes block, else at the end
/// of the `routes:` section under `marlin.gateway`. With the indent the routes' names have.
fn insertion_point(text: &str) -> Option<(usize, usize)> {
    let lines: Vec<&str> = text.lines().collect();
    if let Some(end) = lines.iter().position(|l| l.trim() == "# marlin:gateway-routes:end") {
        let indent = lines[end].len() - lines[end].trim_start().len() + 2;
        return Some((end, indent));
    }
    let mut in_gateway = None;
    for (i, line) in lines.iter().enumerate() {
        let indent = line.len() - line.trim_start().len();
        let trimmed = line.trim_start();
        if trimmed.starts_with('#') || trimmed.is_empty() {
            continue;
        }
        if trimmed == "gateway:" {
            in_gateway = Some(indent);
        } else if let Some(g) = in_gateway {
            if indent <= g {
                in_gateway = None;
            } else if trimmed == "routes:" && indent == g + 2 {
                let end = (i + 1..lines.len())
                    .find(|&j| {
                        let t = lines[j].trim_start();
                        !t.is_empty() && !t.starts_with('#') && lines[j].len() - t.len() <= indent
                    })
                    .unwrap_or(lines.len());
                return Some((end, indent + 2));
            }
        }
    }
    None
}

/// What writing the routes found and did.
#[derive(Debug, Default)]
pub struct Report {
    pub added: Vec<Route>,
    pub kept: Vec<String>,
    pub differ: Vec<String>,
    pub gone: Vec<String>,
}

/// The new text of the gateway's application.yml, and what changed.
pub fn merge(text: &str, routes: &[Route]) -> (String, Report) {
    let have = existing(text);
    let from = written_from(text);
    let mut report = Report::default();
    let mut new = Vec::new();
    for route in routes {
        if let Some(old) = have.get(&route.name) {
            let wanted = Existing { path: route.path.clone(), methods: route.methods.clone(), to: route.to.clone(), access: Some(route.access.clone()) };
            if *old == wanted {
                report.kept.push(route.name.clone());
            } else {
                report.differ.push(format!(
                    "{}: {} would write {} {}to {}, {}",
                    route.name,
                    route.to,
                    route.path,
                    if route.methods.is_empty() { String::new() } else { format!("({}) ", route.methods.join(", ")) },
                    route.to,
                    route.access.describe()
                ));
            }
            continue;
        }
        if let Some((name, _)) = have.iter().find(|(_, r)| r.path == route.path && r.methods == route.methods) {
            report.kept.push(format!("{name} (for {})", route.name));
            continue;
        }
        new.push(route.clone());
    }
    let names: BTreeSet<&str> = routes.iter().map(|r| r.name.as_str()).collect();
    for (name, app) in &from {
        if !names.contains(name.as_str()) && have.contains_key(name) {
            report.gone.push(format!("{name}, from {app}"));
        }
    }
    if new.is_empty() {
        return (text.to_string(), report);
    }
    let out = match insertion_point(text) {
        Some((at, indent)) => {
            let mut lines: Vec<String> = text.lines().map(str::to_string).collect();
            let block: Vec<String> = new.iter().flat_map(|r| r.yaml(indent).lines().map(str::to_string).collect::<Vec<_>>()).collect();
            lines.splice(at..at, block);
            let mut s = lines.join("\n");
            s.push('\n');
            s
        }
        None => {
            let block: String = new.iter().map(|r| r.yaml(6)).collect();
            crate::capabilities::merge_yaml(text, &format!("marlin:\n  gateway:\n    routes:\n{block}"), "gateway-routes")
        }
    };
    report.added = new;
    (out, report)
}

// ---------------------------------------------------------------- the command

/// The apps `selection` names in the workspace at `root`, without the gateway itself: `all`, or
/// app folder or service names separated by commas.
fn chosen(root: &Path, gateway_root: &Path, gateway: &str, selection: &str) -> Result<Vec<crate::services::Member>> {
    // Compared as canonical paths: /tmp and /private/tmp are one folder on macOS.
    let canonical = |p: &Path| p.canonicalize().unwrap_or_else(|_| p.to_path_buf());
    let gateway_root = canonical(gateway_root);
    let roots: Vec<std::path::PathBuf> =
        crate::workspace::projects(root, "apps").into_iter().filter(|p| canonical(p) != gateway_root).collect();
    let others = crate::services::members_of(&roots)?;
    if selection.trim() == "all" {
        // Another gateway isn't somewhere to send calls to; name it to have its own routes.
        let others: Vec<_> = others.into_iter().filter(|m| !is_gateway(&m.project)).collect();
        if others.is_empty() {
            bail!("the workspace has no apps besides {gateway} to send to. Create them with `marlin g app orders`, then run this again.");
        }
        return Ok(others);
    }
    let wanted: Vec<&str> = selection.split(',').map(str::trim).filter(|s| !s.is_empty()).collect();
    if wanted.is_empty() {
        bail!("--routes-to takes all, or the apps to send to, such as --routes-to orders,payment.");
    }
    let known: Vec<String> = others.iter().map(|m| m.service.clone()).collect();
    for name in &wanted {
        if *name == gateway {
            bail!("{name} is the gateway itself. --routes-to lists the apps it sends to.");
        }
        if !others.iter().any(|m| m.service == *name || folder(&m.project) == *name) {
            bail!("the workspace has no app {name}. Its apps are {}; use --routes-to all for every one.", known.join(", "));
        }
    }
    Ok(others.into_iter().filter(|m| wanted.iter().any(|w| m.service == *w || folder(&m.project) == *w)).collect())
}

fn is_gateway(project: &Project) -> bool {
    std::fs::read_to_string(project.root.join("build.gradle.kts")).is_ok_and(|b| b.contains("// marlin:gateway"))
}

/// `a`, `a and b`, `a, b and c`.
fn and_list(items: &[String]) -> String {
    match items {
        [] => String::new(),
        [one] => one.clone(),
        [rest @ .., last] => format!("{} and {last}", rest.join(", ")),
    }
}

fn folder(project: &Project) -> String {
    project.root.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default()
}

/// Checks `--routes-to` before anything changes.
pub fn check(gateway: &Project, selection: &str) -> Result<()> {
    let Some(root) = crate::workspace::containing(&gateway.root) else {
        bail!(
            "--routes-to writes routes from the apps of a workspace, and {} isn't in one. List routes by hand under \
             marlin.gateway.routes in application.yml, each with a path, a `to` and access.",
            gateway.name
        );
    };
    check_in(&root, &gateway.root, &gateway.name, selection)
}

/// Checks `--routes-to` for a gateway at `gateway_root`, which may not exist yet.
pub fn check_in(root: &Path, gateway_root: &Path, gateway: &str, selection: &str) -> Result<()> {
    chosen(root, gateway_root, gateway, selection).map(|_| ())
}

/// Writes (or tops up) the gateway's routes from the apps `selection` names.
pub fn write(gateway: &Project, selection: &str, dry_run: bool) -> Result<Output> {
    check(gateway, selection)?;
    let root = crate::workspace::containing(&gateway.root).expect("checked");
    let mut all = Vec::new();
    for member in chosen(&root, &gateway.root, &gateway.name, selection)? {
        let command = format!("marlin add gateway --routes-to {selection}");
        let metadata = crate::metadata::compiled(&member.project, "route", &command)?;
        all.extend(endpoints(&member.service, &metadata));
    }
    let Plan { routes, shared } = plan(&all)?;
    let file = gateway.resources().join("application.yml");
    let text = std::fs::read_to_string(&file).unwrap_or_default();
    let (merged, report) = merge(&text, &routes);
    if !dry_run && merged != text {
        std::fs::write(&file, &merged)?;
    }
    let verb = if dry_run { "Would add" } else { "Added" };
    let mut lines = Vec::new();
    if report.added.is_empty() {
        lines.push(format!("The gateway's routes are up to date with {}.", if selection.trim() == "all" { "every app".to_string() } else { selection.to_string() }));
    } else {
        lines.push(format!("{verb} {} gateway route{} to {}:", report.added.len(), if report.added.len() == 1 { "" } else { "s" }, gateway.relative(&file)));
        let width = report.added.iter().map(|r| r.name.len()).max().unwrap_or(0);
        for r in &report.added {
            lines.push(format!("  {:width$}  {}{} -> {}, {}", r.name, r.path, if r.methods.is_empty() { String::new() } else { format!(" ({})", r.methods.join(", ")) }, r.to, r.access.describe()));
        }
    }
    if !report.differ.is_empty() {
        lines.push("Kept as you have them, though the apps now say otherwise:".into());
        lines.extend(report.differ.iter().map(|d| format!("  {d}")));
    }
    if !shared.is_empty() {
        lines.push("Left out, since two apps have them and the gateway can't tell which one a call is for:".into());
        lines.extend(shared.iter().map(|s| format!("  {s}")));
        lines.push("  Give one of them another path, such as a prefix on its @Controller, then run this again.".into());
    }
    if !report.gone.is_empty() {
        lines.push("No longer written from the apps, whose paths or access changed; remove them if nothing else needs them:".into());
        lines.extend(report.gone.iter().map(|g| format!("  {g}")));
    }
    if !report.added.is_empty() {
        lines.push("The apps still check every call themselves: the gateway isn't the only line of defence.".into());
    }
    let json = serde_json::json!({
        "added": report.added.iter().map(|r| serde_json::json!({"name": r.name, "path": r.path, "methods": r.methods, "to": r.to, "access": r.access.describe()})).collect::<Vec<_>>(),
        "kept": report.kept,
        "differ": report.differ,
        "gone": report.gone,
        "shared": shared,
    });
    Ok(Output::new(json, lines.join("\n")))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn e(app: &str, method: &str, path: &str, access: Access) -> Endpoint {
        Endpoint { app: app.into(), method: method.into(), path: path.into(), access, note: None }
    }

    #[test]
    fn access_is_what_the_gateway_can_check_and_the_rest_stays_with_the_app() {
        assert_eq!(access_of(&json!({"public": true})), (Access::Public, None));
        assert_eq!(access_of(&json!({"public": false, "summary": "signed in"})), (Access::Authenticated, None));
        assert_eq!(access_of(&json!({"roles": ["ADMIN", "SUPPORT"], "rolesMatch": "ANY"})).0, Access::Roles(vec!["ADMIN".into(), "SUPPORT".into()]));
        assert_eq!(access_of(&json!({"permissions": ["orders:read"]})).0, Access::Permissions(vec!["orders:read".into()]));
        let all = access_of(&json!({"roles": ["A", "B"], "rolesMatch": "ALL", "summary": "roles A and B"}));
        assert_eq!(all, (Access::Authenticated, Some("roles A and B".into())));
        let rule = access_of(&json!({"rules": ["owner"], "summary": "rule owner"}));
        assert_eq!(rule, (Access::Authenticated, Some("rule owner".into())));
    }

    #[test]
    fn a_part_of_the_tree_with_one_app_and_one_access_is_one_route() {
        let routes = plan(&[
            e("orders", "GET", "/orders", Access::Authenticated),
            e("orders", "POST", "/orders", Access::Authenticated),
            e("orders", "GET", "/orders/{id}", Access::Authenticated),
            e("catalog", "GET", "/products", Access::Public),
            e("catalog", "GET", "/products/{sku}", Access::Public),
        ])
        .unwrap()
        .routes;
        let got: Vec<(&str, &str, &str)> = routes.iter().map(|r| (r.name.as_str(), r.path.as_str(), r.to.as_str())).collect();
        assert_eq!(got, [("orders", "/orders/**", "orders"), ("catalog-products", "/products/**", "catalog")]);
        assert!(routes[0].methods.is_empty());
        assert_eq!(routes[0].comment, "from orders: 3 endpoints under /orders, signed in");
    }

    #[test]
    fn mixed_access_splits_down_to_paths_and_methods() {
        let routes = plan(&[
            e("books", "GET", "/books", Access::Public),
            e("books", "POST", "/books", Access::Roles(vec!["LIBRARIAN".into()])),
            e("books", "GET", "/books/{id}", Access::Public),
            e("books", "PUT", "/books/{id}", Access::Roles(vec!["LIBRARIAN".into()])),
            e("books", "DELETE", "/books/{id}", Access::Roles(vec!["LIBRARIAN".into()])),
            e("books", "GET", "/books/{id}/reviews", Access::Public),
            e("books", "GET", "/books/{id}/reviews/{n}", Access::Public),
        ])
        .unwrap()
        .routes;
        let got: Vec<(String, String, String)> =
            routes.iter().map(|r| (r.name.clone(), r.path.clone(), r.methods.join(","))).collect();
        assert_eq!(
            got,
            [
                ("books-get".into(), "/books".into(), "GET".into()),
                ("books-post".into(), "/books".into(), "POST".into()),
                ("books-id-get".into(), "/books/{id}".into(), "GET".into()),
                ("books-id-delete-put".into(), "/books/{id}".into(), "DELETE,PUT".into()),
                ("books-id-reviews".into(), "/books/{id}/reviews/**".into(), "".into()),
            ]
        );
        assert_eq!(routes[1].access, Access::Roles(vec!["LIBRARIAN".into()]));
    }

    #[test]
    fn lists_read_as_sentences() {
        let names = |n: &[&str]| and_list(&n.iter().map(|s| s.to_string()).collect::<Vec<_>>());
        assert_eq!((names(&["a"]), names(&["a", "b"]), names(&["a", "b", "c"])), ("a".into(), "a and b".into(), "a, b and c".into()));
    }

    #[test]
    fn a_path_and_method_two_apps_have_is_left_out_and_said() {
        // As in a new workspace, where each app starts with GET /hello.
        let got = plan(&[
            e("orders", "GET", "/hello", Access::Public),
            e("catalog", "GET", "/hello", Access::Public),
            e("orders", "GET", "/orders", Access::Authenticated),
        ])
        .unwrap();
        assert_eq!(got.shared, ["GET /hello is in catalog and orders"]);
        assert_eq!(got.routes.iter().map(|r| r.path.as_str()).collect::<Vec<_>>(), ["/orders"]);
        // The same path with other methods is fine: each method goes to its app.
        let routes = plan(&[e("orders", "GET", "/status", Access::Public), e("billing", "POST", "/status", Access::Public)]).unwrap();
        assert_eq!(routes.routes.len(), 2);
        assert!(routes.shared.is_empty());
    }

    #[test]
    fn the_gateways_own_paths_are_left_out() {
        let metadata = json!({"routes": [
            {"method": "GET", "path": "/health", "access": {"public": true}},
            {"method": "GET", "path": "/_marlin/x", "access": {"public": true}},
            {"method": "get", "path": "/orders", "access": {"public": false}},
        ]});
        let found = endpoints("orders", &metadata);
        assert_eq!(found.len(), 1);
        assert_eq!(found[0].method, "GET");
    }

    const GATEWAY_YML: &str = "app:\n  name: edge\n\nmarlin:\n  # marlin:gateway:start\n  gateway:\n    # Each route: which requests it takes.\n    # routes:\n    #   orders:\n    max-body-size: 100MB\n  # marlin:gateway:end\n";

    #[test]
    fn routes_are_written_into_the_gateway_block_and_read_back_as_the_gateway_reads_them() {
        let routes = plan(&[
            e("orders", "GET", "/orders", Access::Authenticated),
            e("books", "POST", "/books", Access::Roles(vec!["LIBRARIAN".into()])),
            e("books", "GET", "/books", Access::Public),
        ])
        .unwrap()
        .routes;
        let (text, report) = merge(GATEWAY_YML, &routes);
        assert_eq!(report.added.len(), 3);
        assert!(text.contains("      # marlin:gateway-routes:start\n") || text.contains("    # marlin:gateway-routes:start\n"), "{text}");
        let flat = crate::yaml::flatten(&text);
        assert_eq!(flat.get("marlin.gateway.routes.orders.path").map(String::as_str), Some("/orders"));
        assert_eq!(flat.get("marlin.gateway.routes.orders.access").map(String::as_str), Some("authenticated"));
        assert_eq!(flat.get("marlin.gateway.max-body-size").map(String::as_str), Some("100MB"));
        let have = existing(&text);
        assert_eq!(have["books-post"].access, Some(Access::Roles(vec!["LIBRARIAN".into()])));
        assert_eq!(have["books-post"].methods, ["POST"]);
        // Removing the gateway takes its routes with it.
        let stripped = crate::capabilities::strip_markers(&text, "gateway");
        assert!(!stripped.contains("routes"), "{stripped}");
    }

    #[test]
    fn running_again_adds_whats_new_and_reports_what_you_changed_without_touching_it() {
        let first = plan(&[e("orders", "GET", "/orders", Access::Authenticated)]).unwrap().routes;
        let (text, _) = merge(GATEWAY_YML, &first);
        // You open the orders route to everyone.
        let edited = text.replace("        access: authenticated\n", "        access: public\n");
        assert_ne!(edited, text);
        let second = plan(&[
            e("orders", "GET", "/orders", Access::Authenticated),
            e("billing", "GET", "/invoices", Access::Roles(vec!["FINANCE".into()])),
        ])
        .unwrap()
        .routes;
        let (text, report) = merge(&edited, &second);
        assert_eq!(report.added.iter().map(|r| r.name.as_str()).collect::<Vec<_>>(), ["billing-invoices"]);
        assert_eq!(report.differ.len(), 1, "{:?}", report.differ);
        assert!(report.differ[0].starts_with("orders: "), "{:?}", report.differ);
        assert!(text.contains("        access: public\n"), "your edit stays");
        assert_eq!(text.matches("# marlin:gateway-routes:start").count(), 1, "one block\n{text}");
        // Nothing new: nothing changes.
        let (again, report) = merge(&text, &second);
        assert_eq!(again, text);
        assert!(report.added.is_empty());
        // An endpoint the app no longer has is reported, not removed.
        let third = plan(&[e("orders", "GET", "/orders", Access::Authenticated)]).unwrap().routes;
        let (kept, report) = merge(&text, &third);
        assert_eq!(kept, text);
        assert_eq!(report.gone, ["billing-invoices, from billing"]);
    }

    #[test]
    fn a_gateway_app_finds_the_workspace_around_it() {
        // The gateway has a marlin.yml of its own, so the workspace is the one above it.
        let root = std::env::temp_dir().join(format!("marlin-gateway-routes-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        for (dir, text) in [
            (root.clone(), "workspace: shop\nbase-package: com.acme\n"),
            (root.join("apps/edge"), "name: edge\nbase-package: com.acme.edge\n"),
            (root.join("apps/orders"), "name: orders\nbase-package: com.acme.orders\n"),
            (root.join("apps/admin-edge"), "name: admin-edge\nbase-package: com.acme.admin\n"),
        ] {
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(dir.join("marlin.yml"), text).unwrap();
        }
        let gateway_build = "dependencies {\n    implementation(\"dev.blackmarlin:marlin-gateway\") // marlin:gateway\n}\n";
        std::fs::write(root.join("apps/admin-edge/build.gradle.kts"), gateway_build).unwrap();
        let edge = Project::load(&root.join("apps/edge")).unwrap();
        assert!(check(&edge, "orders").is_ok());
        // Another gateway is left out of `all`, and can still be named.
        let all = chosen(&crate::workspace::containing(&edge.root).unwrap(), &edge.root, "edge", "all").unwrap();
        assert_eq!(all.iter().map(|m| m.service.as_str()).collect::<Vec<_>>(), ["orders"]);
        assert!(check(&edge, "admin-edge").is_ok());
        let wrong = check(&edge, "billing").err().expect("refused").to_string();
        assert!(wrong.contains("has no app billing. Its apps are admin-edge, orders"), "{wrong}");
        let itself = check(&edge, "edge").err().expect("refused").to_string();
        assert!(itself.contains("edge is the gateway itself"), "{itself}");
        let _ = std::fs::remove_dir_all(&root);
    }
}
