//! `marlin routes`, `graph` and `explain`, read from the `marlin-metadata.json` the annotation
//! processor writes at compile time. Nothing has to be running. `marlin g test` (testgen.rs) reads
//! the same file: routes, `schemas`, `enums` and `services`. `marlin ts-client` (tsclient.rs) reads
//! routes, `schemas` (with each field's `checks`, its constraints as written), `enums`, `unions`
//! (each sealed interface with the records it permits) and `sockets` (each `@Socket` class with its
//! query values, the messages it takes and sends, and its presence statuses).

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

const CANDIDATES: [&str; 2] = [
    "build/classes/java/main/META-INF/marlin/marlin-metadata.json",
    "target/classes/META-INF/marlin/marlin-metadata.json",
];

fn find(root: &Path) -> Option<PathBuf> {
    CANDIDATES.iter().map(|c| root.join(c)).find(|p| p.is_file())
}

/// Marks the metadata as matching the sources after a successful build. Gradle skips compiling
/// when a saved file's contents didn't change, so the file keeps its old time and would look stale.
pub fn mark_built(project: &Project) {
    mark_built_in(&project.root);
}

fn mark_built_in(root: &Path) {
    if let Some(path) = find(root) {
        if let Ok(file) = std::fs::File::options().append(true).open(&path) {
            let _ = file.set_modified(SystemTime::now());
        }
    }
}

fn stale(metadata: &Path, sources: &Path) -> bool {
    let written = std::fs::metadata(metadata).and_then(|m| m.modified()).unwrap_or(SystemTime::UNIX_EPOCH);
    newest_java(sources) > written
}

pub fn load(project: &Project) -> Result<Metadata> {
    let path = find(&project.root);
    let Some(path) = path else {
        bail!("no marlin-metadata.json yet. Compile the app first: `marlin build` or `./gradlew classes`.");
    };
    let text = std::fs::read_to_string(&path).with_context(|| format!("cannot read {}", path.display()))?;
    let value: Value = serde_json::from_str(&text).context("marlin-metadata.json isn't valid JSON; rebuild the app")?;
    let value = with_libraries(value);
    let stale = stale(&path, &project.java_main());
    Ok(Metadata { value, path, stale })
}

/// The app's metadata with its libraries' merged in (ADR 0056): the processor embeds the metadata
/// of every library module the app imports under `libraries`, so routes, modules, config and
/// schemas from library jars are listed with the app's. The app's own entries win on a clash.
pub fn with_libraries(mut value: Value) -> Value {
    let Some(libraries) = value.get("libraries").and_then(Value::as_array).cloned() else { return value };
    for library in &libraries {
        for key in ["modules", "routes", "groups", "config", "clients", "events", "appEvents", "sockets"] {
            merge_list(&mut value, &[key], library.get(key));
        }
        for key in ["services", "clients"] {
            merge_list(&mut value, &["grpc", key], library.get("grpc").and_then(|g| g.get(key)));
        }
        for key in ["schemas", "enums", "unions", "services"] {
            if let (Some(theirs), Some(ours)) = (library.get(key).and_then(Value::as_object), value.get_mut(key).and_then(Value::as_object_mut)) {
                for (name, entry) in theirs {
                    ours.entry(name.clone()).or_insert_with(|| entry.clone());
                }
            }
        }
        for key in ["roles", "permissions"] {
            let Some(theirs) = library.pointer(&format!("/catalog/{key}")).and_then(Value::as_array).cloned() else { continue };
            let slot = &mut value["catalog"][key];
            if !slot.is_array() {
                *slot = Value::Array(Vec::new());
            }
            if let Some(ours) = slot.as_array_mut() {
                for name in theirs {
                    if !ours.contains(&name) {
                        ours.push(name);
                    }
                }
            }
        }
    }
    value
}

/// Appends the entries of `theirs` to the list at `path`, skipping ones already there.
fn merge_list(value: &mut Value, path: &[&str], theirs: Option<&Value>) {
    let Some(theirs) = theirs.and_then(Value::as_array) else { return };
    let mut slot = &mut *value;
    for key in path {
        if !slot[*key].is_object() && !slot[*key].is_array() {
            slot[*key] = if *key == path[path.len() - 1] { Value::Array(Vec::new()) } else { serde_json::json!({}) };
        }
        slot = &mut slot[*key];
    }
    if let Some(ours) = slot.as_array_mut() {
        for entry in theirs {
            if !ours.contains(entry) {
                ours.push(entry.clone());
            }
        }
    }
}

/// The metadata, compiling the app first when there's none or the sources are newer than it.
/// `what` and `command` finish the error when it doesn't compile: "nothing to {what}", "run {command} again".
pub fn compiled(project: &Project, what: &str, command: &str) -> Result<Value> {
    if let Ok(m) = load(project) {
        if !m.stale {
            return Ok(m.value);
        }
    }
    let out = crate::run::gradle_command(project)
        .args(["-q", "classes"])
        .output()
        .context("couldn't run Gradle. Is the gradlew script present and executable?")?;
    if !out.status.success() {
        bail!(
            "{} doesn't compile, so there's nothing to {what}:\n{}\nFix these, then run {command} again.",
            project.name,
            String::from_utf8_lossy(&out.stderr).trim()
        );
    }
    mark_built(project);
    Ok(load(project)?.value)
}

/// One key a `@Config` record reads, from the metadata's `config` list.
#[derive(Debug, Clone, PartialEq)]
pub struct ConfigKey {
    pub key: String,
    pub type_name: String,
    /// `value`, `list` or `map`.
    pub shape: String,
    pub default: Option<String>,
    pub required: bool,
    pub description: String,
    /// Held in `Live<T>`, so a reload changes it while the app runs.
    pub live: bool,
    /// Read as a `Secret`, so its value is never shown.
    pub secret: bool,
}

impl ConfigKey {
    /// Whether a key from the config files belongs to this one: the key, a list item, or a map entry.
    pub fn covers(&self, candidate: &str) -> bool {
        match self.shape.as_str() {
            "list" => {
                candidate == self.key
                    || candidate.strip_prefix(&self.key).is_some_and(|rest| {
                        rest.starts_with('[') && rest.ends_with(']') && rest[1..rest.len() - 1].chars().all(|c| c.is_ascii_digit())
                    })
            }
            "map" => candidate.starts_with(&format!("{}.", self.key)),
            _ => candidate == self.key,
        }
    }
}

/// A `@Config` record and its keys.
#[derive(Debug, Clone, PartialEq)]
pub struct ConfigRecord {
    pub record: String,
    pub prefix: String,
    /// The module whose `config` lists the record; `None` when any module can ask for it.
    pub module: Option<String>,
    pub keys: Vec<ConfigKey>,
}

impl ConfigRecord {
    pub fn simple_name(&self) -> &str {
        simple(&self.record)
    }

    /// Whether a config key falls under this record's prefix.
    pub fn owns(&self, key: &str) -> bool {
        key == self.prefix || key.starts_with(&format!("{}.", self.prefix))
    }
}

