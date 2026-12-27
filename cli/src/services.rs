//! `marlin services [--graph]`: the Black Marlin projects in a folder, the port each runs on in
//! `marlin dev`, and the services each calls, read from `marlin.clients.<name>` (HTTP) and
//! `marlin.grpc.clients.<name>` (gRPC) in its config.
//! `marlin dev` in that folder runs them together (see `run::start_all`).

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use anyhow::{bail, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

/// A project of the folder, with what `marlin dev` needs to run it next to the others.
pub struct Member {
    pub project: Project,
    /// The name other services call it by: app.name, else the project's name.
    pub service: String,
    /// marlin.server.port in the dev profile, or Marlin's default port.
    pub port: u16,
    pub calls: Vec<Call>,
}

/// A client of a project and what it calls.
pub struct Call {
    pub client: String,
    pub target: Target,
    /// A `marlin.grpc.clients` client rather than an HTTP one.
    pub grpc: bool,
}

#[derive(Clone, PartialEq, Debug)]
pub enum Target {
    /// `service: <name>`, or a URL on this machine at another project's port.
    Service(String),
    /// A URL elsewhere, by host.
    External(String),
}

/// The folder that holds the projects: `start` itself when its subfolders are projects, else the
/// folder above the project `start` is in, when that holds others.
pub fn folder(start: &Path) -> Option<PathBuf> {
    let start = start.canonicalize().unwrap_or_else(|_| start.to_path_buf());
    if !start.join("marlin.yml").is_file() && !projects_in(&start).is_empty() {
        return Some(start);
    }
    let mut dir = Some(start.as_path());
    while let Some(d) = dir {
        if d.join("marlin.yml").is_file() {
            let parent = d.parent()?;
            return (projects_in(parent).len() > 1).then(|| parent.to_path_buf());
        }
        dir = d.parent();
    }
    None
}

/// The projects `marlin services` and `marlin topics` look at from `start`, and the folder they're
/// in: a workspace's apps when `start` is in a workspace, else the projects `folder` finds.
pub fn service_projects(start: &Path) -> Option<(PathBuf, Vec<PathBuf>)> {
    if let Some(root) = crate::workspace::containing(start) {
        let apps = crate::workspace::projects(&root, "apps");
        if !apps.is_empty() {
            return Some((root, apps));
        }
    }
    let dir = folder(start)?;
    let projects = projects_in(&dir);
    Some((dir, projects))
}

/// The subfolders of `dir` with a marlin.yml, by folder name.
pub fn projects_in(dir: &Path) -> Vec<PathBuf> {
    let Ok(entries) = std::fs::read_dir(dir) else { return Vec::new() };
    let mut found: Vec<PathBuf> =
        entries.flatten().map(|e| e.path()).filter(|p| p.is_dir() && p.join("marlin.yml").is_file()).collect();
    found.sort();
    found
}

/// The projects in `dir`, with their ports and calls.
pub fn members(dir: &Path) -> Result<Vec<Member>> {
    members_of(&projects_in(dir))
}

/// These projects, with their ports and calls: a workspace's apps, or the ones `--project` names.
pub fn members_of(roots: &[PathBuf]) -> Result<Vec<Member>> {
    let mut members = Vec::new();
    for root in roots {
        let project = Project::load(root)?;
        let values = crate::config_cmd::values(&project, "dev").unwrap_or_default();
        let service = values.get("app.name").filter(|s| !s.is_empty()).cloned().unwrap_or_else(|| project.name.clone());
        let port = values
            .get("marlin.server.port")
            .and_then(|p| p.parse::<u16>().ok())
            .filter(|p| *p != 0)
            .unwrap_or(crate::run::DEFAULT_PORT);
        members.push(Member { project, service, port, calls: Vec::new() });
    }
    let ports: BTreeMap<u16, String> = members.iter().map(|m| (m.port, m.service.clone())).collect();
    for member in &mut members {
        let values = crate::config_cmd::values(&member.project, "dev").unwrap_or_default();
        member.calls = calls(&values, &ports);
    }
    Ok(members)
}

/// The clients in a project's config and what each calls.
fn calls(values: &BTreeMap<String, String>, ports: &BTreeMap<u16, String>) -> Vec<Call> {
    // By client name, then gRPC after HTTP, so a client of each kind with one name shows both.
    let mut clients: BTreeMap<(String, bool), Target> = BTreeMap::new();
    for (key, value) in values {
        let (rest, grpc) = match (key.strip_prefix("marlin.clients."), key.strip_prefix("marlin.grpc.clients.")) {
            (Some(rest), _) => (rest, false),
            (_, Some(rest)) => (rest, true),
            _ => continue,
        };
        let Some((client, setting)) = rest.split_once('.') else { continue };
        let setting = setting.split('[').next().unwrap_or(setting);
        let value = value.trim();
        if value.is_empty() || clients.contains_key(&(client.to_string(), grpc)) {
            continue;
        }
        let target = match setting {
            "service" => Target::Service(value.to_string()),
            "url" | "urls" => {
                let first = value.trim_start_matches('[').split(',').next().unwrap_or("").trim().trim_matches('"');
                if first.is_empty() {
                    continue;
                }
                url_target(first, ports)
            }
            _ => continue,
        };
        clients.insert((client.to_string(), grpc), target);
    }
    clients.into_iter().map(|((client, grpc), target)| Call { client, target, grpc }).collect()
}

/// A URL on this machine at another project's port is that project; any other URL is its host.
fn url_target(url: &str, ports: &BTreeMap<u16, String>) -> Target {
    let after = url.split("://").nth(1).unwrap_or(url);
    let authority = after.split(['/', '?']).next().unwrap_or(after);
    let (host, port) = match authority.rsplit_once(':') {
        Some((h, p)) if p.chars().all(|c| c.is_ascii_digit()) => (h, p.parse::<u16>().ok()),
        _ => (authority, None),
    };
    if matches!(host, "localhost" | "127.0.0.1" | "[::1]") {
        if let Some(name) = port.and_then(|p| ports.get(&p)) {
            return Target::Service(name.clone());
        }
    }
    Target::External(authority.to_string())
}

pub fn run(start: &Path, graph: bool) -> Result<Output> {
    let Some((dir, projects)) = service_projects(start) else {
        bail!(
            "{} has no Black Marlin projects beside or below it. Run `marlin services` in the folder that holds \
             your services (each a folder with a marlin.yml), or in one of them.",
            start.display()
        );
    };
    let members = members_of(&projects)?;
    let names: Vec<&str> = members.iter().map(|m| m.service.as_str()).collect();
    let edges: Vec<(String, String, Target)> = members
        .iter()
        .flat_map(|m| m.calls.iter().map(move |c| (m.service.clone(), edge_label(c), c.target.clone())))
        .collect();

    let json_members: Vec<_> = members
        .iter()
        .map(|m| {
            json!({
                "service": m.service,
                "folder": m.project.root.file_name().map(|n| n.to_string_lossy().to_string()),
                "port": m.port,
                "calls": m.calls.iter().map(|c| match &c.target {
                    Target::Service(s) => json!({ "client": c.client, "grpc": c.grpc, "service": s, "here": names.contains(&s.as_str()) }),
                    Target::External(h) => json!({ "client": c.client, "grpc": c.grpc, "external": h }),
                }).collect::<Vec<_>>(),
            })
        })
        .collect();
    let data = json!({ "folder": dir.display().to_string(), "services": json_members, "mermaid": mermaid(&members, &edges) });

    if graph {
        return Ok(Output::new(data, mermaid(&members, &edges)));
    }
    let width = members.iter().map(|m| m.service.len()).max().unwrap_or(8);
    let folder_width = members
        .iter()
        .map(|m| m.project.root.file_name().map_or(0, |n| n.to_string_lossy().len() + 1))
        .max()
        .unwrap_or(8);
    let mut text = format!("{} in {}:\n\n", plural(members.len(), "service"), dir.display());
    for m in &members {
        let folder = m.project.root.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
        let calls: Vec<String> = m
            .calls
            .iter()
            .map(|c| {
                let call = match &c.target {
                    Target::Service(s) if names.contains(&s.as_str()) => same_or_client(s, &c.client),
                    Target::Service(s) => format!("{} (not in this folder)", same_or_client(s, &c.client)),
                    Target::External(h) => format!("{h} (client {})", c.client),
                };
                if c.grpc { format!("{call} over gRPC") } else { call }
            })
            .collect();
        let line = format!("  {:width$}  http://localhost:{:<5}  {:folder_width$}", m.service, m.port, format!("{folder}/"));
        if calls.is_empty() {
            text.push_str(line.trim_end());
        } else {
            text.push_str(&format!("{line}  calls {}", calls.join(", ")));
        }
        text.push('\n');
    }
    let mut ports: BTreeMap<u16, Vec<&str>> = BTreeMap::new();
    for m in &members {
        ports.entry(m.port).or_default().push(&m.service);
    }
    for (port, on) in ports.iter().filter(|(_, on)| on.len() > 1) {
        let names = match on.split_last() {
            Some((last, rest)) if rest.len() == 1 => format!("{} and {last} both", rest[0]),
            Some((last, rest)) => format!("{} and {last} all", rest.join(", ")),
            None => String::new(),
        };
        text.push_str(&format!("\n{names} listen on {port} in dev; `marlin dev` here gives each after the first a free port."));
    }
    text.push_str("\n\n`marlin dev` here runs them together, each finding the others by name. `marlin services --graph`\n\
                   prints the calls as a Mermaid diagram, and `marlin contract check` in a service checks its calls.");
    Ok(Output::new(data, text))
}

/// The client's name on a graph edge, marked when it's a gRPC client.
fn edge_label(call: &Call) -> String {
    if call.grpc { format!("{} gRPC", call.client) } else { call.client.clone() }
}

/// "payments", or "payments (client billing)" when the client has another name.
fn same_or_client(service: &str, client: &str) -> String {
    if service == client {
        service.to_string()
    } else {
        format!("{service} (client {client})")
    }
}

/// The calls between services as a Mermaid flowchart, for docs and pull requests.
pub fn mermaid(members: &[Member], edges: &[(String, String, Target)]) -> String {
    let mut out = String::from("flowchart LR\n");
    let id = |name: &str| name.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '_' }).collect::<String>();
    for m in members {
        out.push_str(&format!("  {}[\"{}\"]\n", id(&m.service), m.service));
    }
    for (from, client, target) in edges {
        let label = |to: &str| if to == client { String::new() } else { format!("|{client}|") };
        match target {
            Target::Service(to) => out.push_str(&format!("  {} -->{} {}\n", id(from), label(to), id(to))),
            Target::External(host) => {
                out.push_str(&format!("  {} -.->|{client}| ext_{}([\"{host}\"])\n", id(from), id(host)))
            }
        }
    }
    out.trim_end().to_string()
}

