//! `marlin`: the Black Marlin command-line tool.
//!
//! It creates projects, generates idiomatic Java, runs and builds apps through Gradle, and
//! explains an app from the `marlin-metadata.json` the annotation processor writes. `marlin mcp`
//! exposes the inspection and generation commands to coding agents over MCP.
// The MCP tool list is one json! literal, deeper than the macro's default limit.
#![recursion_limit = "256"]

mod added;
mod arch;
mod capabilities;
mod config_cmd;
mod contract;
mod contracts;
mod db;
mod defaults;
mod deploy;
mod deployment;
mod doctor;
mod fields;
mod gateway_routes;
mod generate;
mod identity;
mod java;
mod keys;
mod mcp;
mod metadata;
mod names;
mod new_project;
mod ops;
mod output;
mod proto;
mod project;
mod recordtools;
mod remove_code;
mod rename_package;
mod run;
mod secrets;
mod security;
mod seed;
mod services;
mod scaffold;
mod style;
mod templates;
mod testgen;
mod tsclient;
mod workspace;
mod yaml;

use std::path::PathBuf;
use std::process::ExitCode;

use clap::{CommandFactory, Parser, Subcommand};

use crate::output::Output;

#[derive(Parser)]
#[command(
    name = "marlin",
    version,
    about = "Black Marlin: create, generate, run and explain Black Marlin apps.",
    long_about = None,
    styles = style::help_styles()
)]
struct Cli {
    /// Print machine-readable JSON instead of text.
    #[arg(long, global = true)]
    json: bool,

    /// Project folder. Default: the nearest folder upwards with a marlin.yml. In a workspace,
    /// `marlin add`, `remove`, `dev`, `build`, `test`, `lint` and `clean` also take several
    /// (`orders,payment`) or `all` apps.
    #[arg(long, global = true, value_name = "DIR")]
    project: Option<PathBuf>,

    /// Colour: auto (a terminal, unless NO_COLOR is set), always or never. The theme follows the
    /// terminal; set MARLIN_THEME or `marlin defaults set theme` to dark or light to choose.
    #[arg(long, global = true, value_name = "WHEN", default_value = "auto")]
    color: style::When,

    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Create a project. Without a name, starts an interactive wizard.
    New(new_project::NewArgs),

    /// Generate code: module, controller, service, guard, interceptor, middleware, repository,
    /// entity, enum, dto, exception, validator, migration, resource, client, or tests
    /// (`marlin g test c|s|res <Class>`).
    #[command(alias = "g")]
    Generate(generate::GenerateArgs),

    /// Add a capability (postgres, redis, kafka, grpc, consul, cache, security, access, accounts, oauth2, devices, network, webhooks, flags, audit, gateway, events, chat, firebase, money, mail, storage, cors,
    /// openapi, ai, dev-ui, native, format...) or deployment files (docker, kubernetes,
    /// github-actions, gitlab-ci, and deployment: a pipeline that deploys to staging and prod).
    ///
    /// Several at once: `marlin add redis queue cache` or `marlin add redis,queue,cache`. They're
    /// added in that order, so put one before those that need it (`security accounts`). In a
    /// workspace, `--project orders,payment` adds them to each app named, and `--project all` to every app.
    Add {
        #[arg(required = true, value_delimiter = ',')]
        capabilities: Vec<String>,
        #[arg(long)]
        dry_run: bool,
        /// Deployment files: replace them even when you've edited them.
        #[arg(long)]
        force: bool,
        /// For deployment: branches (an environment per branch, the default: develop to dev,
        /// staging to staging, main to prod) or trunk (main to staging, v* tags to prod).
        #[arg(long, value_name = "branches|trunk")]
        flow: Option<String>,
        /// For deployment: the branch dev follows (default develop).
        #[arg(long, value_name = "BRANCH")]
        dev_branch: Option<String>,
        /// For deployment: the branch staging follows (default staging).
        #[arg(long, value_name = "BRANCH")]
        staging_branch: Option<String>,
        /// For deployment: the branch prod follows (default main).
        #[arg(long, value_name = "BRANCH")]
        prod_branch: Option<String>,
        /// For gateway, in a workspace: write its routes from these apps' routes and access, `all`
        /// or `orders,payment`. Run it again after adding apps or endpoints to add their routes.
        #[arg(long, value_name = "all|APPS")]
        routes_to: Option<String>,
    },

    /// Remove capabilities added with `marlin add` (`marlin remove redis cache`), or code written by
    /// `marlin g`: a kind and a name (`marlin remove co OrdersController`, `marlin remove res orders`).
    Remove {
        #[arg(required = true, value_delimiter = ',', value_name = "CAPABILITY | KIND NAME")]
        capabilities: Vec<String>,
        #[arg(long)]
        dry_run: bool,
        /// For code: the package to look in when several classes share the name.
        #[arg(short = 'p', long)]
        path: Option<String>,
        /// For code: remove it even when other code still uses it or the git tree has changes.
        #[arg(long)]
        force: bool,
        /// For code: also delete files in the package that marlin g didn't write, without asking.
        #[arg(long)]
        yes: bool,
        /// For code: don't compile the app afterwards.
        #[arg(long)]
        no_check: bool,
    },

    /// Run the app with application.yml plus the named profiles, e.g. `marlin start prod,eu`.
    Start {
        /// Comma-separated profiles.
        profile: Option<String>,
        /// Restart the app when source files change.
        #[arg(short, long)]
        watch: bool,
    },

    /// Shortcut for `marlin start dev --watch`. In a folder of services (subfolders with a
    /// marlin.yml), runs them all, each on its own port and finding the others by name.
    Dev,

    /// Build the app: a JVM distribution, or a native executable with --native.
    Build {
        #[arg(long)]
        native: bool,
    },

    /// Run the tests.
    Test {
        /// Also write a coverage report.
        #[arg(long)]
        coverage: bool,
    },