/// The `@Config` records in the metadata; empty for metadata written before typed config.
pub fn config_records(value: &Value) -> Vec<ConfigRecord> {
    let text = |v: &Value, k: &str| v[k].as_str().unwrap_or_default().to_string();
    value["config"]
        .as_array()
        .map(|records| {
            records
                .iter()
                .map(|r| ConfigRecord {
                    record: text(r, "record"),
                    prefix: text(r, "prefix"),
                    module: r["module"].as_str().map(str::to_string),
                    keys: r["keys"]
                        .as_array()
                        .map(|keys| {
                            keys.iter()
                                .map(|k| ConfigKey {
                                    key: text(k, "key"),
                                    type_name: text(k, "type"),
                                    shape: text(k, "shape"),
                                    default: k["default"].as_str().map(str::to_string),
                                    required: k["required"].as_bool().unwrap_or(false),
                                    description: text(k, "description"),
                                    live: k["live"].as_bool().unwrap_or(false),
                                    secret: k["secret"].as_bool().unwrap_or(false),
                                })
                                .collect()
                        })
                        .unwrap_or_default(),
                })
                .collect()
        })
        .unwrap_or_default()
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
pub(crate) fn global_prefix(project: &Project) -> String {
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

/// The fingerprint of what the TypeScript client is made from: the routes, records, enums and
/// unions. The app sends it in the `Marlin-Api` header. Missing in metadata from older processors.
pub fn fingerprint(value: &Value) -> Option<&str> {
    value["fingerprint"].as_str().filter(|f| !f.is_empty() && f.chars().all(|c| c.is_ascii_hexdigit()))
}

pub fn simple(name: &str) -> &str {
    name.rsplit('.').next().unwrap_or(name)
}

fn strings(v: &Value) -> Vec<String> {
    v.as_array().map(|a| a.iter().filter_map(|s| s.as_str().map(str::to_string)).collect()).unwrap_or_default()
}

/// A Kafka topic from `events` in the metadata (ADR 0036): its `@Event` type and the consumers.
#[derive(Debug, Clone, PartialEq)]
pub struct EventTopic {
    pub topic: String,
    /// The `@Event` record or sealed interface.
    pub event_type: String,
    /// The records on the topic: the type itself, or each record a sealed interface permits.
    pub records: Vec<String>,
    pub consumers: Vec<EventConsumer>,
}

/// A `@Consumer` method: `source` is `com.acme.Billing#on`; `group` is None for the app's group.
#[derive(Debug, Clone, PartialEq)]
pub struct EventConsumer {
    pub source: String,
    pub group: Option<String>,
    pub concurrency: u64,
    pub attempts: u64,
}

/// The `events` section; empty for apps without marlin-kafka or built before it existed.
pub fn events(value: &Value) -> Vec<EventTopic> {
    value["events"]
        .as_array()
        .map(|items| {
            items
                .iter()
                .map(|e| EventTopic {
                    topic: e["topic"].as_str().unwrap_or_default().to_string(),
                    event_type: e["type"].as_str().unwrap_or_default().to_string(),
                    records: strings(&e["records"]),
                    consumers: e["consumers"]
                        .as_array()
                        .map(|cs| {
                            cs.iter()
                                .map(|c| EventConsumer {
                                    source: c["source"].as_str().unwrap_or_default().to_string(),
                                    group: c["group"].as_str().map(str::to_string),
                                    concurrency: c["concurrency"].as_u64().unwrap_or(1),
                                    attempts: c["attempts"].as_u64().unwrap_or(3),
                                })
                                .collect()
                        })
                        .unwrap_or_default(),
                })
                .collect()
        })
        .unwrap_or_default()
}

/// The rpcs of the app's gRPC services (ADR 0037), shaped like routes: `method` is `GRPC`,
/// `path` the full method name (`shop.Greeter/SayHello`), plus `kind`, `request`, `response`,
/// `handler`, `access` and `service`. Empty for apps without marlin-grpc.
pub fn grpc_rpcs(value: &Value) -> Vec<Value> {
    let mut out = Vec::new();
    for service in value["grpc"]["services"].as_array().cloned().unwrap_or_default() {
        for rpc in service["rpcs"].as_array().cloned().unwrap_or_default() {
            out.push(json!({
                "method": "GRPC",
                "path": rpc["method"],
                "service": service["service"],
                "kind": rpc["kind"],
                "request": rpc["request"],
                "response": rpc["response"],
                "handler": rpc["handler"],
                "access": rpc["access"],
            }));
        }
    }
    out
}

/// The `@GrpcClient` providers in `module` (ADR 0037): `name`, `service` (the gRPC service the
/// stub calls, or null), `stub` and `provider` (`com.acme.ClientsModule#billing`).
pub fn grpc_clients(value: &Value, module: &str) -> Vec<Value> {
    value["grpc"]["clients"]
        .as_array()
        .cloned()
        .unwrap_or_default()
        .into_iter()
        .filter(|c| c["module"].as_str() == Some(module))
        .collect()
}

/// What an rpc reads and writes: `HelloRequest -> HelloReply`, with `stream` on a streaming side.
fn rpc_body(rpc: &Value) -> String {
    let kind = rpc["kind"].as_str().unwrap_or_default();
    let side = |key: &str, streams: bool| {
        let name = simple(rpc[key].as_str().unwrap_or_default()).to_string();
        if streams { format!("stream {name}") } else { name }
    };
    format!(
        "{} -> {}",
        side("request", matches!(kind, "CLIENT_STREAMING" | "BIDI_STREAMING")),
        side("response", matches!(kind, "SERVER_STREAMING" | "BIDI_STREAMING"))
    )
}

/// Columns padded to their widest cell, headers first.
fn table(headers: &[&str], rows: &[Vec<String>]) -> String {
    let widths: Vec<usize> =
        (0..headers.len()).map(|i| rows.iter().map(|r| r[i].len()).chain([headers[i].len()]).max().unwrap_or(0)).collect();
    let line = |cells: Vec<&str>| {
        let padded: Vec<String> = cells.iter().zip(&widths).map(|(c, w)| format!("{c:w$}")).collect();
        format!("{}\n", padded.join("  ").trim_end())
    };
    let mut text = line(headers.to_vec());
    for row in rows {
        text.push_str(&line(row.iter().map(String::as_str).collect()));
    }
    text
}

/// A `@Notification` record from `notifications` in the metadata (ADR 0101): its type, such as
/// `order.shipped`, and the record's class.
#[derive(Debug, Clone, PartialEq)]
pub struct NotificationType {
    pub notification_type: String,
    pub record: String,
}

/// The `notifications` section; empty for apps without marlin-notifications or built before it.
pub fn notification_types(value: &Value) -> Vec<NotificationType> {
    value["notifications"].as_array().into_iter().flatten().map(|n| NotificationType {
        notification_type: n["type"].as_str().unwrap_or_default().to_string(),
        record: n["record"].as_str().unwrap_or_default().to_string(),
    }).collect()
}

/// An `@OnEvent` method from `appEvents` in the metadata (ADR 0089): `source` is
/// `com.acme.Receipts#send`; `when` is `NOW` or `AFTER_COMMIT`.
#[derive(Debug, Clone, PartialEq)]
pub struct AppEventListener {
    pub event_type: String,
    pub source: String,
    pub when: String,
    pub is_async: bool,
    pub order: i64,
}

/// The `appEvents` section, one entry per listener; empty for apps without marlin-events or
/// built before it existed.
pub fn app_events(value: &Value) -> Vec<AppEventListener> {
    let mut out = Vec::new();
    for e in value["appEvents"].as_array().into_iter().flatten() {
        let event_type = e["type"].as_str().unwrap_or_default().to_string();
        for l in e["listeners"].as_array().into_iter().flatten() {
            out.push(AppEventListener {
                event_type: event_type.clone(),
                source: l["source"].as_str().unwrap_or_default().to_string(),
                when: l["when"].as_str().unwrap_or("NOW").to_string(),
                is_async: l["async"].as_bool().unwrap_or(false),
                order: l["order"].as_i64().unwrap_or(0),
            });
        }
    }
    // In the order AppEvents runs them for an event: lowest order first, then by name.
    out.sort_by(|a, b| (&a.event_type, a.order, simple(&a.source)).cmp(&(&b.event_type, b.order, simple(&b.source))));
    out
}

/// When a listener runs, as `after the commit, async`; empty for the default.
fn listener_timing(l: &AppEventListener) -> String {
    let mut parts = Vec::new();
    if l.when == "AFTER_COMMIT" {
        parts.push("after the commit".to_string());
    }
    if l.is_async {
        parts.push("async".to_string());
    }
    if l.order != 0 {
        parts.push(format!("order {}", l.order));
    }
    if parts.is_empty() { String::new() } else { format!(" ({})", parts.join(", ")) }
}

/// A consumer as `Billing.on`, with its group when it has its own.
fn consumer_label(c: &EventConsumer) -> String {
    let label = simple_handler(&c.source);
    match &c.group {
        Some(g) => format!("{label} (group {g})"),
        None => label,
    }
}

/// The `@Key` components of a topic's records, as `orderId`; "none" without one.
/// An `@Event` type in a workspace library. Apps publish it without declaring it, so their
/// metadata doesn't list it; `marlin topics` reads it from the library's sources.
#[derive(Debug, Clone, PartialEq)]
pub struct LibraryEvent {
    pub topic: String,
    pub event_type: String,
    pub key: Option<String>,
    /// The library's folder in the workspace, such as `libs/events`.
    pub library: String,
}

/// The `@Event` records and sealed interfaces in these libraries' `src/main/java`.
pub fn library_events(workspace: &Path, libraries: &[PathBuf]) -> Vec<LibraryEvent> {
    let mut out = Vec::new();
    for library in libraries {
        let label = library.strip_prefix(workspace).unwrap_or(library).display().to_string().replace('\\', "/");
        let mut stack = vec![library.join("src/main/java")];
        while let Some(dir) = stack.pop() {
            let Ok(entries) = std::fs::read_dir(&dir) else { continue };
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_dir() {
                    stack.push(path);
                    continue;
                }
                if path.extension().is_none_or(|e| e != "java") {
                    continue;
                }
                let Ok(source) = std::fs::read_to_string(&path) else { continue };
                let Some(topic) = event_topic(&source) else { continue };
                let stem = path.file_stem().unwrap_or_default().to_string_lossy().to_string();
                let package = source.lines().map(str::trim).find_map(|l| l.strip_prefix("package ")).map(|p| p.trim_end_matches(';').trim().to_string());
                let event_type = match package {
                    Some(package) => format!("{package}.{stem}"),
                    None => stem,
                };
                out.push(LibraryEvent { topic, event_type, key: event_key(&source), library: label.clone() });
            }
        }
    }
    out.sort_by(|a, b| (&a.topic, &a.event_type).cmp(&(&b.topic, &b.event_type)));
    out
}

/// The workspace libraries an app's build.gradle.kts depends on.
pub fn app_libraries(project: &Project) -> Vec<PathBuf> {
    let Some(workspace) = &project.workspace else { return Vec::new() };
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    let mut out: Vec<PathBuf> = Vec::new();
    for rest in build.split("project(\":libs:").skip(1) {
        let Some(name) = rest.split('"').next() else { continue };
        let dir = workspace.join("libs").join(name.replace(':', "/"));
        if dir.is_dir() && !out.contains(&dir) {
            out.push(dir);
        }
    }
    out
}

/// Java source lines outside comments.
fn code_lines(source: &str) -> impl Iterator<Item = &str> {
    source.lines().map(str::trim).filter(|l| !(l.starts_with("//") || l.starts_with("/*") || l.starts_with('*')))
}

/// The topic in `@Event("orders.placed")` or `@Event(value = "orders.placed")`.
fn event_topic(source: &str) -> Option<String> {
    let line = code_lines(source).find(|l| l.starts_with("@Event("))?;
    let rest = line["@Event(".len()..].trim_start();
    let rest = rest.strip_prefix("value").map(|r| r.trim_start().trim_start_matches('=').trim_start()).unwrap_or(rest);
    rest.strip_prefix('"')?.split('"').next().map(str::to_string)
}

/// The component marked `@Key`, if any.
fn event_key(source: &str) -> Option<String> {
    let code: Vec<&str> = code_lines(source).collect();
    let code = code.join(" ");
    let rest = code.split("@Key").nth(1)?;
    let component = rest.split([',', ')']).next()?;
    component.split_whitespace().last().map(str::to_string)
}

fn topic_keys(value: &Value, topic: &str) -> String {
    let keys: Vec<String> = value["events"]
        .as_array()
        .and_then(|events| events.iter().find(|e| e["topic"] == topic))
        .map(|e| strings(&e["keys"]).iter().map(|k| simple(k).to_string()).collect())
        .unwrap_or_default();
    let mut unique: Vec<String> = Vec::new();
    for k in keys {
        if !unique.contains(&k) {
            unique.push(k);
        }
    }
    if unique.is_empty() { "none".into() } else { unique.join(", ") }
}

/// `marlin topics`: the app's Kafka topics, their event types and keys, and its consumers.
pub fn topics(project: &Project) -> Result<Output> {
    let value = compiled(project, "list", "marlin topics")?;
    let events = events(&value);
    let workspace = project.workspace.clone().unwrap_or_default();
    // Library events the app's own metadata doesn't list: it can publish them, but declares none.
    let shared: Vec<LibraryEvent> = library_events(&workspace, &app_libraries(project))
        .into_iter()
        .filter(|l| !events.iter().any(|e| e.event_type == l.event_type))
        .collect();
    if events.is_empty() && shared.is_empty() {
        return Ok(Output::new(json!({ "topics": [] }),
            "No topics. Write an event with `marlin g event order-placed` (after `marlin add kafka`).\n"));
    }
    let mut rows: Vec<Vec<String>> = events
        .iter()
        .map(|e| {
            let records = if e.records.len() > 1 {
                format!("{} ({})", simple(&e.event_type), e.records.iter().map(|r| simple(r)).collect::<Vec<_>>().join(", "))
            } else {
                simple(&e.event_type).to_string()
            };
            let consumers = if e.consumers.is_empty() { "-".to_string() } else { e.consumers.iter().map(consumer_label).collect::<Vec<_>>().join(", ") };
            vec![e.topic.clone(), records, topic_keys(&value, &e.topic), consumers]
        })
        .collect();
    for l in &shared {
        rows.push(vec![
            l.topic.clone(),
            format!("{} ({})", simple(&l.event_type), l.library),
            l.key.clone().unwrap_or_else(|| "none".into()),
            "-".into(),
        ]);
    }
    let mut text = table(&["TOPIC", "EVENT", "KEY", "CONSUMERS"], &rows);
    if events.iter().any(|e| !e.consumers.is_empty()) {
        text.push_str("Consumers without a group of their own read in the app's group (marlin.kafka.group-id, else app.name).\n");
    }
    if !shared.is_empty() {
        let mut libraries: Vec<&str> = shared.iter().map(|l| l.library.as_str()).collect();
        libraries.dedup();
        text.push_str(&format!(
            "Events from {} can be published here. `marlin topics` at the workspace's root shows who consumes them.\n",
            libraries.join(", ")
        ));
    }
    let mut json = events
        .iter()
        .map(|e| json!({
            "topic": e.topic, "type": e.event_type, "records": e.records,
            "consumers": e.consumers.iter().map(|c| json!({ "source": c.source, "group": c.group, "concurrency": c.concurrency,
                "attempts": c.attempts })).collect::<Vec<_>>(),
        }))
        .collect::<Vec<_>>();
    for l in &shared {
        json.push(json!({ "topic": l.topic, "type": l.event_type, "records": [l.event_type], "consumers": [], "library": l.library }));
    }
    Ok(Output::new(json!({ "topics": json }), text))
}

/// `marlin topics` over these projects, such as a folder of services or a workspace's apps: each
/// topic with the services that declare it and those that consume it. An event declared in one of
/// the workspace's libraries is listed under the library, with or without consumers.
pub fn topics_of(projects: &[std::path::PathBuf], libraries: &[LibraryEvent]) -> Result<Output> {
    let mut by_topic: std::collections::BTreeMap<String, (Vec<String>, Vec<String>)> = std::collections::BTreeMap::new();
    let mut unbuilt = Vec::new();
    for dir in projects {
        let Ok(project) = Project::load(dir) else { continue };
        let Ok(m) = load(&project) else {
            unbuilt.push(project.name.clone());
            continue;
        };
        for e in events(&m.value) {
            let entry = by_topic.entry(e.topic.clone()).or_default();
            let owner = libraries.iter().find(|l| l.event_type == e.event_type).map_or(project.name.as_str(), |l| l.library.as_str());
            let declared = format!("{owner} ({})", simple(&e.event_type));
            if !entry.0.contains(&declared) {
                entry.0.push(declared);
            }
            for c in &e.consumers {
                entry.1.push(format!("{}: {}", project.name, consumer_label(c)));
            }
        }
    }
    for l in libraries {
        let entry = by_topic.entry(l.topic.clone()).or_default();
        let declared = format!("{} ({})", l.library, simple(&l.event_type));
        if !entry.0.contains(&declared) {
            entry.0.push(declared);
        }
    }
    for (declared, _) in by_topic.values_mut() {
        declared.sort();
    }
    let mut text = if by_topic.is_empty() {
        "No topics in these services.\n".to_string()
    } else {
        let rows: Vec<Vec<String>> = by_topic
            .iter()
            .map(|(t, (declared, consumed))| {
                vec![t.clone(), declared.join(", "), if consumed.is_empty() { "-".into() } else { consumed.join(", ") }]
            })
            .collect();
        table(&["TOPIC", "DECLARED IN", "CONSUMED BY"], &rows)
    };
    if !unbuilt.is_empty() {
        text.push_str(&format!("Not built yet, so not listed: {}. Run `marlin build` in each.\n", unbuilt.join(", ")));
    }
    let json = by_topic
        .iter()
        .map(|(t, (declared, consumed))| json!({ "topic": t, "declaredIn": declared, "consumedBy": consumed }))
        .collect::<Vec<_>>();
    Ok(Output::new(json!({ "topics": json, "unbuilt": unbuilt }), text))
}

pub fn routes(project: &Project) -> Result<Output> {
    let m = load(project)?;
    let prefix = global_prefix(project);
    let mut rows: Vec<Vec<String>> = Vec::new();
    let mut out = Vec::new();
    for r in m.value["routes"].as_array().cloned().unwrap_or_default() {
        let path = format!("{prefix}{}", r["path"].as_str().unwrap_or_default());
        let guards: Vec<String> = strings(&r["guards"]).iter().map(|g| simple(g).to_string()).collect();
        rows.push(vec![
            r["method"].as_str().unwrap_or_default().to_string(),
            path.clone(),
            access_summary(&r),
            simple_handler(r["handler"].as_str().unwrap_or_default()),
            guards.join(", "),
            route_interceptors(&r).join(", "),
            route_body(&r),
            route_errors(&r).join(", "),
            route_statuses(&r),
        ]);
        let mut entry = r.clone();
        entry["path"] = json!(path);
        out.push(entry);
    }
    // gRPC rpcs aren't under the HTTP prefix: clients call them by their full method name.
    let rpcs = grpc_rpcs(&m.value);
    for r in &rpcs {
        rows.push(vec![
            "GRPC".to_string(),
            r["path"].as_str().unwrap_or_default().to_string(),
            access_summary(r),
            simple_handler(r["handler"].as_str().unwrap_or_default()),
            String::new(),
            String::new(),
            rpc_body(r),
            String::new(),
            String::new(),
        ]);
    }
    // WebSockets (ADR 0069) are under the prefix, like routes.
    let mut sockets = Vec::new();
    for s in m.value["sockets"].as_array().cloned().unwrap_or_default() {
        let path = format!("{prefix}{}", s["path"].as_str().unwrap_or_default());
        rows.push(vec![
            "WS".to_string(),
            path.clone(),
            access_summary(&s),
            simple(s["class"].as_str().unwrap_or_default()).to_string(),
            String::new(),
            String::new(),
            socket_body(&s),
            String::new(),
            String::new(),
        ]);
        let mut entry = s.clone();
        entry["path"] = json!(path);
        sockets.push(entry);
    }
    if rows.is_empty() {
        let mut text = "No routes. Add a @Controller to a module's controllers.\n".to_string();
        text.push_str(stale_note(&m));
        return Ok(Output::new(
            json!({ "routes": out, "rpcs": rpcs, "sockets": sockets, "globalPrefix": prefix, "stale": m.stale }),
            text,
        ));
    }
    // The interceptors and body columns only appear when some route has them.
    let mut columns: Vec<(usize, &str)> = vec![(0, "METHOD"), (1, "PATH"), (2, "ACCESS"), (3, "HANDLER"), (4, "GUARDS")];
    if rows.iter().any(|r| !r[5].is_empty()) {
        columns.push((5, "INTERCEPTORS"));
    }
    if rows.iter().any(|r| !r[6].is_empty()) {
        columns.push((6, "BODY"));
    }
    if rows.iter().any(|r| !r[7].is_empty()) {
        columns.push((7, "ERRORS"));
    }
    if rows.iter().any(|r| !r[8].is_empty()) {
        columns.push((8, "STATUSES"));
    }
    let widths: Vec<usize> = columns
        .iter()
        .map(|(i, h)| rows.iter().map(|r| r[*i].len()).chain([h.len()]).max().unwrap_or(0))
        .collect();
    let line = |cells: Vec<&str>| {
        let padded: Vec<String> = cells.iter().zip(&widths).map(|(c, w)| format!("{c:w$}")).collect();
        format!("{}\n", padded.join("  ").trim_end())
    };
    let mut text = line(columns.iter().map(|(_, h)| *h).collect());
    for row in &rows {
        text.push_str(&line(columns.iter().map(|(i, _)| row[*i].as_str()).collect()));
    }
    text.push_str(stale_note(&m));
    Ok(Output::new(json!({ "routes": out, "rpcs": rpcs, "sockets": sockets, "globalPrefix": prefix, "stale": m.stale }), text))
}

/// What a socket takes and sends, for the BODY column: `say, kick -> said`, with `presence`
/// when it tracks who's in its rooms (ADR 0096), or `text` and `binary` for raw frames.
fn socket_body(socket: &Value) -> String {
    let types = |key: &str| -> Vec<String> {
        socket[key].as_array().into_iter().flatten().filter_map(|m| m["type"].as_str().map(str::to_string)).collect()
    };
    let mut taken = types("messages");
    for raw in ["text", "binary"] {
        if socket[raw] == true {
            taken.push(raw.to_string());
        }
    }
    let sent = types("sends");
    let mut body = if taken.is_empty() { "-".to_string() } else { taken.join(", ") };
    if !sent.is_empty() {
        body = format!("{body} -> {}", sent.join(", "));
    }
    if socket["presence"].is_object() {
        body.push_str(" (presence)");
    }
    body
}

/// The statuses a `Response<T>` route lists on `@Status` when it can answer more than one
/// (ADR 0075), such as `200, 202`. Empty for other routes.
fn route_statuses(route: &Value) -> String {
    let listed: Vec<String> = route["statuses"].as_array().into_iter().flatten().filter_map(Value::as_u64)
        .map(|s| s.to_string()).collect();
    if route["response"] == true && listed.len() > 1 { listed.join(", ") } else { String::new() }
}

/// What a route reads from the request body: `JSON CreateOrder`, `form SignIn` or
/// `multipart NewPost`. Empty for routes without a body.
fn route_body(route: &Value) -> String {
    // A server-sent events route (ADR 0064) reads no body; it answers with a stream.
    if route["events"] == true {
        return "-> event stream".to_string();
    }
    let Some(body) = route["body"].as_str() else { return String::new() };
    let kind = match route["bodyMedia"].as_str() {
        Some("multipart/form-data") => "multipart",
        Some("application/x-www-form-urlencoded") => "form",
        _ => "JSON",
    };
    format!("{kind} {}", simple_type(body))
}

/// A Java type without its packages, generics included: `java.util.List<shop.Line>` is `List<Line>`.
pub fn simple_type(name: &str) -> String {
    let mut out = String::new();
    let mut word = String::new();
    for c in name.chars().chain(std::iter::once('\0')) {
        if c.is_alphanumeric() || c == '_' || c == '$' || c == '.' {
            word.push(c);
            continue;
        }
        out.push_str(simple(&word));
        word.clear();
        if c != '\0' {
            out.push(c);
        }
    }
    out
}

/// Who may call a route, as the processor summarised it: PUBLIC, "signed in", "roles ADMIN or SUPPORT",
/// or "signed in (app default)" when the route relies on the root module's `@Authenticated` (ADR 0034).
fn access_summary(route: &Value) -> String {
    let summary = match route["access"]["summary"].as_str() {
        Some("public") => "PUBLIC".to_string(),
        Some(summary) => summary.to_string(),
        // Metadata from before deny by default.
        None => "-".to_string(),
    };
    if route["access"]["from"] == "app default" { format!("{summary} (app default)") } else { summary }
}

/// What wraps a route's handler, outermost first: the rate limit, `Idempotent`, then the
/// interceptors.
/// What the exceptions a route declares in `throws` answer (ADR 0051): `404 OrderNotFound`, or
/// `PaymentDeclined (PaymentErrors)` when a mapper shapes the answer. Empty in older metadata.
fn route_errors(route: &Value) -> Vec<String> {
    route["errors"]
        .as_array()
        .into_iter()
        .flatten()
        .map(|e| {
            let exception = simple(e["exception"].as_str().unwrap_or_default());
            match e["status"].as_i64() {
                Some(status) => format!("{status} {exception}"),
                None => format!("{exception} ({})", simple(e["mapper"].as_str().unwrap_or("a mapper"))),
            }
        })
        .collect()
}

fn route_interceptors(route: &Value) -> Vec<String> {
    let mut out = Vec::new();
    if let Some(budget) = route["queryBudget"].as_i64() {
        out.push(format!("QueryBudget({budget})"));
    }
    let limit = &route["rateLimit"];
    if limit.is_object() {
        let requests = limit["requests"].as_i64().unwrap_or(0);
        let per = limit["per"].as_str().unwrap_or("?");
        out.push(match limit["by"].as_str() {
            Some("IP") => format!("RateLimit({requests}/{per} per IP)"),
            Some("ROUTE") => format!("RateLimit({requests}/{per} shared)"),
            _ => format!("RateLimit({requests}/{per})"),
        });
    }
    if route["idempotent"].is_object() {
        out.push("Idempotent".to_string());
    }
    out.extend(strings(&route["interceptors"]).iter().map(|i| simple(i).to_string()));
    out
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
                // @Global modules (ADR 0057) are labelled, since nothing but the root imports them.
                if module["global"].as_bool() == Some(true) {
                    s.push_str(&format!("  {name}[\"{name} (global)\"]\n"));
                } else if imports.is_empty() {
                    s.push_str(&format!("  {name}\n"));
                }
                for import in imports {
                    s.push_str(&format!("  {name} --> {}\n", simple(&import)));
                }
            }
            s
        }
        "text" | "json" => {
            let mut s = module_tree(&format!("{}/", project.name), &modules);
            s.push_str(stale_note(&m));
            s
        }
        other => bail!("unknown format '{other}'. Use text, mermaid or json."),
    };
    Ok(Output::new(json!({ "modules": modules, "stale": m.stale }), text))
}

