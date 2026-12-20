//! `marlin contract check` (ADR 0032, D3): compares the calls an app's `@HttpClient` interfaces
//! make with the routes of the services they call, from the compiled metadata of a Marlin project
//! or the OpenAPI document of any service.
//!
//! ```yaml
//! # marlin.yml
//! services:
//!   payments:
//!     contract: ../payments                      # a Marlin project, an OpenAPI JSON file or URL
//! consumers:
//!   orders: ../orders                            # Marlin projects whose clients call this app
//! ```
//!
//! Errors are calls that would fail: a route that isn't served, a required parameter or field the
//! client doesn't send, a type or enum constant the other side can't read. Warnings are fields the
//! client reads that never arrive. Errors make the command exit 1.
//!
//! Kafka events (ADR 0036) are checked too: for each topic this app shares with another Marlin
//! project (one in marlin.yml, or a sibling in the same services folder that declares `@Event`s),
//! the records the side with `@Consumer`s reads are compared with the records the other side
//! publishes.
//!
//! gRPC services (ADR 0037) are checked from the `.proto` files: for each `@GrpcClient` that calls a
//! service another Marlin project serves (one in marlin.yml, or a sibling with `.proto` files),
//! the client's copy of the file is compared with the serving project's, by full service name.

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::metadata;
use crate::output::Output;
use crate::project::Project;
use crate::testgen::split_type;

// ------------------------------------------------------------------ the model both sides share

#[derive(Clone, Debug, PartialEq)]
enum Ty {
    Text,
    Int,
    Num,
    Bool,
    List(Box<Ty>),
    Object(Vec<Field>),
    Enum(Vec<String>),
    Any,
}

#[derive(Clone, Debug, PartialEq)]
struct Field {
    name: String,
    ty: Ty,
    required: bool,
}

impl Ty {
    fn kind(&self) -> &'static str {
        match self {
            Ty::Text => "text",
            Ty::Int => "a whole number",
            Ty::Num => "a number",
            Ty::Bool => "true or false",
            Ty::List(_) => "a list",
            Ty::Object(_) => "an object",
            Ty::Enum(_) => "one of a set of values",
            Ty::Any => "anything",
        }
    }
}

#[derive(Clone, Debug)]
struct Param {
    name: String,
    location: String,
    required: bool,
}

/// A route the provider serves.
#[derive(Clone, Debug)]
struct Route {
    method: String,
    path: String,
    params: Vec<Param>,
    body: Option<Ty>,
    body_required: bool,
    /// The body is a form, not JSON.
    form: bool,
    response: Option<Ty>,
}

/// A call a client makes.
#[derive(Clone, Debug)]
struct Call {
    client: String,
    name: String,
    method: String,
    path: String,
    params: Vec<(String, String)>,
    body: Option<Ty>,
    returns: Option<Ty>,
}

#[derive(Debug, PartialEq)]
enum Level {
    Error,
    Warning,
}

#[derive(Debug)]
struct Problem {
    level: Level,
    call: String,
    text: String,
}

// ------------------------------------------------------------------ Java types from the metadata

/// The JSON shape of a Java type, using the metadata's records and enums.
fn java_ty(meta: &Value, ty: &str, depth: usize) -> Ty {
    let (raw, args) = split_type(ty);
    let arg = |i: usize| args.get(i).map(String::as_str).unwrap_or("java.lang.Object");
    match raw.as_str() {
        "java.lang.String" | "java.lang.CharSequence" | "char" | "java.lang.Character" | "java.util.UUID" | "java.net.URI"
        | "java.net.URL" | "java.time.Instant" | "java.time.OffsetDateTime" | "java.time.ZonedDateTime" | "java.time.LocalDate"
        | "java.time.LocalDateTime" | "java.time.LocalTime" | "java.time.Duration" | "byte[]" => Ty::Text,
        "int" | "java.lang.Integer" | "long" | "java.lang.Long" | "short" | "java.lang.Short" | "byte" | "java.lang.Byte"
        | "java.math.BigInteger" => Ty::Int,
        "double" | "java.lang.Double" | "float" | "java.lang.Float" | "java.math.BigDecimal" => Ty::Num,
        "boolean" | "java.lang.Boolean" => Ty::Bool,
        "java.util.Optional" | "dev.blackmarlin.core.async.Promise" => java_ty(meta, arg(0), depth),
        "java.util.List" | "java.util.Set" | "java.util.Collection" | "java.lang.Iterable" => {
            Ty::List(Box::new(java_ty(meta, arg(0), depth)))
        }
        _ if raw.ends_with("[]") => Ty::List(Box::new(java_ty(meta, raw.trim_end_matches("[]"), depth))),
        _ => {
            if let Some(constants) = meta["enums"][&raw].as_array() {
                return Ty::Enum(constants.iter().filter_map(|c| c.as_str().map(str::to_string)).collect());
            }
            match meta["schemas"][&raw].as_array() {
                Some(fields) if depth < 8 => Ty::Object(
                    fields
                        .iter()
                        .map(|f| Field {
                            name: f["name"].as_str().unwrap_or_default().to_string(),
                            ty: java_ty(meta, f["type"].as_str().unwrap_or_default(), depth + 1),
                            required: f["required"].as_bool().unwrap_or(false),
                        })
                        .collect(),
                ),
                _ => Ty::Any,
            }
        }
    }
}

/// What a call's result is read as, or None when the body isn't decoded as JSON.
fn returned(meta: &Value, ty: &str) -> Option<Ty> {
    let (raw, args) = split_type(ty);
    let inner = match raw.as_str() {
        "dev.blackmarlin.core.async.Promise" | "java.util.Optional" => args.first().cloned().unwrap_or_default(),
        _ => ty.to_string(),
    };
    let (inner_raw, _) = split_type(&inner);
    match inner_raw.as_str() {
        "void" | "java.lang.Void" | "java.lang.String" | "java.io.InputStream" | "dev.blackmarlin.client.Response" | "byte[]"
        | "dev.blackmarlin.core.http.Download" | "dev.blackmarlin.core.http.View" | "" => None,
        _ => Some(java_ty(meta, &inner, 0)),
    }
}

