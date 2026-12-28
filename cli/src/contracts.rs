//! Shared, versioned contract repositories (ADR 0045, phase 4).

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};
use serde_json::{json, Map, Value};

use crate::output::Output;
use crate::project::Project;

const INDEX: &str = "marlin-contracts.yml";

/// Creates the repository folders and starts git when the target is not already a repository.
pub fn init(target: Option<&Path>, force: bool) -> Result<Output> {
    let root = target.map(Path::to_path_buf).unwrap_or(std::env::current_dir().context("cannot read the current folder")?);
    std::fs::create_dir_all(&root).with_context(|| format!("cannot create {}", root.display()))?;
    let index = root.join(INDEX);
    if index.exists() && !force {
        bail!("{} already exists. Keep it, or rerun `marlin contracts init --force` to replace the starter index.", index.display());
    }
    let content = "version: 1\napis: {}\n";
    std::fs::write(&index, content).with_context(|| format!("cannot write {}", index.display()))?;
    let readme = root.join("README.md");
    if !readme.exists() {
        std::fs::write(&readme, "# API contracts\n\nThis repository stores requested and published OpenAPI contracts.\n\nRun `marlin contracts publish --repository <this-folder>` from a backend project.\n")?;
    }
    let initialized = std::process::Command::new("git").args(["rev-parse", "--is-inside-work-tree"]).current_dir(&root).output()
        .is_ok_and(|out| out.status.success());
    if !initialized {
        let out = std::process::Command::new("git").arg("init").current_dir(&root).output().context("couldn't run git init")?;
        if !out.status.success() { bail!("git init failed: {}", String::from_utf8_lossy(&out.stderr).trim()); }
    }
    Ok(Output::new(json!({"repository":root, "index":index, "initializedGit":!initialized}),
        format!("Initialized contracts repository at {}\nCreated {INDEX}\n", root.display())))
}

/// Reads the requested OpenAPI document from `<repo>#<api>`; append `@ref` to pin a branch or tag.
pub fn requested_contract(from: &str) -> Result<String> {
    read_repo_file(from, "requested")
}

pub fn requested_exceptions(from: &str) -> Result<String> {
    read_repo_file(from, "exceptions")
}

/// Reads the published client metadata from `<repo>#<api>`; append `@ref` to pin a branch or tag.
pub fn published_client(from: &str) -> Result<String> {
    read_repo_file(from, "client")
}

fn read_repo_file(from: &str, kind: &str) -> Result<String> {
    let (repository, fragment) = from.split_once('#').ok_or_else(|| anyhow::anyhow!(
        "{from} must name a contracts repository and API as `<repository>#<api>`. Add `#<api>` from marlin-contracts.yml."
    ))?;
    let (api, revision) = fragment.split_once('@').map_or((fragment, None), |(api, rev)| (api, Some(rev)));
    if api.is_empty() || api.contains('/') || revision.is_some_and(str::is_empty) {
        bail!("{from} must use `<repository>#<api>` or `<repository>#<api>@<branch-or-tag>`. Check the API name in marlin-contracts.yml.");
    }
    let local = Path::new(repository).is_dir();
    let temp = if local { None } else {
        let root = std::env::temp_dir().join(format!("marlin-contracts-{}-{}", std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos()));
        let mut command = std::process::Command::new("git");
        command.args(["clone", "--quiet", "--depth", "1"]);
        if let Some(revision) = revision { command.args(["--branch", revision]); }
        let output = command.arg(repository).arg(&root).output().context("couldn't run git clone. Install git, or use a local contracts repository.")?;
        if !output.status.success() { bail!("couldn't clone contracts repository {repository}: {}", String::from_utf8_lossy(&output.stderr).trim()); }
        Some(root)
    };
    let root = temp.as_deref().unwrap_or_else(|| Path::new(repository));
    let result = (|| {
        let index_path = root.join(INDEX);
        let index_text = if let Some(revision) = revision {
            git_show(root, revision, INDEX)?
        } else { std::fs::read_to_string(&index_path).with_context(|| format!("{} has no {INDEX}. Run `marlin contracts init` there.", root.display()))? };
        let index: serde_yaml::Value = serde_yaml::from_str(&index_text).context("marlin-contracts.yml isn't valid YAML")?;
        let api_config = index.get("apis").and_then(|apis| apis.get(api)).ok_or_else(|| anyhow::anyhow!(
            "{api} isn't listed in {}. Use an API name from its `apis` map.", index_path.display()
        ))?;
        let relative = match kind {
            "requested" => api_config.get("requested").and_then(serde_yaml::Value::as_str)
                .map(str::to_string).unwrap_or_else(|| format!("{api}/requested/api-contract.yaml")),
            "exceptions" => {
                let requested = api_config.get("requested").and_then(serde_yaml::Value::as_str)
                    .map(str::to_string).unwrap_or_else(|| format!("{api}/requested/api-contract.yaml"));
                Path::new(&requested).parent().unwrap_or_else(|| Path::new("")).join("contract-exceptions.yaml").to_string_lossy().to_string()
            }
            _ => api_config.get("published").and_then(serde_yaml::Value::as_str)
                .map(|dir| format!("{}/client.json", dir.trim_end_matches('/')))
                .unwrap_or_else(|| format!("{api}/published/client.json")),
        };
        let file = if let Some(revision) = revision {
            match git_show(root, revision, &relative) {
                Ok(text) => text,
                Err(_) if kind == "exceptions" => String::new(),
                Err(error) => return Err(error),
            }
        } else {
            match std::fs::read_to_string(root.join(&relative)) {
                Ok(text) => text,
                Err(_) if kind == "exceptions" => String::new(),
                Err(error) => return Err(error).with_context(|| format!("{} doesn't exist. Publish the API or add the requested contract, then retry.", root.join(&relative).display())),
            }
        };
        Ok(file)
    })();
    if let Some(temp) = temp { let _ = std::fs::remove_dir_all(temp); }
    result
}