/// `marlin graph` over several projects, such as a workspace's apps: one tree with the workspace
/// at its root, each folder of apps (`apps/`) under it and each app's modules under the app; in
/// Mermaid one subgraph per app. An app that hasn't been built yet says so.
pub fn graph_of(root: &Path, projects: &[PathBuf], format: &str) -> Result<Output> {
    if !matches!(format, "text" | "json" | "mermaid") {
        bail!("unknown format '{format}'. Use text, mermaid or json.");
    }
    let mut mermaid = String::from("graph LR\n");
    let mut apps = Vec::new();
    // Each app as (its folder's parent, like "apps", its folder's name, its tree's lines).
    let mut trees: Vec<(String, String, Option<Vec<Value>>, String)> = Vec::new();
    let mut stale = false;
    for dir in projects {
        let Ok(project) = Project::load(dir) else { continue };
        let relative = dir.strip_prefix(root).unwrap_or(dir);
        let folder = relative.display().to_string();
        let parent = relative.parent().map(|p| p.display().to_string()).unwrap_or_default();
        let name = relative.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_else(|| folder.clone());
        match load(&project) {
            Ok(m) => {
                let modules = m.value["modules"].as_array().cloned().unwrap_or_default();
                stale |= m.stale;
                mermaid.push_str(&mermaid_subgraph(&project.name, &modules));
                apps.push(json!({ "name": project.name, "path": folder, "modules": modules, "stale": m.stale }));
                trees.push((parent, name, Some(modules), folder));
            }
            Err(_) => {
                apps.push(json!({ "name": project.name, "path": folder, "built": false }));
                trees.push((parent, name, None, folder));
            }
        }
    }
    if format == "mermaid" {
        return Ok(Output::new(json!({ "apps": apps }), mermaid));
    }
    let top = root.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_else(|| root.display().to_string());
    let mut text = format!("{top}/\n");
    let mut parents: Vec<&str> = Vec::new();
    for (parent, ..) in &trees {
        if !parents.contains(&parent.as_str()) {
            parents.push(parent);
        }
    }
    for (p, parent) in parents.iter().enumerate() {
        let last_parent = p + 1 == parents.len();
        // Apps straight under the root hang from it; the others from their folder, such as apps/.
        let prefix = if parent.is_empty() {
            String::new()
        } else {
            text.push_str(&format!("{}{parent}/\n", if last_parent { "└─ " } else { "├─ " }));
            (if last_parent { "   " } else { "│  " }).to_string()
        };
        let mine: Vec<_> = trees.iter().filter(|(p, ..)| p == parent).collect();
        for (i, (_, name, modules, folder)) in mine.iter().enumerate() {
            let last = i + 1 == mine.len() && (!parent.is_empty() || last_parent);
            text.push_str(&format!("{prefix}{}{name}/\n", if last { "└─ " } else { "├─ " }));
            let inner = format!("{prefix}{}", if last { "   " } else { "│  " });
            match modules {
                Some(modules) => tree_body(&mut text, modules, &inner),
                None => text.push_str(&format!("{inner}└─ not built yet: run `marlin build --project {folder}`\n")),
            }
        }
    }
    if stale {
        text.push_str("Note: sources changed since the last build of some apps; rebuild them for current results.\n");
    }
    Ok(Output::new(json!({ "apps": apps }), text))
}

