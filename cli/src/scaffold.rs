//! `marlin scaffold --from`: creates a Black Marlin API from an OpenAPI 3.1 contract (ADR 0045).

use std::collections::{BTreeMap, BTreeSet};
use std::path::{Path, PathBuf};

use anyhow::{Context, Result, bail};
use serde_json::{Value, json};

use crate::arch::Role;
use crate::contract;
use crate::names;
use crate::output::Output;
use crate::project::Project;

#[derive(Clone)]
struct Operation {
    method: String,
    path: String,
    id: String,
    params: Vec<Parameter>,
    body: Option<Value>,
    form: bool,
    response: Option<Value>,
    status: u16,
    public: bool,
    roles: Vec<String>,
    permissions: Vec<String>,
    example: Option<String>,
}

#[derive(Clone)]
struct Parameter {
    name: String,
    java_name: String,
    location: String,
    schema: Value,
    required: bool,
}

#[derive(Clone)]
struct Resource {
    path: String,
    name: String,
    plural: String,
    entity: String,
    schema: Value,
    children: Vec<ChildResource>,
    operations: Vec<Operation>,
}

#[derive(Clone)]
struct ChildResource {
    field: String,
    name: String,
    entity: String,
    table: String,
    schema: Value,
}

type Files = BTreeMap<PathBuf, String>;

/// Generates contract-backed modules and files. Existing files are always kept; a changed expected
/// file is reported for manual review on subsequent runs.
pub fn run(project: &Project, from: &str, dry_run: bool) -> Result<Output> {
    let mut doc = contract::read_contract(from)?;
    let lint = contract::lint(from)?;
    if lint.failed {
        bail!(
            "the requested contract has lint errors. Fix them with `marlin contract lint {from}` before scaffolding."
        );
    }

    normalize_component_schemas(&mut doc);

    let operations = operations(&doc);
    if operations.is_empty() {
        bail!(
            "{from} contains no HTTP operations. Add routes under `paths`, then run `marlin scaffold --from {from}` again."
        );
    }
    let resources = resources(&doc, &operations);
    let needs_data = !resources.is_empty();
    let uses_data = std::fs::read_to_string(project.root.join("build.gradle.kts"))
        .is_ok_and(|text| text.contains("dev.blackmarlin:marlin-data"));
    let capability = if needs_data && !uses_data {
        Some(crate::capabilities::add(project, "postgres", dry_run)?)
    } else {
        None
    };

    let mut files = Files::new();
    let (database_module, database_import) = if needs_data {
        let mut database_files = Vec::new();
        let result = crate::capabilities::database_module(project, &mut database_files);
        for (path, source) in database_files {
            files.insert(path, source);
        }
        result
    } else {
        (String::new(), String::new())
    };
    let mut registrations = Vec::<(PathBuf, String, String)>::new();
    let mut notes = Vec::new();
    // An x-marlin-references hint becomes a foreign key only when its target is a CRUD resource here.
    for resource in &resources {
        for (wire, schema) in resource.schema["properties"]
            .as_object()
            .into_iter()
            .flatten()
        {
            let explicit = schema["x-marlin-references"]
                .as_str()
                .or_else(|| schema["x-marlin"].get("references").and_then(Value::as_str));
            if let Some(target) = explicit {
                if referenced_resource(wire, schema, &resources).is_none() {
                    notes.push(format!(
                        "{}.{wire} references {target}, which isn't a create/read/update/delete resource in this contract, so no foreign key was generated. Add the foreign key in a migration once {target} has a table.",
                        resource.entity
                    ));
                }
            }
        }
    }
    for resource in &resources {
        add_resource(
            project,
            &doc,
            resource,
            &resources,
            &database_module,
            &database_import,
            &mut files,
            &mut registrations,
        )?;
    }
    if !resources.is_empty() {
        let migration_dir = project.resources().join("db/migration");
        let mut constraints = Vec::new();
        let mut sql =
            String::from("-- Generated from the OpenAPI contract. Review before applying.\n");
        for resource in &resources {
            sql.push_str(&migration(&doc, resource, &resources, &mut constraints));
        }
        if !constraints.is_empty() {
            sql.push('\n');
            sql.push_str(&constraints.join("\n"));
            sql.push('\n');
        }
        let mut previous = Vec::new();
        if let Ok(entries) = std::fs::read_dir(&migration_dir) {
            let mut paths = entries
                .flatten()
                .map(|entry| entry.path())
                .filter(|path| {
                    path.file_name().is_some_and(|name| {
                        name.to_string_lossy().ends_with("__contract_resources.sql")
                    })
                })
                .collect::<Vec<_>>();
            paths.sort();
            for path in paths {
                if let Ok(content) = std::fs::read_to_string(path) {
                    previous.push(content);
                }
            }
        }
        let existing_sql = previous.join("\n");
        let (delta, migration_notes) = migration_delta(&existing_sql, &sql);
        notes.extend(migration_notes);
        if !delta.is_empty() {
            let version = crate::generate::next_migration_version(&migration_dir);
            let content = if previous.is_empty() {
                sql
            } else {
                format!(
                    "-- Additions from the OpenAPI contract. Review before applying.\n{}\n",
                    delta.join("\n")
                )
            };
            files.insert(
                migration_dir.join(format!("V{version}__contract_resources.sql")),
                content,
            );
        }
    }

    let mut groups: BTreeMap<String, Vec<Operation>> = BTreeMap::new();
    for operation in &operations {
        let root = route_root(&operation.path);
        groups.entry(root).or_default().push(operation.clone());
    }
    for (root, group) in groups {
        let Some(resource) = resources.iter().find(|r| r.path == root) else {
            add_controller(project, &doc, &root, &group, &mut files, &mut registrations)?;
            continue;
        };
        let custom: Vec<Operation> = group
            .into_iter()
            .filter(|op| !is_crud(resource, op))
            .collect();
        if !custom.is_empty() {
            add_custom_methods(project, &doc, resource, &custom, &mut files)?;
        }
    }

    let conflicts: Vec<String> = files
        .iter()
        .filter_map(|(path, expected)| {
            std::fs::read_to_string(path)
                .ok()
                .filter(|actual| actual != expected)
                .map(|_| project.relative(path))
        })
        .collect();
    let creates: Vec<String> = files
        .iter()
        .filter(|(path, _)| !path.exists())
        .map(|(p, _)| project.relative(p))
        .collect();
    let same: Vec<String> = files
        .iter()
        .filter(|(path, expected)| {
            std::fs::read_to_string(path).ok().as_deref() == Some(expected.as_str())
        })
        .map(|(p, _)| project.relative(p))
        .collect();

    if !dry_run {
        for (path, content) in &files {
            if path.exists() {
                continue;
            }
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent)
                    .with_context(|| format!("cannot create {}", parent.display()))?;
            }
            std::fs::write(path, content)
                .with_context(|| format!("cannot write {}", path.display()))?;
        }
        for (module_file, class, fqn) in &registrations {
            if !module_file.exists() {
                notes.push(format!(
                    "no module at {}; add {class} to AppModule imports",
                    project.relative(module_file)
                ));
                continue;
            }
            let source = std::fs::read_to_string(module_file)
                .with_context(|| format!("cannot read {}", module_file.display()))?;
            let package = source
                .lines()
                .find_map(|line| {
                    line.trim()
                        .strip_prefix("package ")
                        .map(|p| p.trim_end_matches(';').trim().to_string())
                })
                .unwrap_or_default();
            if let Some(updated) =
                crate::generate::register(&source, "imports", class, fqn, &package)?
            {
                std::fs::write(module_file, updated)
                    .with_context(|| format!("cannot update {}", module_file.display()))?;
            }
        }
    }

    let mut text = String::new();
    for path in &creates {
        text.push_str(&format!(
            "{} {path}\n",
            if dry_run { "Would create" } else { "Created" }
        ));
    }
    for path in &same {
        text.push_str(&format!("Kept {path}: already matches the contract\n"));
    }
    for path in &conflicts {
        text.push_str(&format!(
            "Kept {path}: it differs from the contract; review and update it manually\n"
        ));
    }
    if let Some(add) = &capability {
        if let Some(changed) = add.json["changed"].as_array() {
            for path in changed {
                if let Some(path) = path.as_str() {
                    text.push_str(&format!(
                        "{} {path} (Postgres capability)\n",
                        if dry_run { "Would update" } else { "Updated" }
                    ));
                }
            }
        }
    }
    for note in &notes {
        text.push_str(&format!("Note: {note}\n"));
    }
    text.push_str(&format!(
        "Scaffolded {} route{} and {} data resource{} from {}.\n",
        operations.len(),
        if operations.len() == 1 { "" } else { "s" },
        resources.len(),
        if resources.len() == 1 { "" } else { "s" },
        from
    ));
    if needs_data {
        text.push_str("Review the migration, then run `marlin db sync` so the build checks entities against the schema snapshot.\n");
    }
    let output = Output::new(
        json!({
            "from": from,
            "routes": operations.len(),
            "resources": resources.iter().map(|r| json!({"name":r.name, "path":r.path, "schema":r.entity})).collect::<Vec<_>>(),
            "created": creates,
            "kept": same,
            "conflicts": conflicts,
            "dryRun": dry_run,
        }),
        text,
    );
    Ok(if conflicts.is_empty() {
        output
    } else {
        output.failing()
    })
}

