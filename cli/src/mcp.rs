//! `marlin mcp`: an MCP server over stdio (newline-delimited JSON-RPC), so coding agents such as
//! Claude Code or Cursor can inspect and extend a Black Marlin app with the same commands people use.
//!
//! Register it with an agent, for example in `.mcp.json`:
//! `{"mcpServers": {"marlin": {"command": "marlin", "args": ["mcp"]}}}`

use std::io::{BufRead, Write};
use std::path::PathBuf;

use anyhow::{bail, Result};
use serde_json::{json, Value};

use crate::generate::GenerateArgs;
use crate::output::Output;
use crate::project::Project;

const PROTOCOL_VERSIONS: [&str; 2] = ["2025-06-18", "2025-03-26"];

pub fn serve(project_dir: Option<PathBuf>) -> Result<()> {
    let stdin = std::io::stdin();
    let mut stdout = std::io::stdout();
    for line in stdin.lock().lines() {
        let line = line?;
        if line.trim().is_empty() {
            continue;
        }
        let response = match serde_json::from_str::<Value>(&line) {
            Ok(request) => handle(&request, project_dir.as_ref()),
            Err(_) => Some(error(Value::Null, -32700, "Parse error")),
        };
        if let Some(response) = response {
            writeln!(stdout, "{response}")?;
            stdout.flush()?;
        }
    }
    Ok(())
}

fn handle(request: &Value, project_dir: Option<&PathBuf>) -> Option<Value> {
    let id = request.get("id").cloned()?; // Notifications get no response.
    let method = request["method"].as_str().unwrap_or_default();
    let params = &request["params"];
    Some(match method {
        "initialize" => {
            let requested = params["protocolVersion"].as_str().unwrap_or_default();
            let version = if PROTOCOL_VERSIONS.contains(&requested) { requested } else { PROTOCOL_VERSIONS[0] };
            result(id, json!({
                "protocolVersion": version,
                "capabilities": { "tools": { "listChanged": false } },
                "serverInfo": { "name": "marlin", "version": env!("CARGO_PKG_VERSION") },
                "instructions": "Inspect a Black Marlin app (routes, module graph, one module, config, setup health) and generate code. \
                                 routes/graph/explain need a compiled app: run `marlin build` if they report no metadata."
            }))
        }
        "ping" => result(id, json!({})),
        "tools/list" => result(id, json!({ "tools": tools() })),
        "tools/call" => {
            let name = params["name"].as_str().unwrap_or_default();
            let args = params.get("arguments").cloned().unwrap_or(json!({}));
            match call(name, &args, project_dir) {
                Ok(out) => result(id, json!({
                    "content": [{ "type": "text", "text": serde_json::to_string_pretty(&out.json).unwrap_or_default() }],
                    "structuredContent": out.json,
                    "isError": false
                })),
                Err(e) => result(id, json!({ "content": [{ "type": "text", "text": format!("{e:#}") }], "isError": true })),
            }
        }
        other => error(id, -32601, &format!("Method not found: {other}")),
    })
}