/// One app's modules for Mermaid, inside a subgraph named after the app, with ids that keep two
/// apps' modules of the same name apart.
fn mermaid_subgraph(app: &str, modules: &[Value]) -> String {
    let id = |name: &str| format!("{}_{name}", app.chars().map(|c| if c.is_ascii_alphanumeric() { c } else { '_' }).collect::<String>());
    let mut s = format!("  subgraph {}[\"{app}\"]\n", id("app"));
    for module in modules {
        let name = module["name"].as_str().unwrap_or_default();
        let label = if module["global"].as_bool() == Some(true) { format!("{name} (global)") } else { name.to_string() };
        s.push_str(&format!("    {}[\"{label}\"]\n", id(name)));
        for import in strings(&module["imports"]) {
            s.push_str(&format!("    {} --> {}\n", id(name), id(simple(&import))));
        }
    }
    s.push_str("  end\n");
    s
}

/// The modules as a tree under `header`: each root module (one nothing imports), what it
/// provides, serves, exports and reads from config, then the modules it imports, each the same
/// way. A module met again is named with "(see above)" rather than drawn twice.
fn module_tree(header: &str, modules: &[Value]) -> String {
    let name_of = |m: &Value| m["name"].as_str().unwrap_or_default().to_string();
    let by_name: std::collections::HashMap<String, &Value> = modules.iter().map(|m| (name_of(m), m)).collect();
    let imported: std::collections::HashSet<String> =
        modules.iter().flat_map(|m| strings(&m["imports"])).map(|i| simple(&i).to_string()).collect();
    let mut roots: Vec<&Value> = modules.iter().filter(|m| !imported.contains(&name_of(m))).collect();
    if roots.is_empty() {
        roots.extend(modules.first());
    }
    let mut out = format!("{header}\n");
    tree_body_from(&mut out, modules, roots, "", &by_name);
    out
}