    /// Run the project's checks.
    Lint,

    /// Format the code (needs `marlin add format`).
    Format,

    /// Delete build output.
    Clean,

    /// List every route with who may call it, its handler and guards.
    Routes,

    /// List the Kafka topics: each one's event, key and consumers. In a folder of services or a
    /// workspace, which services or libraries declare each topic and who consumes it.
    Topics,

    /// Check a workspace's OAuth settings together: scopes and audiences callers ask for against
    /// what the apps check and accept (ADR 0065).
    Identity {
        #[command(subcommand)]
        action: IdentityAction,
    },

    /// Record who may call each route in access.lock.json, or fail when a route became more open.
    Security {
        #[command(subcommand)]
        action: SecurityAction,
    },

    /// Write a TypeScript client for this app's routes into a frontend (ADR 0033, 0040).
    TsClient {
        /// Where to write it: a file such as ../web/src/api.ts, or a folder for one file per part.
        /// Saved in marlin.yml when run in the backend project.
        #[arg(long)]
        out: Option<String>,
        /// Only check that the written client matches the API; exit 1 when it doesn't.
        #[arg(long)]
        check: bool,
        /// Read the API from a running app (https://staging.example.com) or a contract or
        /// marlin-metadata.json file, instead of this project. Needs no backend code or Java.
        #[arg(long)]
        from: Option<String>,
        /// The environment variable holding the token a running app asks for its contract.
        #[arg(long, requires = "from")]
        token_env: Option<String>,
        /// Write an npm package with this name into --out (package.json, index.js, index.d.ts),
        /// for CI to publish: --package @acme/orders-api --out build/client.
        #[arg(long, requires = "out")]
        package: Option<String>,
        /// The package's version, instead of the app's (app.version, or the Gradle version).
        #[arg(long = "version", requires = "package")]
        package_version: Option<String>,
        /// Also write React hooks over the query cache: useQuery, useMutation, useInfiniteQuery
        /// (react.ts). Saved in marlin.yml when run in the backend project, like the flags below.
        #[arg(long)]
        react: bool,
        /// Also write Vue composables over the query cache (vue.ts).
        #[arg(long)]
        vue: bool,
        /// Also write Svelte stores over the query cache (svelte.ts).
        #[arg(long)]
        svelte: bool,
        /// Also write Angular signals over the query cache (angular.ts).
        #[arg(long)]
        angular: bool,
    },

    /// The services in this folder (or beside this project): each one's dev port and what it calls.
    Services {
        /// Print the calls as a Mermaid flowchart instead.
        #[arg(long)]
        graph: bool,
    },

    /// Contracts between services: `marlin contract check` compares this app's clients with the
    /// services it calls, and its routes with the apps that call it (marlin.yml services and consumers).
    Contract {
        #[command(subcommand)]
        action: ContractAction,
    },

    /// Create controllers, data resources and service stubs from an OpenAPI contract.
    Scaffold {
        /// OpenAPI 3.1 JSON or YAML file.
        #[arg(long, value_name = "FILE")]
        from: String,
        /// Show the files and changes without writing them.
        #[arg(long)]
        dry_run: bool,
    },

    /// Share requested and published APIs in a git repository.
    Contracts {
        #[command(subcommand)]
        action: ContractsAction,
    },

    /// Fill the dev database with made-up rows from the @Table records, after the app's seeders
    /// (`marlin g seed <name>`). Refuses the prod profile.
    Seed(seed::SeedArgs),

    /// Database tools: `marlin db sync` writes db/schema.json, which the build checks entities against.
    Db {
        #[command(subcommand)]
        action: DbAction,
    },

    /// Rename the base package: moves the folders, rewrites package and import lines, Gradle,
    /// marlin.yml and config, then compiles to check (ADR 0035).
    Package {
        /// The new base package, such as com.acme.orders.
        package: String,
        /// List what would move and change, and change nothing.
        #[arg(long)]
        dry_run: bool,
        /// Run even with uncommitted changes, or outside git (the rename can't then be undone by git).
        #[arg(long)]
        force: bool,
        /// Don't compile afterwards.
        #[arg(long)]
        no_build: bool,
    },

    /// Choices saved on this machine for `marlin new`, such as package-prefix. `marlin defaults`
    /// lists them.
    Defaults {
        #[command(subcommand)]
        action: Option<DefaultsAction>,
    },

    /// Show the module graph as a tree, from the root module down; in a workspace, every app's.
    Graph {
        /// text, mermaid or json.
        #[arg(long, default_value = "text")]
        format: String,
    },

    /// Explain a module: what it owns, exports, imports and serves, and who depends on it.
    Explain { module: String },

    /// Check the JDK, the build, config, metadata freshness and .env safety.
    Doctor,

    /// Show the Java Gradle and your IDE will use; `marlin java install` installs Java 25 through
    /// SDKMAN, Homebrew or winget, and `marlin java use 25` picks it for a project or everywhere.
    Java {
        #[command(subcommand)]
        action: Option<JavaAction>,
    },

    /// Show which config files a profile loads, their values, and the @Config records' keys.
    #[command(args_conflicts_with_subcommands = true)]
    Config {
        #[command(subcommand)]
        action: Option<ConfigAction>,
        /// Comma-separated profiles, such as prod or prod,eu.
        profile: Option<String>,
    },

    /// Keep secrets in git, encrypted with age in src/main/resources/secrets-<profile>.yml.
    Secrets {
        #[command(subcommand)]
        action: SecretsAction,
    },

    /// Work with a running app through its ops routes (marlin-ops).
    Ops {
        #[command(subcommand)]
        action: OpsAction,
    },

    /// Run as an MCP server over stdio, so coding agents can call marlin's tools.
    Mcp,