fn operations(doc: &Value) -> Vec<Operation> {
    let mut out = Vec::new();
    for (path, item) in doc["paths"].as_object().into_iter().flatten() {
        let shared = item["parameters"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|p| resolve_document_ref(doc, p))
            .collect::<Vec<_>>();
        for method in ["get", "post", "put", "patch", "delete"] {
            let Some(op) = item.get(method).filter(|v| v.is_object()) else {
                continue;
            };
            let mut params = Vec::new();
            for p in shared.iter().chain(
                op["parameters"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .map(|p| resolve_document_ref(doc, p))
                    .collect::<Vec<_>>()
                    .iter(),
            ) {
                let Some(name) = p["name"].as_str() else {
                    continue;
                };
                let location = p["in"].as_str().unwrap_or("query").to_string();
                params.retain(|old: &Parameter| !(old.name == name && old.location == location));
                params.push(Parameter {
                    name: name.to_string(),
                    java_name: java_ident(name),
                    location,
                    schema: p.get("schema").cloned().unwrap_or(Value::Null),
                    required: p["required"].as_bool().unwrap_or(p["in"] == "path"),
                });
            }
            let request = resolve_document_ref(doc, &op["requestBody"]);
            let content = request["content"].as_object();
            let request_schema = content
                .and_then(|content| {
                    content.get("application/json").or_else(|| {
                        content
                            .iter()
                            .find(|(k, _)| k.ends_with("+json"))
                            .map(|(_, v)| v)
                    })
                })
                .map(|v| v["schema"].clone());
            let form_schema = content
                .and_then(|content| {
                    content
                        .get("multipart/form-data")
                        .or_else(|| content.get("application/x-www-form-urlencoded"))
                })
                .map(|media| media["schema"].clone());
            let is_form = request_schema.is_none() && form_schema.is_some();
            let request_schema = request_schema.or(form_schema);
            let mut responses: Vec<(&String, &Value)> = op["responses"]
                .as_object()
                .into_iter()
                .flatten()
                .filter(|(code, _)| code.starts_with('2'))
                .collect();
            responses.sort_by_key(|(code, _)| code.parse::<u16>().unwrap_or(999));
            let (status, response, example) = responses
                .first()
                .map(|(code, response)| {
                    let response = resolve_document_ref(doc, response);
                    let code = code.parse::<u16>().unwrap_or(200);
                    let content = response["content"]
                        .as_object()
                        .and_then(|content| {
                            content.get("application/json").or_else(|| {
                                content
                                    .iter()
                                    .find(|(media, _)| media.ends_with("+json"))
                                    .map(|(_, v)| v)
                            })
                        })
                        .cloned()
                        .unwrap_or(Value::Null);
                    let schema = content.get("schema").cloned();
                    let sample = content
                        .get("example")
                        .and_then(|v| serde_json::to_string(v).ok())
                        .or_else(|| {
                            content["examples"]
                                .as_object()
                                .and_then(|m| m.values().next())
                                .and_then(|v| v.get("value"))
                                .and_then(|v| serde_json::to_string(v).ok())
                        });
                    (code, schema, sample)
                })
                .unwrap_or((204, None, None));
            let security = op.get("security").or_else(|| doc.get("security"));
            let public = security.is_some_and(|s| s.as_array().is_some_and(Vec::is_empty));
            let roles = string_list(&op["x-marlin-roles"])
                .or_else(|| string_list(&op["x-marlin"]["roles"]))
                .unwrap_or_default();
            let permissions = string_list(&op["x-marlin-permissions"])
                .or_else(|| string_list(&op["x-marlin"]["permissions"]))
                .unwrap_or_default();
            let id = op["operationId"]
                .as_str()
                .map(str::to_string)
                .unwrap_or_else(|| default_operation_name(method, path));
            out.push(Operation {
                method: method.to_uppercase(),
                path: path.clone(),
                id,
                params,
                body: request_schema,
                form: is_form,
                response,
                status,
                public,
                roles,
                permissions,
                example,
            });
        }
    }
    out
}

fn resolve_document_ref(doc: &Value, value: &Value) -> Value {
    let Some(reference) = value["$ref"]
        .as_str()
        .and_then(|reference| reference.strip_prefix("#/"))
    else {
        return value.clone();
    };
    reference
        .split('/')
        .fold(doc, |current, key| &current[key])
        .clone()
}

fn string_list(value: &Value) -> Option<Vec<String>> {
    value.as_array().map(|items| {
        items
            .iter()
            .filter_map(Value::as_str)
            .map(str::to_string)
            .collect()
    })
}

fn default_operation_name(method: &str, path: &str) -> String {
    let words = path
        .split('/')
        .filter(|s| !s.is_empty() && !s.starts_with('{'))
        .collect::<Vec<_>>()
        .join("-");
    let base = if words.is_empty() { "root" } else { &words };
    format!("{}{}", method.to_lowercase(), names::pascal(base))
}

fn route_root(path: &str) -> String {
    let first = path
        .split('/')
        .filter(|s| !s.is_empty())
        .find(|s| !s.starts_with('{'))
        .unwrap_or("root");
    format!("/{first}")
}

fn resources(doc: &Value, ops: &[Operation]) -> Vec<Resource> {
    let mut out = Vec::new();
    for (path, item) in doc["paths"].as_object().into_iter().flatten() {
        if path.contains('{') {
            continue;
        }
        let Some(get) = item.get("get") else { continue };
        let response = get["responses"]
            .as_object()
            .into_iter()
            .flatten()
            .find(|(code, _)| code.starts_with('2'))
            .map(|(_, r)| &r["content"]["application/json"]["schema"]);
        let Some(schema) = response.and_then(|s| collection_item(doc, s)) else {
            continue;
        };
        let Some(name) = schema["$ref"].as_str().and_then(|r| r.rsplit('/').next()) else {
            continue;
        };
        let Some(definition) = doc["components"]["schemas"].get(name) else {
            continue;
        };
        if definition["type"] != "object" || !definition["properties"].is_object() {
            continue;
        }
        let leaf = path
            .split('/')
            .filter(|s| !s.is_empty())
            .last()
            .unwrap_or("resources");
        let singular = names::singular(leaf);
        let plural = names::pascal(leaf);
        let resource_ops = ops
            .iter()
            .filter(|o| o.path == *path || o.path.starts_with(&format!("{path}/{{")))
            .cloned()
            .collect();
        let mut children = Vec::new();
        for (field, field_schema) in definition["properties"].as_object().into_iter().flatten() {
            if field_schema["type"] != "array" {
                continue;
            }
            let Some(item_name) = field_schema["items"]["$ref"]
                .as_str()
                .and_then(|r| r.rsplit('/').next())
            else {
                continue;
            };
            let Some(item_schema) = doc["components"]["schemas"].get(item_name) else {
                continue;
            };
            if item_schema["type"] != "object" || !item_schema["properties"].is_object() {
                continue;
            }
            children.push(ChildResource {
                field: java_ident(field),
                name: item_name.to_string(),
                entity: format!("{}Entity", names::pascal(item_name)),
                table: format!("{}_{}", names::snake(leaf), names::snake(field)),
                schema: item_schema.clone(),
            });
        }
        out.push(Resource {
            path: path.clone(),
            name: singular,
            plural,
            entity: format!("{}Entity", names::pascal(name)),
            schema: definition.clone(),
            children,
            operations: resource_ops,
        });
    }
    out
}

fn normalize_component_schemas(doc: &mut Value) {
    let Some(original) = doc["components"]["schemas"].as_object().cloned() else {
        return;
    };
    // Popped from the end, so reversed: the first schema in the contract names a shared enum.
    let mut pending = original.into_iter().rev().collect::<Vec<_>>();
    let mut generated = BTreeMap::<String, Value>::new();
    let mut enum_names = BTreeMap::<String, String>::new();
    while let Some((owner, mut schema)) = pending.pop() {
        normalize_inline_properties(&owner, &mut schema, &mut generated, &mut enum_names);
        doc["components"]["schemas"][&owner] = schema;
        for (name, nested) in std::mem::take(&mut generated) {
            if doc["components"]["schemas"].get(&name).is_none() {
                pending.push((name.clone(), nested.clone()));
                doc["components"]["schemas"][&name] = nested;
            }
        }
    }
}

fn normalize_inline_properties(
    owner: &str,
    schema: &mut Value,
    generated: &mut BTreeMap<String, Value>,
    enum_names: &mut BTreeMap<String, String>,
) {
    let Some(properties) = schema["properties"].as_object_mut() else {
        return;
    };
    for (field, definition) in properties {
        if definition["enum"].is_array() {
            let key = serde_json::to_string(&json!({"type":definition["type"],"enum":definition["enum"],"format":definition["format"]})).unwrap_or_default();
            let name = enum_names
                .entry(key)
                .or_insert_with(|| format!("{}{}", names::pascal(owner), names::pascal(field)))
                .clone();
            generated
                .entry(name.clone())
                .or_insert_with(|| definition.clone());
            *definition = json!({"$ref":format!("#/components/schemas/{name}")});
        } else if definition["type"] == "array" && definition["items"]["enum"].is_array() {
            // An array of an inline enum: the enum gets a name, as a field's inline enum does.
            let items = &definition["items"];
            let key = serde_json::to_string(
                &json!({"type":items["type"],"enum":items["enum"],"format":items["format"]}),
            )
            .unwrap_or_default();
            let name = enum_names
                .entry(key)
                .or_insert_with(|| {
                    format!(
                        "{}{}",
                        names::pascal(owner),
                        names::pascal(&names::singular(field))
                    )
                })
                .clone();
            generated
                .entry(name.clone())
                .or_insert_with(|| items.clone());
            definition["items"] = json!({"$ref":format!("#/components/schemas/{name}")});
        } else if definition["type"] == "array"
            && definition["items"]["type"] == "object"
            && definition["items"]["properties"].is_object()
        {
            let name = format!("{}{}Item", names::pascal(owner), names::pascal(field));
            let nested = definition["items"].clone();
            generated.insert(name.clone(), nested);
            definition["items"] = json!({"$ref":format!("#/components/schemas/{name}")});
        } else if definition["type"] == "object" && definition["properties"].is_object() {
            let name = format!("{}{}", names::pascal(owner), names::pascal(field));
            let nested = definition.clone();
            generated.insert(name.clone(), nested);
            *definition = json!({"$ref":format!("#/components/schemas/{name}")});
        }
    }
}

fn collection_item(doc: &Value, schema: &Value) -> Option<Value> {
    if schema["type"] == "array" {
        return Some(schema["items"].clone());
    }
    let schema = resolve_schema(doc, schema);
    schema["properties"]["items"]
        .as_object()
        .map(|_| schema["properties"]["items"]["items"].clone())
}

fn is_crud(resource: &Resource, op: &Operation) -> bool {
    let by_id = op.path != resource.path && op.path.starts_with(&format!("{}/{{", resource.path));
    matches!(
        (op.method.as_str(), by_id),
        ("GET", false)
            | ("POST", false)
            | ("GET", true)
            | ("PUT", true)
            | ("PATCH", true)
            | ("DELETE", true)
    )
}

fn add_resource(
    project: &Project,
    doc: &Value,
    resource: &Resource,
    all_resources: &[Resource],
    database_module: &str,
    database_import: &str,
    files: &mut Files,
    registrations: &mut Vec<(PathBuf, String, String)>,
) -> Result<()> {
    let module_dir = project
        .base_dir()
        .join(names::package_segment(&resource.plural));
    let arch = project.architecture;
    let module_path = arch.place(&module_dir, Role::Module);
    let controller_path = arch.place(&module_dir, Role::Controller);
    let service_path = arch.place(&module_dir, Role::Service);
    let repository_path = arch.place(&module_dir, Role::Repository);
    let entity_path = arch.place(&module_dir, Role::Entity);
    let dto_path = arch.place(&module_dir, Role::Dto);
    let pkg = |dir: &Path| project.package_of(dir);
    let response_name = resource.schema["title"]
        .as_str()
        .map(names::pascal)
        .unwrap_or_else(|| resource.entity.trim_end_matches("Entity").to_string());
    let id_schema = resource.schema["properties"]["id"].clone();
    let id_type = java_type(doc, &id_schema);
    let id_type = if id_type == "Object" {
        "UUID".to_string()
    } else {
        id_type
    };
    let entity_source = entity_source(
        doc,
        resource,
        &pkg(&entity_path),
        &pkg(&dto_path),
        &id_type,
        all_resources,
    )?;
    files.insert(
        entity_path.join(format!("{}.java", resource.entity)),
        entity_source,
    );
    let entity_fqn = format!("{}.{}", pkg(&entity_path), resource.entity);
    for child in &resource.children {
        files.insert(
            entity_path.join(format!("{}.java", child.entity)),
            child_entity_source(
                doc,
                resource,
                child,
                &pkg(&entity_path),
                &id_type,
                &pkg(&dto_path),
            )?,
        );
    }
    let repository = format!("{}Repository", resource.plural);
    let details = format!("{}WithRelations", resource.plural);
    if !resource.children.is_empty() {
        files.insert(
            repository_path.join(format!("{details}.java")),
            relation_shape_source(
                resource,
                &pkg(&repository_path),
                &pkg(&entity_path),
                &id_type,
            ),
        );
    }
    let mut repository_source = format!(
        "package {};\n\nimport dev.blackmarlin.data.CrudRepository;\nimport dev.blackmarlin.data.Repository;\nimport {};\n",
        pkg(&repository_path),
        entity_fqn
    );
    if id_type == "UUID" {
        repository_source.push_str("import java.util.UUID;\n");
    }
    if !resource.children.is_empty() {
        repository_source.push_str("import java.util.List;\nimport java.util.Optional;\n");
    }
    repository_source.push_str(&format!(
        "\n@Repository\npublic interface {repository} extends CrudRepository<{}, {}> {{\n",
        resource.entity, id_type
    ));
    if !resource.children.is_empty() {
        repository_source.push_str(&format!("    List<{details}> details(List<{}> rows);\n    Optional<{details}> findDetailsById({id_type} id);\n", resource.entity));
    }
    repository_source.push_str("}\n");
    files.insert(
        repository_path.join(format!("{repository}.java")),
        repository_source,
    );
    for child in &resource.children {
        let child_repo = format!("{}Repository", names::pascal(&child.name));
        files.insert(repository_path.join(format!("{child_repo}.java")), format!(
            "package {};\n\nimport dev.blackmarlin.data.CrudRepository;\nimport dev.blackmarlin.data.Repository;\nimport {}.{};\nimport java.util.UUID;\n\n@Repository\npublic interface {child_repo} extends CrudRepository<{}, UUID> {{\n}}\n",
            pkg(&repository_path), pkg(&entity_path), child.entity, child.entity));
    }
    let dto_source = record_source(
        doc,
        &response_name,
        &resource.schema,
        &pkg(&dto_path),
        false,
    )?;
    files.insert(dto_path.join(format!("{response_name}.java")), dto_source);
    let mut component_types = BTreeSet::new();
    add_schema_type_names(
        doc,
        &json!({"$ref":format!("#/components/schemas/{response_name}")}),
        &mut component_types,
    );
    for operation in &resource.operations {
        if let Some(schema) = &operation.body {
            add_schema_type_names(doc, schema, &mut component_types);
        }
        if let Some(schema) = &operation.response {
            add_schema_type_names(doc, schema, &mut component_types);
        }
        for parameter in &operation.params {
            add_schema_type_names(doc, &parameter.schema, &mut component_types);
        }
    }
    add_component_types(
        doc,
        &dto_path,
        &pkg(&dto_path),
        files,
        true,
        Some(&component_types),
    )?;

    let mut request_types = BTreeMap::<String, (Value, String)>::new();
    for op in &resource.operations {
        if let Some(body) = &op.body {
            let schema = resolve_schema(doc, body);
            if let Some((name, definition)) = named_schema(doc, body) {
                request_types.insert(name.clone(), (definition.clone(), name));
            } else if schema["type"] == "object" {
                let request_name = format!("{}Request", names::pascal(&op.id));
                request_types.insert(request_name.clone(), (schema, request_name));
            }
        }
    }
    for (name, (schema, _)) in &request_types {
        files.insert(
            dto_path.join(format!("{name}.java")),
            record_source(doc, name, schema, &pkg(&dto_path), true)?,
        );
    }

    let mut providers = vec![
        format!("{}Service.class", resource.plural),
        format!("{repository}.class"),
    ];
    for child in &resource.children {
        providers.push(format!("{}Repository.class", names::pascal(&child.name)));
    }
    let mut module_source = format!(
        "package {};\n\nimport dev.blackmarlin.annotations.Module;\n{}import {}.{}Controller;\nimport {}.{}Service;\nimport {}.{}Repository;\n",
        pkg(&module_path),
        database_import,
        pkg(&controller_path),
        resource.plural,
        pkg(&service_path),
        resource.plural,
        pkg(&repository_path),
        resource.plural
    );
    for child in &resource.children {
        module_source.push_str(&format!(
            "import {}.{}Repository;\n",
            pkg(&repository_path),
            names::pascal(&child.name)
        ));
    }
    module_source.push_str(&format!("\n@Module(\n    imports = {database_module}.class,\n    controllers = {}Controller.class,\n    providers = {{{}}}\n)\npublic final class {}Module {{\n}}\n",
        resource.plural, providers.join(", "), resource.plural));
    files.insert(
        module_path.join(format!("{}Module.java", resource.plural)),
        module_source,
    );
    let module_fqn = format!("{}.{}Module", pkg(&module_path), resource.plural);
    let root_module = project.base_dir().join("AppModule.java");
    registrations.push((
        root_module,
        format!("{}Module", resource.plural),
        module_fqn,
    ));

    let service = resource_service(
        project,
        doc,
        resource,
        &pkg(&service_path),
        &pkg(&repository_path),
        &pkg(&entity_path),
        &pkg(&dto_path),
        &id_type,
        &response_name,
        &request_types,
    )?;
    files.insert(
        service_path.join(format!("{}Service.java", resource.plural)),
        service,
    );
    let controller = resource_controller(
        project,
        doc,
        resource,
        &pkg(&controller_path),
        &pkg(&service_path),
        &pkg(&dto_path),
        &response_name,
        &id_type,
        &request_types,
    )?;
    files.insert(
        controller_path.join(format!("{}Controller.java", resource.plural)),
        controller,
    );
    Ok(())
}

fn add_controller(
    project: &Project,
    doc: &Value,
    root: &str,
    ops: &[Operation],
    files: &mut Files,
    registrations: &mut Vec<(PathBuf, String, String)>,
) -> Result<()> {
    let segment = root.trim_matches('/');
    let plural = names::pascal(segment);
    let module_dir = project.base_dir().join(names::package_segment(segment));
    let controller_dir = project.architecture.place(&module_dir, Role::Controller);
    let service_dir = project.architecture.place(&module_dir, Role::Service);
    let dto_dir = project.architecture.place(&module_dir, Role::Dto);
    let module_dir = project.architecture.place(&module_dir, Role::Module);
    let controller_pkg = project.package_of(&controller_dir);
    let service_pkg = project.package_of(&service_dir);
    let dto_pkg = project.package_of(&dto_dir);
    let mut request_records = Vec::new();
    // Only the records and enums these routes use (and what those refer to), not every schema.
    let mut used = BTreeSet::new();
    for op in ops {
        for schema in [&op.body, &op.response].into_iter().flatten() {
            add_schema_type_names(doc, schema, &mut used);
        }
        for parameter in &op.params {
            add_schema_type_names(doc, &parameter.schema, &mut used);
        }
    }
    add_component_types(doc, &dto_dir, &dto_pkg, files, false, Some(&used))?;
    for op in ops {
        if let Some(body) = &op.body {
            if named_schema(doc, body).is_none() {
                let name = format!("{}Request", names::pascal(&op.id));
                let schema = resolve_schema(doc, body);
                if schema["type"] == "object" {
                    request_records.push((
                        name.clone(),
                        record_source(doc, &name, &schema, &dto_pkg, true)?,
                    ));
                }
            }
        }
    }
    for (name, content) in request_records {
        files.insert(dto_dir.join(format!("{name}.java")), content);
    }
    let class = format!("{plural}Controller");
    let service = format!("{plural}Service");
    let service_source = generic_service(project, doc, ops, &service_pkg, &dto_pkg, &plural)?;
    files.insert(service_dir.join(format!("{service}.java")), service_source);
    let controller_source = generic_controller(
        project,
        doc,
        root,
        ops,
        &controller_pkg,
        &service_pkg,
        &dto_pkg,
        &plural,
    )?;
    files.insert(
        controller_dir.join(format!("{class}.java")),
        controller_source,
    );
    let module_source = format!(
        "package {};\n\nimport dev.blackmarlin.annotations.Module;\nimport {}.{};\nimport {}.{};\n\n@Module(controllers = {class}.class, providers = {service}.class)\npublic final class {plural}Module {{\n}}\n",
        project.package_of(&module_dir),
        controller_pkg,
        class,
        service_pkg,
        service
    );
    files.insert(
        module_dir.join(format!("{plural}Module.java")),
        module_source,
    );
    registrations.push((
        project.base_dir().join("AppModule.java"),
        format!("{plural}Module"),
        format!("{}.{plural}Module", project.package_of(&module_dir)),
    ));
    Ok(())
}

fn add_custom_methods(
    project: &Project,
    doc: &Value,
    resource: &Resource,
    ops: &[Operation],
    files: &mut Files,
) -> Result<()> {
    let module_dir = project
        .base_dir()
        .join(names::package_segment(&resource.plural));
    let service_dir = project.architecture.place(&module_dir, Role::Service);
    let service_path = service_dir.join(format!("{}Service.java", resource.plural));
    let Some(existing) = files.get_mut(&service_path) else {
        return Ok(());
    };
    let additions = custom_service_methods(doc, ops, &format!("{}Service", resource.plural))?;
    if additions.contains("Json.read")
        && !existing.contains("import dev.blackmarlin.core.json.Json;")
    {
        let at = existing.find("\n\n").unwrap_or(0);
        existing.insert_str(at + 1, "import dev.blackmarlin.core.json.Json;\n");
    }
    let at = existing.rfind('}').unwrap_or(existing.len());
    existing.insert_str(at, &format!("\n{additions}"));
    let controller_dir = project.architecture.place(&module_dir, Role::Controller);
    let controller_path = controller_dir.join(format!("{}Controller.java", resource.plural));
    if let Some(controller) = files.get_mut(&controller_path) {
        let methods = custom_controller_methods(doc, ops, &resource.path)?;
        let at = controller.rfind('}').unwrap_or(controller.len());
        controller.insert_str(at, &format!("\n{methods}"));
    }
    Ok(())
}

fn add_schema_type_names(doc: &Value, schema: &Value, names: &mut BTreeSet<String>) {
    if let Some((name, _)) = named_schema(doc, schema) {
        names.insert(name);
    }
    let resolved = resolve_schema(doc, schema);
    if let Some(items) = resolved.get("items") {
        add_schema_type_names(doc, items, names);
    }
    if let Some(properties) = resolved["properties"].as_object() {
        for field in properties.values() {
            add_schema_type_names(doc, field, names);
        }
    }
}

fn add_dto_schema_imports(
    doc: &Value,
    schema: &Value,
    package: &str,
    imports: &mut BTreeSet<String>,
) {
    let mut names = BTreeSet::new();
    add_schema_type_names(doc, schema, &mut names);
    for name in names {
        imports.insert(format!("{package}.{name}"));
    }
}

fn add_java_type_imports(imports: &mut BTreeSet<String>, ty: &str) {
    for (short, fqn) in [
        ("UUID", "java.util.UUID"),
        ("Instant", "java.time.Instant"),
        ("LocalDate", "java.time.LocalDate"),
        ("BigDecimal", "java.math.BigDecimal"),
        ("List", "java.util.List"),
        ("Map", "java.util.Map"),
        ("Upload", "dev.blackmarlin.core.http.Upload"),
    ] {
        if ty.contains(short) {
            imports.insert(fqn.to_string());
        }
    }
}

fn custom_controller_methods(doc: &Value, ops: &[Operation], root: &str) -> Result<String> {
    let mut out = String::new();
    for op in ops {
        let relative = relative_path(root, &op.path);
        let method_ann = match op.method.as_str() {
            "GET" => format!("@Get(\"{relative}\")"),
            "POST" => format!("@Post(\"{relative}\")"),
            "PUT" => format!("@Put(\"{relative}\")"),
            "PATCH" => format!("@Patch(\"{relative}\")"),
            "DELETE" => format!("@Delete(\"{relative}\")"),
            _ => continue,
        };
        out.push_str(&format!("    {method_ann}\n"));
        if op.status != 200 {
            out.push_str(&format!("    @Status({})\n", op.status));
        }
        out.push_str(&access_annotation(op));
        let request = op.body.as_ref().map(|_| {
            request_type(doc, op).unwrap_or_else(|| format!("{}Request", names::pascal(&op.id)))
        });
        let mut args = op
            .params
            .iter()
            .map(|p| parameter_decl(doc, p))
            .collect::<Vec<_>>();
        if let Some(name) = &request {
            args.push(format!(
                "@{} {name} request",
                if op.form { "Form" } else { "Body" }
            ));
        }
        let ret = op
            .response
            .as_ref()
            .map(|s| java_type(doc, s))
            .filter(|s| s != "Object")
            .unwrap_or_else(|| "void".into());
        let call_args = op
            .params
            .iter()
            .map(|p| p.java_name.clone())
            .chain(request.iter().map(|_| "request".into()))
            .collect::<Vec<_>>()
            .join(", ");
        let call = format!("service.{}({call_args})", java_ident(&op.id));
        let invocation = if ret == "void" {
            format!("{call};")
        } else {
            format!("return {call};")
        };
        out.push_str(&format!(
            "    @ContractStub\n    public {ret} {}({}) {{ {invocation} }}\n\n",
            java_ident(&op.id),
            args.join(", ")
        ));
    }
    Ok(out)
}

fn resource_service(
    _project: &Project,
    doc: &Value,
    resource: &Resource,
    pkg: &str,
    repo_pkg: &str,
    entity_pkg: &str,
    dto_pkg: &str,
    id_type: &str,
    response_name: &str,
    request_types: &BTreeMap<String, (Value, String)>,
) -> Result<String> {
    let entity = &resource.entity;
    let response_fields: Vec<(String, String)> = resource.schema["properties"]
        .as_object()
        .into_iter()
        .flatten()
        .map(|(name, schema)| (java_ident(name), java_type(doc, schema)))
        .collect();
    let mut imports = BTreeSet::from([
        "dev.blackmarlin.annotations.Injectable".to_string(),
        "dev.blackmarlin.core.config.Config".to_string(),
        "dev.blackmarlin.core.http.HttpStatusException".to_string(),
        "dev.blackmarlin.data.PageRequest".to_string(),
        "java.util.List".to_string(),
        format!("{repo_pkg}::{}Repository", resource.plural),
        format!("{entity_pkg}.{entity}"),
        format!("{dto_pkg}.{response_name}"),
    ]);
    if !resource.children.is_empty() {
        imports.insert(format!("{repo_pkg}.{}WithRelations", resource.plural));
    }
    for child in &resource.children {
        imports.insert(format!(
            "{repo_pkg}.{}Repository",
            names::pascal(&child.name)
        ));
        imports.insert(format!("{entity_pkg}.{}", child.entity));
        imports.insert(format!("{entity_pkg}.{}_", child.entity));
        imports.insert(format!("{dto_pkg}.{}", child.name));
    }
    for op in &resource.operations {
        if let Some(schema) = &op.response {
            add_dto_schema_imports(doc, schema, dto_pkg, &mut imports);
            add_java_type_imports(&mut imports, &java_type(doc, schema));
        }
        if let Some(schema) = &op.body {
            add_dto_schema_imports(doc, schema, dto_pkg, &mut imports);
            add_java_type_imports(&mut imports, &java_type(doc, schema));
        }
        for parameter in &op.params {
            add_dto_schema_imports(doc, &parameter.schema, dto_pkg, &mut imports);
            add_java_type_imports(&mut imports, &java_type(doc, &parameter.schema));
        }
    }
    for (_, (schema, request)) in request_types {
        if schema["type"] == "object" {
            imports.insert(format!("{dto_pkg}.{request}"));
        }
        for (field, property) in schema["properties"].as_object().into_iter().flatten() {
            if let Some(reference) = property["$ref"].as_str().and_then(|r| r.rsplit('/').next()) {
                imports.insert(format!("{dto_pkg}.{reference}"));
            }
            if property["type"] == "array" {
                if let Some(reference) = property["items"]["$ref"]
                    .as_str()
                    .and_then(|r| r.rsplit('/').next())
                {
                    imports.insert(format!("{dto_pkg}.{reference}"));
                }
            }
            let _ = field;
        }
    }
    let mut source = String::from("package ");
    source.push_str(pkg);
    source.push_str(";\n\n");
    for import in imports {
        source.push_str(&format!("import {};\n", import.replace("::", ".")));
    }
    source.push_str(&format!("\n@Injectable\npublic class {}Service {{\n    private final {}Repository repository;\n    private final Config config;\n", resource.plural, resource.plural));
    for child in &resource.children {
        source.push_str(&format!(
            "    private final {}Repository {}Repository;\n",
            names::pascal(&child.name),
            child.field
        ));
    }
    let mut constructor_params = vec![
        format!("{}Repository repository", resource.plural),
        "Config config".to_string(),
    ];
    for child in &resource.children {
        constructor_params.push(format!(
            "{}Repository {}Repository",
            names::pascal(&child.name),
            child.field
        ));
    }
    source.push_str(&format!("\n    public {}Service({}) {{\n        this.repository = repository;\n        this.config = config;\n", resource.plural, constructor_params.join(", ")));
    for child in &resource.children {
        source.push_str(&format!(
            "        this.{}Repository = {}Repository;\n",
            child.field, child.field
        ));
    }
    source.push_str("    }\n\n");
    for op in &resource.operations {
        let by_id =
            op.path != resource.path && op.path.starts_with(&format!("{}/{{", resource.path));
        if op.method == "GET" && !by_id {
            let return_type = op
                .response
                .as_ref()
                .map(|schema| java_type(doc, schema))
                .unwrap_or_else(|| format!("List<{response_name}>"));
            let limit = op
                .params
                .iter()
                .find(|p| p.name == "limit")
                .map(|p| p.java_name.as_str())
                .unwrap_or("limit");
            let cursor = op
                .params
                .iter()
                .find(|p| p.name == "cursor")
                .map(|p| p.java_name.as_str())
                .unwrap_or("cursor");
            let page = op
                .response
                .as_ref()
                .map(|schema| resolve_schema(doc, schema))
                .unwrap_or(Value::Null);
            let wrapped =
                page["type"] == "object" && page["properties"]["items"]["type"] == "array";
            let args = if op.params.iter().any(|p| p.name == "cursor") {
                format!("Integer {limit}, String {cursor}")
            } else {
                "Integer page, Integer size".into()
            };
            let body = if op.params.iter().any(|p| p.name == "cursor") {
                let value =
                    format!("repository.select().slice({limit} == null ? 25 : {limit}, {cursor})");
                if wrapped {
                    format!(
                        "        var page = {value};\n        var items = {} ;\n        return new {}({});",
                        detail_mapping(&resource.children, "page.items()"),
                        return_type,
                        page["properties"]
                            .as_object()
                            .into_iter()
                            .flatten()
                            .map(|(field, _)| match field.as_str() {
                                "items" => "items".to_string(),
                                "next" => "page.next()".into(),
                                "total" => count_value(
                                    doc,
                                    &page["properties"]["total"],
                                    "repository.count()"
                                ),
                                "hasNext" => "page.hasNext()".into(),
                                _ => "null".into(),
                            })
                            .collect::<Vec<_>>()
                            .join(", ")
                    )
                } else {
                    format!(
                        "        return {} ;",
                        detail_mapping(&resource.children, &format!("{value}.items()"))
                    )
                }
            } else if wrapped {
                // Marlin's Page shape: {items, page, size, total}, in the order the contract lists them.
                format!(
                    "        var result = repository.findAll(PageRequest.of(page == null ? 0 : page, size == null ? 25 : size));\n        var items = {};\n        return new {}({});",
                    detail_mapping(&resource.children, "result.items()"),
                    return_type,
                    page["properties"]
                        .as_object()
                        .into_iter()
                        .flatten()
                        .map(|(field, _)| match field.as_str() {
                            "items" => "items".to_string(),
                            "page" => "result.page()".into(),
                            "size" => "result.size()".into(),
                            "total" =>
                                count_value(doc, &page["properties"]["total"], "result.total()"),
                            _ => "null".into(),
                        })
                        .collect::<Vec<_>>()
                        .join(", ")
                )
            } else {
                format!(
                    "        var rows = repository.findAll(PageRequest.of(page == null ? 0 : page, size == null ? 25 : size)).items();\n        return {};",
                    detail_mapping(&resource.children, "rows")
                )
            };
            source.push_str(&format!(
                "    public {return_type} list({args}) {{\n{body}\n    }}\n\n"
            ));
        } else if op.method == "GET" && by_id {
            let lookup = if resource.children.is_empty() {
                format!("repository.findById(id).map(this::view)")
            } else {
                format!("repository.findDetailsById(id).map(this::view)")
            };
            source.push_str(&format!("    public {response_name} find({id_type} id) {{\n        return {lookup}.orElseThrow(() -> HttpStatusException.notFound(\"{} \" + id + \" not found\"));\n    }}\n\n", resource.name));
        } else if op.method == "POST" && !by_id {
            let request = request_type(doc, op)
                .unwrap_or_else(|| format!("{}Request", names::pascal(&op.id)));
            let args = constructor_values(
                doc,
                &resource.schema,
                entity,
                &request,
                request_types,
                &resource.children,
                true,
            );
            source.push_str(&format!("    public {response_name} create({request} request) {{\n        var row = repository.insert(new {entity}({args}));\n"));
            source.push_str(&child_write(
                doc,
                resource,
                request_types,
                &request,
                "row",
                false,
                false,
            ));
            let lookup: String = if resource.children.is_empty() {
                "view(row)".into()
            } else {
                "repository.findDetailsById(row.id()).map(this::view).orElseThrow()".into()
            };
            source.push_str(&format!("        return {lookup};\n    }}\n\n"));
        } else if matches!(op.method.as_str(), "PUT" | "PATCH") && by_id {
            let request = request_type(doc, op)
                .unwrap_or_else(|| format!("{}Request", names::pascal(&op.id)));
            let args = constructor_values(
                doc,
                &resource.schema,
                entity,
                &request,
                request_types,
                &resource.children,
                false,
            );
            let patch = op.method == "PATCH";
            let mut values = Vec::new();
            let properties = resource.schema["properties"].as_object().unwrap();
            if !properties.contains_key("id") {
                values.push("id".to_string());
            }
            for (wire, definition) in properties {
                if definition["x-marlin-computed"] == true {
                    continue;
                }
                let name = java_ident(wire);
                if resource.children.iter().any(|child| child.field == name) {
                    continue;
                }
                values.push(if name == "id" {
                    "id".to_string()
                } else if name == "version" {
                    "current.version()".into()
                } else if name == "createdAt" {
                    "current.createdAt()".into()
                } else if name == "updatedAt" {
                    "java.time.Instant.now()".into()
                } else if name == "tenantId" {
                    "current.tenantId()".into()
                } else if args.contains(&format!("request.{name}()")) {
                    let value =
                        to_entity(doc, definition, entity, &name, &format!("request.{name}()"));
                    if patch {
                        format!("request.{name}() != null ? {value} : current.{name}()")
                    } else {
                        value
                    }
                } else if patch {
                    format!("current.{name}()")
                } else if definition.get("default").is_some() {
                    serde_json::to_string(&definition["default"]).unwrap_or_else(|_| "null".into())
                } else {
                    "null".into()
                });
            }
            let values = values.join(", ");
            source.push_str(&format!("    public {response_name} update({id_type} id, {request} request) {{\n        var current = repository.getById(id);\n        var row = repository.update(new {entity}({values}));\n"));
            source.push_str(&child_write(
                doc,
                resource,
                request_types,
                &request,
                "row",
                op.method == "PUT",
                patch,
            ));
            let lookup: String = if resource.children.is_empty() {
                "view(row)".into()
            } else {
                "repository.findDetailsById(row.id()).map(this::view).orElseThrow()".into()
            };
            source.push_str(&format!("        return {lookup};\n    }}\n\n"));
        } else if op.method == "DELETE" && by_id {
            source.push_str(&format!("    public void delete({id_type} id) {{\n        if (!repository.deleteById(id)) throw HttpStatusException.notFound(\"{} \" + id + \" not found\");\n    }}\n\n", resource.name));
        }
    }
    let view_parameter = if resource.children.is_empty() {
        entity.to_string()
    } else {
        format!("{}WithRelations", resource.plural)
    };
    let view_fields = response_fields
        .iter()
        .map(|(name, _)| {
            if resource.schema["properties"]
                .get(name)
                .is_some_and(|field| field["x-marlin-computed"] == true)
            {
                format!("/* TODO set computed field `{name}` */ null")
            } else if let Some(child) = resource.children.iter().find(|child| &child.field == name)
            {
                format!(
                    "row.{}().stream().map(this::view{}).toList()",
                    child.field,
                    names::pascal(&child.name)
                )
            } else {
                let value = if resource.children.is_empty() {
                    format!("row.{name}()")
                } else {
                    format!("row.{}().{name}()", java_ident(&resource.name))
                };
                match resource.schema["properties"].get(name) {
                    Some(field) => from_entity(doc, field, name, &value),
                    None => value,
                }
            }
        })
        .collect::<Vec<_>>()
        .join(", ");
    let view_body = if resource.children.is_empty() {
        format!(
            "    private {response_name} view({view_parameter} row) {{\n        return new {response_name}({view_fields});\n    }}\n"
        )
    } else {
        format!(
            "    private {response_name} view({view_parameter} row) {{\n        return new {response_name}({view_fields});\n    }}\n"
        )
    };
    source.push_str(&view_body);
    for child in &resource.children {
        let child_values = child.schema["properties"]
            .as_object()
            .into_iter()
            .flatten()
            .map(|(wire, definition)| {
                if definition["x-marlin-computed"] == true {
                    "null".into()
                } else {
                    let name = java_ident(wire);
                    from_entity(doc, definition, &name, &format!("row.{name}()"))
                }
            })
            .collect::<Vec<_>>()
            .join(", ");
        source.push_str(&format!(
            "    private {} view{}({} row) {{ return new {}({child_values}); }}\n",
            child.name,
            names::pascal(&child.name),
            child.entity,
            child.name
        ));
    }
    source.push_str("}\n");
    Ok(source)
}

fn detail_mapping(children: &[ChildResource], entities: &str) -> String {
    if children.is_empty() {
        return format!("{entities}.stream().map(this::view).toList()");
    }
    format!("repository.details({entities}).stream().map(this::view).toList()")
}

fn child_write(
    doc: &Value,
    resource: &Resource,
    requests: &BTreeMap<String, (Value, String)>,
    request_name: &str,
    row: &str,
    replace: bool,
    patch: bool,
) -> String {
    let Some((schema, _)) = requests.get(request_name) else {
        return String::new();
    };
    let mut source = String::new();
    for child in &resource.children {
        if schema["properties"].get(&child.field).is_none() {
            continue;
        }
        let repo = format!("{}Repository", names::pascal(&child.name));
        let fk = java_ident(&resource.name) + "Id";
        if replace {
            source.push_str(&format!(
                "        {}.select().where({}_.{}.eq(id)).delete();\n",
                format!("{}Repository", child.field),
                child.entity,
                fk
            ));
        } else if patch {
            source.push_str(&format!(
                "        if (request.{}() != null) {}.select().where({}_.{}.eq(id)).delete();\n",
                child.field,
                format!("{}Repository", child.field),
                child.entity,
                fk
            ));
        }
        let fields = child.schema["properties"]
            .as_object()
            .into_iter()
            .flatten()
            .filter(|(field, def)| *field != "id" && def["x-marlin-computed"] != true)
            .map(|(field, def)| {
                let name = java_ident(field);
                to_entity(doc, def, &child.entity, &name, &format!("item.{name}()"))
            })
            .collect::<Vec<_>>()
            .join(", ");
        let entity_args = if fields.is_empty() {
            format!("null, {row}.id()")
        } else {
            format!("null, {row}.id(), {fields}")
        };
        source.push_str(&format!("        if (request.{}() != null && !request.{}().isEmpty()) {{\n            {}Repository.insertAll(request.{}().stream().map(item -> new {}({entity_args})).toList());\n        }}\n",
            child.field, child.field, child.field, child.field, child.entity));
        let _ = repo;
    }
    source
}

fn resource_controller(
    _project: &Project,
    doc: &Value,
    resource: &Resource,
    pkg: &str,
    service_pkg: &str,
    dto_pkg: &str,
    response_name: &str,
    id_type: &str,
    request_types: &BTreeMap<String, (Value, String)>,
) -> Result<String> {
    let controller = format!("{}Controller", resource.plural);
    let service = format!("{}Service", resource.plural);
    let mut imports = BTreeSet::new();
    imports.insert(format!("{service_pkg}.{service}"));
    imports.insert(format!("{dto_pkg}.{response_name}"));
    imports.insert("java.util.List".into());
    for (_, (schema, request)) in request_types {
        if schema["type"] == "object" {
            imports.insert(format!("{dto_pkg}.{request}"));
        }
    }
    for op in &resource.operations {
        if let Some(schema) = &op.response {
            add_dto_schema_imports(doc, schema, dto_pkg, &mut imports);
            add_java_type_imports(&mut imports, &java_type(doc, schema));
        }
        if let Some(schema) = &op.body {
            add_dto_schema_imports(doc, schema, dto_pkg, &mut imports);
            add_java_type_imports(&mut imports, &java_type(doc, schema));
        }
        for parameter in &op.params {
            add_dto_schema_imports(doc, &parameter.schema, dto_pkg, &mut imports);
            add_java_type_imports(&mut imports, &java_type(doc, &parameter.schema));
        }
    }
    let mut source = format!("package {pkg};\n\nimport dev.blackmarlin.annotations.*;\n");
    for import in imports {
        source.push_str(&format!("import {import};\n"));
    }
    source.push_str(&format!("\n@Controller(\"{}\")\npublic class {controller} {{\n    private final {service} service;\n    public {controller}({service} service) {{ this.service = service; }}\n\n", resource.path));
    for op in &resource.operations {
        if !is_crud(resource, op) {
            continue;
        }
        let by_id =
            op.path != resource.path && op.path.starts_with(&format!("{}/{{", resource.path));
        let path = if by_id {
            let variable = op
                .path
                .rsplit('/')
                .next()
                .unwrap_or("{id}")
                .trim_matches(['{', '}']);
            format!("(\"/{{{variable}}}\")")
        } else {
            String::new()
        };
        let annotation = match op.method.as_str() {
            "GET" => format!("@Get{path}"),
            "POST" => format!("@Post{path}"),
            "PUT" => format!("@Put{path}"),
            "PATCH" => format!("@Patch{path}"),
            "DELETE" => format!("@Delete{path}"),
            _ => continue,
        };
        source.push_str(&format!("    {annotation}\n"));
        if op.method == "POST" {
            source.push_str("    @Status(201)\n");
        }
        if op.method == "DELETE" {
            source.push_str("    @Status(204)\n");
        }
        source.push_str(&access_annotation(op));
        let request = if op.body.is_some() {
            Some(
                request_type(doc, op)
                    .unwrap_or_else(|| format!("{}Request", names::pascal(&op.id))),
            )
        } else {
            None
        };
        match (op.method.as_str(), by_id, request) {
            ("GET", false, _) => {
                let return_type = op.response.as_ref().map(|schema| java_type(doc, schema)).unwrap_or_else(|| format!("List<{response_name}>"));
                let page_args = if op.params.iter().any(|p| p.name == "cursor") {
                    op.params.iter().filter(|p| matches!(p.name.as_str(), "limit" | "cursor"))
                        .map(|p| format!("@Query(\"{}\") {} {}", java_escape(&p.name), java_type(doc, &p.schema), p.java_name)).collect::<Vec<_>>()
                } else {
                    op.params.iter().filter(|p| matches!(p.name.as_str(), "page" | "size"))
                        .map(|p| format!("@Query(\"{}\") {} {}", java_escape(&p.name), java_type(doc, &p.schema), p.java_name)).collect::<Vec<_>>()
                };
                source.push_str(&format!("    public {return_type} {}({}) {{ return service.list({}); }}\n\n", java_ident(&op.id), page_args.join(", "),
                    page_args.iter().map(|arg| arg.split_whitespace().last().unwrap_or("")).collect::<Vec<_>>().join(", ")));
            }
            ("GET", true, _) => {
                let parameter = op.params.iter().find(|p| p.location == "path");
                let wire_name = parameter.map(|p| p.name.as_str()).unwrap_or("id");
                let java_name = parameter.map(|p| p.java_name.as_str()).unwrap_or("id");
                let ty = parameter.map(|p| java_type(doc, &p.schema)).unwrap_or_else(|| id_type.to_string());
                source.push_str(&format!("    public {response_name} {}(@Param(\"{}\") {} {}) {{ return service.find({}); }}\n\n", java_ident(&op.id), java_escape(wire_name), ty, java_name, java_name));
            }
            ("POST", false, Some(request)) => source.push_str(&format!("    public {response_name} {}(@{} {request} request) {{ return service.create(request); }}\n\n", java_ident(&op.id), if op.form { "Form" } else { "Body" })),
            ("PUT" | "PATCH", true, Some(request)) => {
                let parameter = op.params.iter().find(|p| p.location == "path");
                let wire_name = parameter.map(|p| p.name.as_str()).unwrap_or("id");
                let java_name = parameter.map(|p| p.java_name.as_str()).unwrap_or("id");
                let ty = parameter.map(|p| java_type(doc, &p.schema)).unwrap_or_else(|| id_type.to_string());
                source.push_str(&format!("    public {response_name} {}(@Param(\"{}\") {} {}, @{} {request} request) {{ return service.update({}, request); }}\n\n", java_ident(&op.id), java_escape(wire_name), ty, java_name, if op.form { "Form" } else { "Body" }, java_name));
            }
            ("DELETE", true, _) => source.push_str(&format!("    public void {}(@Param(\"id\") {id_type} id) {{ service.delete(id); }}\n\n", java_ident(&op.id))),
            _ => {}
        }
    }
    source.push_str("}\n");
    Ok(source)
}

fn generic_service(
    _project: &Project,
    doc: &Value,
    ops: &[Operation],
    pkg: &str,
    dto_pkg: &str,
    plural: &str,
) -> Result<String> {
    let mut dto_imports = BTreeSet::new();
    let mut imports = BTreeSet::new();
    for op in ops {
        if let Some(body) = &op.body {
            add_schema_type_names(doc, body, &mut dto_imports);
        }
        if op.body.as_ref().is_some_and(|body| {
            named_schema(doc, body).is_none() && resolve_schema(doc, body)["type"] == "object"
        }) {
            dto_imports.insert(format!("{}Request", names::pascal(&op.id)));
        }
        if let Some(response) = &op.response {
            add_schema_type_names(doc, response, &mut dto_imports);
            add_java_type_imports(&mut imports, &java_type(doc, response));
        }
        for parameter in &op.params {
            add_schema_type_names(doc, &parameter.schema, &mut dto_imports);
            add_java_type_imports(&mut imports, &java_type(doc, &parameter.schema));
        }
    }
    let mut source = format!(
        "package {pkg};\n\nimport dev.blackmarlin.annotations.Injectable;\nimport dev.blackmarlin.core.config.Config;\nimport dev.blackmarlin.core.http.HttpStatusException;\nimport dev.blackmarlin.core.json.Json;\n"
    );
    for import in dto_imports {
        source.push_str(&format!("import {dto_pkg}.{import};\n"));
    }
    for import in imports {
        source.push_str(&format!("import {import};\n"));
    }
    source.push_str(&format!("\n@Injectable\npublic class {plural}Service {{\n    private final Config config;\n    public {plural}Service(Config config) {{ this.config = config; }}\n\n"));
    source.push_str(&custom_service_methods(
        doc,
        ops,
        &format!("{plural}Service"),
    )?);
    source.push_str("}\n");
    Ok(source)
}

fn generic_controller(
    _project: &Project,
    doc: &Value,
    root: &str,
    ops: &[Operation],
    pkg: &str,
    service_pkg: &str,
    dto_pkg: &str,
    plural: &str,
) -> Result<String> {
    let service = format!("{plural}Service");
    let mut imports = BTreeSet::new();
    imports.insert(format!("{service_pkg}.{service}"));
    for op in ops {
        if let Some(body) = &op.body {
            if let Some((name, _)) = named_schema(doc, body) {
                imports.insert(format!("{dto_pkg}.{name}"));
            } else if resolve_schema(doc, body)["type"] == "object" {
                imports.insert(format!("{dto_pkg}.{}Request", names::pascal(&op.id)));
            }
        }
        if let Some(response) = &op.response {
            add_type_import(&mut imports, dto_pkg, &java_type(doc, response));
        }
        if let Some(response) = &op.response {
            add_java_type_imports(&mut imports, &java_type(doc, response));
        }
        for parameter in &op.params {
            add_type_import(&mut imports, dto_pkg, &java_type(doc, &parameter.schema));
            add_java_type_imports(&mut imports, &java_type(doc, &parameter.schema));
        }
    }
    let mut source = format!("package {pkg};\n\nimport dev.blackmarlin.annotations.*;\n");
    for import in imports {
        source.push_str(&format!("import {import};\n"));
    }
    source.push_str(&format!("\n@Controller(\"{root}\")\npublic class {plural}Controller {{\n    private final {service} service;\n    public {plural}Controller({service} service) {{ this.service = service; }}\n\n"));
    for op in ops {
        let method_ann = match op.method.as_str() {
            "GET" => format!("@Get(\"{}\")", relative_path(root, &op.path)),
            "POST" => format!("@Post(\"{}\")", relative_path(root, &op.path)),
            "PUT" => format!("@Put(\"{}\")", relative_path(root, &op.path)),
            "PATCH" => format!("@Patch(\"{}\")", relative_path(root, &op.path)),
            "DELETE" => format!("@Delete(\"{}\")", relative_path(root, &op.path)),
            _ => continue,
        };
        let request = op.body.as_ref().map(|_| {
            request_type(doc, op).unwrap_or_else(|| format!("{}Request", names::pascal(&op.id)))
        });
        let response = op
            .response
            .as_ref()
            .map(|schema| java_type(doc, schema))
            .filter(|s| s != "Object");
        source.push_str(&format!("    {method_ann}\n"));
        if op.status != 200 {
            source.push_str(&format!("    @Status({})\n", op.status));
        }
        source.push_str(&access_annotation(op));
        source.push_str("    @ContractStub\n");
        let mut args = op
            .params
            .iter()
            .map(|p| parameter_decl(doc, p))
            .collect::<Vec<_>>();
        if let Some(request) = &request {
            args.push(format!(
                "@{} {request} request",
                if op.form { "Form" } else { "Body" }
            ));
        }
        let result = response
            .as_deref()
            .map(|t| format!("{t} "))
            .unwrap_or_default();
        let call = format!(
            "service.{}({})",
            java_ident(&op.id),
            op.params
                .iter()
                .map(|p| p.java_name.clone())
                .chain(request.iter().map(|_| "request".into()))
                .collect::<Vec<_>>()
                .join(", ")
        );
        let invocation = if result.is_empty() || result == "void " {
            format!("{call};")
        } else {
            format!("return {call};")
        };
        source.push_str(&format!(
            "    public {result}{}({}) {{ {invocation} }}\n\n",
            java_ident(&op.id),
            args.join(", ")
        ));
    }
    source.push_str("}\n");
    Ok(source)
}

fn custom_service_methods(doc: &Value, ops: &[Operation], service_name: &str) -> Result<String> {
    let mut source = String::new();
    for op in ops {
        let request_name = op.body.as_ref().map(|_| {
            request_type(doc, op).unwrap_or_else(|| format!("{}Request", names::pascal(&op.id)))
        });
        let response_type = op
            .response
            .as_ref()
            .map(|s| java_type(doc, s))
            .filter(|s| s != "Object");
        let mut args = op
            .params
            .iter()
            .map(|p| format!("{} {}", java_type(doc, &p.schema), p.java_name))
            .collect::<Vec<_>>();
        if let Some(name) = &request_name {
            args.push(format!("{name} request"));
        }
        let ret = response_type
            .as_ref()
            .map(|s| format!("{s} "))
            .unwrap_or_default();
        let example = op
            .example
            .clone()
            .or_else(|| op.response.as_ref().and_then(|s| example_json(doc, s)));
        source.push_str(&format!(
            "    @dev.blackmarlin.annotations.ContractStub\n    public {ret}{}({}) {{\n",
            java_ident(&op.id),
            args.join(", ")
        ));
        if let (Some(ty), Some(sample)) = (&response_type, example) {
            let escaped = java_string(&sample);
            if ty.contains('<') {
                source.push_str(&format!("        if (config.hasProfile(\"dev\")) return Json.read({escaped}, new tools.jackson.core.type.TypeReference<{ty}>() {{}});\n"));
            } else {
                source.push_str(&format!("        if (config.hasProfile(\"dev\")) return Json.read({escaped}, {ty}.class);\n"));
            }
        } else if ret.is_empty() {
            // No body to show: in dev the call succeeds, so the frontend can carry on.
            source.push_str("        if (config.hasProfile(\"dev\")) return;\n");
        }
        let expectation = response_type
            .as_ref()
            .map(|ty| format!("{ty} with status {}", op.status))
            .unwrap_or_else(|| format!("status {}", op.status));
        source.push_str(&format!("        throw new HttpStatusException(501, \"{}.{} isn't written yet: the contract expects {expectation}\");\n    }}\n\n",
            service_name,
            java_ident(&op.id)));
    }
    Ok(source)
}

fn request_type(doc: &Value, op: &Operation) -> Option<String> {
    op.body
        .as_ref()
        .and_then(|body| named_schema(doc, body).map(|(name, _)| name))
        .or_else(|| {
            op.body
                .as_ref()
                .filter(|body| resolve_schema(doc, body)["type"] == "object")
                .map(|_| format!("{}Request", names::pascal(&op.id)))
        })
}

fn named_schema<'a>(doc: &'a Value, schema: &'a Value) -> Option<(String, &'a Value)> {
    let name = schema["$ref"].as_str()?.rsplit('/').next()?.to_string();
    Some((name.clone(), &doc["components"]["schemas"][name]))
}