/// The modules' tree without a header, each line starting with `prefix`.
fn tree_body(out: &mut String, modules: &[Value], prefix: &str) {
    let name_of = |m: &Value| m["name"].as_str().unwrap_or_default().to_string();
    let by_name: std::collections::HashMap<String, &Value> = modules.iter().map(|m| (name_of(m), m)).collect();
    let imported: std::collections::HashSet<String> =
        modules.iter().flat_map(|m| strings(&m["imports"])).map(|i| simple(&i).to_string()).collect();
    let mut roots: Vec<&Value> = modules.iter().filter(|m| !imported.contains(&name_of(m))).collect();
    if roots.is_empty() {
        roots.extend(modules.first());
    }
    tree_body_from(out, modules, roots, prefix, &by_name);
}

fn tree_body_from(
    out: &mut String,
    modules: &[Value],
    roots: Vec<&Value>,
    prefix: &str,
    by_name: &std::collections::HashMap<String, &Value>,
) {
    if modules.is_empty() {
        out.push_str(&format!("{prefix}└─ no modules yet\n"));
        return;
    }
    let mut seen = std::collections::HashSet::new();
    // Modules only a cycle reaches have no root above them, so they're drawn after the roots.
    let mut reach = std::collections::HashSet::new();
    roots.iter().for_each(|r| reachable(r, by_name, &mut reach));
    let rest: Vec<&Value> = modules.iter().filter(|m| !reach.contains(m["name"].as_str().unwrap_or_default())).collect();
    let all: Vec<&Value> = roots.into_iter().chain(rest).collect();
    let count = all.len();
    for (i, module) in all.into_iter().enumerate() {
        tree_node(out, module, prefix, i + 1 == count, by_name, &mut seen);
    }
}

/// The names of `module` and every module it imports, directly or not.
fn reachable(module: &Value, by_name: &std::collections::HashMap<String, &Value>, into: &mut std::collections::HashSet<String>) {
    let name = module["name"].as_str().unwrap_or_default().to_string();
    if !into.insert(name) {
        return;
    }
    for import in strings(&module["imports"]) {
        if let Some(child) = by_name.get(simple(&import)) {
            reachable(child, by_name, into);
        }
    }
}