fn tools() -> Value {
    let project = json!({ "type": "string", "description": "Project folder. Default: the server's working folder." });
    json!([
        { "name": "marlin_routes", "description": "List every route with method, path, access (who may call it), handler and guards.",
          "inputSchema": { "type": "object", "properties": { "project": project } } },
        { "name": "marlin_topics", "description": "List the app's Kafka topics: each one's @Event type, key and @Consumer methods with their groups.",
          "inputSchema": { "type": "object", "properties": { "project": project } } },
        { "name": "marlin_graph", "description": "The module graph: each module's imports, providers, controllers and exports.",
          "inputSchema": { "type": "object", "properties": { "project": project } } },
        { "name": "marlin_explain", "description": "Explain one module: what it owns, exports, imports and serves, and which modules import it.",
          "inputSchema": { "type": "object", "properties": { "module": { "type": "string", "description": "Module name, e.g. users or UsersModule" }, "project": project }, "required": ["module"] } },
        { "name": "marlin_doctor", "description": "Check the JDK, build, config, .env safety and metadata freshness.",
          "inputSchema": { "type": "object", "properties": { "project": project } } },
        { "name": "marlin_contract_check", "description": "Compare this app's @HttpClient calls with the services it calls, and its routes with the apps that call it (marlin.yml services and consumers): routes not served, required parameters or fields not sent, types and enum values the other side can't read. errors > 0 means a call would break.",
          "inputSchema": { "type": "object", "properties": { "service": { "type": "string", "description": "Only this service or consumer from marlin.yml." }, "project": project } } },
        { "name": "marlin_ts_client", "description": "Write the TypeScript client for this app's routes into a frontend folder (typed calls such as api.orders.findOne({ id }), the records' types and validators, ApiError with fields), or with check only report whether the written client matches the API. out is saved in marlin.yml after the first run. With package, it writes an npm package (package.json, index.js, index.d.ts) into out instead, for CI to publish.",
          "inputSchema": { "type": "object", "properties": { "out": { "type": "string", "description": "A file such as ../web/src/api.ts, or a folder such as ../web/src/api." }, "check": { "type": "boolean" },
            "package": { "type": "string", "description": "An npm package name, such as @acme/orders-api." }, "version": { "type": "string", "description": "The package's version (default: the app's)." },
            "react": { "type": "boolean", "description": "Also write React hooks over the query cache (useQuery, useMutation)." },
            "vue": { "type": "boolean", "description": "Also write Vue composables over the query cache." },
            "svelte": { "type": "boolean", "description": "Also write Svelte stores over the query cache." },
            "angular": { "type": "boolean", "description": "Also write Angular signals over the query cache." }, "project": project } } },
        { "name": "marlin_services", "description": "The Black Marlin services in a folder (or beside this project): each one's dev port and which services its clients call, from marlin.clients.<name>; also a Mermaid flowchart of the calls. `marlin dev` in that folder runs them all.",
          "inputSchema": { "type": "object", "properties": { "project": { "type": "string", "description": "The folder holding the services, or one of them (default: the current folder)." } } } },
        { "name": "marlin_config", "description": "Effective config for comma-separated profiles, with each value's source. Secrets are masked.",
          "inputSchema": { "type": "object", "properties": { "profile": { "type": "string" }, "project": project } } },
        { "name": "marlin_config_check", "description": "Check a profile's config against the app's @Config records: unknown keys and values that don't convert; with strict, also builds the app and starts it in check-only mode, reading secret stores and every @Config record as startup would.",
          "inputSchema": { "type": "object", "properties": { "profile": { "type": "string" }, "strict": { "type": "boolean" }, "project": project } } },
        { "name": "marlin_package", "description": "Rename the project's base package: moves the folders under src/main/java and src/test/java, rewrites package and import lines, build.gradle.kts, marlin.yml and config, then compiles. Needs a clean git tree. Use dryRun first to list the files it would move and edit.",
          "inputSchema": { "type": "object", "properties": {
              "package": { "type": "string", "description": "The new base package, such as com.acme.orders." },
              "dryRun": { "type": "boolean" }, "build": { "type": "boolean", "description": "Compile afterwards (default true)." } },
            "required": ["package"] } },
        { "name": "marlin_generate", "description": "Generate code and register it in the nearest module. Kinds: module, controller, service, repository, guard, interceptor, middleware, entity, enum, dto, exception, validator, migration, resource, client, event (a Kafka @Event record; topic sets its topic), consumer (a @Consumer of event), grpc (a .proto file and the @GrpcService serving it), grpc-client (a @GrpcClient provider for another service; proto is the path of its .proto file), builder or with (put @Builder or @With on the record named, with its import and, for @With, `implements <Record>With`), config (a @Config record), field (add fields to the record named, with a migration for a @Table record), admin (an @Admin screen of the @Table record named, beside the module that provides its repository; adds marlin-admin), test. entity, dto, event, config and resource take fields (a SQL entity gets @Table and its conventions; a resource's requests, migration and tests follow the fields); enum takes constants. For test, name is c, s or res and target is the class (OrdersController, OrdersService, OrdersModule): it writes route or service tests from the compiled metadata, adding only missing test methods. Files go where the project's architecture (marlin.yml) puts them. Use dryRun first to preview.",
          "inputSchema": { "type": "object", "properties": {
              "kind": { "type": "string" }, "name": { "type": "string" },
              "path": { "type": "string", "description": "Package under the base package: `user.service` (exact) or `user` (nearest folder)." },
              "target": { "type": "string", "description": "For kind test: the controller, service or module to write tests for." },
              "flat": { "type": "boolean" }, "dryRun": { "type": "boolean" }, "log": { "type": "boolean", "description": "Give each class that does work an SLF4J logger, log" },
              "topic": { "type": "string", "description": "For an event: its Kafka topic, such as orders.placed." },
              "event": { "type": "string", "description": "For a consumer: the @Event record it consumes, such as OrderPlaced." },
              "proto": { "type": "string", "description": "For a grpc-client: the path of the service's .proto file, copied into src/main/proto." },
              "encrypt": { "type": "string", "description": "For a mongo-migration: encrypt the plain values of an @Encrypt field, as collection.field." },
              "empty": { "type": "boolean", "description": "For a migration: write it empty instead of drafting SQL from the @Table records." },
              "with": { "type": "boolean", "description": "For kind builder: add @With too (withers and toBuilder()). For entity, dto or event: add @With." },
              "fields": { "type": "array", "description": "For entity, dto, event, config and resource: the record's fields. Types are short names (uuid, string, string(80), text, int, long, double, decimal, bool, instant, date, time, duration, email, url, json, bytes, list<T>, set<T>, map<K,V>, enum, enum(A,B)) or Java types (BigDecimal, an app's OrderStatus). Modifiers: optional (nullable), required (@NotBlank/@NotNull in requests), unique, index, default=value. On a SQL entity, createdAt/updatedAt instants, version:long and an optional deletedAt instant get @CreatedAt, @UpdatedAt, @Version and @DeletedAt.",
                  "items": { "type": "object", "properties": {
                      "name": { "type": "string" }, "type": { "type": "string" },
                      "modifiers": { "type": "array", "items": { "type": "string" } } },
                    "required": ["name", "type"] } },
              "constants": { "type": "array", "items": { "type": "string" }, "description": "For kind enum: its constants, such as DEPOSIT and WITHDRAWAL." },
              "builder": { "type": "boolean", "description": "For entity, dto or event: add @Builder." },
              "store": { "type": "string", "description": "For entity, when the app has a SQL database and MongoDB: sql or mongo." },
              "plain": { "type": "boolean", "description": "For entity: no annotations from field names (@CreatedAt on createdAt)." },
              "repo": { "type": "boolean", "description": "For entity: also write its repository." },
              "migration": { "type": "boolean", "description": "For a SQL entity: also write the migration that creates its table." },
              "nested": { "type": "boolean", "description": "Write the record's enums inside it." },
              "allowMissing": { "type": "boolean", "description": "Allow field types the app doesn't have yet." },
              "fromTable": { "type": "string", "description": "For entity: read its components from this table in db/schema.json." },
              "from": { "type": "string", "description": "For mapper: the record it maps from, such as Order." },
              "to": { "type": "string", "description": "For mapper: the record it maps to, such as OrderView." },
              "project": project },
            "required": ["kind", "name"] } },
        { "name": "marlin_remove_code", "description": "Remove code that marlin g wrote: the class and its test, its entries in every @Module list, a client's settings, or with kind resource (res) or module (m) the whole feature package and its parent's import. Kinds are marlin_generate's, except migrations, which are never removed; builder and with take @Builder or @With off the record named; field takes the components in fields off the record named, with a DROP COLUMN migration for a @Table record. When code that stays still uses the class, nothing is removed and the lines are listed (stillUses): change that code first. Files in a package that marlin g didn't write are only deleted with yes. Compiles the app afterwards (compiles). Use dryRun first.",
          "inputSchema": { "type": "object", "properties": {
              "kind": { "type": "string" }, "name": { "type": "string", "description": "The class name (OrdersController) or the name given to marlin g (orders)." },
              "path": { "type": "string", "description": "The package, when several classes share the name." },
              "dryRun": { "type": "boolean" },
              "yes": { "type": "boolean", "description": "Also delete files in the package that marlin g didn't write. List them with dryRun first." },
              "force": { "type": "boolean", "description": "For kind field: remove the fields even though code reads them or creates the record (they're listed otherwise)." },
              "fields": { "type": "array", "items": { "type": "string" }, "description": "For kind field: the components to take off the record named." },
              "check": { "type": "boolean", "description": "Compile afterwards (default true)." },
              "project": project },
            "required": ["kind", "name"] } }
    ])
}