    /// Print a shell completion script for marlin itself, such as
    /// `marlin completions zsh > ~/.zfunc/_marlin`, then restart your shell.
    Completions {
        /// The shell to print completions for: bash, zsh, fish or powershell.
        shell: clap_complete::Shell,
    },
}

#[derive(Subcommand)]
enum JavaAction {
    /// Install a JDK (Temurin), Java 25 unless you name another, through the installer found:
    /// SDKMAN, then Homebrew (macOS) or winget (Windows). Offers SDKMAN when there's none.
    Install {
        /// The Java version, such as 25.
        #[arg(default_value_t = java::WANTED)]
        version: u32,
        /// Use this installer: sdkman, brew or winget.
        #[arg(long, value_name = "INSTALLER")]
        with: Option<String>,
        /// Run the installer's commands without asking.
        #[arg(long)]
        yes: bool,
    },
    /// Use a Java version for this project (writes .sdkmanrc), or everywhere with --global.
    Use {
        /// The Java version, such as 25.
        version: u32,
        /// Make it the default for every terminal, not just this project.
        #[arg(long)]
        global: bool,
    },
}

#[derive(Subcommand)]
enum DefaultsAction {
    /// Save a default, e.g. `marlin defaults set package-prefix com.acme`.
    Set { key: String, value: String },
    /// Remove a saved default.
    Unset { key: String },
}

#[derive(Subcommand)]
enum OpsAction {
    /// Record a CPU and allocation profile on a running app, download the .jfr and print the
    /// hottest methods. The token comes from MARLIN_OPS_TOKEN, .env or the profile's secrets.
    Profile {
        /// The app's address, such as https://orders.example.com.
        #[arg(long, default_value = "http://localhost:6275")]
        url: String,
        /// How long to record, 1 to 120.
        #[arg(long, default_value_t = 30)]
        seconds: u32,
        /// Where to save the .jfr file. Default: profile-<id>.jfr here.
        #[arg(long, value_name = "FILE")]
        out: Option<PathBuf>,
        /// The profile whose encrypted secrets hold marlin.ops.token, when it isn't in the environment.
        #[arg(long, default_value = "dev")]
        profile: String,
    },
}

#[derive(Subcommand)]
enum SecretsAction {
    /// Make this machine's key for a profile (in .marlin/keys, which git ignores) and, if it's new,
    /// the profile's secrets file.
    Init {
        #[arg(long)]
        profile: String,
    },
    /// Encrypt a value into the profile's file. The value comes from a hidden prompt, stdin or
    /// --from-file, never the command line.
    Set {
        /// The config key, such as payments.api-key.
        key: String,
        #[arg(long)]
        profile: String,
        /// Read the value from a file, such as a PEM key.
        #[arg(long)]
        from_file: Option<std::path::PathBuf>,
        /// Set a new random key, 32 bytes in base64, such as for marlin.encryption.keys.k1.
        /// It's encrypted straight into the file and never shown.
        #[arg(long, conflicts_with = "from_file")]
        generate: bool,
    },
    /// List the keys in a profile's file and the public keys that can read them. Never values.
    List {
        #[arg(long)]
        profile: String,
    },
    /// Remove a key from a profile's file.
    Remove {
        key: String,
        #[arg(long)]
        profile: String,
    },
    /// Let another key (a teammate's or a deployment's, age1...) read the profile's secrets. Needs
    /// this machine's key, to encrypt every value again.
    AddRecipient {
        /// The public key, as `marlin secrets init` prints it.
        recipient: String,
        #[arg(long)]
        profile: String,
    },
}

#[derive(Subcommand)]
enum ConfigAction {
    /// Check a profile against the @Config records: unknown keys, values that don't convert, and
    /// required keys nothing sets. Run it in CI before deploying.
    Check {
        /// Comma-separated profiles, such as prod.
        #[arg(long)]
        profile: Option<String>,
        /// Also build the app and start it in check-only mode: it reads secret stores (Vault, AWS,
        /// Google), encrypted secrets and every @Config record as startup would, then exits
        /// without migrations or a port.
        #[arg(long)]
        strict: bool,
        /// Variables to check with, as the deployment sets them (KEY=value lines); they win over
        /// .env and this shell's environment.
        #[arg(long, value_name = "FILE")]
        env_file: Option<std::path::PathBuf>,
    },
}

#[derive(Subcommand)]
enum DbAction {
    /// Apply the migrations to a throwaway Postgres in Docker and write db/schema.json. Commit it.
    Sync {
        /// The Postgres image; match the one your tests and production use.
        #[arg(long, default_value = db::DEFAULT_IMAGE)]
        image: String,
    },
}

#[derive(Subcommand)]
enum SecurityAction {
    /// Write access.lock.json from the compiled app. Commit it.
    Lock,
    /// Compare the compiled app with access.lock.json; exits 1 when a route became more open.
    Diff {
        /// Compare with access.lock.json at this git ref (such as main) instead of the working tree.
        #[arg(long, value_name = "REF")]
        against: Option<String>,
    },
}

#[derive(Subcommand)]
enum IdentityAction {
    /// Fail when a caller asks for a scope its target never checks, for an audience the target
    /// doesn't accept, or when two apps accept one audience. Run it in CI.
    Check,
}

#[derive(Subcommand)]
enum ContractAction {
    /// Print the OpenAPI contract rules and a starter example for an AI tool.
    Prompt,
    /// Check an OpenAPI 3.1 contract before generating code.
    Lint {
        /// JSON or YAML OpenAPI document.
        file: String,
    },
    /// Fails (exit 1) when a call between services would break: a route that isn't served, a
    /// required parameter or field that isn't sent, or a type or enum value the other side can't read.
    Check {
        /// Only this service or consumer from marlin.yml.
        service: Option<String>,
        /// Compare the compiled app with the frontend's requested OpenAPI contract.
        #[arg(long, value_name = "FILE")]
        requested: Option<String>,
    },
}