fn git_show(root: &Path, revision: &str, file: &str) -> Result<String> {
    let spec = format!("{revision}:{file}");
    let output = std::process::Command::new("git").arg("-C").arg(root).args(["show", &spec]).output()
        .with_context(|| format!("couldn't read {file} at {revision} with git"))?;
    if !output.status.success() { bail!("git has no {file} at {revision}: {}", String::from_utf8_lossy(&output.stderr).trim()); }
    String::from_utf8(output.stdout).context("contracts file isn't UTF-8")
}

/// Publishes a compiled app's API metadata, OpenAPI document and single-file TypeScript client.
pub fn publish(project: &Project, repository: Option<&str>, version: Option<&str>, breaking: Option<&str>) -> Result<Output> {
    if breaking.is_some_and(|reason| reason.trim().is_empty()) {
        bail!("--breaking needs a reason. Say why this version intentionally changes or removes a published contract.");
    }
    if breaking.is_some() && version.is_none() {
        bail!("--breaking needs --version so the reason is recorded against a release. Pass `--version <version>`. ");
    }
    let repository = repository.map(PathBuf::from).or_else(|| configured_repository(project))
        .ok_or_else(|| anyhow::anyhow!("no contracts repository is configured. Pass `--repository <folder>` or add `contracts.repository` to marlin.yml."))?;
    let root = if repository.is_absolute() { repository } else { project.root.join(repository) };
    if !root.join(INDEX).is_file() {
        bail!("{} has no {INDEX}. Run `marlin contracts init` there, or pass the contracts repository folder.", root.display());
    }
    let meta = crate::metadata::compiled(project, "publish", "marlin contracts publish")?;
    let openapi = openapi(project, &meta);
    let version = version.map(str::to_string).unwrap_or_else(|| project_version(project));
    let openapi = with_version(openapi, &version);
    let api = crate::names::kebab(&project.name);
    let api_root = root.join(&api);
    let requested = api_root.join("requested/api-contract.yaml");
    let published = api_root.join("published");
    let clients = api_root.join("clients/ts");
    let old_path = published.join("openapi.json");
    if old_path.is_file() && breaking.is_none() {
        let old: Value = serde_json::from_slice(&std::fs::read(&old_path)?).context("published/openapi.json isn't valid JSON")?;
        let changes = breaking_changes(&old, &openapi);
        if !changes.is_empty() {
            bail!("this publish breaks the API:\n  {}\nPass `--breaking \"<reason>\" --version <version>` after reviewing the change.", changes.join("\n  "));
        }
    }
    let client = crate::tsclient::generate_single(&meta, &project.name, crate::tsclient::Bindings::default())?;
    let openapi_text = serde_json::to_string_pretty(&openapi)? + "\n";
    let metadata_text = serde_json::to_string_pretty(&meta)? + "\n";
    let client_path = clients.join("api.ts");
    let changes_path = api_root.join("CHANGES.md");
    let change_line = breaking.map(|reason| format!("\n## {version}\n\nBreaking change: {reason}\n"))
        .unwrap_or_else(|| format!("\n## {version}\n\nPublished from {}.\n", project.name));
    let mut changes = std::fs::read_to_string(&changes_path).unwrap_or_else(|_| format!("# {} API changes\n", project.name));
    if !changes.contains(&format!("## {version}")) { changes.push_str(&change_line); }
    let writes = [
        (published.join("openapi.json"), openapi_text),
        (published.join("client.json"), metadata_text),
        (client_path.clone(), client),
        (changes_path.clone(), changes),
    ];
    for (path, content) in &writes {
        if let Some(parent) = path.parent() { std::fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?; }
        std::fs::write(path, content).with_context(|| format!("cannot publish {}", path.display()))?;
    }
    ensure_api_entry(&root.join(INDEX), &api, &project.name)?;
    let contract_hint = if requested.is_file() { format!("Requested contract kept at {}", requested.display()) }
        else { format!("Add the frontend request at {}", requested.display()) };
    Ok(Output::new(json!({"api":api, "version":version, "repository":root, "files":writes.iter().map(|(p,_)|p).collect::<Vec<_>>(), "requested":requested}),
        format!("Published {} API v{version} to {}\n{}\n", project.name, root.display(), contract_hint)))
}