fn record_source(
    doc: &Value,
    name: &str,
    schema: &Value,
    pkg: &str,
    request: bool,
) -> Result<String> {
    let properties = schema["properties"]
        .as_object()
        .ok_or_else(|| anyhow::anyhow!("schema {name} must define object properties"))?;
    let required: BTreeSet<&str> = schema["required"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .collect();
    let mut imports = BTreeSet::new();
    let mut fields = Vec::new();
    for (wire, definition) in properties {
        let field = java_ident(wire);
        let ty = java_type(doc, definition);
        for standard in [
            "UUID",
            "Instant",
            "LocalDate",
            "BigDecimal",
            "List",
            "Map",
            "Upload",
            "Integer",
            "Long",
            "Double",
            "Boolean",
        ] {
            let fqn = match standard {
                "UUID" => Some("java.util.UUID"),
                "Instant" => Some("java.time.Instant"),
                "LocalDate" => Some("java.time.LocalDate"),
                "BigDecimal" => Some("java.math.BigDecimal"),
                "List" => Some("java.util.List"),
                "Map" => Some("java.util.Map"),
                "Upload" => Some("dev.blackmarlin.core.http.Upload"),
                _ => None,
            };
            if ty.contains(standard) {
                if let Some(fqn) = fqn {
                    imports.insert(fqn.to_string());
                }
            }
        }
        let simple_ty = ty.rsplit('.').next().unwrap_or(&ty);
        let mut annotation = String::new();
        // A field the server supplies (an id, readOnly, computed...) can be missing from a request.
        if required.contains(wire.as_str())
            && !is_primitive(&ty)
            && !contract::server_managed(wire, definition)
        {
            annotation.push_str("@NotNull ");
        }
        if definition["format"] == "email" {
            annotation.push_str("@Email ");
        }
        if definition["format"] == "binary" || definition["contentMediaType"].is_string() {
            if let Some(max_size) = definition["x-marlin-max-size"].as_str() {
                annotation.push_str(&format!("@MaxSize(\"{}\") ", java_escape(max_size)));
            }
            if let Some(content_type) = definition["x-marlin-content-type"].as_str() {
                annotation.push_str(&format!("@ContentType(\"{}\") ", java_escape(content_type)));
            }
        }
        let min_length = definition["minLength"].as_u64();
        let max_length = definition["maxLength"].as_u64();
        if min_length.is_some() || max_length.is_some() {
            let mut constraints = Vec::new();
            if let Some(min) = min_length {
                constraints.push(format!("min = {min}"));
            }
            if let Some(max) = max_length {
                constraints.push(format!("max = {max}"));
            }
            annotation.push_str(&format!("@Size({}) ", constraints.join(", ")));
        }
        if let Some(minimum) = definition["minimum"].as_i64() {
            annotation.push_str(&format!("@Min({minimum}) "));
        }
        if let Some(maximum) = definition["maximum"].as_i64() {
            annotation.push_str(&format!("@Max({maximum}) "));
        }
        if let Some(pattern) = definition["pattern"].as_str() {
            annotation.push_str(&format!("@Pattern(regexp = \"{}\") ", java_escape(pattern)));
        }
        fields.push(format!("    {annotation}{simple_ty} {field}"));
    }
    let mut source = format!("package {pkg};\n\nimport dev.blackmarlin.validation.*;\n");
    for import in imports {
        source.push_str(&format!("import {import};\n"));
    }
    source.push_str(&format!(
        "\n/** Contract {}. */\npublic record {name}(\n{}) {{\n}}\n",
        if request { "request" } else { "schema" },
        fields.join(",\n")
    ));
    Ok(source)
}

fn add_component_types(
    doc: &Value,
    dir: &Path,
    pkg: &str,
    files: &mut Files,
    stored_enums: bool,
    only: Option<&BTreeSet<String>>,
) -> Result<()> {
    for (name, schema) in doc["components"]["schemas"]
        .as_object()
        .into_iter()
        .flatten()
    {
        if only.is_some_and(|names| !names.contains(name)) {
            continue;
        }
        if let Some(values) = schema["enum"].as_array() {
            files.insert(
                dir.join(format!("{name}.java")),
                enum_source(name, values, pkg, stored_enums)?,
            );
        } else if schema["type"] == "object" && schema["properties"].is_object() {
            files.insert(
                dir.join(format!("{name}.java")),
                record_source(doc, name, schema, pkg, false)?,
            );
        }
    }
    Ok(())
}

fn enum_source(name: &str, values: &[Value], pkg: &str, stored: bool) -> Result<String> {
    if values.is_empty() {
        bail!("enum schema {name} has no values. Add at least one value.");
    }
    let constants = values
        .iter()
        .enumerate()
        .map(|(i, value)| {
            let stored_value = value
                .as_str()
                .map(str::to_string)
                .or_else(|| value.as_i64().map(|n| n.to_string()))
                .ok_or_else(|| {
                    anyhow::anyhow!("enum schema {name} must use string or integer values")
                })?;
            let const_name = screaming_snake(&stored_value);
            Ok(format!(
                "    {}{const_name}{}",
                if stored {
                    format!(
                        "@dev.blackmarlin.data.Stored(\"{}\")\n    ",
                        java_escape(&stored_value)
                    )
                } else {
                    String::new()
                },
                if i + 1 == values.len() { ";" } else { "," }
            ))
        })
        .collect::<Result<Vec<_>>>()?
        .join("\n");
    Ok(format!(
        "package {pkg};\n\npublic enum {name} {{\n{constants}\n}}\n"
    ))
}

fn screaming_snake(input: &str) -> String {
    let mut out = String::new();
    let mut previous_lower = false;
    for c in input.chars() {
        if c.is_ascii_alphanumeric() {
            if c.is_ascii_uppercase() && previous_lower {
                out.push('_');
            }
            out.push(c.to_ascii_uppercase());
            previous_lower = c.is_ascii_lowercase() || c.is_ascii_digit();
        } else if !out.is_empty() && !out.ends_with('_') {
            out.push('_');
            previous_lower = false;
        }
    }
    if out.is_empty() || out.as_bytes()[0].is_ascii_digit() {
        format!("VALUE_{out}")
    } else {
        out
    }
}

fn add_type_import(imports: &mut BTreeSet<String>, package: &str, ty: &str) {
    const BUILT_INS: &[&str] = &[
        "String",
        "UUID",
        "Instant",
        "LocalDate",
        "BigDecimal",
        "List",
        "Map",
        "Upload",
        "Integer",
        "Long",
        "Double",
        "Boolean",
        "Object",
        "void",
    ];
    for part in ty.split(|c: char| !c.is_ascii_alphanumeric() && c != '_' && c != '.') {
        if part.chars().next().is_some_and(char::is_uppercase)
            && !BUILT_INS.contains(&part)
            && !part.starts_with("java.")
        {
            imports.insert(format!("{package}.{part}"));
        }
    }
}

fn entity_source(
    doc: &Value,
    resource: &Resource,
    pkg: &str,
    dto_pkg: &str,
    id_type: &str,
    resources: &[Resource],
) -> Result<String> {
    let properties = resource.schema["properties"].as_object().unwrap();
    let required: BTreeSet<&str> = resource.schema["required"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .collect();
    let mut parts = Vec::new();
    let mut imports = BTreeSet::new();
    if !properties.contains_key("id") {
        parts.push(format!("    @Id {id_type} id"));
    }
    for (wire, schema) in properties {
        if schema["x-marlin-computed"] == true {
            continue;
        }
        let name = java_ident(wire);
        if schema["type"] == "array" && resource.children.iter().any(|child| child.field == name) {
            continue;
        }
        let reference = referenced_resource(wire, schema, resources);
        let ty = if wire == "id" {
            id_type.to_string()
        } else if let Some(target) = reference {
            resource_id_type(doc, target)
        } else {
            java_type(doc, schema)
        };
        type_imports(&ty, dto_pkg, &mut imports);
        let ty = json_wrapper(doc, schema, &name).unwrap_or(ty);
        let mut annotation = String::new();
        if wire == "id" {
            annotation.push_str("@Id ");
        }
        if wire == "createdAt" {
            annotation.push_str("@CreatedAt ");
        }
        if wire == "updatedAt" {
            annotation.push_str("@UpdatedAt ");
        }
        if wire == "version" {
            annotation.push_str("@Version ");
        }
        if wire == "tenantId"
            || schema["x-marlin-tenant"] == true
            || resource.schema["x-marlin-tenant"].as_str() == Some(wire)
            || resource.schema["x-marlin-tenant"] == true
                && wire.to_ascii_lowercase().ends_with("tenantid")
        {
            annotation.push_str("@TenantId ");
        }
        if schema["x-marlin-unique"] == true {
            annotation.push_str("@Unique ");
        }
        if schema["x-marlin-index"] == true || reference.is_some() {
            annotation.push_str("@Index ");
        }
        if matches!(
            resolve_schema(doc, schema)["type"].as_str(),
            Some("object" | "array")
        ) && scalar_array_sql(doc, schema).is_none()
        {
            annotation.push_str("@Json ");
        }
        if required.contains(wire.as_str()) || wire == "id" { /* SQL owns nullability. */ }
        parts.push(format!("    {annotation}{ty} {name}"));
    }
    let mut source = format!("package {pkg};\n\nimport dev.blackmarlin.data.*;\n");
    for import in imports {
        source.push_str(&format!("import {import};\n"));
    }
    let children = resource
        .children
        .iter()
        .map(|child| child.field.clone())
        .collect::<Vec<_>>();
    source.push_str(&format!(
        "\n@Table(\"{}\")\npublic record {}(\n{}) {{\n{}}}\n",
        names::snake(&resource.plural),
        resource.entity,
        parts.join(",\n"),
        json_records(doc, properties, &children)
    ));
    Ok(source)
}

/// Turns a freshly generated resource schema into a migration that can be applied after the
/// migrations this command already wrote. New tables and fields are additive; changed existing
/// column definitions are called out for manual review because their data migration is domain
/// specific.
fn migration_delta(previous: &str, requested: &str) -> (Vec<String>, Vec<String>) {
    let previous_statements = sql_statements(previous);
    let requested_statements = sql_statements(requested);
    let previous_set = previous_statements.iter().cloned().collect::<BTreeSet<_>>();
    let mut previous_tables = previous_statements
        .iter()
        .filter_map(|statement| parse_create_table(statement))
        .collect::<BTreeMap<_, _>>();
    for statement in &previous_statements {
        if let Some((table, column, definition)) = parse_add_column(statement) {
            previous_tables
                .entry(table)
                .or_default()
                .insert(column, definition);
        }
    }
    let requested_tables = requested_statements
        .iter()
        .filter_map(|statement| parse_create_table(statement))
        .collect::<BTreeMap<_, _>>();
    let mut statements = Vec::new();
    let mut notes = Vec::new();

    for statement in requested_statements {
        if let Some((table, columns)) = parse_create_table(&statement) {
            let Some(old_columns) = previous_tables.get(&table) else {
                statements.push(format!("{statement};"));
                continue;
            };
            for (name, definition) in columns {
                match old_columns.get(&name) {
                    None => statements.push(format!("alter table {table} add column {definition};")),
                    Some(old) if old != &definition => notes.push(format!(
                        "{table}.{name} changed from `{old}` to `{definition}`; update its existing migration with the intended data conversion."
                    )),
                    _ => {}
                }
            }
        } else if !previous_set.contains(&statement) {
            statements.push(format!("{statement};"));
        }
    }

    for (table, old_columns) in &previous_tables {
        let Some(new_columns) = requested_tables.get(table) else {
            notes.push(format!(
                "table {table} is no longer in the contract; its existing table was kept. Add a reviewed drop migration if that is intended."
            ));
            continue;
        };
        for column in old_columns.keys() {
            if !new_columns.contains_key(column) {
                notes.push(format!(
                    "{table}.{column} is no longer in the contract; its existing column was kept. Add a reviewed drop migration if that is intended."
                ));
            }
        }
    }

    (statements, notes)
}

fn sql_statements(sql: &str) -> Vec<String> {
    sql.lines()
        .filter(|line| !line.trim_start().starts_with("--"))
        .collect::<Vec<_>>()
        .join("\n")
        .split(';')
        .map(str::trim)
        .filter(|statement| !statement.is_empty())
        .map(str::to_string)
        .collect()
}

#[cfg(test)]
mod migration_delta_tests {
    use super::*;

    #[test]
    fn contract_migrations_add_new_fields_and_tables_without_recreating_existing_tables() {
        let old = "-- first scaffold\ncreate table orders (\n    id uuid primary key,\n    customer_id uuid not null\n);\ncreate index orders_customer_id_idx on orders (customer_id);\n";
        let requested = "-- latest contract\ncreate table orders (\n    id uuid primary key,\n    customer_id uuid not null,\n    status varchar(80) not null\n);\ncreate index orders_customer_id_idx on orders (customer_id);\ncreate table order_notes (\n    id uuid primary key,\n    order_id uuid not null\n);\ncreate index order_notes_order_id_idx on order_notes (order_id);\n";
        let (delta, notes) = migration_delta(old, requested);
        assert!(
            delta.contains(
                &"alter table orders add column status varchar(80) not null;".to_string()
            ),
            "{delta:?}"
        );
        assert!(
            delta
                .iter()
                .any(|statement| statement.starts_with("create table order_notes")),
            "{delta:?}"
        );
        assert!(
            delta.contains(
                &"create index order_notes_order_id_idx on order_notes (order_id);".to_string()
            ),
            "{delta:?}"
        );
        assert!(
            !delta
                .iter()
                .any(|statement| statement.starts_with("create table orders")),
            "{delta:?}"
        );
        assert!(notes.is_empty(), "{notes:?}");
        let history = format!("{old}\n{}", delta.join("\n"));
        assert!(migration_delta(&history, requested).0.is_empty());
    }

    #[test]
    fn contract_migration_calls_out_changed_existing_columns() {
        let old =
            "create table orders (\n    id uuid primary key,\n    status varchar(40) not null\n);";
        let requested =
            "create table orders (\n    id uuid primary key,\n    status varchar(80) not null\n);";
        let (delta, notes) = migration_delta(old, requested);
        assert!(delta.is_empty(), "{delta:?}");
        assert!(
            notes
                .iter()
                .any(|note| note.contains("orders.status changed")),
            "{notes:?}"
        );
    }
}

fn parse_create_table(statement: &str) -> Option<(String, BTreeMap<String, String>)> {
    let rest = statement.strip_prefix("create table ")?;
    let (table, definition) = rest.split_once('(')?;
    let table = table.trim().to_string();
    let columns = definition
        .rsplit_once(')')?
        .0
        .lines()
        .map(|line| line.trim().trim_end_matches(',').trim())
        .filter(|line| !line.is_empty())
        .filter_map(|line| {
            let name = line.split_whitespace().next()?.to_string();
            Some((name, line.to_string()))
        })
        .collect();
    Some((table, columns))
}

fn parse_add_column(statement: &str) -> Option<(String, String, String)> {
    let rest = statement.strip_prefix("alter table ")?;
    let (table, definition) = rest.split_once(" add column ")?;
    let definition = definition.trim();
    let column = definition.split_whitespace().next()?.to_string();
    Some((table.trim().to_string(), column, definition.to_string()))
}

fn migration(
    doc: &Value,
    resource: &Resource,
    resources: &[Resource],
    constraints: &mut Vec<String>,
) -> String {
    let properties = resource.schema["properties"].as_object().unwrap();
    let required: BTreeSet<&str> = resource.schema["required"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .collect();
    let table = names::snake(&resource.plural);
    let mut columns = Vec::new();
    let mut indexes = Vec::new();
    for (wire, schema) in properties {
        if schema["x-marlin-computed"] == true {
            continue;
        }
        if resource
            .children
            .iter()
            .any(|child| child.field == java_ident(wire))
        {
            continue;
        }
        let column = names::snake(wire);
        let reference = referenced_resource(wire, schema, resources);
        let ty = if let Some(target) = reference {
            sql_id_type(doc, target)
        } else {
            sql_type(doc, schema)
        };
        let primary = wire == "id";
        let mut line = format!("    {column} {ty}");
        if primary {
            line.push_str(" primary key");
        }
        if required.contains(wire.as_str()) && !primary {
            line.push_str(" not null");
        }
        if wire == "createdAt" || wire == "updatedAt" {
            line.push_str(" default now()");
        }
        if wire == "version" {
            line.push_str(" default 0");
        }
        columns.push(line);
        if let Some(target) = reference {
            let constraint = format!("fk_{}_{}", table, column);
            constraints.push(format!("alter table {table} add constraint {constraint} foreign key ({column}) references {}(id);", names::snake(&target.plural)));
        }
        if schema["x-marlin-unique"] == true {
            indexes.push(format!(
                "create unique index {}_{}_key on {table} ({column});",
                table, column
            ));
        }
        if schema["x-marlin-index"] == true || reference.is_some() {
            indexes.push(format!(
                "create index {}_{}_idx on {table} ({column});",
                table, column
            ));
        }
    }
    if !properties.contains_key("id") {
        columns.insert(0, "    id uuid primary key".into());
    }
    let mut text = format!("create table {table} (\n{}\n);\n", columns.join(",\n"));
    for index in indexes {
        text.push_str(&index);
        text.push('\n');
    }
    for child in &resource.children {
        let parent_id = java_ident(&resource.name) + "Id";
        let parent_column = names::snake(&parent_id);
        let mut child_columns = vec![
            "    id uuid primary key".to_string(),
            format!(
                "    {parent_column} {} not null references {table}(id) on delete cascade",
                sql_id_type(doc, resource)
            ),
        ];
        let mut child_indexes = vec![format!(
            "create index {}_{}_idx on {} ({});",
            child.table, parent_column, child.table, parent_column
        )];
        let child_required: BTreeSet<&str> = child.schema["required"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .collect();
        for (field, schema) in child.schema["properties"].as_object().into_iter().flatten() {
            if field == "id" || schema["x-marlin-computed"] == true {
                continue;
            }
            let column = names::snake(field);
            let mut line = format!("    {column} {}", sql_type(doc, schema));
            if child_required.contains(field.as_str()) {
                line.push_str(" not null");
            }
            child_columns.push(line);
            if schema["x-marlin-unique"] == true {
                child_indexes.push(format!(
                    "create unique index {}_{}_key on {} ({});",
                    child.table, column, child.table, column
                ));
            }
            if schema["x-marlin-index"] == true {
                child_indexes.push(format!(
                    "create index {}_{}_idx on {} ({});",
                    child.table, column, child.table, column
                ));
            }
        }
        text.push_str(&format!(
            "\ncreate table {} (\n{}\n);\n",
            child.table,
            child_columns.join(",\n")
        ));
        for index in child_indexes {
            text.push_str(&index);
            text.push('\n');
        }
    }
    text
}

/// A row count (a `long`) as the contract's `total` field type: an `int` when it says `integer`
/// without `format: int64`.
fn count_value(doc: &Value, schema: &Value, count: &str) -> String {
    if java_type(doc, schema) == "Integer" {
        format!("Math.toIntExact({count})")
    } else {
        count.to_string()
    }
}
/// Adds the imports a field type needs: each type name in it (`List<OrderLinesItem>` holds two)
/// from the JDK or Marlin, or from the DTO package for the contract's own records and enums.
fn type_imports(ty: &str, dto_pkg: &str, imports: &mut BTreeSet<String>) {
    for name in ty
        .split(|c: char| !(c.is_alphanumeric() || c == '_'))
        .filter(|t| !t.is_empty())
    {
        let fqn = match name {
            "UUID" => "java.util.UUID".to_string(),
            "Instant" => "java.time.Instant".to_string(),
            "LocalDate" => "java.time.LocalDate".to_string(),
            "BigDecimal" => "java.math.BigDecimal".to_string(),
            "List" => "java.util.List".to_string(),
            "Map" => "java.util.Map".to_string(),
            "Upload" => "dev.blackmarlin.core.http.Upload".to_string(),
            "String" | "Integer" | "Long" | "Double" | "Float" | "Short" | "Byte" | "Boolean"
            | "Object" => continue,
            other if other.chars().next().is_some_and(char::is_uppercase) => {
                format!("{dto_pkg}.{other}")
            }
            _ => continue,
        };
        imports.insert(fqn);
    }
}

fn child_entity_source(
    doc: &Value,
    resource: &Resource,
    child: &ChildResource,
    pkg: &str,
    id_type: &str,
    dto_pkg: &str,
) -> Result<String> {
    let parent_id = java_ident(&resource.name) + "Id";
    let mut parts = vec![
        "    @Id UUID id".to_string(),
        format!("    @Index {id_type} {parent_id}"),
    ];
    let mut imports = BTreeSet::from(["java.util.UUID".to_string()]);
    if id_type == "UUID" {
        imports.insert("java.util.UUID".into());
    }
    for (wire, schema) in child.schema["properties"].as_object().into_iter().flatten() {
        if wire == "id" || schema["x-marlin-computed"] == true {
            continue;
        }
        let ty = java_type(doc, schema);
        type_imports(&ty, dto_pkg, &mut imports);
        let ty = json_wrapper(doc, schema, &java_ident(wire)).unwrap_or(ty);
        let annotation = if matches!(
            resolve_schema(doc, schema)["type"].as_str(),
            Some("array" | "object")
        ) && scalar_array_sql(doc, schema).is_none()
        {
            "@Json "
        } else {
            ""
        };
        parts.push(format!("    {annotation}{ty} {}", java_ident(wire)));
    }
    let mut source = format!("package {pkg};\n\nimport dev.blackmarlin.data.*;\n");
    for import in imports {
        source.push_str(&format!("import {import};\n"));
    }
    let properties = child.schema["properties"]
        .as_object()
        .cloned()
        .unwrap_or_default();
    source.push_str(&format!(
        "\n@Table(\"{}\")\npublic record {}(\n{}) {{\n{}}}\n",
        child.table,
        child.entity,
        parts.join(",\n"),
        json_records(doc, &properties, &["id".to_string()])
    ));
    Ok(source)
}

fn relation_shape_source(
    resource: &Resource,
    pkg: &str,
    entity_pkg: &str,
    id_type: &str,
) -> String {
    let shape = format!("{}WithRelations", resource.plural);
    let mut source = format!(
        "package {pkg};\n\nimport dev.blackmarlin.data.Via;\nimport java.util.List;\nimport {entity_pkg}.{};\n",
        resource.entity
    );
    for child in &resource.children {
        source.push_str(&format!("import {entity_pkg}.{};\n", child.entity));
    }
    let fields = resource
        .children
        .iter()
        .map(|child| {
            format!(
                "    @Via(\"{}_id\") List<{}> {}",
                names::snake(&resource.name),
                child.entity,
                child.field
            )
        })
        .collect::<Vec<_>>();
    let fields = std::iter::once(format!(
        "    {} {}",
        resource.entity,
        java_ident(&resource.name)
    ))
    .chain(fields)
    .collect::<Vec<_>>()
    .join(",\n");
    let _ = id_type;
    source.push_str(&format!("\npublic record {shape}(\n{fields}\n) {{\n}}\n"));
    source
}

/// The Postgres array type for a list marlin-data stores as an array (`List` of `String`, `UUID`,
/// `Integer` or `Long`), or None for a list stored as JSON.
fn scalar_array_sql(doc: &Value, schema: &Value) -> Option<&'static str> {
    let schema = resolve_schema(doc, schema);
    if schema["type"] != "array" {
        return None;
    }
    let items = resolve_schema(doc, &schema["items"]);
    if items["enum"].is_array() {
        return None;
    }
    match (items["type"].as_str(), items["format"].as_str()) {
        (Some("string"), Some("uuid")) => Some("uuid[]"),
        (Some("string"), Some("date" | "date-time" | "binary")) => None,
        (Some("string"), _) => Some("text[]"),
        (Some("integer"), Some("int64")) => Some("bigint[]"),
        (Some("integer"), _) => Some("integer[]"),
        _ => None,
    }
}

/// marlin-data stores `@Json` only for records and plain classes, so a list or map it can't store
/// as an array column lives in a record nested in its entity: `record TagsJson(List<Tag> value)`.
/// Returns that record's name, or None when the field is stored as it is.
fn json_wrapper(doc: &Value, schema: &Value, name: &str) -> Option<String> {
    let ty = java_type(doc, schema);
    ((ty.starts_with("List<") || ty.starts_with("Map<")) && scalar_array_sql(doc, schema).is_none())
        .then(|| format!("{}Json", names::pascal(name)))
}

/// `value` as the entity stores the field: wrapped in its JSON record when it needs one.
fn to_entity(doc: &Value, schema: &Value, entity: &str, name: &str, value: &str) -> String {
    match json_wrapper(doc, schema, name) {
        Some(wrapper) => format!("{value} == null ? null : new {entity}.{wrapper}({value})"),
        None => value.to_string(),
    }
}

/// `value`, read from the entity, as the API returns the field.
fn from_entity(doc: &Value, schema: &Value, name: &str, value: &str) -> String {
    match json_wrapper(doc, schema, name) {
        Some(_) => format!("{value} == null ? null : {value}.value()"),
        None => value.to_string(),
    }
}

/// The JSON records nested in an entity, one per field `json_wrapper` names.
fn json_records(
    doc: &Value,
    properties: &serde_json::Map<String, Value>,
    skip: &[String],
) -> String {
    properties
        .iter()
        .filter(|(wire, schema)| {
            schema["x-marlin-computed"] != true && !skip.contains(&java_ident(wire))
        })
        .filter_map(|(wire, schema)| {
            let name = java_ident(wire);
            json_wrapper(doc, schema, &name).map(|wrapper| {
                format!(
                    "    /** {name}, stored as JSON. */\n    public record {wrapper}({} value) {{\n    }}\n",
                    java_type(doc, schema)
                )
            })
        })
        .collect()
}

fn sql_type(doc: &Value, schema: &Value) -> String {
    if let Some(array) = scalar_array_sql(doc, schema) {
        return array.into();
    }
    let schema = resolve_schema(doc, schema);
    if schema["enum"].is_array() {
        return format!("varchar({})", schema["maxLength"].as_u64().unwrap_or(80));
    }
    match schema["format"].as_str().unwrap_or("") {
        "uuid" => "uuid".into(),
        "date" => "date".into(),
        "date-time" => "timestamp with time zone".into(),
        _ => match schema["type"].as_str().unwrap_or("") {
            "integer" => {
                if schema["format"] == "int64" {
                    "bigint".into()
                } else {
                    "integer".into()
                }
            }
            "number" => "numeric".into(),
            "boolean" => "boolean".into(),
            "array" | "object" => "jsonb".into(),
            "string" => schema["maxLength"]
                .as_u64()
                .map(|n| format!("varchar({n})"))
                .unwrap_or_else(|| "text".into()),
            _ => "jsonb".into(),
        },
    }
}

fn referenced_resource<'a>(
    field: &str,
    schema: &Value,
    resources: &'a [Resource],
) -> Option<&'a Resource> {
    let explicit = schema["x-marlin-references"]
        .as_str()
        .or_else(|| schema["x-marlin"].get("references").and_then(Value::as_str));
    let schema_name = schema["$ref"].as_str().and_then(|r| r.rsplit('/').next());
    let inferred = field
        .strip_suffix("Id")
        .or_else(|| field.strip_suffix("ID"));
    resources.iter().find(|resource| {
        let table = names::snake(&resource.plural);
        let matches_resource = |value: &str| {
            [
                resource.name.as_str(),
                resource.plural.as_str(),
                resource.entity.as_str(),
                table.as_str(),
            ]
            .iter()
            .any(|name| value.eq_ignore_ascii_case(name) || value.ends_with(&format!("/{name}")))
        };
        explicit.is_some_and(matches_resource)
            || schema_name.is_some_and(|name| {
                name.eq_ignore_ascii_case(resource.entity.trim_end_matches("Entity"))
                    || name.eq_ignore_ascii_case(&resource.name)
            })
            || inferred.is_some_and(|name| name.eq_ignore_ascii_case(&resource.name))
    })
}

fn resource_id_schema(resource: &Resource) -> Option<&Value> {
    resource.schema["properties"].get("id")
}

fn resource_id_type(doc: &Value, resource: &Resource) -> String {
    resource_id_schema(resource)
        .map(|schema| java_type(doc, schema))
        .filter(|ty| ty != "Object")
        .unwrap_or_else(|| "UUID".into())
}

fn sql_id_type(doc: &Value, resource: &Resource) -> String {
    resource_id_schema(resource)
        .map(|schema| sql_type(doc, schema))
        .unwrap_or_else(|| "uuid".into())
}

fn java_type(doc: &Value, input: &Value) -> String {
    let schema = resolve_schema(doc, input);
    if let Some(reference) = input["$ref"].as_str().or_else(|| schema["$ref"].as_str()) {
        return names::pascal(reference.rsplit('/').next().unwrap_or("Value"));
    }
    if schema["enum"].is_array() {
        return names::pascal(schema["title"].as_str().unwrap_or("Value"));
    }
    if schema["type"].as_array().is_some() {
        let kind = schema["type"]
            .as_array()
            .and_then(|a| a.iter().filter_map(Value::as_str).find(|k| *k != "null"))
            .unwrap_or("object");
        return java_type(doc, &json!({"type":kind, "format":schema["format"]}));
    }
    match (
        schema["type"].as_str().unwrap_or(""),
        schema["format"].as_str().unwrap_or(""),
    ) {
        ("string", "uuid") => "UUID".into(),
        ("string", "date") => "LocalDate".into(),
        ("string", "date-time") => "Instant".into(),
        ("string", "binary") => "Upload".into(),
        ("string", _) => "String".into(),
        ("integer", "int64") => "Long".into(),
        ("integer", _) => "Integer".into(),
        ("number", "float" | "double") => "Double".into(),
        ("number", _) => "BigDecimal".into(),
        ("boolean", _) => "Boolean".into(),
        ("array", _) => format!("List<{}>", java_type(doc, &schema["items"])),
        ("object", _) => "Map<String, Object>".into(),
        _ => "Object".into(),
    }
}

fn resolve_schema(doc: &Value, input: &Value) -> Value {
    if let Some(reference) = input["$ref"].as_str() {
        if let Some(name) = reference.rsplit('/').next() {
            return doc["components"]["schemas"][name].clone();
        }
    }
    input.clone()
}

fn example_json(doc: &Value, schema: &Value) -> Option<String> {
    if let Some(example) = schema.get("example") {
        return serde_json::to_string(example).ok();
    }
    let schema = resolve_schema(doc, schema);
    if let Some(example) = schema.get("example") {
        return serde_json::to_string(example).ok();
    }
    if let Some(default) = schema.get("default") {
        return serde_json::to_string(default).ok();
    }
    if let Some(values) = schema["enum"].as_array() {
        return values.first().and_then(|v| serde_json::to_string(v).ok());
    }
    match schema["type"].as_str().unwrap_or("") {
        "object" => {
            let required: BTreeSet<&str> = schema["required"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .collect();
            let mut object = serde_json::Map::new();
            for (name, field) in schema["properties"].as_object().into_iter().flatten() {
                if required.contains(name.as_str()) {
                    object.insert(
                        name.clone(),
                        serde_json::from_str(&example_json(doc, field)?).ok()?,
                    );
                }
            }
            (!object.is_empty())
                .then(|| serde_json::to_string(&Value::Object(object)).ok())
                .flatten()
        }
        _ => None,
    }
}

fn constructor_values(
    doc: &Value,
    schema: &Value,
    entity: &str,
    request: &str,
    requests: &BTreeMap<String, (Value, String)>,
    children: &[ChildResource],
    create: bool,
) -> String {
    let request_schema = requests
        .get(request)
        .map(|x| x.0.clone())
        .unwrap_or_else(|| resolve_schema(doc, &json!({})));
    let props = schema["properties"]
        .as_object()
        .into_iter()
        .flatten()
        .filter(|(wire, def)| {
            def["x-marlin-computed"] != true
                && !children.iter().any(|child| child.field == java_ident(wire))
        });
    let mut values = props
        .map(|(wire, def)| {
            let name = java_ident(wire);
            if wire == "id" {
                return if create { "null".into() } else { "id".into() };
            }
            if wire == "version" {
                return if create {
                    "0".into()
                } else {
                    "current.version()".into()
                };
            }
            if wire == "createdAt" {
                return if create {
                    "null".into()
                } else {
                    "current.createdAt()".into()
                };
            }
            if wire == "updatedAt" {
                return if create {
                    "null".into()
                } else {
                    "java.time.Instant.now()".into()
                };
            }
            if wire == "tenantId" && !create {
                return "current.tenantId()".into();
            }
            if request_schema["properties"].get(wire).is_some() {
                return to_entity(doc, def, entity, &name, &format!("request.{name}()"));
            }
            if def.get("default").is_some() {
                return serde_json::to_string(&def["default"]).unwrap_or_else(|_| "null".into());
            }
            "null".into()
        })
        .collect::<Vec<_>>();
    if !schema["properties"]
        .as_object()
        .is_some_and(|p| p.contains_key("id"))
    {
        values.insert(0, if create { "null".into() } else { "id".into() });
    }
    values.join(", ")
}

fn access_annotation(op: &Operation) -> String {
    if op.public {
        return "    @Public\n".into();
    }
    if !op.roles.is_empty() {
        return format!(
            "    @Roles({})\n",
            op.roles
                .iter()
                .map(|s| format!("\"{}\"", java_escape(s)))
                .collect::<Vec<_>>()
                .join(", ")
        );
    }
    if !op.permissions.is_empty() {
        return format!(
            "    @Permission({})\n",
            op.permissions
                .iter()
                .map(|s| format!("\"{}\"", java_escape(s)))
                .collect::<Vec<_>>()
                .join(", ")
        );
    }
    "    @Authenticated\n".into()
}

fn param_annotation(location: &str) -> &'static str {
    match location {
        "path" => "Param",
        "header" => "Header",
        _ => "Query",
    }
}

fn parameter_decl(doc: &Value, parameter: &Parameter) -> String {
    let required = if parameter.required {
        "@dev.blackmarlin.validation.NotNull "
    } else {
        ""
    };
    format!(
        "@{}(\"{}\") {required}{} {}",
        param_annotation(&parameter.location),
        java_escape(&parameter.name),
        java_type(doc, &parameter.schema),
        parameter.java_name
    )
}

fn relative_path(root: &str, path: &str) -> String {
    path.strip_prefix(root).unwrap_or(path).to_string()
}

fn java_ident(input: &str) -> String {
    let pascal = names::pascal(input);
    let mut chars = pascal.chars();
    let first = chars.next().unwrap_or('x').to_lowercase().to_string();
    let rest: String = chars.collect();
    let result = format!("{first}{rest}")
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_')
        .collect::<String>();
    const RESERVED: &[&str] = &[
        "abstract",
        "assert",
        "boolean",
        "break",
        "byte",
        "case",
        "catch",
        "char",
        "class",
        "const",
        "continue",
        "default",
        "do",
        "double",
        "else",
        "enum",
        "extends",
        "final",
        "finally",
        "float",
        "for",
        "goto",
        "if",
        "implements",
        "import",
        "instanceof",
        "int",
        "interface",
        "long",
        "native",
        "new",
        "package",
        "private",
        "protected",
        "public",
        "return",
        "short",
        "static",
        "strictfp",
        "super",
        "switch",
        "synchronized",
        "this",
        "throw",
        "throws",
        "transient",
        "try",
        "void",
        "volatile",
        "while",
        "true",
        "false",
        "null",
        "record",
        "sealed",
        "permits",
        "var",
        "yield",
    ];
    if result.is_empty() || result.chars().next().is_some_and(|c| c.is_ascii_digit()) {
        format!("_{result}")
    } else if RESERVED.contains(&result.as_str()) {
        format!("{result}_")
    } else {
        result
    }
}

fn is_primitive(ty: &str) -> bool {
    matches!(ty, "int" | "long" | "boolean" | "double" | "float")
}
fn java_escape(value: &str) -> String {
    value
        .replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', "\\n")
}
fn java_string(value: &str) -> String {
    format!("\"{}\"", java_escape(value))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    fn fixture() -> (Project, Value) {
        fixture_with(SHOP)
    }

    fn fixture_with(contract: &str) -> (Project, Value) {
        static NEXT: AtomicU64 = AtomicU64::new(0);
        let root = std::env::temp_dir().join(format!(
            "marlin-contract-scaffold-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = std::fs::remove_dir_all(&root);
        let base = root.join("src/main/java/com/acme/shop");
        std::fs::create_dir_all(&base).unwrap();
        std::fs::create_dir_all(root.join("src/main/resources/db/migration")).unwrap();
        std::fs::write(
            root.join("marlin.yml"),
            "name: shop\nbase-package: com.acme.shop\narchitecture: feature\n",
        )
        .unwrap();
        std::fs::write(base.join("AppModule.java"), "package com.acme.shop;\n\nimport dev.blackmarlin.annotations.Module;\n\n@Module(imports = {})\npublic final class AppModule {}\n").unwrap();
        std::fs::write(
            root.join("src/main/resources/db/migration/V1__initial.sql"),
            "select 1;\n",
        )
        .unwrap();
        let project = Project::load(&root).unwrap();
        let doc: Value = serde_yaml::from_str(contract).unwrap();
        (project, doc)
    }

    const SHOP: &str = r##"
openapi: 3.1.0
info: { title: Shop, version: "1" }
security: [{ bearerAuth: [] }]
paths:
  /customers:
    get:
      operationId: listCustomers
      parameters:
        - { name: page, in: query, schema: { type: integer } }
        - { name: size, in: query, schema: { type: integer } }
      responses:
        "200":
          description: Customers
          content:
            application/json:
              schema: { type: array, items: { $ref: "#/components/schemas/Customer" } }
  /orders:
    get:
      operationId: listOrders
      parameters:
        - { name: limit, in: query, schema: { type: integer } }
        - { name: cursor, in: query, schema: { type: string } }
      responses:
        "200":
          description: Orders
          content:
            application/json:
              schema: { $ref: "#/components/schemas/OrderPage" }
    post:
      operationId: createOrder
      requestBody:
        required: true
        content:
          application/json:
            schema: { $ref: "#/components/schemas/CreateOrder" }
      responses:
        "201":
          description: Created
          content:
            application/json:
              schema: { $ref: "#/components/schemas/Order" }
  /orders/{id}:
    get:
      operationId: getOrder
      parameters:
        - { name: id, in: path, required: true, schema: { type: string, format: uuid } }
      responses:
        "200":
          description: Order
          content:
            application/json:
              schema: { $ref: "#/components/schemas/Order" }
    put:
      operationId: updateOrder
      parameters:
        - { name: id, in: path, required: true, schema: { type: string, format: uuid } }
      requestBody:
        required: true
        content:
          application/json:
            schema: { $ref: "#/components/schemas/CreateOrder" }
      responses:
        "200":
          description: Updated
          content:
            application/json:
              schema: { $ref: "#/components/schemas/Order" }
    patch:
      operationId: patchOrder
      parameters:
        - { name: id, in: path, required: true, schema: { type: string, format: uuid } }
      requestBody:
        required: true
        content:
          application/json:
            schema: { $ref: "#/components/schemas/PatchOrder" }
      responses:
        "200":
          description: Patched
          content:
            application/json:
              schema: { $ref: "#/components/schemas/Order" }
  /orders/{id}/cancel:
    post:
      operationId: cancelOrder
      parameters:
        - { name: id, in: path, required: true, schema: { type: string, format: uuid } }
      responses:
        "200":
          description: Order
          content:
            application/json:
              schema:
                $ref: "#/components/schemas/Order"
                example: { id: "00000000-0000-0000-0000-000000000001", status: PENDING, lines: [] }
components:
  schemas:
    Customer:
      type: object
      required: [id, email]
      properties:
        id: { type: string, format: uuid, readOnly: true }
        email: { type: string, format: email, maxLength: 200, x-marlin-unique: true }
    Order:
      type: object
      required: [id, customerId, status]
      properties:
        id: { type: string, format: uuid, readOnly: true }
        customerId: { type: string, format: uuid, x-marlin-references: customers }
        status: { type: string, enum: [PENDING, PAID] }
        lines:
          type: array
          items:
            type: object
            required: [sku, quantity]
            properties:
              sku: { type: string, minLength: 1 }
              quantity: { type: integer, minimum: 1 }
    CreateOrder:
      type: object
      required: [customerId, status]
      properties:
        customerId: { type: string, format: uuid }
        status: { type: string, enum: [PENDING, PAID] }
        lines:
          type: array
          items:
            type: object
            properties:
              sku: { type: string }
              quantity: { type: integer }
    PatchOrder:
      type: object
      properties:
        status: { type: string, enum: [PENDING, PAID] }
        lines:
          type: array
          items:
            type: object
            properties:
              sku: { type: string }
              quantity: { type: integer }
    OrderPage:
      type: object
      required: [items]
      properties:
        items: { type: array, items: { $ref: "#/components/schemas/Order" } }
        next: { type: [string, "null"] }
"##;

    /// The contract from the first real scaffold trial: a page-object list, a scalar list, a
    /// reference to a resource without a table, a pattern, and routes that aren't CRUD.
    const LIBRARY: &str = r##"
openapi: 3.1.0
info: { title: Library, version: "1" }
paths:
  /authors:
    post:
      operationId: createAuthor
      requestBody:
        required: true
        content: { application/json: { schema: { $ref: "#/components/schemas/CreateAuthor" } } }
      responses:
        "201":
          description: Created
          content: { application/json: { schema: { $ref: "#/components/schemas/Author" } } }
  /books:
    get:
      operationId: listBooks
      parameters:
        - { name: page, in: query, schema: { type: integer } }
        - { name: size, in: query, schema: { type: integer } }
      responses:
        "200":
          description: Books
          content: { application/json: { schema: { $ref: "#/components/schemas/BookPage" } } }
    post:
      operationId: createBook
      requestBody:
        required: true
        content: { application/json: { schema: { $ref: "#/components/schemas/CreateBook" } } }
      responses:
        "201":
          description: Created
          content: { application/json: { schema: { $ref: "#/components/schemas/Book" } } }
  /books/{id}:
    get:
      operationId: getBook
      parameters:
        - { name: id, in: path, required: true, schema: { type: string, format: uuid } }
      responses:
        "200":
          description: Book
          content: { application/json: { schema: { $ref: "#/components/schemas/Book" } } }
    delete:
      operationId: deleteBook
      parameters:
        - { name: id, in: path, required: true, schema: { type: string, format: uuid } }
      responses:
        "204": { description: Deleted }
components:
  schemas:
    Author:
      type: object
      required: [id, name]
      properties:
        id: { type: string, format: uuid, readOnly: true }
        name: { type: string }
    CreateAuthor:
      type: object
      required: [name]
      properties:
        name: { type: string }
    Book:
      type: object
      required: [id, isbn, authorId]
      properties:
        id: { type: string, format: uuid, readOnly: true }
        isbn: { type: string, pattern: "^[0-9]{13}$" }
        authorId: { type: string, format: uuid, x-marlin-references: Author }
        tags: { type: array, items: { type: string } }
        ratings: { type: array, items: { type: integer, format: int64 } }
        genres: { type: array, items: { type: string, enum: [FICTION, HISTORY] } }
        details: { type: object, additionalProperties: { type: string } }
    CreateBook:
      type: object
      required: [isbn, authorId]
      properties:
        isbn: { type: string, pattern: "^[0-9]{13}$" }
        authorId: { type: string, format: uuid }
        tags: { type: array, items: { type: string } }
        ratings: { type: array, items: { type: integer, format: int64 } }
        genres: { type: array, items: { type: string, enum: [FICTION, HISTORY] } }
        details: { type: object, additionalProperties: { type: string } }
    BookPage:
      type: object
      required: [items, page, size, total]
      properties:
        items: { type: array, items: { $ref: "#/components/schemas/Book" } }
        page: { type: integer }
        size: { type: integer }
        total: { type: integer }
"##;

    #[test]
    fn fields_the_server_supplies_are_not_required_in_a_request() {
        let schema = json!({
            "type": "object",
            "required": ["id", "title", "slug", "createdAt"],
            "properties": {
                "id": { "type": "string", "format": "uuid", "readOnly": true },
                "title": { "type": "string" },
                "slug": { "type": "string", "x-marlin-computed": true },
                "createdAt": { "type": "string", "format": "date-time" }
            }
        });
        let source = record_source(&json!({}), "Book", &schema, "shop.books", false).unwrap();
        assert!(source.contains("    UUID id,"), "{source}");
        assert!(source.contains("    @NotNull String title,"), "{source}");
        assert!(source.contains("    String slug,"), "{source}");
        assert!(source.contains("    Instant createdAt) {"), "{source}");
    }

    #[test]
    fn the_library_trial_scaffolds_code_that_compiles() {
        let (project, mut doc) = fixture_with(LIBRARY);
        normalize_component_schemas(&mut doc);
        let operations = operations(&doc);
        let resources = resources(&doc, &operations);
        let book = resources.iter().find(|r| r.name == "book").unwrap();
        assert!(resources.iter().all(|r| r.name != "author"));
        let mut files = Files::new();
        let mut registrations = Vec::new();
        add_resource(
            &project,
            &doc,
            book,
            &resources,
            "DatabaseModule",
            "import com.acme.shop.database.DatabaseModule;\n",
            &mut files,
            &mut registrations,
        )
        .unwrap();
        let entity = files
            .values()
            .find(|text| text.contains("record BookEntity"))
            .unwrap();
        // marlin-data stores lists of strings and longs as Postgres arrays, and refuses @Json on them.
        assert!(entity.contains("List<String> tags"), "{entity}");
        assert!(entity.contains("List<Long> ratings"), "{entity}");
        // Other lists and maps live in a record nested in the entity, which @Json can store.
        assert!(entity.contains("@Json GenresJson genres"), "{entity}");
        assert!(entity.contains("@Json DetailsJson details"), "{entity}");
        assert!(
            entity.contains("public record GenresJson(List<BookGenre> value)"),
            "{entity}"
        );
        assert!(!entity.contains("@Json List"), "{entity}");
        assert!(!entity.contains("@Json Map"), "{entity}");
        assert!(entity.contains("import java.util.List;"), "{entity}");
        assert!(entity.contains("import java.util.UUID;"), "{entity}");
        assert!(!entity.contains("dto.List"), "{entity}");
        let service = files
            .values()
            .find(|text| text.contains("class BooksService"))
            .unwrap();
        assert!(service.contains("PageRequest.of("), "{service}");
        assert!(
            service.contains("Math.toIntExact(result.total())"),
            "page/size with a page object answers that object: {service}"
        );
        assert!(!service.contains("{}"), "no empty blocks: {service}");
        assert!(
            service.contains(
                "request.genres() == null ? null : new BookEntity.GenresJson(request.genres())"
            ),
            "{service}"
        );
        assert!(
            service.contains("row.genres() == null ? null : row.genres().value()"),
            "{service}"
        );
        let dto = files
            .values()
            .find(|text| text.contains("record CreateBook"))
            .unwrap();
        assert!(dto.contains("@Pattern(regexp = "), "{dto}");

        let mut fk = Vec::new();
        let sql = migration(&doc, book, &resources, &mut fk);
        assert!(sql.contains("tags text[]"), "{sql}");
        assert!(sql.contains("ratings bigint[]"), "{sql}");
        assert!(sql.contains("genres jsonb"), "{sql}");
        assert!(
            !sql.contains("Generated from"),
            "the header is written once, by run: {sql}"
        );
        assert!(
            fk.is_empty(),
            "Author has no table, so no foreign key: {fk:?}"
        );

        let authors = operations
            .iter()
            .filter(|op| op.path.starts_with("/authors"))
            .cloned()
            .collect::<Vec<_>>();
        let mut files = Files::new();
        add_controller(
            &project,
            &doc,
            "/authors",
            &authors,
            &mut files,
            &mut registrations,
        )
        .unwrap();
        let all = files.values().cloned().collect::<Vec<_>>().join("\n");
        assert!(!all.contains("ControllerController"), "{all}");
        assert!(!all.contains("ServiceService"), "{all}");
        assert!(
            !all.contains("record BookPage"),
            "only the DTOs the routes use: {all}"
        );
        assert!(all.contains("record CreateAuthor"), "{all}");
        let _ = std::fs::remove_dir_all(project.root);
    }

    #[test]
    fn resource_generation_has_paging_child_tables_and_references() {
        let (project, mut doc) = fixture();
        normalize_component_schemas(&mut doc);
        let operations = operations(&doc);
        let resources = resources(&doc, &operations);
        let order = resources
            .iter()
            .find(|resource| resource.name == "order")
            .unwrap();
        assert_eq!(order.children.len(), 1);
        let mut files = Files::new();
        let mut registrations = Vec::new();
        add_resource(
            &project,
            &doc,
            order,
            &resources,
            "DatabaseModule",
            "import com.acme.shop.database.DatabaseModule;\n",
            &mut files,
            &mut registrations,
        )
        .unwrap();
        let service = files
            .values()
            .find(|text| text.contains("class OrdersService"))
            .unwrap();
        assert!(
            service.contains("repository.select().slice(limit == null ? 25 : limit, cursor)"),
            "{service}"
        );
        assert!(service.contains("findDetailsById(row.id())"), "{service}");
        assert!(service.contains("linesRepository.insertAll"), "{service}");
        let entity = files
            .values()
            .find(|text| text.contains("record OrderEntity"))
            .unwrap();
        assert!(entity.contains("UUID customerId"), "{entity}");
        assert!(
            !entity.contains("List<OrderLinesItem> lines"),
            "child rows must live in their own table: {entity}"
        );
        assert!(
            !entity.contains("import com.acme.shop.orders.dto.List<OrderLinesItem>"),
            "{entity}"
        );
        let repository = files
            .values()
            .find(|text| text.contains("interface OrdersRepository"))
            .unwrap();
        assert!(
            repository.contains("details(List<OrderEntity> rows)"),
            "{repository}"
        );
        assert!(
            !repository.contains("import OrdersWithRelations;"),
            "{repository}"
        );
        let shape = files
            .values()
            .find(|text| text.contains("record OrdersWithRelations"))
            .unwrap();
        assert!(
            shape.starts_with("package com.acme.shop.orders;"),
            "{shape}"
        );
        assert!(service.contains("row.lines().stream()"), "{service}");
        assert!(
            service.contains("new OrderEntity(id, request.customerId(), request.status())"),
            "{service}"
        );
        assert!(service.contains("current.customerId()"), "{service}");
        assert!(
            service.contains("if (request.lines() != null) linesRepository.select()"),
            "{service}"
        );
        let mut fk = Vec::new();
        let sql = migration(&doc, order, &resources, &mut fk);
        assert!(sql.contains("create table orders_lines"), "{sql}");
        assert!(
            fk.iter()
                .any(|constraint| constraint.contains("references customers(id)")),
            "{fk:?}"
        );
        let _ = std::fs::remove_dir_all(project.root);
    }

    #[test]
    fn custom_routes_keep_contract_examples_and_name_501_expectations() {
        let (project, mut doc) = fixture();
        normalize_component_schemas(&mut doc);
        let operations = operations(&doc);
        let resources = resources(&doc, &operations);
        let order = resources
            .iter()
            .find(|resource| resource.name == "order")
            .unwrap();
        let mut files = Files::new();
        let mut registrations = Vec::new();
        add_resource(
            &project,
            &doc,
            order,
            &resources,
            "DatabaseModule",
            "import com.acme.shop.database.DatabaseModule;\n",
            &mut files,
            &mut registrations,
        )
        .unwrap();
        let custom = order
            .operations
            .iter()
            .filter(|op| op.id == "cancelOrder")
            .cloned()
            .collect::<Vec<_>>();
        add_custom_methods(&project, &doc, order, &custom, &mut files).unwrap();
        let service = files
            .values()
            .find(|text| text.contains("class OrdersService"))
            .unwrap();
        assert!(
            service.contains("@dev.blackmarlin.annotations.ContractStub"),
            "{service}"
        );
        assert!(service.contains("config.hasProfile(\"dev\")"), "{service}");
        assert!(service.contains("isn't written yet"), "{service}");
        assert!(
            service.contains("OrdersService.cancelOrder isn't written yet: the contract expects Order with status 200"),
            "{service}"
        );
        let controller = files
            .values()
            .find(|text| text.contains("class OrdersController"))
            .unwrap();
        assert!(
            controller.contains("@Post(\"/{id}/cancel\")"),
            "{controller}"
        );
        let _ = std::fs::remove_dir_all(project.root);
    }
}