#[derive(Subcommand)]
enum ContractsAction {
    /// Create the shared contracts repository layout in the current folder.
    Init {
        /// Overwrite existing Marlin contract files.
        #[arg(long)]
        force: bool,
    },
    /// Publish this app's OpenAPI and TypeScript client into its contracts repository.
    Publish {
        /// Contracts repository folder.
        #[arg(long)]
        repository: Option<String>,
        /// Version/tag to publish. Defaults to app.version, then the Gradle version.
        #[arg(long)]
        version: Option<String>,
        /// Explain why this publish intentionally breaks a contract.
        #[arg(long, requires = "version")]
        breaking: Option<String>,
    },
}

fn main() -> ExitCode {
    let cli = Cli::parse();
    let json = cli.json;
    style::init(cli.color);
    match dispatch(cli) {
        Ok(Some(out)) => {
            out.print(json);
            if out.failed {
                ExitCode::FAILURE
            } else {
                ExitCode::SUCCESS
            }
        }
        Ok(None) => ExitCode::SUCCESS,
        Err(error) => {
            if json {
                println!("{}", serde_json::json!({ "error": format!("{error:#}") }));
            } else {
                style::print_error(&format!("{error:#}"));
            }
            ExitCode::FAILURE
        }
    }
}

/// The folder a command starts from: --project, else the current folder.
fn start_dir(dir: &Option<PathBuf>) -> anyhow::Result<PathBuf> {
    Ok(match dir {
        Some(d) => d.clone(),
        None => std::env::current_dir()?,
    })
}