fn configured_repository(project: &Project) -> Option<PathBuf> {
    let text = std::fs::read_to_string(project.root.join("marlin.yml")).ok()?;
    crate::yaml::flatten(&text).get("contracts.repository").filter(|s| !s.is_empty()).map(PathBuf::from)
}

fn project_version(project: &Project) -> String {
    let config = std::fs::read_to_string(project.resources().join("application.yml")).unwrap_or_default();
    if let Some(version) = crate::yaml::flatten(&config).get("app.version") { return version.clone(); }
    std::fs::read_to_string(project.root.join("gradle.properties")).unwrap_or_default().lines()
        .find_map(|line| line.strip_prefix("version=").map(str::trim).filter(|v| !v.is_empty()).map(str::to_string))
        .unwrap_or_else(|| "0.1.0".into())
}

fn with_version(mut doc: Value, version: &str) -> Value {
    if let Some(info) = doc.get_mut("info").and_then(Value::as_object_mut) { info.insert("version".into(), json!(version)); }
    doc
}

/// A route's success responses: every status a `Response<T>` route lists (ADR 0075), or the one
/// status of any other route, each with the body's schema unless the status has no body.
fn responses(meta: &Value, route: &Value) -> Map<String, Value> {
    let statuses: Vec<u64> = match route["statuses"].as_array() {
        Some(listed) if route["response"] == true => listed.iter().filter_map(Value::as_u64).collect(),
        _ => vec![route["status"].as_u64().unwrap_or(200)],
    };
    let mut responses = Map::new();
    for status in statuses {
        let mut response = json!({"description":"Generated from Black Marlin route metadata"});
        let has_body = status != 204 && status != 304 && !(300..400).contains(&status);
        if let (Some(returns), true) = (route["returns"].as_str(), has_body) {
            response["content"] = json!({"application/json":{"schema":java_schema(meta,returns)}});
        }
        responses.insert(status.to_string(), response);
    }
    responses
}