fn calls(meta: &Value, client: &str) -> Vec<Call> {
    let mut out = Vec::new();
    for c in meta["clients"].as_array().into_iter().flatten().filter(|c| c["name"] == client) {
        let iface = c["interface"].as_str().unwrap_or_default();
        let simple = iface.rsplit('.').next().unwrap_or(iface).to_string();
        for call in c["calls"].as_array().into_iter().flatten() {
            out.push(Call {
                client: simple.clone(),
                name: call["name"].as_str().unwrap_or_default().to_string(),
                method: call["method"].as_str().unwrap_or("GET").to_string(),
                path: call["path"].as_str().unwrap_or("/").to_string(),
                params: call["params"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .map(|p| (p["name"].as_str().unwrap_or_default().to_string(), p["in"].as_str().unwrap_or_default().to_string()))
                    .collect(),
                body: call["body"].as_str().map(|b| java_ty(meta, b, 0)),
                returns: call["returns"].as_str().and_then(|r| returned(meta, r)),
            });
        }
    }
    out
}

/// The routes of a Marlin app, from its metadata.
fn marlin_routes(meta: &Value) -> Vec<Route> {
    meta["routes"]
        .as_array()
        .into_iter()
        .flatten()
        .map(|r| {
            let status = r["status"].as_i64().unwrap_or(200);
            Route {
                method: r["method"].as_str().unwrap_or("GET").to_string(),
                path: r["path"].as_str().unwrap_or("/").to_string(),
                params: r["params"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .map(|p| Param {
                        name: p["name"].as_str().unwrap_or_default().to_string(),
                        location: p["in"].as_str().unwrap_or_default().to_string(),
                        required: p["required"].as_bool().unwrap_or(false),
                    })
                    .collect(),
                body: r["body"].as_str().filter(|b| !b.is_empty()).map(|b| java_ty(meta, b, 0)),
                body_required: r["body"].as_str().is_some_and(|b| !b.is_empty()),
                form: r["bodyMedia"].as_str().is_some_and(|m| m != "application/json"),
                response: if status == 204 { None } else { r["returns"].as_str().and_then(|t| returned(meta, t)) },
            }
        })
        .collect()
}

// ------------------------------------------------------------------ OpenAPI

fn openapi_ty(doc: &Value, schema: &Value, depth: usize) -> Ty {
    if depth > 8 {
        return Ty::Any;
    }
    if let Some(reference) = schema["$ref"].as_str() {
        let target = reference.strip_prefix("#/").map(|p| p.split('/').fold(doc, |v, k| &v[k])).unwrap_or(&Value::Null);
        return openapi_ty(doc, target, depth + 1);
    }
    if let Some(parts) = schema["allOf"].as_array() {
        let mut fields = Vec::new();
        for part in parts {
            if let Ty::Object(more) = openapi_ty(doc, part, depth + 1) {
                fields.extend(more);
            }
        }
        return Ty::Object(fields);
    }
    if let Some(values) = schema["enum"].as_array() {
        return Ty::Enum(values.iter().map(|v| v.as_str().map(str::to_string).unwrap_or_else(|| v.to_string())).collect());
    }
    let kind = match &schema["type"] {
        Value::String(s) => s.clone(),
        // OpenAPI 3.1: ["string", "null"].
        Value::Array(kinds) => kinds.iter().filter_map(Value::as_str).find(|k| *k != "null").unwrap_or("").to_string(),
        _ if schema["properties"].is_object() => "object".into(),
        _ => String::new(),
    };
    match kind.as_str() {
        "string" => Ty::Text,
        "integer" => Ty::Int,
        "number" => Ty::Num,
        "boolean" => Ty::Bool,
        "array" => Ty::List(Box::new(openapi_ty(doc, &schema["items"], depth + 1))),
        "object" => match schema["properties"].as_object() {
            Some(properties) => {
                let required: Vec<&str> = schema["required"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
                Ty::Object(
                    properties
                        .iter()
                        .map(|(name, s)| Field { name: name.clone(), ty: openapi_ty(doc, s, depth + 1), required: required.contains(&name.as_str()) })
                        .collect(),
                )
            }
            None => Ty::Any,
        },
        _ => Ty::Any,
    }
}

fn openapi_routes(doc: &Value) -> Vec<Route> {
    let mut out = Vec::new();
    let resolve = |v: &Value| -> Value {
        match v["$ref"].as_str().and_then(|r| r.strip_prefix("#/")) {
            Some(path) => path.split('/').fold(doc, |v, k| &v[k]).clone(),
            None => v.clone(),
        }
    };
    for (path, item) in doc["paths"].as_object().into_iter().flatten() {
        let shared: Vec<Value> = item["parameters"].as_array().into_iter().flatten().map(resolve).collect();
        for method in ["get", "put", "post", "delete", "patch", "head", "options"] {
            let Some(op) = item.get(method).filter(|o| o.is_object()) else { continue };
            let mut params: Vec<Param> = Vec::new();
            for p in shared.iter().cloned().chain(op["parameters"].as_array().into_iter().flatten().map(resolve)) {
                let name = p["name"].as_str().unwrap_or_default().to_string();
                let location = p["in"].as_str().unwrap_or_default().to_string();
                params.retain(|q| !(q.name == name && q.location == location));
                params.push(Param { required: p["required"].as_bool().unwrap_or(location == "path"), name, location });
            }
            let request = resolve(&op["requestBody"]);
            let content = request["content"].as_object();
            let json_body = content.and_then(|c| c.get("application/json").or_else(|| c.iter().find(|(k, _)| k.ends_with("+json")).map(|(_, v)| v)));
            let body = match (content, json_body) {
                (Some(_), Some(media)) => Some(openapi_ty(doc, &media["schema"], 0)),
                (Some(c), None) if !c.is_empty() => Some(Ty::Any),
                _ => None,
            };
            let form = content.is_some_and(|c| !c.is_empty()) && json_body.is_none();
            let mut codes: Vec<(&String, &Value)> = op["responses"].as_object().into_iter().flatten().filter(|(k, _)| k.starts_with('2')).collect();
            codes.sort_by(|a, b| a.0.cmp(b.0));
            let response = codes.first().and_then(|(_, r)| {
                let r = resolve(r);
                let media = r["content"]["application/json"].clone();
                (!media.is_null()).then(|| openapi_ty(doc, &media["schema"], 0))
            });
            out.push(Route {
                method: method.to_uppercase(),
                path: path.clone(),
                params,
                body_required: body.is_some() && request["required"].as_bool().unwrap_or(false),
                body,
                form,
                response,
            });
        }
    }
    out
}

// ------------------------------------------------------------------ comparing

fn segments(path: &str) -> Vec<&str> {
    path.split('/').filter(|s| !s.is_empty()).collect()
}

fn placeholder(segment: &str) -> bool {
    segment.starts_with('{') && segment.ends_with('}')
}

fn same_path(a: &str, b: &str) -> bool {
    let (a, b) = (segments(a), segments(b));
    a.len() == b.len() && a.iter().zip(&b).all(|(x, y)| (placeholder(x) && placeholder(y)) || x == y)
}

/// How alike two paths are, for suggesting the route a client probably meant.
fn likeness(a: &str, b: &str) -> usize {
    let (a, b) = (segments(a), segments(b));
    let common = a.iter().zip(&b).take_while(|(x, y)| x == y || (placeholder(x) && placeholder(y))).count();
    common * 10 + 10usize.saturating_sub(a.len().abs_diff(b.len()))
}

struct Ctx<'a> {
    service: &'a str,
    consumer: &'a str,
    problems: &'a mut Vec<Problem>,
    call: String,
}

impl Ctx<'_> {
    fn error(&mut self, text: String) {
        self.problems.push(Problem { level: Level::Error, call: self.call.clone(), text });
    }

    fn warn(&mut self, text: String) {
        self.problems.push(Problem { level: Level::Warning, call: self.call.clone(), text });
    }
}

fn at(path: &str, name: &str) -> String {
    if path.is_empty() { name.to_string() } else { format!("{path}.{name}") }
}

/// What the client sends against what the service accepts.
fn compare_sent(sent: &Ty, accepted: &Ty, path: &str, cx: &mut Ctx) {
    match (sent, accepted) {
        (_, Ty::Any) | (Ty::Any, _) => {}
        (Ty::Object(ours), Ty::Object(theirs)) => {
            for field in theirs {
                match ours.iter().find(|f| f.name == field.name) {
                    None if field.required => cx.error(format!(
                        "{} needs {} in the body, which the client's record doesn't have. Add `{}` to the record, or make it optional on {}.",
                        cx.service, at(path, &field.name), field.name, cx.service
                    )),
                    None => {}
                    Some(f) => compare_sent(&f.ty, &field.ty, &at(path, &field.name), cx),
                }
            }
        }
        (Ty::List(a), Ty::List(b)) => compare_sent(a, b, &format!("{path}[]"), cx),
        (Ty::Enum(ours), Ty::Enum(theirs)) => {
            let unknown: Vec<&String> = ours.iter().filter(|c| !theirs.contains(c)).collect();
            if !unknown.is_empty() {
                cx.error(format!(
                    "the client can send {} as {}, which {} doesn't accept (it takes {}). Remove the constant from the client's enum, or add it on {}.",
                    list(&unknown), name_or_body(path), cx.service, theirs.join(", "), cx.service
                ));
            }
        }
        (Ty::Text, Ty::Enum(theirs)) => cx.warn(format!(
            "the client sends any text as {}, but {} accepts only {}. An enum on the client would catch a wrong value before sending.",
            name_or_body(path), cx.service, theirs.join(", ")
        )),
        (Ty::Enum(_), Ty::Text) | (Ty::Int, Ty::Num) => {}
        (a, b) if std::mem::discriminant(a) == std::mem::discriminant(b) => {}
        (a, b) => cx.error(format!(
            "the client sends {} as {}, but {} expects {}. Change the type on one side.",
            name_or_body(path), a.kind(), cx.service, b.kind()
        )),
    }
}

/// What the client reads against what the service answers.
fn compare_read(read: &Ty, answered: &Ty, path: &str, cx: &mut Ctx) {
    match (read, answered) {
        (_, Ty::Any) | (Ty::Any, _) => {}
        (Ty::Object(ours), Ty::Object(theirs)) => {
            for field in ours {
                match theirs.iter().find(|f| f.name == field.name) {
                    None => cx.warn(format!(
                        "the client reads {}, which {} doesn't send, so it's always null. Remove it from the record, or send it from {}.",
                        at(path, &field.name), cx.service, cx.service
                    )),
                    Some(f) => compare_read(&field.ty, &f.ty, &at(path, &field.name), cx),
                }
            }
        }
        (Ty::List(a), Ty::List(b)) => compare_read(a, b, &format!("{path}[]"), cx),
        (Ty::Enum(ours), Ty::Enum(theirs)) => {
            let unknown: Vec<&String> = theirs.iter().filter(|c| !ours.contains(c)).collect();
            if !unknown.is_empty() {
                cx.error(format!(
                    "{} can answer {} in {}, which the client's enum doesn't have, so reading it fails. Add {} to the client's enum.",
                    cx.service, list(&unknown), name_or_body(path), list(&unknown)
                ));
            }
        }
        (Ty::Enum(ours), Ty::Text) => cx.warn(format!(
            "{} sends {} as any text, but the client reads it as one of {}. An unexpected value fails the read.",
            cx.service, name_or_body(path), ours.join(", ")
        )),
        (Ty::Text, Ty::Enum(_)) | (Ty::Num, Ty::Int) => {}
        (a, b) if std::mem::discriminant(a) == std::mem::discriminant(b) => {}
        (a, b) => cx.error(format!(
            "the client reads {} as {}, but {} sends {}. Change the type on one side.",
            name_or_body(path), a.kind(), cx.service, b.kind()
        )),
    }
}

fn name_or_body(path: &str) -> String {
    if path.is_empty() { "the body".into() } else { path.to_string() }
}

fn list(items: &[&String]) -> String {
    items.iter().map(|s| s.as_str()).collect::<Vec<_>>().join(", ")
}

/// Every problem with `calls` against `routes`.
fn compare(calls: &[Call], routes: &[Route], service: &str, consumer: &str) -> Vec<Problem> {
    let mut problems = Vec::new();
    for call in calls {
        let mut cx = Ctx { service, consumer, problems: &mut problems, call: format!("{}.{}", call.client, call.name) };
        let Some(route) = routes.iter().find(|r| r.method == call.method && same_path(&r.path, &call.path)) else {
            let near = routes
                .iter()
                .filter(|r| r.method == call.method && likeness(&r.path, &call.path) >= 10)
                .max_by_key(|r| likeness(&r.path, &call.path))
                .or_else(|| routes.iter().find(|r| same_path(&r.path, &call.path)));
            cx.error(format!(
                "it calls {} {}, which {} doesn't serve.{} Point the client at a route {} has, or keep {} {} on {} until {} stops calling it.",
                call.method,
                call.path,
                service,
                near.map(|r| format!(" Closest: {} {}.", r.method, r.path)).unwrap_or_default(),
                service,
                call.method,
                call.path,
                service,
                cx.consumer
            ));
            continue;
        };
        for p in route.params.iter().filter(|p| p.required && (p.location == "query" || p.location == "header")) {
            if !call.params.iter().any(|(n, l)| l == &p.location && n.eq_ignore_ascii_case(&p.name)) {
                let annotation = if p.location == "query" { "Query" } else { "Header" };
                cx.error(format!(
                    "{} {} needs the {} parameter {}, which the client doesn't send. Add a parameter with @{annotation}(\"{}\") to the method, or make it optional on {}.",
                    route.method, route.path, p.location, p.name, p.name, service
                ));
            }
        }
        match (&call.body, &route.body) {
            (None, Some(_)) if route.body_required => cx.error(format!(
                "{} {} needs a body, and the client sends none. Add a @Body parameter.",
                route.method, route.path
            )),
            (Some(_), _) if route.form => cx.error(format!(
                "{} {} reads a form, but the client sends JSON. Call it with a form, or give {} a JSON route.",
                route.method, route.path, service
            )),
            (Some(sent), Some(accepted)) => compare_sent(sent, accepted, "", &mut cx),
            _ => {}
        }
        if let (Some(read), Some(answered)) = (&call.returns, &route.response) {
            compare_read(read, answered, "", &mut cx);
        }
    }
    problems
}


// ------------------------------------------------------------------ Kafka events

/// What a consumer reads against what a publisher writes. Unknown fields are ignored on reading,
/// so extra fields are fine; a field the consumer needs that never arrives isn't.
fn compare_event(read: &Ty, written: &Ty, path: &str, writer: &str, out: &mut Vec<(Level, String)>) {
    match (read, written) {
        (_, Ty::Any) | (Ty::Any, _) => {}
        (Ty::Object(ours), Ty::Object(theirs)) => {
            for field in ours {
                match theirs.iter().find(|f| f.name == field.name) {
                    None if field.required => out.push((Level::Error, format!(
                        "the consumer needs {}, which {writer}'s record doesn't have, so every event fails validation and goes \
                         to the dead-letter topic. Add `{}` on {writer}, or make it optional on the consumer's side.",
                        at(path, &field.name), field.name
                    ))),
                    None => out.push((Level::Warning, format!(
                        "the consumer reads {}, which {writer} doesn't send, so it's always null. Remove it, or send it from {writer}.",
                        at(path, &field.name)
                    ))),
                    Some(f) => compare_event(&field.ty, &f.ty, &at(path, &field.name), writer, out),
                }
            }
        }
        (Ty::List(a), Ty::List(b)) => compare_event(a, b, &format!("{path}[]"), writer, out),
        (Ty::Enum(ours), Ty::Enum(theirs)) => {
            let unknown: Vec<&String> = theirs.iter().filter(|c| !ours.contains(c)).collect();
            if !unknown.is_empty() {
                out.push((Level::Error, format!(
                    "{writer} can send {} as {}, which the consumer's enum doesn't have, so those events go to the dead-letter \
                     topic. Add {} to the consumer's enum.",
                    list(&unknown), name_or_body(path), list(&unknown)
                )));
            }
        }
        (Ty::Enum(ours), Ty::Text) => out.push((Level::Warning, format!(
            "{writer} sends {} as any text, but the consumer reads it as one of {}. An unexpected value sends the event to the \
             dead-letter topic.",
            name_or_body(path), ours.join(", ")
        ))),
        (Ty::Text, Ty::Enum(_)) | (Ty::Num, Ty::Int) => {}
        (a, b) if std::mem::discriminant(a) == std::mem::discriminant(b) => {}
        (a, b) => out.push((Level::Error, format!(
            "the consumer reads {} as {}, but {writer} sends {}. Change the type on one side.",
            name_or_body(path), a.kind(), b.kind()
        ))),
    }
}

/// One topic two apps share: who publishes, who consumes, and what doesn't fit.
struct EventReport {
    topic: String,
    publisher: String,
    consumer: String,
    problems: Vec<Problem>,
}

fn simple_name(fqn: &str) -> &str {
    fqn.rsplit('.').next().unwrap_or(fqn)
}

/// The topics `reader` consumes that `writer` also declares, compared record by record.
fn compare_topics(reader: &Value, reader_name: &str, writer: &Value, writer_name: &str) -> Vec<EventReport> {
    let theirs = metadata::events(writer);
    let mut out = Vec::new();
    for ours in metadata::events(reader).into_iter().filter(|e| !e.consumers.is_empty()) {
        let Some(published) = theirs.iter().find(|t| t.topic == ours.topic) else { continue };
        let mut problems = Vec::new();
        let single = ours.records.len() == 1 && published.records.len() == 1;
        for written in &published.records {
            let label = format!("{} {}", ours.topic, simple_name(written));
            let read = if single {
                ours.records.first()
            } else {
                ours.records.iter().find(|r| simple_name(r) == simple_name(written))
            };
            let Some(read) = read else {
                problems.push(Problem { level: Level::Error, call: label, text: format!(
                    "{writer_name} publishes {} on {}, which {}'s {} doesn't permit, so those events go to the dead-letter topic. \
                     Add a {} record to {} on {reader_name}.",
                    simple_name(written), ours.topic, reader_name, simple_name(&ours.event_type), simple_name(written),
                    simple_name(&ours.event_type)
                ) });
                continue;
            };
            let mut found = Vec::new();
            compare_event(&java_ty(reader, read, 0), &java_ty(writer, written, 0), "", writer_name, &mut found);
            problems.extend(found.into_iter().map(|(level, text)| Problem { level, call: label.clone(), text }));
        }
        out.push(EventReport { topic: ours.topic.clone(), publisher: writer_name.to_string(), consumer: reader_name.to_string(), problems });
    }
    out
}

/// Whether a project's sources declare a Kafka event, so it's worth compiling to compare.
fn declares_events(project: &Project) -> bool {
    let mut stack = vec![project.java_main()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let path = e.path();
            if path.is_dir() {
                stack.push(path);
            } else if path.extension().is_some_and(|x| x == "java")
                && std::fs::read_to_string(&path).is_ok_and(|t| t.contains("@Event(\""))
            {
                return true;
            }
        }
    }
    false
}