fn dispatch(cli: Cli) -> anyhow::Result<Option<Output>> {
    let cwd = std::env::current_dir()?;
    let dir = cli.project.as_deref().map(|d| workspace::resolve(d, &cwd));
    match cli.command {
        Command::New(args) => {
            let mut created = new_project::run(args)?;
            // The project doesn't need Java until its first build, so a missing one is a note, not an error.
            if let Some(note) = java::new_project_note(java::current().as_ref()) {
                created.text = format!("{}\n\n{note}\n", created.text.trim_end());
                if let Some(obj) = created.json.as_object_mut() {
                    obj.insert("java".into(), serde_json::Value::String(note));
                }
            }
            Ok(Some(created))
        }
        Command::Generate(args) => {
            if workspace::is_project_kind(&args.kind) {
                return workspace::generate(&start_dir(&dir)?, &args).map(Some);
            }
            if workspace::options_given(&args.workspace) {
                anyhow::bail!("--package, --arch, --server, --features, --into and --publish are for `marlin g app` and `marlin g library` in a workspace.");
            }
            let project = project::Project::find(dir.as_deref())?;
            generate::run(&project, &args).map(Some)
        }
        Command::Add { capabilities: names, dry_run, force, flow, dev_branch, staging_branch, prod_branch, routes_to } => {
            if routes_to.is_some() && !names.iter().flat_map(|n| n.split(',')).any(|n| n.trim() == "gateway") {
                anyhow::bail!("--routes-to is for `marlin add gateway --routes-to all` (or some apps, such as orders,payment).");
            }
            let options = deployment::Options { flow, dev_branch, staging_branch, prod_branch };
            if options.given() {
                if !names.iter().any(|n| n.trim() == "deployment") {
                    anyhow::bail!("--flow, --dev-branch, --staging-branch and --prod-branch are for `marlin add deployment`.");
                }
                deployment::use_options(options)?;
            }
            let check = |name: &str| if deploy::is_target(name) { Ok(()) } else { capabilities::check_name(name) };
            // --project orders,payment: the same capabilities in each project named.
            let cwd = std::env::current_dir()?;
            if let Some(dirs) = dir.as_deref().map(|d| workspace::listed(d, &cwd)).transpose()?.flatten() {
                if routes_to.is_some() {
                    anyhow::bail!("--routes-to writes one gateway's routes: run it in the gateway's folder, or with --project apps/<gateway>.");
                }
                let names = capability_names(&names, check)?;
                return each_project(&dirs, &cwd, "add", &names, |project| add_to_project(project, &names, force, dry_run)).map(Some);
            }
            // At a workspace's root: one pipeline for it, or files in each app or library.
            if let Some(root) = workspace::at(&start_dir(&dir)?) {
                let given: Vec<&str> = names.iter().map(|n| n.trim()).filter(|n| !n.is_empty()).collect();
                let names = capability_names(&names, |name| {
                    if deploy::is_target(name) {
                        return Ok(());
                    }
                    capabilities::check_name(name)?;
                    anyhow::bail!(
                        "`marlin add {name}` adds to apps and libraries, not to the workspace. Run it in an app's folder, or here: \
                         `marlin add {list} --project all` for every app, or `--project orders,payment` for some. At the \
                         workspace's root on its own, marlin add takes docker, kubernetes, deployment, github-actions, gitlab-ci and publish.",
                        list = given.join(" ")
                    )
                })?;
                let names = deployment_last(names);
                return each_capability(&names, "add", "added", |name| deploy::add_to_workspace(&root, name, force, dry_run)).map(Some);
            }
            let project = project::Project::find(dir.as_deref())?;
            let names = deployment_last(capability_names(&names, check)?);
            let Some(selection) = routes_to else {
                return add_to_project(&project, &names, force, dry_run).map(Some);
            };
            // Checked first, so a wrong app name changes nothing.
            gateway_routes::check(&project, &selection)?;
            let added = add_to_project(&project, &names, force, dry_run)?;
            let routes = gateway_routes::write(&project, &selection, dry_run)?;
            let json = serde_json::json!({ "added": added.json, "routes": routes.json });
            Ok(Some(output::Output::new(json, format!("{}

{}", added.text.trim_end(), routes.text))))
        }
        Command::Remove { capabilities: names, dry_run, path, force, yes, no_check } => {
            let code_only = "--path, --force, --yes and --no-check are for removing code, such as `marlin remove co OrdersController --force`; \
                             removing a capability takes --dry-run only.";
            let check = |name: &str| if deploy::is_target(name) { Ok(()) } else { capabilities::check_name(name) };
            // --project orders,payment or all, and the workspace's root: capabilities and deployment files only.
            let cwd = std::env::current_dir()?;
            let listed = dir.as_deref().map(|d| workspace::listed(d, &cwd)).transpose()?.flatten();
            let root = if listed.is_none() { workspace::at(&start_dir(&dir)?) } else { None };
            if listed.is_some() || root.is_some() {
                if remove_code::is_code(&names) || names.first().is_some_and(|k| recordtools::is_kind(k)) {
                    anyhow::bail!("removing code works in one project: run it in the app's or library's folder, or here with --project apps/<app>.");
                }
                if path.is_some() || force || yes || no_check {
                    anyhow::bail!(code_only);
                }
            }
            if let Some(dirs) = listed {
                let names = capability_names(&names, check)?;
                return each_project(&dirs, &cwd, "remove", &names, |project| remove_from_project(project, &names, dry_run)).map(Some);
            }
            if let Some(root) = root {
                let given: Vec<&str> = names.iter().map(|n| n.trim()).filter(|n| !n.is_empty()).collect();
                let names = capability_names(&names, |name| {
                    if deploy::is_target(name) {
                        return Ok(());
                    }
                    capabilities::check_name(name)?;
                    anyhow::bail!(
                        "`marlin remove {name}` removes from apps and libraries, not from the workspace. Run it in an app's folder, \
                         or here: `marlin remove {list} --project all` for every app, or `--project orders,payment` for some. At the \
                         workspace's root on its own, marlin remove takes docker, kubernetes, deployment, github-actions, gitlab-ci and publish.",
                        list = given.join(" ")
                    )
                })?;
                return each_capability(&names, "remove", "removed", |name| deploy::remove_from_workspace(&root, name, dry_run)).map(Some);
            }
            let project = project::Project::find(dir.as_deref())?;
            // `marlin remove field Transaction reference` takes components off a record (ADR 0070).
            if names.first().is_some_and(|k| k.eq_ignore_ascii_case("field") || k.eq_ignore_ascii_case("fields")) {
                let [_, record, fields @ ..] = names.as_slice() else {
                    anyhow::bail!("`marlin remove field` takes the record and the fields, such as `marlin remove field Transaction reference`.");
                };
                if path.is_some() || no_check || yes {
                    anyhow::bail!("`marlin remove field {record}` takes --dry-run and --force only.");
                }
                return generate::remove_fields(&project, record, fields, dry_run, force, force).map(Some);
            }
            if let Some(kind) = names.first().filter(|k| recordtools::is_kind(k)) {
                let [_, record] = names.as_slice() else {
                    anyhow::bail!("`marlin remove {kind}` takes the record's name, such as `marlin remove {kind} Order`.");
                };
                if path.is_some() || yes || no_check {
                    anyhow::bail!("`marlin remove {kind} {record}` takes --dry-run and --force only.");
                }
                return recordtools::remove(&project, kind, record, dry_run, force).map(Some);
            }
            if remove_code::is_code(&names) {
                let args = remove_code::Args {
                    kind: &names[0],
                    name: &names[1],
                    path: path.as_deref(),
                    dry_run,
                    force,
                    allow_dirty: force,
                    yes,
                    check: !no_check,
                };
                return remove_code::run(&project, &args).map(Some);
            }
            if let Some(error) = remove_code::misuse(&names) {
                anyhow::bail!(error);
            }
            if path.is_some() || force || yes || no_check {
                anyhow::bail!(code_only);
            }
            let names = capability_names(&names, check)?;
            remove_from_project(&project, &names, dry_run).map(Some)
        }
        Command::Start { profile, watch } => {
            let project = project::Project::find(dir.as_deref())?;
            run::start(&project, profile.as_deref(), watch).map(|_| None)
        }
        Command::Dev => {
            let cwd = std::env::current_dir()?;
            if let Some(projects) = dir.as_deref().map(|d| workspace::listed(d, &cwd)).transpose()?.flatten() {
                return run::start_projects(&projects, &cwd).map(|_| None);
            }
            let start = start_dir(&dir)?;
            if let Some(root) = workspace::at(&start) {
                return run::start_projects(&workspace::projects(&root, "apps"), &root).map(|_| None);
            }
            match project::Project::find(Some(&start)) {
                Ok(project) => run::start(&project, Some("dev"), true).map(|_| None),
                Err(not_found) => match services::folder(&start) {
                    Some(folder) => run::start_all(&folder).map(|_| None),
                    None => Err(not_found),
                },
            }
        }
        Command::TsClient { out, check, from, token_env, package, package_version, react, vue, svelte, angular } => {
            let project = match from {
                Some(_) => project::Project::find(dir.as_deref()).ok(),
                None => Some(project::Project::find(dir.as_deref())?),
            };
            let options = tsclient::Options {
                out: out.as_deref(),
                check,
                from: from.as_deref(),
                token_env: token_env.as_deref(),
                package: package.as_deref(),
                version: package_version.as_deref(),
                bindings: tsclient::Bindings { react, vue, svelte, angular },
            };
            tsclient::run(project.as_ref(), options).map(Some)
        }
        Command::Services { graph } => {
            let start = match dir.as_deref() {
                Some(d) => d.to_path_buf(),
                None => std::env::current_dir()?,
            };
            services::run(&start, graph).map(Some)
        }
        Command::Build { native } => {
            if let Some((root, dirs)) = some_projects(&dir, &cwd)? {
                if native {
                    anyhow::bail!("--native builds one app's executable: run it in the app's folder, or with --project apps/<app>.");
                }
                return workspace::gradle_some(&root, &dirs, &["build", "installDist"]).map(|_| None);
            }
            if let Some(root) = workspace::at(&start_dir(&dir)?).filter(|_| !native) {
                return workspace::gradle(&root, &["build", "installDist"]).map(|_| None);
            }
            let project = project::Project::find(dir.as_deref())?;
            run::build(&project, native).map(|_| None)
        }
        Command::Test { coverage } => {
            if let Some((root, dirs)) = some_projects(&dir, &cwd)? {
                return workspace::gradle_some(&root, &dirs, if coverage { &["test", "jacocoTestReport"][..] } else { &["test"][..] }).map(|_| None);
            }
            if let Some(root) = workspace::at(&start_dir(&dir)?) {
                return workspace::gradle(&root, if coverage { &["test", "jacocoTestReport"][..] } else { &["test"][..] }).map(|_| None);
            }
            let project = project::Project::find(dir.as_deref())?;
            run::gradle(&project, if coverage { &["test", "jacocoTestReport"][..] } else { &["test"][..] }).map(|_| None)
        }
        Command::Lint => {
            if let Some((root, dirs)) = some_projects(&dir, &cwd)? {
                return workspace::gradle_some(&root, &dirs, &["check"]).map(|_| None);
            }
            if let Some(root) = workspace::at(&start_dir(&dir)?) {
                return workspace::gradle(&root, &["check"]).map(|_| None);
            }
            let project = project::Project::find(dir.as_deref())?;
            run::gradle(&project, &["check"]).map(|_| None)
        }
        Command::Format => {
            let project = project::Project::find(dir.as_deref())?;
            run::format(&project).map(|_| None)
        }
        Command::Clean => {
            if let Some((root, dirs)) = some_projects(&dir, &cwd)? {
                return workspace::gradle_some(&root, &dirs, &["clean"]).map(|_| None);
            }
            if let Some(root) = workspace::at(&start_dir(&dir)?) {
                return workspace::gradle(&root, &["clean"]).map(|_| None);
            }
            let project = project::Project::find(dir.as_deref())?;
            run::gradle(&project, &["clean"]).map(|_| None)
        }
        Command::Routes => {
            let project = project::Project::find(dir.as_deref())?;
            metadata::routes(&project).map(Some)
        }
        Command::Topics => match project::Project::find(dir.as_deref()) {
            // A library has no consumers or metadata of its own: show the workspace's apps.
            Ok(project) if !(project.library && project.workspace.is_some()) => metadata::topics(&project).map(Some),
            found => {
                let start = match dir.as_deref() {
                    Some(d) => d.to_path_buf(),
                    None => std::env::current_dir()?,
                };
                match services::service_projects(&start) {
                    Some((_, projects)) => {
                        let libraries = match workspace::containing(&start) {
                            Some(ws) => metadata::library_events(&ws, &workspace::projects(&ws, "libs")),
                            None => Vec::new(),
                        };
                        metadata::topics_of(&projects, &libraries).map(Some)
                    }
                    None => Err(found.err().unwrap_or_else(|| {
                        anyhow::anyhow!("this workspace has no apps yet. Add one with `marlin g app <name>`.")
                    })),
                }
            }
        },
        Command::Identity { action } => match action {
            IdentityAction::Check => {
                let start = match dir.as_deref() {
                    Some(d) => d.to_path_buf(),
                    None => std::env::current_dir()?,
                };
                identity::check(&start).map(Some)
            }
        },
        Command::Security { action } => {
            let project = project::Project::find(dir.as_deref())?;
            match action {
                SecurityAction::Lock => security::lock(&project).map(Some),
                SecurityAction::Diff { against } => security::diff(&project, against.as_deref()).map(Some),
            }
        }
        Command::Contract { action } => {
            match action {
                ContractAction::Prompt => Ok(Some(contract::prompt())),
                ContractAction::Lint { file } => contract::lint(&file).map(Some),
                ContractAction::Check { service, requested } => {
                    let project = project::Project::find(dir.as_deref())?;
                    if let Some(requested) = requested {
                        contract::check_requested(&project, &requested).map(Some)
                    } else {
                        contract::check(&project, service.as_deref()).map(Some)
                    }
                }
            }
        }
        Command::Scaffold { from, dry_run } => {
            let project = project::Project::find(dir.as_deref())?;
            scaffold::run(&project, &from, dry_run).map(Some)
        }
        Command::Contracts { action } => match action {
            ContractsAction::Init { force } => contracts::init(dir.as_deref(), force).map(Some),
            ContractsAction::Publish { repository, version, breaking } => {
                let project = project::Project::find(dir.as_deref())?;
                contracts::publish(&project, repository.as_deref(), version.as_deref(), breaking.as_deref()).map(Some)
            }
        },
        Command::Seed(args) => {
            let project = project::Project::find(dir.as_deref())?;
            seed::run(&project, &args).map(Some)
        }
        Command::Db { action } => {
            let project = project::Project::find(dir.as_deref())?;
            match action {
                DbAction::Sync { image } => db::sync(&project, &image).map(Some),
            }
        }
        Command::Graph { format } => match project::Project::find(dir.as_deref()) {
            Ok(project) => metadata::graph(&project, &format).map(Some),
            // A workspace, or a folder of services: every app's graph.
            Err(not_a_project) => {
                let start = match dir.as_deref() {
                    Some(d) => d.to_path_buf(),
                    None => std::env::current_dir()?,
                };
                match services::service_projects(&start) {
                    Some((root, projects)) if !projects.is_empty() => metadata::graph_of(&root, &projects, &format).map(Some),
                    _ => Err(not_a_project),
                }
            }
        },
        Command::Explain { module } => {
            let project = project::Project::find(dir.as_deref())?;
            metadata::explain(&project, &module).map(Some)
        }
        Command::Package { package, dry_run, force, no_build } => {
            let project = project::Project::find(dir.as_deref())?;
            let args = rename_package::RenameArgs { new_package: &package, dry_run, force, build: !no_build };
            rename_package::run(&project, &args).map(Some)
        }
        Command::Defaults { action } => match action {
            None => defaults::list().map(Some),
            Some(DefaultsAction::Set { key, value }) => defaults::set(&key, &value).map(Some),
            Some(DefaultsAction::Unset { key }) => defaults::unset(&key).map(Some),
        },
        Command::Doctor => {
            let project = project::Project::find(dir.as_deref())?;
            doctor::run(&project).map(Some)
        }
        Command::Java { action } => match action {
            None => java::status().map(Some),
            Some(JavaAction::Install { version, with, yes }) => {
                java::install(&java::InstallArgs { version, with: with.as_deref(), yes }).map(Some)
            }
            Some(JavaAction::Use { version, global }) => java::use_version(version, global, &start_dir(&dir)?).map(Some),
        },
        Command::Config { action, profile } => {
            let project = project::Project::find(dir.as_deref())?;
            match action {
                Some(ConfigAction::Check { profile, strict, env_file }) => {
                    config_cmd::check(&project, profile.as_deref(), strict, env_file.as_deref()).map(Some)
                }
                None => config_cmd::run(&project, profile.as_deref()).map(Some),
            }
        }
        Command::Secrets { action } => {
            let project = project::Project::find(dir.as_deref())?;
            match action {
                SecretsAction::Init { profile } => secrets::init(&project, &profile),
                SecretsAction::Set { key, profile, from_file, generate } => {
                    secrets::set(&project, &key, &profile, from_file.as_deref(), generate)
                }
                SecretsAction::List { profile } => secrets::list(&project, &profile),
                SecretsAction::Remove { key, profile } => secrets::remove(&project, &key, &profile),
                SecretsAction::AddRecipient { recipient, profile } => secrets::add_recipient(&project, &recipient, &profile),
            }
            .map(Some)
        }
        Command::Ops { action } => {
            // Outside a project the token must come from MARLIN_OPS_TOKEN.
            let project = project::Project::find(dir.as_deref()).ok();
            match action {
                OpsAction::Profile { url, seconds, out, profile } => ops::profile(
                    project.as_ref(),
                    &ops::ProfileArgs { url: &url, seconds, out: out.as_deref(), profile: &profile },
                ),
            }
            .map(Some)
        }
        Command::Mcp => mcp::serve(dir).map(|_| None),
        Command::Completions { shell } => {
            let mut command = Cli::command();
            clap_complete::generate(shell, &mut command, "marlin", &mut std::io::stdout());
            Ok(None)
        }
    }
}

/// The names given to `marlin add` or `remove`, trimmed and without repeats, each checked before
/// anything changes, so a typo in the third name doesn't leave the first two half done.
fn capability_names(given: &[String], check: impl Fn(&str) -> anyhow::Result<()>) -> anyhow::Result<Vec<String>> {
    let mut names: Vec<String> = Vec::new();
    for name in given.iter().map(|n| n.trim().to_string()).filter(|n| !n.is_empty()) {
        if !names.contains(&name) {
            check(&name)?;
            names.push(name);
        }
    }
    if names.is_empty() {
        anyhow::bail!("name a capability, such as `marlin add redis`, or several: `marlin add redis queue cache`.");
    }
    Ok(names)
}

/// `--project orders,payment` or `all` in a workspace: its root and the projects named.
fn some_projects(dir: &Option<PathBuf>, cwd: &std::path::Path) -> anyhow::Result<Option<(PathBuf, Vec<PathBuf>)>> {
    let Some(dirs) = dir.as_deref().map(|d| workspace::listed(d, cwd)).transpose()?.flatten() else { return Ok(None) };
    let Some(root) = workspace::containing(cwd) else {
        anyhow::bail!("several projects (`--project a,b`) build together only in a workspace; run the command in each project's folder.");
    };
    Ok(Some((root, dirs)))
}

/// `deployment` after the others, so `marlin add deployment gitlab-ci` deploys from the GitLab
/// pipeline it has just written.
fn deployment_last(mut names: Vec<String>) -> Vec<String> {
    names.sort_by_key(|n| n == "deployment");
    names
}

/// `marlin add` in one app or library.
fn add_to_project(project: &project::Project, names: &[String], force: bool, dry_run: bool) -> anyhow::Result<Output> {
    capabilities::gateway_keeps_no_state_together(names)?;
    each_capability(names, "add", "added", |name| {
        if deploy::is_target(name) {
            deploy::add(project, name, force, dry_run)
        } else {
            capabilities::add(project, name, dry_run)
        }
    })
}

/// `marlin remove` in one app or library: capabilities, deployment files and publishing.
fn remove_from_project(project: &project::Project, names: &[String], dry_run: bool) -> anyhow::Result<Output> {
    each_capability(names, "remove", "removed", |name| match name {
        "publish" => workspace::unpublish(project, dry_run),
        target if deploy::is_target(target) => deploy::remove(project, target, dry_run),
        _ => capabilities::remove(project, name, dry_run),
    })
}

/// `marlin add|remove ... --project a,b`: `step` in each project in turn, under its name. A failure
/// says which projects are done and the command that finishes the rest.
fn each_project(
    dirs: &[PathBuf],
    cwd: &std::path::Path,
    verb: &str,
    names: &[String],
    step: impl Fn(&project::Project) -> anyhow::Result<Output>,
) -> anyhow::Result<Output> {
    let root = workspace::containing(cwd).unwrap_or_else(|| cwd.to_path_buf());
    let labels: Vec<String> = dirs.iter().map(|d| workspace::label(&root, d)).collect();
    let mut texts = Vec::new();
    let mut results = Vec::new();
    for (i, dir) in dirs.iter().enumerate() {
        let outcome = project::Project::load(dir).and_then(|p| step(&p));
        match outcome {
            Ok(out) => {
                let body: Vec<String> = out.text.lines().map(|l| if l.is_empty() { String::new() } else { format!("  {l}") }).collect();
                texts.push(format!("{}:\n{}", labels[i], body.join("\n")));
                results.push(serde_json::json!({ "project": labels[i], "result": out.json }));
            }
            Err(error) => {
                let done = if i == 0 { String::new() } else { format!("Done in {}. ", labels[..i].join(", ")) };
                // One way on: the whole command again, as what's already done is skipped.
                let error = format!("{error:#}");
                let error = error.lines().filter(|l| !l.starts_with("Fix that, then run")).collect::<Vec<_>>().join("\n");
                anyhow::bail!(
                    "{done}{}: {error}\nFix that, then run `marlin {verb} {} --project {}` for the rest; what's already done stays as it is.",
                    labels[i],
                    names.join(" "),
                    labels[i..].join(",")
                );
            }
        }
    }
    Ok(Output::new(serde_json::Value::Array(results), texts.join("\n\n") + "\n"))
}

/// Runs `step` for each name in order. One name gives that step's own result. With several, a
/// failure says which were done and the command to finish the rest.
fn each_capability(
    names: &[String],
    verb: &str,
    done_verb: &str,
    mut step: impl FnMut(&str) -> anyhow::Result<Output>,
) -> anyhow::Result<Output> {
    if let [name] = names {
        return step(name);
    }
    let mut texts = Vec::new();
    let mut results = Vec::new();
    for (i, name) in names.iter().enumerate() {
        match step(name) {
            Ok(out) => {
                texts.push(out.text);
                results.push(serde_json::json!({ "capability": name, "result": out.json }));
            }
            Err(error) => {
                let done = if i == 0 { String::new() } else { format!("{done_verb} {}; ", names[..i].join(", ")) };
                anyhow::bail!("{done}{name} failed: {error:#}\nFix that, then run `marlin {verb} {}` for the rest.", names[i..].join(" "));
            }
        }
    }
    // Each step's closing note about reloading the editor is said once, at the end.
    let reload = |line: &str| line.starts_with("New dependencies:");
    let note = texts.iter().flat_map(|t| t.lines()).find(|l| reload(l)).map(str::to_string);
    let mut text = texts
        .iter()
        .map(|t| t.lines().filter(|l| !reload(l)).collect::<Vec<_>>().join("\n").trim_end().to_string())
        .collect::<Vec<_>>()
        .join("\n\n");
    if let Some(note) = note {
        text = format!("{text}\n\n{note}");
    }
    Ok(Output::new(serde_json::Value::Array(results), text))
}


#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn add_takes_several_capabilities_with_spaces_or_commas() {
        let cli = Cli::try_parse_from(["marlin", "add", "redis,queue", "handlebars", "redis"]).unwrap();
        let Command::Add { capabilities: given, .. } = cli.command else { panic!("not add") };
        assert_eq!(given, ["redis", "queue", "handlebars", "redis"]);
        let names = capability_names(&given, capabilities::check_name).unwrap();
        assert_eq!(names, ["redis", "queue", "handlebars"]);
    }

    #[test]
    fn completions_name_marlin_and_its_commands_for_each_shell() {
        for shell in [
            clap_complete::Shell::Bash,
            clap_complete::Shell::Zsh,
            clap_complete::Shell::Fish,
            clap_complete::Shell::PowerShell,
        ] {
            let mut script = Vec::new();
            clap_complete::generate(shell, &mut Cli::command(), "marlin", &mut script);
            let script = String::from_utf8(script).unwrap();
            assert!(script.contains("marlin"), "{shell}: no marlin in the script");
            assert!(script.contains("doctor"), "{shell}: no doctor command in the script");
            assert!(script.contains("completions"), "{shell}: no completions command in the script");
        }
        // The shell is a positional value, and an unknown one is refused by clap.
        assert!(Cli::try_parse_from(["marlin", "completions", "zsh"]).is_ok());
        assert!(Cli::try_parse_from(["marlin", "completions", "tcsh"]).is_err());
    }

    #[test]
    fn an_unknown_name_stops_everything_before_any_change() {
        let given = vec!["redis".to_string(), "queu".to_string()];
        let error = capability_names(&given, capabilities::check_name).unwrap_err().to_string();
        assert!(error.contains("unknown capability 'queu'. Did you mean queue?"), "{error}");
    }

    #[test]
    fn an_unknown_capability_suggests_the_one_it_most_likely_meant() {
        for (given, meant) in [("mongodb", "mongo"), ("redsi", "redis"), ("postgresql", "postgres"), ("Kafka", "kafka")] {
            let error = capabilities::check_name(given).unwrap_err().to_string();
            assert!(error.contains(&format!("Did you mean {meant}?")), "{given}: {error}");
        }
        let error = capabilities::check_name("blockchain").unwrap_err().to_string();
        assert!(!error.contains("Did you mean"), "{error}");
    }

    #[test]
    fn a_failure_part_way_names_what_was_done_and_how_to_finish() {
        let names: Vec<String> = ["security", "accounts", "oauth2"].map(String::from).to_vec();
        let Err(error) = each_capability(&names, "add", "added", |name| {
            if name == "accounts" { anyhow::bail!("run `marlin add postgres` first") }
            Ok(Output::new(serde_json::json!({}), format!("Added {name}")))
        }) else {
            panic!("accounts should have failed")
        };
        let error = error.to_string();
        assert_eq!(error, "added security; accounts failed: run `marlin add postgres` first\nFix that, then run `marlin add accounts oauth2` for the rest.");
    }
}