fn openapi(project: &Project, meta: &Value) -> Value {
    let prefix = crate::metadata::global_prefix(project);
    let mut paths = Map::new();
    for route in meta["routes"].as_array().into_iter().flatten() {
        let method = route["method"].as_str().unwrap_or("GET").to_lowercase();
        let path = format!("{prefix}{}", route["path"].as_str().unwrap_or("/"));
        let mut operation = Map::new();
        operation.insert("operationId".into(), json!(route["handler"].as_str().unwrap_or("route").rsplit('#').next().unwrap_or("route")));
        let mut parameters = Vec::new();
        for p in route["params"].as_array().into_iter().flatten() {
            parameters.push(json!({"name":p["name"], "in":p["in"], "required":p["required"], "schema":java_schema(meta,p["type"].as_str().unwrap_or(""))}));
        }
        if !parameters.is_empty() { operation.insert("parameters".into(), json!(parameters)); }
        if let Some(body) = route["body"].as_str() {
            operation.insert("requestBody".into(), json!({"required":true,"content":{"application/json":{"schema":java_schema(meta,body)}}}));
        }
        operation.insert("responses".into(), Value::Object(responses(meta, route)));
        let access = &route["access"];
        if access["public"] == true { operation.insert("security".into(), json!([])); }
        else { operation.insert("security".into(), json!([{"bearerAuth":[]}])) ; }
        if access["roles"].is_array() && !access["roles"].as_array().unwrap().is_empty() { operation.insert("x-marlin-roles".into(), access["roles"].clone()); }
        if access["permissions"].is_array() && !access["permissions"].as_array().unwrap().is_empty() { operation.insert("x-marlin-permissions".into(), access["permissions"].clone()); }
        // Routes relying on the root module's @Authenticated (ADR 0034) say so, for review.
        if access["from"] == "app default" { operation.insert("x-marlin-access-from".into(), json!("app default")); }
        paths.entry(path).or_insert_with(|| json!({}))[method] = Value::Object(operation);
    }
    let mut schemas = Map::new();
    for (fqn, fields) in meta["schemas"].as_object().into_iter().flatten() {
        let name = fqn.rsplit('.').next().unwrap_or(fqn);
        let mut properties = Map::new();
        let mut required = Vec::new();
        for field in fields.as_array().into_iter().flatten() {
            let key = field["name"].as_str().unwrap_or_default();
            properties.insert(key.into(), java_schema(meta, field["type"].as_str().unwrap_or("")));
            if field["required"] == true { required.push(key.to_string()); }
        }
        let mut schema = json!({"type":"object", "properties":properties});
        if !required.is_empty() { schema["required"] = json!(required); }
        schemas.insert(name.into(), schema);
    }
    json!({"openapi":"3.1.0", "info":{"title":project.name,"version":"0.1.0"}, "paths":paths,
        "components":{"securitySchemes":{"bearerAuth":{"type":"http","scheme":"bearer"}},"schemas":schemas}})
}

fn java_schema(meta: &Value, ty: &str) -> Value {
    let (raw, args) = crate::testgen::split_type(ty);
    let simple = raw.rsplit('.').next().unwrap_or(&raw);
    if meta["enums"][&raw].is_array() {
        return json!({"type":"string", "enum":meta["enums"][&raw]});
    }
    match raw.as_str() {
        "java.lang.String" | "java.lang.CharSequence" | "java.util.UUID" | "java.time.Instant" | "java.time.LocalDate" | "java.time.LocalDateTime" => {
            let format = match raw.as_str() { "java.util.UUID" => "uuid", "java.time.Instant" | "java.time.LocalDateTime" => "date-time", "java.time.LocalDate" => "date", _ => "" };
            if format.is_empty() { json!({"type":"string"}) } else { json!({"type":"string","format":format}) }
        }
        "int" | "java.lang.Integer" | "long" | "java.lang.Long" | "short" | "java.lang.Short" => json!({"type":"integer"}),
        "double" | "java.lang.Double" | "float" | "java.lang.Float" | "java.math.BigDecimal" => json!({"type":"number"}),
        "boolean" | "java.lang.Boolean" => json!({"type":"boolean"}),
        "dev.blackmarlin.money.Money" => json!({"type":"object", "required":["amount","currency"], "properties":{
            "amount":{"type":"string", "pattern":"^-?[0-9]+(\\.[0-9]+)?$"}, "currency":{"type":"string"}}}),
        "dev.blackmarlin.money.Currency" => json!({"type":"string"}),
        "java.util.List" | "java.util.Set" | "java.util.Collection" => json!({"type":"array", "items":java_schema(meta,args.first().map(String::as_str).unwrap_or("java.lang.Object"))}),
        _ if meta["schemas"][&raw].is_array() => json!({"$ref":format!("#/components/schemas/{simple}")}),
        _ => json!({"type":"object"}),
    }
}