/// The other Marlin projects to compare events with: those marlin.yml links to, and the siblings in
/// the same services folder that declare events.
fn event_peers(project: &Project, links: &[Link]) -> Vec<Project> {
    let own = project.root.canonicalize().unwrap_or_else(|_| project.root.clone());
    let mut seen = vec![own.clone()];
    let mut out = Vec::new();
    for link in links {
        if let Ok(Source::Marlin(other)) = source(project, &link.source) {
            let path = other.root.canonicalize().unwrap_or_else(|_| other.root.clone());
            if !seen.contains(&path) {
                seen.push(path);
                out.push(other);
            }
        }
    }
    if let Some(folder) = crate::services::folder(&project.root) {
        for dir in crate::services::projects_in(&folder) {
            let path = dir.canonicalize().unwrap_or_else(|_| dir.clone());
            if seen.contains(&path) {
                continue;
            }
            if let Ok(other) = Project::load(&dir) {
                if declares_events(&other) {
                    seen.push(path);
                    out.push(other);
                }
            }
        }
    }
    out
}

// ------------------------------------------------------------------ gRPC: .proto files

struct ProtoFile {
    /// From the project's root, for messages.
    path: String,
    proto: crate::proto::Proto,
}

/// The `.proto` files under the project's `src/main/proto`. One that can't be read is left out:
/// the build reports it.
fn proto_files(project: &Project) -> Vec<ProtoFile> {
    let mut out = Vec::new();
    let mut stack = vec![project.root.join("src/main/proto")];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        let mut paths: Vec<PathBuf> = entries.flatten().map(|e| e.path()).collect();
        paths.sort();
        for path in paths {
            if path.is_dir() {
                stack.push(path);
            } else if path.extension().is_some_and(|x| x == "proto") {
                let shown = path.strip_prefix(&project.root).unwrap_or(&path).display().to_string();
                if let Some(proto) = std::fs::read_to_string(&path).ok().and_then(|t| crate::proto::parse(&t, &shown).ok()) {
                    out.push(ProtoFile { path: shown, proto });
                }
            }
        }
    }
    out
}

