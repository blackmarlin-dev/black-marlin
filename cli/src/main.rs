//! `marlin`: the Black Marlin command-line tool.
//!
//! It creates projects, generates idiomatic Java, runs and builds apps through Gradle, and
//! explains an app from the `marlin-metadata.json` the annotation processor writes. `marlin mcp`
//! exposes the inspection and generation commands to coding agents over MCP.

mod arch;
mod capabilities;
mod config_cmd;
mod contract;
mod db;
mod defaults;
mod deploy;
mod doctor;
mod generate;
mod keys;
mod mcp;
mod metadata;
mod names;
mod new_project;
mod ops;
mod output;
mod proto;
mod project;
mod rename_package;
mod run;
mod secrets;
mod security;
mod services;
mod templates;
mod testgen;
mod tsclient;
mod yaml;

use std::path::PathBuf;
use std::process::ExitCode;

use clap::{Parser, Subcommand};

use crate::output::Output;

#[derive(Parser)]
#[command(
    name = "marlin",
    version,
    about = "Black Marlin: create, generate, run and explain Black Marlin apps.",
    long_about = None
)]
struct Cli {
    /// Print machine-readable JSON instead of text.
    #[arg(long, global = true)]
    json: bool,

    /// Project folder. Default: the nearest folder upwards with a marlin.yml.
    #[arg(long, global = true, value_name = "DIR")]
    project: Option<PathBuf>,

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

    /// Add a capability (postgres, redis, kafka, grpc, consul, cache, security, access, accounts, oauth2, mail, storage, cors,
    /// openapi, ai, dev-ui, native, format...) or deployment files (docker, kubernetes,
    /// github-actions, gitlab-ci).
    Add {
        capability: String,
        #[arg(long)]
        dry_run: bool,
        /// Deployment files: replace them even when you've edited them.
        #[arg(long)]
        force: bool,
    },

    /// Remove a capability added with `marlin add`.
    Remove {
        capability: String,
        #[arg(long)]
        dry_run: bool,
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

    /// List the Kafka topics: each one's event, key and consumers. In a folder of services, which
    /// services declare and consume each topic.
    Topics,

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

    /// Show the module graph.
    Graph {
        /// text, mermaid or json.
        #[arg(long, default_value = "text")]
        format: String,
    },

    /// Explain a module: what it owns, exports, imports and serves, and who depends on it.
    Explain { module: String },

    /// Check the JDK, the build, config, metadata freshness and .env safety.
    Doctor,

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
        #[arg(long, default_value = "http://localhost:8080")]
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
        /// Set a new random key, 32 bytes in base64, such as for marlin.data.encryption.keys.k1.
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
enum ContractAction {
    /// Fails (exit 1) when a call between services would break: a route that isn't served, a
    /// required parameter or field that isn't sent, or a type or enum value the other side can't read.
    Check {
        /// Only this service or consumer from marlin.yml.
        service: Option<String>,
    },
}

fn main() -> ExitCode {
    let cli = Cli::parse();
    let json = cli.json;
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
                eprintln!("error: {error:#}");
            }
            ExitCode::FAILURE
        }
    }
}

fn dispatch(cli: Cli) -> anyhow::Result<Option<Output>> {
    let dir = cli.project.clone();
    match cli.command {
        Command::New(args) => new_project::run(args).map(Some),
        Command::Generate(args) => {
            let project = project::Project::find(dir.as_deref())?;
            generate::run(&project, &args).map(Some)
        }
        Command::Add { capability, dry_run, force } => {
            let project = project::Project::find(dir.as_deref())?;
            if deploy::is_target(&capability) {
                deploy::add(&project, &capability, force, dry_run).map(Some)
            } else {
                capabilities::add(&project, &capability, dry_run).map(Some)
            }
        }
        Command::Remove { capability, dry_run } => {
            let project = project::Project::find(dir.as_deref())?;
            capabilities::remove(&project, &capability, dry_run).map(Some)
        }
        Command::Start { profile, watch } => {
            let project = project::Project::find(dir.as_deref())?;
            run::start(&project, profile.as_deref(), watch).map(|_| None)
        }
        Command::Dev => {
            let start = match dir.as_deref() {
                Some(d) => d.to_path_buf(),
                None => std::env::current_dir()?,
            };
            match project::Project::find(Some(&start)) {
                Ok(project) => run::start(&project, Some("dev"), true).map(|_| None),
                Err(not_found) => match services::folder(&start) {
                    Some(folder) => run::start_all(&folder).map(|_| None),
                    None => Err(not_found),
                },
            }
        }
        Command::TsClient { out, check, from, token_env, package, package_version } => {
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
            let project = project::Project::find(dir.as_deref())?;
            run::build(&project, native).map(|_| None)
        }
        Command::Test { coverage } => {
            let project = project::Project::find(dir.as_deref())?;
            run::gradle(&project, if coverage { &["test", "jacocoTestReport"][..] } else { &["test"][..] }).map(|_| None)
        }
        Command::Lint => {
            let project = project::Project::find(dir.as_deref())?;
            run::gradle(&project, &["check"]).map(|_| None)
        }
        Command::Format => {
            let project = project::Project::find(dir.as_deref())?;
            run::format(&project).map(|_| None)
        }
        Command::Clean => {
            let project = project::Project::find(dir.as_deref())?;
            run::gradle(&project, &["clean"]).map(|_| None)
        }
        Command::Routes => {
            let project = project::Project::find(dir.as_deref())?;
            metadata::routes(&project).map(Some)
        }
        Command::Topics => match project::Project::find(dir.as_deref()) {
            Ok(project) => metadata::topics(&project).map(Some),
            Err(e) => {
                let start = match dir.as_deref() {
                    Some(d) => d.to_path_buf(),
                    None => std::env::current_dir()?,
                };
                match services::folder(&start) {
                    Some(folder) => metadata::topics_in(&folder).map(Some),
                    None => Err(e),
                }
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
            let project = project::Project::find(dir.as_deref())?;
            match action {
                ContractAction::Check { service } => contract::check(&project, service.as_deref()).map(Some),
            }
        }
        Command::Db { action } => {
            let project = project::Project::find(dir.as_deref())?;
            match action {
                DbAction::Sync { image } => db::sync(&project, &image).map(Some),
            }
        }
        Command::Graph { format } => {
            let project = project::Project::find(dir.as_deref())?;
            metadata::graph(&project, &format).map(Some)
        }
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
    }
}