fn tree_node(
    out: &mut String,
    module: &Value,
    prefix: &str,
    last: bool,
    by_name: &std::collections::HashMap<String, &Value>,
    seen: &mut std::collections::HashSet<String>,
) {
    let name = module["name"].as_str().unwrap_or_default();
    let branch = if last { "└─ " } else { "├─ " };
    if !seen.insert(name.to_string()) {
        out.push_str(&format!("{prefix}{branch}{name} (see above)\n"));
        return;
    }
    let global = if module["global"].as_bool() == Some(true) { " (global)" } else { "" };
    out.push_str(&format!("{prefix}{branch}{name}{global}\n"));
    let inner = format!("{prefix}{}", if last { "   " } else { "│  " });
    let rows: Vec<(&str, String)> = ["providers", "controllers", "exports", "config"]
        .into_iter()
        .filter_map(|key| {
            let items: Vec<String> = strings(&module[key]).iter().map(|i| simple(i).to_string()).collect();
            (!items.is_empty()).then(|| (key, items.join(", ")))
        })
        .collect();
    let imports = strings(&module["imports"]);
    let total = rows.len() + imports.len();
    for (i, (label, items)) in rows.iter().enumerate() {
        let branch = if i + 1 == total { "└─ " } else { "├─ " };
        out.push_str(&format!("{inner}{branch}{label:<11}  {items}\n"));
    }
    for (i, import) in imports.iter().enumerate() {
        let last = rows.len() + i + 1 == total;
        match by_name.get(simple(import)) {
            Some(child) => tree_node(out, child, &inner, last, by_name, seen),
            None => out.push_str(&format!("{inner}{}{}\n", if last { "└─ " } else { "├─ " }, simple(import))),
        }
    }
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
    if module["global"].as_bool() == Some(true) {
        text.push_str("  Global:           its exports can be injected in every module; only the root imports it\n");
    }
    text.push_str(&format!("  Owns providers:   {}\n", list("providers")));
    text.push_str(&format!("  Controllers:      {}\n", list("controllers")));
    text.push_str(&format!("  Exports:          {}\n", list("exports")));
    if !strings(&module["config"]).is_empty() {
        text.push_str(&format!("  Config:           {}\n", list("config")));
    }
    text.push_str(&format!("  Imports:          {}\n", list("imports")));
    text.push_str(&format!(
        "  Imported by:      {}\n",
        if imported_by.is_empty() { "none".to_string() } else { imported_by.join(", ") }
    ));
    let rpcs: Vec<Value> = m.value["grpc"]["services"]
        .as_array()
        .cloned()
        .unwrap_or_default()
        .into_iter()
        .filter(|s| s["module"].as_str() == Some(type_name.as_str()))
        .flat_map(|s| s["rpcs"].as_array().cloned().unwrap_or_default())
        .collect();
    if routes.is_empty() && rpcs.is_empty() {
        text.push_str("  Serves:           no routes\n");
    } else {
        text.push_str("  Serves:\n");
        for r in &routes {
            let wrapped = route_interceptors(r);
            text.push_str(&format!(
                "    {} {} -> {}{}\n",
                r["method"].as_str().unwrap_or_default(),
                r["path"].as_str().unwrap_or_default(),
                simple_handler(r["handler"].as_str().unwrap_or_default()),
                if wrapped.is_empty() { String::new() } else { format!("  [{}]", wrapped.join(", ")) }
            ));
        }
        for r in &rpcs {
            text.push_str(&format!(
                "    GRPC {} -> {}\n",
                r["method"].as_str().unwrap_or_default(),
                simple_handler(r["handler"].as_str().unwrap_or_default())
            ));
        }
    }
    // gRPC services this module's @GrpcClient providers call (marlin-grpc).
    let grpc_clients = grpc_clients(&m.value, &type_name);
    if !grpc_clients.is_empty() {
        text.push_str("  Calls over gRPC:\n");
        for c in &grpc_clients {
            text.push_str(&format!(
                "    {} (client {}) -> {}\n",
                c["service"].as_str().unwrap_or("a service"),
                c["name"].as_str().unwrap_or_default(),
                simple_handler(c["provider"].as_str().unwrap_or_default())
            ));
        }
    }
    // Topics this module's providers consume (marlin-kafka).
    let providers = strings(&module["providers"]);
    let mut consumes: Vec<Value> = Vec::new();
    for topic in events(&m.value) {
        for c in &topic.consumers {
            let owner = c.source.split('#').next().unwrap_or_default();
            if providers.iter().any(|p| p == owner) {
                let group = c.group.clone().unwrap_or_else(|| "the app's group".into());
                if consumes.is_empty() {
                    text.push_str("  Consumes:\n");
                }
                text.push_str(&format!(
                    "    {} ({}) -> {}, {group}\n",
                    topic.topic,
                    simple(&topic.event_type),
                    simple_handler(&c.source)
                ));
                consumes.push(json!({ "topic": topic.topic, "event": topic.event_type, "consumer": c.source, "group": c.group }));
            }
        }
    }
    // Events this module's providers listen to inside the app (marlin-events).
    let mut listens: Vec<Value> = Vec::new();
    for l in app_events(&m.value) {
        let owner = l.source.split('#').next().unwrap_or_default();
        if providers.iter().any(|p| p == owner) {
            if listens.is_empty() {
                text.push_str("  Listens to:\n");
            }
            text.push_str(&format!("    {} -> {}{}\n", simple(&l.event_type), simple_handler(&l.source), listener_timing(&l)));
            listens.push(json!({ "event": l.event_type, "listener": l.source, "when": l.when, "async": l.is_async, "order": l.order }));
        }
    }
    text.push_str(stale_note(&m));
    Ok(Output::new(
        json!({ "module": module, "importedBy": imported_by, "routes": routes, "rpcs": rpcs, "grpcClients": grpc_clients,
                "consumes": consumes, "listens": listens, "stale": m.stale }),
        text,
    ))
}

#[allow(dead_code)]
pub fn metadata_path(project: &Project) -> Option<PathBuf> {
    load(project).ok().map(|m| m.path)
}

#[cfg(test)]
mod tests {