fn full_name(package: &Option<String>, name: &str) -> String {
    match package {
        Some(p) => format!("{p}.{name}"),
        None => name.to_string(),
    }
}

/// The file that defines a service, by full name, and the service.
fn find_service<'a>(files: &'a [ProtoFile], full: &str) -> Option<(&'a ProtoFile, &'a crate::proto::Service)> {
    files.iter().find_map(|f| f.proto.services.iter().find(|s| full_name(&f.proto.package, &s.name) == full).map(|s| (f, s)))
}

/// A type as written in a file, relative to the file's package: `.acme.v1.Item` and `Item` read
/// the same in `package acme.v1`.
fn local_type(ty: &str, package: &Option<String>) -> String {
    let (prefix, base) = match ty.strip_prefix("repeated ") {
        Some(rest) => ("repeated ", rest),
        None => ("", ty),
    };
    let base = base.trim_start_matches('.');
    let base = match package {
        Some(p) => base.strip_prefix(&format!("{p}.")).unwrap_or(base),
        None => base,
    };
    format!("{prefix}{base}")
}

fn streams(streams_in: bool, streams_out: bool) -> &'static str {
    match (streams_in, streams_out) {
        (false, false) => "takes one request and answers once",
        (false, true) => "streams its replies",
        (true, false) => "streams its requests",
        (true, true) => "streams both ways",
    }
}

/// The client's copy of a service against the serving project's.
fn compare_proto(client: &ProtoFile, cs: &crate::proto::Service, server: &ProtoFile, ss: &crate::proto::Service,
                 server_name: &str) -> Vec<Problem> {
    let mut out = Vec::new();
    let fix = format!("Copy {server_name}'s {} over {}, then fix the calls to it.", server.path, client.path);
    let (cp, sp) = (&client.proto.package, &server.proto.package);
    for rpc in &cs.rpcs {
        let call = format!("rpc {}", rpc.name);
        let Some(served) = ss.rpcs.iter().find(|r| r.name == rpc.name) else {
            out.push(Problem { level: Level::Error, call, text: format!(
                "{server_name} doesn't serve it, so calls answer UNIMPLEMENTED. Put it back in {server_name}, or remove it from {} \
                 and stop calling it.", client.path) });
            continue;
        };
        for (side, mine, theirs) in [("takes", &rpc.request, &served.request), ("answers", &rpc.response, &served.response)] {
            let (mine, theirs) = (local_type(mine, cp), local_type(theirs, sp));
            if mine != theirs {
                out.push(Problem { level: Level::Error, call: call.clone(), text: format!(
                    "{side} {mine} in this copy but {theirs} in {server_name}'s. {fix}") });
            }
        }
        if (rpc.streams_in, rpc.streams_out) != (served.streams_in, served.streams_out) {
            out.push(Problem { level: Level::Error, call: call.clone(), text: format!(
                "{} in this copy but {} in {server_name}'s. {fix}", streams(rpc.streams_in, rpc.streams_out),
                streams(served.streams_in, served.streams_out)) });
        }
    }
    for message in &client.proto.messages {
        let Some(theirs) = server.proto.messages.iter().find(|m| m.name == message.name) else { continue };
        let call = format!("message {}", message.name);
        for field in &message.fields {
            let mine = local_type(&field.ty, cp);
            if let Some(same) = theirs.fields.iter().find(|f| f.number == field.number) {
                let other = local_type(&same.ty, sp);
                if mine != other {
                    out.push(Problem { level: Level::Error, call: call.clone(), text: format!(
                        "field {} is `{mine} {}` in this copy but `{other} {}` in {server_name}'s, so the two sides misread it. {fix}",
                        field.number, field.name, same.name) });
                }
            } else if let Some(moved) = theirs.fields.iter().find(|f| f.name == field.name) {
                out.push(Problem { level: Level::Error, call: call.clone(), text: format!(
                    "field `{}` is number {} in this copy but {} in {server_name}'s, so its value is lost on the way. {fix}",
                    field.name, field.number, moved.number) });
            } else if !theirs.reserves(field.number, &field.name) {
                out.push(Problem { level: Level::Warning, call: call.clone(), text: format!(
                    "field `{}` ({}) is gone from {server_name}'s copy, and the number isn't reserved there, so a later field \
                     could reuse it with another meaning. Add `reserved {};` to {} in {}.",
                    field.name, field.number, field.number, message.name, server.path) });
            }
        }
    }
    out
}