fn breaking_changes(old: &Value, new: &Value) -> Vec<String> {
    let mut changes = Vec::new();
    for (path, item) in old["paths"].as_object().into_iter().flatten() {
        for method in ["get", "post", "put", "patch", "delete"] {
            let Some(old_operation) = item.get(method) else { continue };
            let Some(new_operation) = new["paths"][path].get(method) else {
                changes.push(format!("removed {method} {}", path));
                continue;
            };
            let old_params = old_operation["parameters"].as_array().cloned().unwrap_or_default();
            let new_params = new_operation["parameters"].as_array().cloned().unwrap_or_default();
            for parameter in &new_params {
                if parameter["required"] != true { continue; }
                let name = parameter["name"].as_str().unwrap_or_default();
                let location = parameter["in"].as_str().unwrap_or_default();
                if !old_params.iter().any(|old| old["name"] == name && old["in"] == location && old["required"] == true) {
                    changes.push(format!("made {method} {path} parameter {name} required"));
                }
            }
            if old_operation["requestBody"]["required"] != true && new_operation["requestBody"]["required"] == true {
                changes.push(format!("made the {method} {path} request body required"));
            }
            let old_success = success_response(old_operation);
            let new_success = success_response(new_operation);
            if old_success.is_some() && new_success.is_none() { changes.push(format!("removed the success response from {method} {path}")); }
            if let (Some(old_schema), Some(new_schema)) = (old_success, new_success) {
                compare_schema_breaking(old_schema, new_schema, &format!("{method} {path}"), &mut changes);
            }
        }
    }
    for (name, schema) in old["components"]["schemas"].as_object().into_iter().flatten() {
        let Some(new_schema) = new["components"]["schemas"].get(name) else {
            changes.push(format!("removed schema {name}"));
            continue;
        };
        let old_required: Vec<&str> = schema["required"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
        let new_required: Vec<&str> = new_schema["required"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
        for field in new_required.iter().filter(|f| !old_required.contains(f)) { changes.push(format!("made {name}.{field} required")); }
        for (field, old_type) in schema["properties"].as_object().into_iter().flatten() {
            let Some(new_type) = new_schema["properties"].get(field) else {
                changes.push(format!("removed {name}.{field}"));
                continue;
            };
            compare_schema_breaking(old_type, new_type, &format!("{name}.{field}"), &mut changes);
        }
    }
    changes.sort();
    changes.dedup();
    changes
}

fn success_response(operation: &Value) -> Option<&Value> {
    operation["responses"].as_object()?.iter().filter(|(status, _)| status.starts_with('2'))
        .min_by_key(|(status, _)| status.parse::<u16>().unwrap_or(u16::MAX)).map(|(_, response)| &response["content"]["application/json"]["schema"])
}

fn compare_schema_breaking(old: &Value, new: &Value, at: &str, changes: &mut Vec<String>) {
    for key in ["type", "format", "$ref"] {
        if old.get(key).is_some() && new.get(key) != old.get(key) { changes.push(format!("changed type or format for {at}")); return; }
    }
    if let (Some(old_enum), Some(new_enum)) = (old["enum"].as_array(), new["enum"].as_array()) {
        if old_enum.iter().any(|value| !new_enum.contains(value)) { changes.push(format!("removed an enum value from {at}")); }
    }
    for key in ["minLength", "minItems", "minimum", "exclusiveMinimum"] {
        if new[key].as_f64().zip(old[key].as_f64()).is_some_and(|(new, old)| new > old) {
            changes.push(format!("tightened {key} for {at}"));
        }
    }
    for key in ["maxLength", "maxItems", "maximum", "exclusiveMaximum"] {
        if new[key].as_f64().zip(old[key].as_f64()).is_some_and(|(new, old)| new < old) {
            changes.push(format!("tightened {key} for {at}"));
        }
    }
}

fn ensure_api_entry(index: &Path, api: &str, app: &str) -> Result<()> {
    let text = std::fs::read_to_string(index).with_context(|| format!("cannot read {}", index.display()))?;
    if text.lines().any(|line| line.trim_start().starts_with(&format!("{api}:"))) { return Ok(()); }
    let mut next = text.trim_end().to_string();
    if next == "version: 1\napis: {}" { next = "version: 1\napis:".into(); }
    next.push_str(&format!("\n  {api}:\n    owner: \"{app}\"\n    requested: {api}/requested/api-contract.yaml\n    published: {api}/published\n    client: {api}/clients/ts/api.ts\n"));
    std::fs::write(index, format!("{next}\n")).with_context(|| format!("cannot update {}", index.display()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn repository_refs_read_requested_and_published_contracts_from_a_git_ref() {
        let root = std::env::temp_dir().join(format!("marlin-contract-repo-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        init(Some(&root), false).unwrap();
        ensure_api_entry(&root.join(INDEX), "orders-api", "orders").unwrap();
        let requested = root.join("orders-api/requested/api-contract.yaml");
        let published = root.join("orders-api/published/client.json");
        std::fs::create_dir_all(requested.parent().unwrap()).unwrap();
        std::fs::create_dir_all(published.parent().unwrap()).unwrap();
        std::fs::write(&requested, "openapi: 3.1.0\ninfo: {title: Orders, version: '1'}\npaths: {}\n").unwrap();
        std::fs::write(&published, "{\"app\":\"orders\",\"routes\":[]}").unwrap();
        let live_requested = requested_contract(&format!("{}#orders-api", root.display())).unwrap();
        let live_client = published_client(&format!("{}#orders-api", root.display())).unwrap();
        assert!(live_requested.contains("openapi: 3.1.0"));
        assert!(live_client.contains("\"routes\":[]"));
        let git = std::process::Command::new("git").arg("-C").arg(&root).args(["add", "."]).status().unwrap();
        assert!(git.success());
        let commit = std::process::Command::new("git").arg("-C").arg(&root)
            .args(["-c", "user.name=Marlin Tests", "-c", "user.email=tests@localhost", "commit", "-m", "contract"])
            .status().unwrap();
        assert!(commit.success());
        let tag = std::process::Command::new("git").arg("-C").arg(&root).args(["tag", "v1"]).status().unwrap();
        assert!(tag.success());
        std::fs::write(&published, "{\"app\":\"changed\",\"routes\":[]}").unwrap();
        let pinned = published_client(&format!("{}#orders-api@v1", root.display())).unwrap();
        assert!(pinned.contains("\"app\":\"orders\""), "{pinned}");
        let _ = std::fs::remove_dir_all(root);
    }

    #[test]
    fn a_response_route_documents_every_status_it_lists() {
        let meta = json!({"schemas":{}, "enums":{}});
        let route = json!({"returns":"shop.Import", "status":200, "statuses":[200, 202, 303], "response":true});
        let listed = responses(&meta, &route);
        assert_eq!(listed.keys().cloned().collect::<Vec<_>>(), vec!["200", "202", "303"]);
        assert!(listed["202"]["content"].is_object());
        assert!(listed["303"].get("content").is_none(), "a redirect has no body");
        let plain = json!({"returns":"shop.Import", "status":201, "statuses":[201, 202]});
        assert_eq!(responses(&meta, &plain).keys().cloned().collect::<Vec<_>>(), vec!["201"]);
    }

    #[test]
    fn breaking_changes_report_removed_routes_and_fields_and_new_required_fields() {
        let old = json!({"paths":{"/orders":{"get":{}}},"components":{"schemas":{"Order":{"type":"object","required":["id","status"],"properties":{"id":{"type":"string"},"status":{"type":"string"},"note":{"type":"string"}}}}}});
        let new = json!({"paths":{},"components":{"schemas":{"Order":{"type":"object","required":["id","status","total"],"properties":{"id":{"type":"string"},"status":{"type":"integer"}}}}}});
        let changes = breaking_changes(&old, &new);
        assert!(changes.iter().any(|change| change.contains("removed get /orders")), "{changes:?}");
        assert!(changes.iter().any(|change| change.contains("made Order.total required")), "{changes:?}");
        assert!(changes.iter().any(|change| change.contains("changed type")), "{changes:?}");
        assert!(changes.iter().any(|change| change.contains("removed Order.note")), "{changes:?}");
    }
}