fn call(name: &str, args: &Value, default_dir: Option<&PathBuf>) -> Result<Output> {
    let dir = args["project"].as_str().map(PathBuf::from).or_else(|| default_dir.cloned());
    if name == "marlin_services" {
        let start = match dir {
            Some(d) => d,
            None => std::env::current_dir()?,
        };
        return crate::services::run(&start, false);
    }
    let project = Project::find(dir.as_deref())?;
    match name {
        "marlin_routes" => crate::metadata::routes(&project),
        "marlin_topics" => crate::metadata::topics(&project),
        "marlin_graph" => crate::metadata::graph(&project, "json"),
        "marlin_explain" => {
            let Some(module) = args["module"].as_str() else { bail!("module is required") };
            crate::metadata::explain(&project, module)
        }
        "marlin_doctor" => crate::doctor::run(&project),
        "marlin_ts_client" => crate::tsclient::run(
            Some(&project),
            crate::tsclient::Options {
                out: args["out"].as_str(),
                check: args["check"].as_bool().unwrap_or(false),
                from: args["from"].as_str(),
                token_env: None,
                package: args["package"].as_str(),
                version: args["version"].as_str(),
                bindings: crate::tsclient::Bindings {
                    react: args["react"].as_bool().unwrap_or(false),
                    vue: args["vue"].as_bool().unwrap_or(false),
                    svelte: args["svelte"].as_bool().unwrap_or(false),
                    angular: args["angular"].as_bool().unwrap_or(false),
                },
            },
        ),
        "marlin_contract_check" => crate::contract::check(&project, args["service"].as_str()),
        "marlin_config" => crate::config_cmd::run(&project, args["profile"].as_str()),
        "marlin_config_check" => crate::config_cmd::check(&project, args["profile"].as_str(), args["strict"].as_bool().unwrap_or(false), None),
        "marlin_package" => {
            let Some(package) = args["package"].as_str() else { bail!("package is required") };
            let args = crate::rename_package::RenameArgs {
                new_package: package,
                dry_run: args["dryRun"].as_bool().unwrap_or(false),
                force: false,
                build: args["build"].as_bool().unwrap_or(true),
            };
            crate::rename_package::run(&project, &args)
        }
        "marlin_generate" => {
            let (Some(kind), Some(item)) = (args["kind"].as_str(), args["name"].as_str()) else {
                bail!("kind and name are required");
            };
            crate::generate::run(&project, &GenerateArgs {
                kind: kind.to_string(),
                name: item.to_string(),
                target: args["target"].as_str().map(str::to_string),
                path: args["path"].as_str().map(str::to_string),
                flat: args["flat"].as_bool().unwrap_or(false),
                dry_run: args["dryRun"].as_bool().unwrap_or(false),
                // Agents work in trees with pending edits; their changes are reviewed as a whole.
                force: true,
                empty: args["empty"].as_bool().unwrap_or(false),
                list_undeclared: false,
                log: args["log"].as_bool().unwrap_or(false),
                topic: args["topic"].as_str().map(str::to_string),
                event: args["event"].as_str().map(str::to_string),
                proto: args["proto"].as_str().map(str::to_string),
                encrypt: args["encrypt"].as_str().map(str::to_string),
                with: args["with"].as_bool().unwrap_or(false),
                fields: match args.get("fields") {
                    Some(fields) if !fields.is_null() => crate::fields::from_json(fields)?,
                    _ => args["constants"].as_array().into_iter().flatten().filter_map(|c| c.as_str().map(str::to_string)).collect(),
                },
                builder: args["builder"].as_bool().unwrap_or(false),
                store: args["store"].as_str().map(str::to_string),
                plain: args["plain"].as_bool().unwrap_or(false),
                repo: args["repo"].as_bool().unwrap_or(false),
                migration: args["migration"].as_bool().unwrap_or(false),
                nested: args["nested"].as_bool().unwrap_or(false),
                allow_missing: args["allowMissing"].as_bool().unwrap_or(false),
                types: false,
                from_table: args["fromTable"].as_str().map(str::to_string),
                from: args["from"].as_str().map(str::to_string),
                to: args["to"].as_str().map(str::to_string),
                workspace: Default::default(),
            })
        }
        "marlin_remove_code" => {
            let (Some(kind), Some(item)) = (args["kind"].as_str(), args["name"].as_str()) else {
                bail!("kind and name are required");
            };
            if crate::recordtools::is_kind(kind) {
                return crate::recordtools::remove(&project, kind, item, args["dryRun"].as_bool().unwrap_or(false), true);
            }
            if kind == "field" {
                let fields: Vec<String> = args["fields"].as_array().into_iter().flatten().filter_map(|f| f.as_str().map(str::to_string)).collect();
                return crate::generate::remove_fields(&project, item, &fields, args["dryRun"].as_bool().unwrap_or(false), true,
                    args["force"].as_bool().unwrap_or(false));
            }
            crate::remove_code::run(&project, &crate::remove_code::Args {
                kind,
                name: item,
                path: args["path"].as_str(),
                dry_run: args["dryRun"].as_bool().unwrap_or(false),
                // Never past "still used": an agent changes that code first.
                force: false,
                // Agents work in trees with pending edits; their changes are reviewed as a whole.
                allow_dirty: true,
                yes: args["yes"].as_bool().unwrap_or(false),
                check: args["check"].as_bool().unwrap_or(true),
            })
        }
        other => bail!("unknown tool {other}"),
    }
}

fn result(id: Value, result: Value) -> Value {
    json!({ "jsonrpc": "2.0", "id": id, "result": result })
}

fn error(id: Value, code: i64, message: &str) -> Value {
    json!({ "jsonrpc": "2.0", "id": id, "error": { "code": code, "message": message } })
}