struct GrpcReport {
    service: String,
    caller: String,
    server: String,
    rpcs: usize,
    problems: Vec<Problem>,
}

/// The services `caller`'s `@GrpcClient`s call that `server` serves, compared.
fn compare_grpc(caller: &Value, caller_files: &[ProtoFile], caller_name: &str,
                server: &Value, server_files: &[ProtoFile], server_name: &str) -> Vec<GrpcReport> {
    let served: Vec<String> = server["grpc"]["services"].as_array().cloned().unwrap_or_default().iter()
        .filter_map(|s| s["service"].as_str().map(str::to_string)).collect();
    let mut called: Vec<String> = caller["grpc"]["clients"].as_array().cloned().unwrap_or_default().iter()
        .filter_map(|c| c["service"].as_str().map(str::to_string)).collect();
    called.dedup();
    let mut out = Vec::new();
    for service in called.into_iter().filter(|s| served.contains(s)) {
        let (Some((cf, cs)), Some((sf, ss))) = (find_service(caller_files, &service), find_service(server_files, &service)) else {
            continue;
        };
        out.push(GrpcReport { problems: compare_proto(cf, cs, sf, ss, server_name), service, caller: caller_name.to_string(),
                              server: server_name.to_string(), rpcs: cs.rpcs.len() });
    }
    out
}

/// The other Marlin projects to compare `.proto` files with: those marlin.yml links to, and the
/// siblings in the same services folder that define a service this project's files also define.
fn grpc_peers(project: &Project, links: &[Link], ours: &[ProtoFile]) -> Vec<Project> {
    let names: Vec<String> = ours.iter()
        .flat_map(|f| f.proto.services.iter().map(|s| full_name(&f.proto.package, &s.name))).collect();
    if names.is_empty() {
        return Vec::new();
    }
    let shares = |other: &Project| proto_files(other).iter()
        .any(|f| f.proto.services.iter().any(|s| names.contains(&full_name(&f.proto.package, &s.name))));
    let own = project.root.canonicalize().unwrap_or_else(|_| project.root.clone());
    let mut seen = vec![own];
    let mut out = Vec::new();
    let mut candidates: Vec<Project> = links.iter()
        .filter_map(|l| match source(project, &l.source) { Ok(Source::Marlin(p)) => Some(p), _ => None }).collect();
    if let Some(folder) = crate::services::folder(&project.root) {
        candidates.extend(crate::services::projects_in(&folder).iter().filter_map(|d| Project::load(d).ok()));
    }
    for other in candidates {
        let path = other.root.canonicalize().unwrap_or_else(|_| other.root.clone());
        if !seen.contains(&path) && shares(&other) {
            seen.push(path);
            out.push(other);
        }
    }
    out
}

// ------------------------------------------------------------------ marlin.yml and sources

struct Link {
    /// The service called, or the consumer calling us.
    other: String,
    source: String,
    client: String,
    /// True when `other` calls this app (consumers:).
    reverse: bool,
}

fn links(project: &Project) -> Result<Vec<Link>> {
    let text = std::fs::read_to_string(project.root.join("marlin.yml")).unwrap_or_default();
    let values = crate::yaml::flatten(&text);
    let mut out = Vec::new();
    for (key, value) in &values {
        let parts: Vec<&str> = key.split('.').collect();
        match parts.as_slice() {
            ["services", name, "contract"] => out.push(Link {
                other: name.to_string(),
                source: value.clone(),
                client: values.get(&format!("services.{name}.client")).cloned().unwrap_or_else(|| name.to_string()),
                reverse: false,
            }),
            ["consumers", name] | ["consumers", name, "contract"] => out.push(Link {
                other: name.to_string(),
                source: value.clone(),
                client: values.get(&format!("consumers.{name}.client")).cloned().unwrap_or_else(|| project.name.clone()),
                reverse: true,
            }),
            _ => {}
        }
    }
    Ok(out)
}

enum Source {
    Marlin(Project),
    OpenApi(Value),
}

fn source(project: &Project, location: &str) -> Result<Source> {
    if location.starts_with("http://") || location.starts_with("https://") {
        let out = std::process::Command::new("curl")
            .args(["-fsSL", "--max-time", "30", location])
            .output()
            .context("couldn't run curl to fetch the contract. Install curl, or save the document to a file")?;
        if !out.status.success() {
            bail!("couldn't fetch {location}: {}", String::from_utf8_lossy(&out.stderr).trim());
        }
        return parse_document(&String::from_utf8_lossy(&out.stdout), location);
    }
    let path: PathBuf = if Path::new(location).is_absolute() { PathBuf::from(location) } else { project.root.join(location) };
    if path.join("marlin.yml").is_file() {
        return Ok(Source::Marlin(Project::load(&path)?));
    }
    if path.is_file() {
        let text = std::fs::read_to_string(&path).with_context(|| format!("cannot read {}", path.display()))?;
        return parse_document(&text, location);
    }
    bail!("{location} isn't a Black Marlin project (no marlin.yml), an OpenAPI file or a URL. Fix the path in marlin.yml.")
}

fn parse_document(text: &str, location: &str) -> Result<Source> {
    let doc: Value = serde_json::from_str(text).map_err(|_| {
        anyhow::anyhow!("{location} isn't JSON. Give the OpenAPI document as JSON: a Black Marlin app serves it at /openapi.json.")
    })?;
    if doc.get("paths").is_none() {
        bail!("{location} has no `paths`, so it isn't an OpenAPI document.");
    }
    Ok(Source::OpenApi(doc))
}

// ------------------------------------------------------------------ the command