    #[test]
    fn global_modules_are_marked_in_explain_and_graph() {
        let root = std::env::temp_dir().join(format!("marlin-global-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let meta = root.join(super::CANDIDATES[0]);
        std::fs::create_dir_all(meta.parent().unwrap()).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: shop\n").unwrap();
        std::fs::write(&meta, serde_json::json!({ "modules": [
            { "name": "AppModule", "type": "shop.AppModule", "imports": ["shop.CommonModule"] },
            { "name": "CommonModule", "type": "shop.CommonModule", "exports": ["shop.Stamp"], "global": true },
        ], "routes": [] }).to_string()).unwrap();
        let project = crate::project::Project::load(&root).unwrap();
        let explained = super::explain(&project, "common").unwrap().text;
        assert!(explained.contains("Global:           its exports can be injected in every module"), "{explained}");
        assert!(!super::explain(&project, "app").unwrap().text.contains("Global:"));
        let text = super::graph(&project, "text").unwrap().text;
        assert_eq!(text, "shop/\n└─ AppModule\n   └─ CommonModule (global)\n      └─ exports      Stamp\n");
        let mermaid = super::graph(&project, "mermaid").unwrap().text;
        assert!(mermaid.contains("  CommonModule[\"CommonModule (global)\"]\n") && mermaid.contains("AppModule --> CommonModule"), "{mermaid}");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn the_graph_is_a_tree_from_the_root_module() {
        let modules = serde_json::json!([
            { "name": "DatabaseModule", "providers": ["shop.Db"], "exports": ["shop.Db"] },
            { "name": "AppModule", "imports": ["shop.RedisModule", "shop.ProductsModule"] },
            { "name": "RedisModule", "providers": ["shop.Redis"] },
            { "name": "ProductsModule", "imports": ["shop.DatabaseModule"], "providers": ["shop.ProductsService"],
              "controllers": ["shop.ProductsController"] },
            { "name": "KafkaModule", "imports": ["shop.DatabaseModule"], "providers": ["shop.Events"] },
        ]);
        let tree = super::module_tree("inventory/", modules.as_array().unwrap());
        assert_eq!(tree, [
            "inventory/",
            "├─ AppModule",
            "│  ├─ RedisModule",
            "│  │  └─ providers    Redis",
            "│  └─ ProductsModule",
            "│     ├─ providers    ProductsService",
            "│     ├─ controllers  ProductsController",
            "│     └─ DatabaseModule",
            "│        ├─ providers    Db",
            "│        └─ exports      Db",
            "└─ KafkaModule",
            "   ├─ providers    Events",
            "   └─ DatabaseModule (see above)",
            "",
        ].join("\n"));
        assert_eq!(super::module_tree("empty/", &[]), "empty/\n└─ no modules yet\n");
    }

    #[test]
    fn a_workspace_graph_has_each_app_and_says_which_arent_built() {
        let root = std::env::temp_dir().join(format!("marlin-graph-ws-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        for (app, built) in [("inventory", true), ("orders", false)] {
            let dir = root.join("apps").join(app);
            std::fs::create_dir_all(&dir).unwrap();
            std::fs::write(dir.join("marlin.yml"), format!("name: {app}\nbase-package: shop.{app}\n")).unwrap();
            if built {
                let meta = dir.join(super::CANDIDATES[0]);
                std::fs::create_dir_all(meta.parent().unwrap()).unwrap();
                std::fs::write(&meta, serde_json::json!({ "modules": [{ "name": "AppModule", "providers": ["shop.Stock"] }] })
                    .to_string()).unwrap();
            }
        }
        let projects = vec![root.join("apps/inventory"), root.join("apps/orders")];
        let text = super::graph_of(&root, &projects, "text").unwrap().text;
        let top = root.file_name().unwrap().to_string_lossy();
        assert_eq!(text, format!("{top}/\n└─ apps/\n   ├─ inventory/\n   │  └─ AppModule\n   │     └─ providers    Stock\n   \
            └─ orders/\n      └─ not built yet: run `marlin build --project apps/orders`\n"), "one trunk:\n{text}");
        let mermaid = super::graph_of(&root, &projects, "mermaid").unwrap().text;
        assert!(mermaid.contains("  subgraph inventory_app[\"inventory\"]\n    inventory_AppModule[\"AppModule\"]\n  end\n"), "{mermaid}");
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn a_librarys_routes_modules_and_config_are_listed_with_the_apps() {
        let app = serde_json::json!({
            "modules": [{ "type": "shop.AppModule" }],
            "routes": [{ "method": "GET", "path": "/greetings" }],
            "config": [],
            "schemas": { "shop.Greeting": { "own": true } },
            "catalog": { "roles": null, "permissions": null },
            "grpc": { "services": [], "clients": [] },
            "libraries": [{
                "modules": [{ "type": "lib.auth.AuthModule" }],
                "routes": [{ "method": "GET", "path": "/auth/tokens/{who}" }],
                "config": [{ "prefix": "auth" }],
                "schemas": { "shop.Greeting": { "own": false }, "lib.auth.Token": {} },
                "catalog": { "roles": ["ADMIN"], "permissions": null },
                "grpc": { "services": [{ "name": "Tokens" }], "clients": [] }
            }]
        });
        let merged = super::with_libraries(app);
        let paths: Vec<&str> = merged["routes"].as_array().unwrap().iter().map(|r| r["path"].as_str().unwrap()).collect();
        assert_eq!(paths, ["/greetings", "/auth/tokens/{who}"]);
        assert_eq!(merged["modules"].as_array().unwrap().len(), 2);
        assert_eq!(merged["config"][0]["prefix"], "auth");
        assert_eq!(merged["schemas"]["shop.Greeting"]["own"], true, "the app's own entry wins");
        assert!(merged["schemas"]["lib.auth.Token"].is_object());
        assert_eq!(merged["catalog"]["roles"], serde_json::json!(["ADMIN"]));
        assert_eq!(merged["grpc"]["services"][0]["name"], "Tokens");
        assert_eq!(super::with_libraries(serde_json::json!({ "routes": [] })), serde_json::json!({ "routes": [] }), "no libraries, no change");
    }

    #[test]
    fn topics_in_a_folder_say_who_declares_and_who_consumes() {
        let root = std::env::temp_dir().join(format!("marlin-topics-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let write = |name: &str, events: Value| {
            let dir = root.join(name);
            std::fs::create_dir_all(dir.join("build/classes/java/main/META-INF/marlin")).unwrap();
            std::fs::write(dir.join("marlin.yml"), format!("name: {name}\nbase-package: com.acme.{name}\n")).unwrap();
            std::fs::write(dir.join(CANDIDATES[0]), json!({ "events": events }).to_string()).unwrap();
        };
        write("orders", json!([{ "topic": "orders.placed", "type": "com.acme.orders.OrderPlaced",
            "records": ["com.acme.orders.OrderPlaced"], "keys": ["com.acme.orders.OrderPlaced.orderId"], "consumers": [] }]));
        write("billing", json!([{ "topic": "orders.placed", "type": "com.acme.billing.OrderPlaced",
            "records": ["com.acme.billing.OrderPlaced"], "keys": [],
            "consumers": [{ "source": "com.acme.billing.Billing#on", "group": "audit", "concurrency": 1, "attempts": 3 }] }]));
        std::fs::create_dir_all(root.join("web")).unwrap();
        std::fs::create_dir_all(root.join("search")).unwrap();
        std::fs::write(root.join("search/marlin.yml"), "name: search\nbase-package: com.acme.search\n").unwrap();

        let out = topics_of(&crate::services::projects_in(&root), &[]).unwrap();
        assert!(out.text.contains("orders.placed  billing (OrderPlaced), orders (OrderPlaced)  billing: Billing.on (group audit)"), "{}", out.text);
        assert!(out.text.contains("Not built yet, so not listed: search."), "{}", out.text);
        assert_eq!(out.json["topics"][0]["consumedBy"][0], "billing: Billing.on (group audit)");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn a_workspace_lists_library_events_under_the_library() {
        let root = std::env::temp_dir().join(format!("marlin-topics-libs-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let events = root.join("libs/events/src/main/java/com/acme/events");
        std::fs::create_dir_all(&events).unwrap();
        std::fs::write(events.join("OrderPlaced.java"), "package com.acme.events;\n\n/** Sent by orders. Not {@code @Event(\"x\")}. */\n\
            @Event(\"orders.placed\")\npublic record OrderPlaced(\n    @Key UUID orderId,\n    String sku) {\n}\n").unwrap();
        std::fs::write(events.join("OrderShipped.java"), "package com.acme.events;\n@Event(value = \"orders.shipped\")\npublic record OrderShipped(String id) {}\n").unwrap();
        std::fs::write(events.join("Money.java"), "package com.acme.events;\npublic record Money(long cents) {}\n").unwrap();
        let found = library_events(&root, &[root.join("libs/events")]);
        assert_eq!(found, vec![
            LibraryEvent { topic: "orders.placed".into(), event_type: "com.acme.events.OrderPlaced".into(), key: Some("orderId".into()), library: "libs/events".into() },
            LibraryEvent { topic: "orders.shipped".into(), event_type: "com.acme.events.OrderShipped".into(), key: None, library: "libs/events".into() },
        ]);

        // billing consumes OrderPlaced, so its metadata lists it; orders publishes it and lists nothing.
        let write = |name: &str, events: Value| {
            let dir = root.join("apps").join(name);
            std::fs::create_dir_all(dir.join("build/classes/java/main/META-INF/marlin")).unwrap();
            std::fs::write(dir.join("marlin.yml"), format!("name: {name}\nbase-package: com.acme.{name}\n")).unwrap();
            std::fs::write(dir.join(CANDIDATES[0]), json!({ "events": events }).to_string()).unwrap();
        };
        write("orders", json!([]));
        write("billing", json!([{ "topic": "orders.placed", "type": "com.acme.events.OrderPlaced",
            "records": ["com.acme.events.OrderPlaced"], "keys": ["com.acme.events.OrderPlaced.orderId"],
            "consumers": [{ "source": "com.acme.billing.Invoicing#on", "group": null, "concurrency": 1, "attempts": 3 }] }]));
        let out = topics_of(&crate::services::projects_in(&root.join("apps")), &found).unwrap();
        assert!(out.text.contains("orders.placed   libs/events (OrderPlaced)   billing: Invoicing.on"), "{}", out.text);
        assert!(out.text.contains("orders.shipped  libs/events (OrderShipped)  -"), "a library event nobody consumes yet: {}", out.text);
        assert!(!out.text.contains("billing (OrderPlaced)"), "{}", out.text);

        // In orders, which uses the library, the event shows with its key and no consumers.
        std::fs::write(root.join("marlin.yml"), "workspace: shop\n").unwrap();
        std::fs::write(root.join("apps/orders/build.gradle.kts"), "dependencies {\n    implementation(project(\":libs:events\"))\n}\n").unwrap();
        let mut orders = Project::load(&root.join("apps/orders")).unwrap();
        orders.workspace = Some(root.clone());
        let out = topics(&orders).unwrap();
        assert!(out.text.contains("orders.placed   OrderPlaced (libs/events)   orderId  -"), "{}", out.text);
        assert!(out.text.contains("Events from libs/events can be published here."), "{}", out.text);
        assert_eq!(out.json["topics"][0]["library"], "libs/events");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn reads_kafka_events() {
        let value = json!({ "events": [{
            "topic": "orders.placed", "type": "shop.OrderPlaced", "records": ["shop.OrderPlaced"], "keys": ["shop.OrderPlaced.orderId"],
            "consumers": [{ "source": "shop.Billing#on", "group": null, "concurrency": 1, "attempts": 3 },
                          { "source": "shop.Audit#on", "group": "audit", "concurrency": 2, "attempts": 5 }]
        }]});
        let topics = events(&value);
        assert_eq!(topics.len(), 1);
        assert_eq!(topics[0].event_type, "shop.OrderPlaced");
        assert_eq!(topics[0].consumers[0].group, None);
        assert_eq!(topics[0].consumers[1], EventConsumer { source: "shop.Audit#on".into(), group: Some("audit".into()), concurrency: 2, attempts: 5 });
        assert!(events(&json!({})).is_empty(), "metadata from before marlin-kafka has no events");
    }

    #[test]
    fn reads_app_event_listeners() {
        let value = json!({ "appEvents": [{ "type": "shop.OrderPlaced", "listeners": [
            { "source": "shop.Receipts#send", "when": "AFTER_COMMIT", "async": true, "order": -1 },
            { "source": "shop.Stock#reserve", "when": "NOW", "async": false, "order": 0 }
        ]}]});
        let listeners = app_events(&value);
        assert_eq!(listeners.len(), 2);
        assert_eq!(listeners[0].event_type, "shop.OrderPlaced");
        assert_eq!(listener_timing(&listeners[0]), " (after the commit, async, order -1)");
        assert_eq!(listener_timing(&listeners[1]), "", "the default says nothing");
        assert!(app_events(&json!({})).is_empty(), "metadata from before marlin-events has no listeners");
    }
    use super::*;

    #[test]
    fn idempotency_runs_first_then_interceptors_by_simple_name() {
        let route = json!({
            "idempotent": { "required": true, "ttl": "PT24H" },
            "interceptors": ["shop.audit.AuditInterceptor", "shop.Timing"]
        });
        assert_eq!(route_interceptors(&route), vec!["Idempotent", "AuditInterceptor", "Timing"]);
    }

    #[test]
    fn the_rate_limit_runs_before_idempotency() {
        let route = json!({
            "rateLimit": { "requests": 5, "per": "PT1M", "by": "IP" },
            "idempotent": { "required": true, "ttl": "PT24H" },
            "interceptors": []
        });
        assert_eq!(route_interceptors(&route), vec!["RateLimit(5/PT1M per IP)", "Idempotent"]);
        let budgeted = json!({ "queryBudget": 3, "rateLimit": { "requests": 5, "per": "PT1M", "by": "IP" } });
        assert_eq!(route_interceptors(&budgeted), vec!["QueryBudget(3)", "RateLimit(5/PT1M per IP)"], "the budget is outermost");
        let caller = json!({ "rateLimit": { "requests": 100, "per": "PT1H", "by": "CALLER" } });
        assert_eq!(route_interceptors(&caller), vec!["RateLimit(100/PT1H)"]);
        let shared = json!({ "rateLimit": { "requests": 1, "per": "PT10S", "by": "ROUTE" } });
        assert_eq!(route_interceptors(&shared), vec!["RateLimit(1/PT10S shared)"]);
    }

    #[test]
    fn a_successful_build_marks_the_metadata_current() {
        let root = std::env::temp_dir().join(format!("marlin-metadata-{}", std::process::id()));
        let metadata = root.join(CANDIDATES[0]);
        let sources = root.join("src/main/java");
        std::fs::create_dir_all(metadata.parent().unwrap()).unwrap();
        std::fs::create_dir_all(&sources).unwrap();
        std::fs::write(&metadata, "{}").unwrap();
        let old = SystemTime::now() - std::time::Duration::from_secs(60);
        std::fs::File::options().append(true).open(&metadata).unwrap().set_modified(old).unwrap();
        // Saved again with the same contents: Gradle won't recompile, so nothing rewrites the metadata.
        std::fs::write(sources.join("App.java"), "class App {}").unwrap();
        assert!(stale(&metadata, &sources));
        mark_built_in(&root);
        assert!(!stale(&metadata, &sources));
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn the_body_column_names_the_record_and_how_it_is_sent() {
        assert_eq!(route_body(&json!({ "body": "shop.CreateOrder", "bodyMedia": "application/json" })), "JSON CreateOrder");
        assert_eq!(route_body(&json!({ "body": "shop.NewPost", "bodyMedia": "multipart/form-data" })), "multipart NewPost");
        assert_eq!(route_body(&json!({ "body": "shop.SignIn", "bodyMedia": "application/x-www-form-urlencoded" })), "form SignIn");
        assert_eq!(route_body(&json!({ "body": "shop.Old" })), "JSON Old", "metadata from before forms");
        assert_eq!(route_body(&json!({ "body": "java.util.List<shop.Line>", "bodyMedia": "application/json" })), "JSON List<Line>");
        assert_eq!(
            route_body(&json!({ "body": "java.util.Map<java.lang.String,java.util.List<shop.Line>>" })),
            "JSON Map<String,List<Line>>"
        );
        assert_eq!(route_body(&json!({ "body": null })), "");
        assert_eq!(route_body(&json!({ "body": null, "events": true })), "-> event stream");
    }

    #[test]
    fn a_socket_lists_what_it_takes_and_sends() {
        let socket = json!({
            "path": "/chat", "class": "shop.ChatSocket", "access": { "public": false },
            "messages": [{ "type": "say" }, { "type": "kick" }], "sends": [{ "type": "said" }],
            "text": false, "binary": false, "presence": { "statuses": [] }
        });
        assert_eq!(socket_body(&socket), "say, kick -> said (presence)");
        let raw = json!({ "messages": [], "sends": [], "text": true, "binary": true, "presence": null });
        assert_eq!(socket_body(&raw), "text, binary");
        assert_eq!(socket_body(&json!({ "messages": [], "presence": { "statuses": [] } })), "- (presence)");
    }

    #[test]
    fn routes_from_older_metadata_have_no_interceptors() {
        assert!(route_interceptors(&json!({ "guards": [] })).is_empty());
        assert_eq!(access_summary(&json!({ "access": { "summary": "public" } })), "PUBLIC");
        assert_eq!(access_summary(&json!({ "access": { "summary": "roles ADMIN or SUPPORT" } })), "roles ADMIN or SUPPORT");
        assert_eq!(access_summary(&json!({})), "-");
        assert_eq!(access_summary(&json!({ "access": { "summary": "signed in", "from": "app default" } })), "signed in (app default)");
        assert!(route_interceptors(&json!({ "idempotent": null, "interceptors": [] })).is_empty());
        assert!(route_interceptors(&json!({ "rateLimit": null, "idempotent": null })).is_empty());
    }

    #[test]
    fn a_route_lists_what_its_exceptions_answer() {
        let route = json!({ "errors": [
            { "exception": "shop.OrderNotFound", "status": 404, "title": "Order not found", "type": null, "mapper": null },
            { "exception": "shop.PaymentDeclined", "status": null, "title": null, "type": null, "mapper": "shop.PaymentErrors" }
        ]});
        assert_eq!(route_errors(&route), ["404 OrderNotFound", "PaymentDeclined (PaymentErrors)"]);
        assert!(route_errors(&json!({ "guards": [] })).is_empty(), "metadata from before ADR 0051");
    }

    #[test]
    fn a_response_route_lists_the_statuses_it_answers() {
        assert_eq!(route_statuses(&json!({ "status": 200, "statuses": [200, 202], "response": true })), "200, 202");
        assert_eq!(route_statuses(&json!({ "status": 201, "statuses": [201], "response": true })), "");
        assert_eq!(route_statuses(&json!({ "status": 200 })), "", "metadata from before ADR 0075");
    }

    #[test]
    fn grpc_rpcs_read_like_routes() {
        let value = json!({ "grpc": { "services": [{
            "service": "shop.Greeter", "class": "shop.Greeter", "grpc": "shop.GreeterGrpc", "module": "shop.AppModule",
            "rpcs": [
                { "name": "SayHello", "method": "shop.Greeter/SayHello", "kind": "UNARY", "request": "shop.proto.HelloRequest",
                  "response": "shop.proto.HelloReply", "handler": "shop.Greeter#sayHello", "access": { "public": true, "summary": "public" } },
                { "name": "Chat", "method": "shop.Greeter/Chat", "kind": "BIDI_STREAMING", "request": "shop.proto.HelloRequest",
                  "response": "shop.proto.HelloReply", "handler": "shop.Greeter#chat", "access": { "summary": "signed in" } }
            ]
        }]}});
        let rpcs = grpc_rpcs(&value);
        assert_eq!(rpcs.len(), 2);
        assert_eq!(rpcs[0]["method"], "GRPC");
        assert_eq!(rpcs[0]["path"], "shop.Greeter/SayHello");
        assert_eq!(access_summary(&rpcs[0]), "PUBLIC");
        assert_eq!(rpc_body(&rpcs[0]), "HelloRequest -> HelloReply");
        assert_eq!(rpc_body(&rpcs[1]), "stream HelloRequest -> stream HelloReply");
        assert!(grpc_rpcs(&json!({ "routes": [] })).is_empty());
    }
}