fn plural(n: usize, word: &str) -> String {
    format!("{n} {word}{}", if n == 1 { "" } else { "s" })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write(dir: &Path, name: &str, yml: &str) {
        let root = dir.join(name);
        std::fs::create_dir_all(root.join("src/main/resources")).unwrap();
        std::fs::write(root.join("marlin.yml"), format!("name: {name}\nbase-package: com.acme.{name}\n")).unwrap();
        std::fs::write(root.join("src/main/resources/application.yml"), yml).unwrap();
    }

    #[test]
    fn the_folder_lists_its_services_and_their_calls() {
        let dir = std::env::temp_dir().join(format!("marlin-services-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        write(&dir, "orders", "app:\n  name: orders\nmarlin:\n  server:\n    port: 8081\n  clients:\n    payments:\n      service: payments\n    billing:\n      url: http://localhost:8082\n    ledger:\n      url: https://ledger.example.com/api\n  grpc:\n    clients:\n      stock:\n        service: stock\n");
        write(&dir, "payments", "app:\n  name: payments\nmarlin:\n  server:\n    port: 8082\n");
        write(&dir, "stock", "app:\n  name: stock\n");

        assert_eq!(folder(&dir.join("orders/src")), Some(dir.canonicalize().unwrap()), "from inside a service");
        let members = members(&dir).unwrap();
        assert_eq!(members.iter().map(|m| (m.service.as_str(), m.port)).collect::<Vec<_>>(),
            vec![("orders", 8081), ("payments", 8082), ("stock", 6275)], "no port set: Marlin's default");
        let targets: Vec<_> = members[0].calls.iter().map(|c| (c.client.as_str(), c.target.clone())).collect();
        assert_eq!(targets, vec![
            ("billing", Target::Service("payments".into())),
            ("ledger", Target::External("ledger.example.com".into())),
            ("payments", Target::Service("payments".into())),
            ("stock", Target::Service("stock".into())),
        ]);
        assert!(members[0].calls.last().unwrap().grpc);

        let out = run(&dir, false).unwrap();
        assert!(out.text.contains("calls payments (client billing), ledger.example.com (client ledger), payments, stock over gRPC"), "{}", out.text);
        let graph = run(&dir, true).unwrap();
        assert!(graph.text.contains("  orders -->|billing| payments\n"), "{}", graph.text);
        assert!(graph.text.contains("  orders --> payments"), "{}", graph.text);
        assert!(graph.text.contains("  orders -->|stock gRPC| stock"), "{}", graph.text);
        assert!(graph.text.contains("  orders -.->|ledger| ext_ledger_example_com([\"ledger.example.com\"])"), "{}", graph.text);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn in_a_workspace_the_services_are_its_apps_not_the_folders_beside_it() {
        let dir = std::env::temp_dir().join(format!("marlin-services-ws-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        write(&dir, "notes", "app:\n  name: notes\n");
        let shop = dir.join("shop");
        std::fs::create_dir_all(&shop).unwrap();
        std::fs::write(shop.join("marlin.yml"), "workspace: shop\nbase-package: com.acme\n").unwrap();
        write(&shop.join("apps"), "catalog", "app:\n  name: catalog\nmarlin:\n  server:\n    port: 6275\n");
        write(&shop.join("apps"), "orders",
            "app:\n  name: orders\nmarlin:\n  server:\n    port: 6276\n  clients:\n    catalog:\n      service: catalog\n");
        std::fs::create_dir_all(shop.join("libs/events")).unwrap();
        std::fs::write(shop.join("libs/events/marlin.yml"), "name: events\nbase-package: com.acme.events\nkind: library\n").unwrap();

        for start in [shop.clone(), shop.join("apps/orders"), shop.join("libs/events")] {
            let (folder, projects) = service_projects(&start).unwrap();
            assert_eq!(folder, shop.canonicalize().unwrap(), "from {}", start.display());
            let names: Vec<_> = projects.iter().map(|p| p.file_name().unwrap().to_string_lossy().to_string()).collect();
            assert_eq!(names, vec!["catalog", "orders"], "the apps, without notes beside it or the library");
        }
        let out = run(&shop, false).unwrap();
        assert!(out.text.starts_with("2 services in "), "{}", out.text);
        assert!(out.text.contains("calls catalog") && !out.text.contains("notes"), "{}", out.text);
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