pub fn check(project: &Project, only: Option<&str>) -> Result<Output> {
    let links: Vec<Link> = links(project)?.into_iter().filter(|l| only.is_none_or_eq(&l.other)).collect();
    let peers: Vec<Project> = if declares_events(project) {
        event_peers(project, &links).into_iter().filter(|p| only.is_none_or_eq(&p.name)).collect()
    } else {
        Vec::new()
    };
    let our_protos = proto_files(project);
    let grpc_peers: Vec<Project> =
        grpc_peers(project, &links, &our_protos).into_iter().filter(|p| only.is_none_or_eq(&p.name)).collect();
    if links.is_empty() && peers.is_empty() && grpc_peers.is_empty() {
        bail!(
            "marlin.yml lists no {}. Add the services this app calls, and the apps that call it:\n\n\
             services:\n  payments:\n    contract: ../payments   # a project folder, or an OpenAPI JSON file or URL\n\
             consumers:\n  orders: ../orders\n\n\
             Kafka events and .proto files are compared with these projects too, and with the projects beside this one that \
             declare @Event records or share a gRPC service.",
            only.map(|o| format!("service or consumer named {o}")).unwrap_or_else(|| "services or consumers".into())
        );
    }
    let ours = metadata::compiled(project, "check", "marlin contract check")?;
    let mut text = String::new();
    let mut reports = Vec::new();
    let (mut errors, mut warnings) = (0, 0);
    for link in &links {
        let (calls, routes, service, consumer) = if link.reverse {
            let Source::Marlin(other) = source(project, &link.source)? else {
                bail!("consumers.{} must be a Black Marlin project folder: its clients are read from its build.", link.other);
            };
            let theirs = metadata::compiled(&other, "check", "marlin contract check")?;
            (calls(&theirs, &link.client), marlin_routes(&ours), project.name.clone(), link.other.clone())
        } else {
            let routes = match source(project, &link.source)? {
                Source::Marlin(other) => marlin_routes(&metadata::compiled(&other, "check", "marlin contract check")?),
                Source::OpenApi(doc) => openapi_routes(&doc),
            };
            (calls(&ours, &link.client), routes, link.other.clone(), project.name.clone())
        };
        let heading = if link.reverse {
            format!("{} calls {} ({})", link.other, project.name, link.source)
        } else {
            format!("{} calls {} ({})", project.name, link.other, link.source)
        };
        if calls.is_empty() {
            text.push_str(&format!("{heading}: no @HttpClient(\"{}\") calls to check\n", link.client));
            warnings += 1;
            reports.push(json!({ "consumer": consumer, "service": service, "source": link.source, "calls": 0,
                                 "problems": [{ "level": "warning", "text": format!("no @HttpClient(\"{}\")", link.client) }] }));
            continue;
        }
        let problems = compare(&calls, &routes, &service, &consumer);
        text.push_str(&format!("{heading}: {} call{} checked\n", calls.len(), if calls.len() == 1 { "" } else { "s" }));
        for p in &problems {
            let level = if p.level == Level::Error { "error" } else { "warning" };
            text.push_str(&format!("  {level}: {}: {}\n", p.call, p.text));
        }
        errors += problems.iter().filter(|p| p.level == Level::Error).count();
        warnings += problems.iter().filter(|p| p.level == Level::Warning).count();
        reports.push(json!({
            "consumer": consumer, "service": service, "source": link.source, "calls": calls.len(),
            "problems": problems.iter().map(|p| json!({
                "level": if p.level == Level::Error { "error" } else { "warning" }, "call": p.call, "text": p.text
            })).collect::<Vec<_>>(),
        }));
    }
    let mut event_reports = Vec::new();
    for peer in &peers {
        let theirs = metadata::compiled(peer, "check", "marlin contract check")?;
        let mut found = compare_topics(&ours, &project.name, &theirs, &peer.name);
        found.extend(compare_topics(&theirs, &peer.name, &ours, &project.name));
        for report in found {
            text.push_str(&format!("{} publishes {}, which {} consumes\n", report.publisher, report.topic, report.consumer));
            for p in &report.problems {
                let level = if p.level == Level::Error { "error" } else { "warning" };
                text.push_str(&format!("  {level}: {}: {}\n", p.call, p.text));
            }
            errors += report.problems.iter().filter(|p| p.level == Level::Error).count();
            warnings += report.problems.iter().filter(|p| p.level == Level::Warning).count();
            event_reports.push(json!({
                "topic": report.topic, "publisher": report.publisher, "consumer": report.consumer,
                "problems": report.problems.iter().map(|p| json!({
                    "level": if p.level == Level::Error { "error" } else { "warning" }, "record": p.call, "text": p.text
                })).collect::<Vec<_>>(),
            }));
        }
    }
    let mut grpc_reports = Vec::new();
    for peer in &grpc_peers {
        let theirs = metadata::compiled(peer, "check", "marlin contract check")?;
        let their_protos = proto_files(peer);
        let mut found = compare_grpc(&ours, &our_protos, &project.name, &theirs, &their_protos, &peer.name);
        found.extend(compare_grpc(&theirs, &their_protos, &peer.name, &ours, &our_protos, &project.name));
        for report in found {
            text.push_str(&format!("{} calls {} over gRPC ({}): {} rpc{} checked\n", report.caller, report.server, report.service,
                report.rpcs, if report.rpcs == 1 { "" } else { "s" }));
            for p in &report.problems {
                let level = if p.level == Level::Error { "error" } else { "warning" };
                text.push_str(&format!("  {level}: {}: {}\n", p.call, p.text));
            }
            errors += report.problems.iter().filter(|p| p.level == Level::Error).count();
            warnings += report.problems.iter().filter(|p| p.level == Level::Warning).count();
            grpc_reports.push(json!({
                "service": report.service, "caller": report.caller, "server": report.server, "rpcs": report.rpcs,
                "problems": report.problems.iter().map(|p| json!({
                    "level": if p.level == Level::Error { "error" } else { "warning" }, "at": p.call, "text": p.text
                })).collect::<Vec<_>>(),
            }));
        }
    }
    text.push_str(&format!(
        "{} error{}, {} warning{}\n",
        errors,
        if errors == 1 { "" } else { "s" },
        warnings,
        if warnings == 1 { "" } else { "s" }
    ));
    let output = Output::new(json!({ "contracts": reports, "events": event_reports, "grpc": grpc_reports, "errors": errors, "warnings": warnings }), text);
    Ok(if errors > 0 { output.failing() } else { output })
}

trait OptionEq {
    fn is_none_or_eq(&self, other: &str) -> bool;
}

impl OptionEq for Option<&str> {
    fn is_none_or_eq(&self, other: &str) -> bool {
        self.map_or(true, |o| o == other)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// orders publishes OrderPlaced and a sealed Shipment; billing consumes both, with its own copies.
    fn publisher() -> Value {
        json!({
            "events": [
                { "topic": "orders.placed", "type": "com.acme.orders.OrderPlaced", "records": ["com.acme.orders.OrderPlaced"],
                  "keys": [], "consumers": [] },
                { "topic": "shipments", "type": "com.acme.orders.Shipment",
                  "records": ["com.acme.orders.Shipment.Sent", "com.acme.orders.Shipment.Lost"], "keys": [], "consumers": [] }
            ],
            "schemas": {
                "com.acme.orders.OrderPlaced": [
                    { "name": "orderId", "type": "java.util.UUID", "required": true },
                    { "name": "total", "type": "java.lang.String", "required": true },
                    { "name": "status", "type": "com.acme.orders.Status", "required": true }
                ],
                "com.acme.orders.Shipment.Sent": [{ "name": "parcel", "type": "java.lang.String", "required": true }],
                "com.acme.orders.Shipment.Lost": [{ "name": "parcel", "type": "java.lang.String", "required": true }]
            },
            "enums": { "com.acme.orders.Status": ["NEW", "PAID", "VOID"] }
        })
    }

    fn subscriber() -> Value {
        json!({
            "events": [
                { "topic": "orders.placed", "type": "com.acme.billing.OrderPlaced", "records": ["com.acme.billing.OrderPlaced"],
                  "keys": [], "consumers": [{ "source": "com.acme.billing.Billing#on", "group": null, "concurrency": 1, "attempts": 3 }] },
                { "topic": "shipments", "type": "com.acme.billing.Shipment", "records": ["com.acme.billing.Shipment.Sent"],
                  "keys": [], "consumers": [{ "source": "com.acme.billing.Billing#shipped", "group": null, "concurrency": 1, "attempts": 3 }] },
                { "topic": "invoices", "type": "com.acme.billing.Invoice", "records": ["com.acme.billing.Invoice"], "keys": [], "consumers": [] }
            ],
            "schemas": {
                "com.acme.billing.OrderPlaced": [
                    { "name": "orderId", "type": "java.util.UUID", "required": true },
                    { "name": "total", "type": "long", "required": true },
                    { "name": "status", "type": "com.acme.billing.Status", "required": true },
                    { "name": "customerId", "type": "java.util.UUID", "required": true },
                    { "name": "note", "type": "java.lang.String", "required": false }
                ],
                "com.acme.billing.Shipment.Sent": [{ "name": "parcel", "type": "java.lang.String", "required": true }]
            },
            "enums": { "com.acme.billing.Status": ["NEW", "PAID"] }
        })
    }

    #[test]
    fn events_a_consumer_cant_read_are_errors() {
        let reports = compare_topics(&subscriber(), "billing", &publisher(), "orders");
        assert_eq!(reports.len(), 2, "invoices is billing's own: nobody else publishes it");
        let placed = reports.iter().find(|r| r.topic == "orders.placed").unwrap();
        assert_eq!((placed.publisher.as_str(), placed.consumer.as_str()), ("orders", "billing"));
        let texts: Vec<String> = placed.problems.iter().map(|p| format!("{:?} {}", p.level, p.text)).collect();
        let all = texts.join("\n");
        assert!(texts.iter().any(|t| t.starts_with("Error") && t.contains("reads total as a whole number, but orders sends text")), "{all}");
        assert!(texts.iter().any(|t| t.starts_with("Error") && t.contains("orders can send VOID as status")), "{all}");
        assert!(texts.iter().any(|t| t.starts_with("Error") && t.contains("needs customerId")), "{all}");
        assert!(texts.iter().any(|t| t.starts_with("Warning") && t.contains("reads note, which orders doesn't send")), "{all}");
        assert_eq!(placed.problems[0].call, "orders.placed OrderPlaced");

        let shipments = reports.iter().find(|r| r.topic == "shipments").unwrap();
        assert_eq!(shipments.problems.len(), 1, "Sent matches by name; Lost has no record on billing's side");
        assert!(shipments.problems[0].text.contains("orders publishes Lost on shipments, which billing's Shipment doesn't permit"));
    }

    #[test]
    fn a_publisher_without_consumers_has_nothing_to_check() {
        assert!(compare_topics(&publisher(), "orders", &subscriber(), "billing").is_empty());
    }

    /// orders' client for payments, and payments' routes, as their metadata says.
    fn consumer() -> Value {
        json!({
            "clients": [{ "name": "payments", "interface": "com.acme.orders.Payments", "calls": [
                { "name": "find", "method": "GET", "path": "/payments/{paymentId}",
                  "params": [{ "name": "paymentId", "in": "path", "type": "java.util.UUID" }],
                  "body": null, "returns": "java.util.Optional<com.acme.orders.Payment>" },
                { "name": "create", "method": "POST", "path": "/payments", "params": [],
                  "body": "com.acme.orders.NewPayment", "returns": "com.acme.orders.Payment" },
                { "name": "refund", "method": "POST", "path": "/payments/{id}/refund", "params": [],
                  "body": null, "returns": "void" },
                { "name": "search", "method": "GET", "path": "/payments", "params": [], "body": null,
                  "returns": "java.util.List<com.acme.orders.Payment>" }
            ]}],
            "schemas": {
                "com.acme.orders.Payment": [
                    { "name": "id", "type": "java.util.UUID", "required": false },
                    { "name": "amount", "type": "long", "required": true },
                    { "name": "status", "type": "com.acme.orders.Status", "required": false },
                    { "name": "receiptUrl", "type": "java.lang.String", "required": false }
                ],
                "com.acme.orders.NewPayment": [
                    { "name": "amount", "type": "double", "required": true },
                    { "name": "status", "type": "com.acme.orders.Status", "required": false }
                ]
            },
            "enums": { "com.acme.orders.Status": ["PENDING", "PAID", "VOID"] }
        })
    }

    fn provider() -> Value {
        json!({
            "routes": [
                { "method": "GET", "path": "/payments/{id}", "params": [{ "name": "id", "in": "path", "type": "java.util.UUID", "required": true }],
                  "body": null, "returns": "com.acme.payments.Payment", "status": 200 },
                { "method": "POST", "path": "/payments", "params": [], "body": "com.acme.payments.CreatePayment",
                  "bodyMedia": "application/json", "returns": "com.acme.payments.Payment", "status": 201 },
                { "method": "POST", "path": "/payments/{id}/refunds", "params": [], "body": null, "returns": "void", "status": 204 },
                { "method": "GET", "path": "/payments", "params": [{ "name": "page", "in": "query", "type": "int", "required": true }],
                  "body": null, "returns": "java.util.List<com.acme.payments.Payment>", "status": 200 }
            ],
            "schemas": {
                "com.acme.payments.Payment": [
                    { "name": "id", "type": "java.util.UUID", "required": false },
                    { "name": "amount", "type": "java.math.BigDecimal", "required": true },
                    { "name": "status", "type": "com.acme.payments.Status", "required": false }
                ],
                "com.acme.payments.CreatePayment": [
                    { "name": "amount", "type": "long", "required": true },
                    { "name": "currency", "type": "java.lang.String", "required": true },
                    { "name": "status", "type": "com.acme.payments.Status", "required": false }
                ]
            },
            "enums": { "com.acme.payments.Status": ["PENDING", "PAID", "REFUNDED"] }
        })
    }

    fn texts(problems: &[Problem]) -> Vec<String> {
        problems.iter().map(|p| format!("{:?} {}: {}", p.level, p.call, p.text)).collect()
    }

    #[test]
    fn breaking_changes_between_marlin_apps_are_errors() {
        let problems = compare(&calls(&consumer(), "payments"), &marlin_routes(&provider()), "payments", "orders");
        let all = texts(&problems);
        let has = |needle: &str| all.iter().any(|t| t.contains(needle));
        // Placeholders match by position, so find's {paymentId} is payments' {id}.
        assert!(!has("Payments.find: it calls"), "{all:#?}");
        // A route that moved, with the nearest one suggested.
        assert!(has("Error Payments.refund: it calls POST /payments/{id}/refund, which payments doesn't serve. Closest: POST /payments/{id}/refunds."), "{all:#?}");
        // A required query parameter the client doesn't send.
        assert!(has("Error Payments.search: GET /payments needs the query parameter page"), "{all:#?}");
        // The body: a required field missing, a number where a whole number is wanted, an enum constant it won't take.
        assert!(has("Error Payments.create: payments needs currency in the body"), "{all:#?}");
        assert!(has("Error Payments.create: the client sends amount as a number, but payments expects a whole number"), "{all:#?}");
        assert!(has("Error Payments.create: the client can send VOID as status, which payments doesn't accept"), "{all:#?}");
        // The answer: an enum constant the client can't read, a field that never arrives, a decimal read as a whole number.
        assert!(has("Error Payments.find: payments can answer REFUNDED in status, which the client's enum doesn't have"), "{all:#?}");
        assert!(has("Warning Payments.find: the client reads receiptUrl, which payments doesn't send"), "{all:#?}");
        assert!(has("Error Payments.find: the client reads amount as a whole number, but payments sends a number"), "{all:#?}");
        assert!(has("Error Payments.search: the client reads [].amount"), "lists are compared item by item: {all:#?}");
    }

    #[test]
    fn openapi_documents_from_any_framework_are_read() {
        let doc = json!({
            "openapi": "3.1.0",
            "paths": {
                "/payments/{id}": {
                    "parameters": [{ "name": "id", "in": "path", "required": true, "schema": { "type": "string" } }],
                    "get": { "responses": { "200": { "content": { "application/json": { "schema": { "$ref": "#/components/schemas/Payment" } } } } } }
                },
                "/payments": {
                    "post": {
                        "parameters": [{ "$ref": "#/components/parameters/Tenant" }],
                        "requestBody": { "required": true, "content": { "application/json": { "schema": {
                            "allOf": [{ "$ref": "#/components/schemas/Money" }, { "type": "object", "properties": { "note": { "type": ["string", "null"] } } }]
                        } } } },
                        "responses": { "201": { "content": { "application/json": { "schema": { "$ref": "#/components/schemas/Payment" } } } } }
                    }
                }
            },
            "components": {
                "parameters": { "Tenant": { "name": "X-Tenant", "in": "header", "required": true, "schema": { "type": "string" } } },
                "schemas": {
                    "Money": { "type": "object", "required": ["amount"], "properties": { "amount": { "type": "integer" } } },
                    "Payment": { "type": "object", "properties": {
                        "id": { "type": "string", "format": "uuid" }, "amount": { "type": "integer" },
                        "status": { "type": "string", "enum": ["PENDING", "PAID"] } } }
                }
            }
        });
        let routes = openapi_routes(&doc);
        assert_eq!(routes.len(), 2);
        let post = routes.iter().find(|r| r.method == "POST").unwrap();
        assert!(post.body_required && post.params.iter().any(|p| p.name == "X-Tenant" && p.required));
        let Some(Ty::Object(fields)) = &post.body else { panic!("{:?}", post.body) };
        assert_eq!(fields.iter().map(|f| (f.name.as_str(), f.required)).collect::<Vec<_>>(), vec![("amount", true), ("note", false)]);

        let problems = compare(&calls(&consumer(), "payments"), &routes, "payments", "orders");
        let all = texts(&problems);
        assert!(all.iter().any(|t| t.contains("Payments.create: POST /payments needs the header parameter X-Tenant")), "{all:#?}");
        assert!(all.iter().any(|t| t.contains("Payments.find: the client reads receiptUrl")), "{all:#?}");
        assert!(!all.iter().any(|t| t.contains("Payments.find: payments can answer")), "PENDING and PAID are both known: {all:#?}");
    }

    #[test]
    fn matching_contracts_have_no_problems() {
        let routes = marlin_routes(&json!({
            "routes": [{ "method": "GET", "path": "/payments/{id}", "params": [], "body": null, "returns": "com.acme.payments.Payment", "status": 200 }],
            "schemas": { "com.acme.payments.Payment": [{ "name": "id", "type": "java.util.UUID", "required": false }] }
        }));
        let consumer = json!({
            "clients": [{ "name": "payments", "interface": "a.Payments", "calls": [
                { "name": "find", "method": "GET", "path": "/payments/{id}", "params": [], "body": null, "returns": "a.Payment" }
            ]}],
            "schemas": { "a.Payment": [{ "name": "id", "type": "java.lang.String", "required": false }] }
        });
        assert!(compare(&calls(&consumer, "payments"), &routes, "payments", "orders").is_empty());
    }

    const SERVED: &str = r#"syntax = "proto3";
package acme.stock.v1;
service Stock {
  rpc Get (ItemRequest) returns (Item);
  rpc Watch (ItemRequest) returns (stream Item);
}
message ItemRequest { string sku = 1; }
message Item {
  reserved 4;
  string sku = 1;
  int64 count = 3;
  repeated string tags = 5;
}
"#;

    fn file(path: &str, text: &str) -> ProtoFile {
        ProtoFile { path: path.into(), proto: crate::proto::parse(text, path).unwrap() }
    }

    fn grpc_meta(serves: &[&str], calls: &[&str]) -> Value {
        json!({ "grpc": {
            "services": serves.iter().map(|s| json!({ "service": s })).collect::<Vec<_>>(),
            "clients": calls.iter().map(|s| json!({ "name": "stock", "service": s })).collect::<Vec<_>>(),
        } })
    }

    fn grpc_texts(client_copy: &str) -> Vec<String> {
        let reports = compare_grpc(&grpc_meta(&[], &["acme.stock.v1.Stock"]), &[file("src/main/proto/acme/stock/v1/stock.proto", client_copy)],
            "orders", &grpc_meta(&["acme.stock.v1.Stock"], &[]), &[file("src/main/proto/stock.proto", SERVED)], "stock");
        assert_eq!(reports.len(), 1);
        reports[0].problems.iter()
            .map(|p| format!("{}: {}: {}", if p.level == Level::Error { "error" } else { "warning" }, p.call, p.text)).collect()
    }

    #[test]
    fn a_matching_proto_copy_has_no_problems() {
        assert!(grpc_texts(SERVED).is_empty());
        // Fully qualified names, a field renamed and a removed field the server reserves are all fine.
        let copy = SERVED.replace("rpc Get (ItemRequest) returns (Item)", "rpc Get (.acme.stock.v1.ItemRequest) returns (acme.stock.v1.Item)")
            .replace("int64 count = 3;", "int64 quantity = 3;\n  string old = 4;");
        assert!(grpc_texts(&copy).is_empty(), "{:?}", grpc_texts(&copy));
    }

    #[test]
    fn breaking_proto_changes_are_errors() {
        let copy = SERVED.replace("rpc Watch (ItemRequest) returns (stream Item);", "rpc Watch (ItemRequest) returns (Item);\n  rpc Delete (ItemRequest) returns (Item);")
            .replace("rpc Get (ItemRequest) returns (Item)", "rpc Get (Item) returns (Item)")
            .replace("int64 count = 3;", "int32 count = 3;")
            .replace("repeated string tags = 5;", "repeated string tags = 6;\n  string colour = 7;");
        let texts = grpc_texts(&copy);
        let has = |needle: &str| assert!(texts.iter().any(|t| t.contains(needle)), "no {needle:?} in {texts:#?}");
        has("error: rpc Get: takes Item in this copy but ItemRequest in stock's. Copy stock's src/main/proto/stock.proto over");
        has("error: rpc Watch: takes one request and answers once in this copy but streams its replies in stock's.");
        has("error: rpc Delete: stock doesn't serve it, so calls answer UNIMPLEMENTED.");
        has("error: message Item: field 3 is `int32 count` in this copy but `int64 count` in stock's");
        has("error: message Item: field `tags` is number 6 in this copy but 5 in stock's");
        has("warning: message Item: field `colour` (7) is gone from stock's copy, and the number isn't reserved there");
        has("Add `reserved 7;` to Item in src/main/proto/stock.proto.");
        assert_eq!(texts.len(), 6, "{texts:#?}");
    }

    #[test]
    fn only_services_one_side_calls_and_the_other_serves_are_compared() {
        let ours = [file("a.proto", SERVED)];
        assert!(compare_grpc(&grpc_meta(&[], &[]), &ours, "orders", &grpc_meta(&["acme.stock.v1.Stock"], &[]), &ours, "stock").is_empty());
        assert!(compare_grpc(&grpc_meta(&[], &["acme.stock.v1.Stock"]), &ours, "orders", &grpc_meta(&[], &[]), &ours, "stock").is_empty());
    }

    #[test]
    fn paths_match_by_shape() {
        assert!(same_path("/a/{id}/b", "/a/{x}/b"));
        assert!(!same_path("/a/{id}/b", "/a/{id}/c"));
        assert!(!same_path("/a", "/a/{id}"));
        assert!(same_path("/a/", "a"));
    }
}
