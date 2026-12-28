//! `marlin new`: creates a NestJS-style Black Marlin project.

use std::io::{BufRead, IsTerminal, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::arch::{Arch, Role};
use crate::output::Output;
use crate::project::Project;
use crate::templates::{self as t, fill};
use crate::{capabilities, generate, names};

#[derive(clap::Args)]
pub struct NewArgs {
    /// Project name, e.g. `payment-service`. Omit it to start the wizard.
    pub name: Option<String>,

    /// Base Java package. Default: <package-prefix>.<name>, where the prefix comes from
    /// `marlin defaults set package-prefix` (com.example until you set one).
    #[arg(long)]
    pub package: Option<String>,

    /// Programming style: modules (NestJS style). express is planned.
    #[arg(long, default_value = "modules")]
    pub style: String,

    /// Folder layout that `marlin g` follows: layer (default), feature, hexagonal (hexa) or
    /// modular (mod). Saved in marlin.yml as `architecture`.
    #[arg(long, default_value = "layer")]
    pub arch: String,

    /// Log format: text (readable console lines) or json (one JSON object per line). Saved in
    /// application.yml as marlin.log.format.
    #[arg(long, default_value = "text")]
    pub log_format: String,

    /// HTTP engine: helidon (production default: Helidon WebServer) or jdk (the JDK's built-in
    /// server, no dependencies; for tiny services and tools).
    #[arg(long, default_value = "helidon")]
    pub server: String,

    /// Database: none or postgres.
    #[arg(long, default_value = "none")]
    pub db: String,

    /// Capabilities to add, comma-separated, as `marlin add` adds them and in the order given: security, accounts, redis, queue, kafka, grpc, mail, storage, cache, ai, native, format... (`marlin add --help` lists them all)
    #[arg(long, value_delimiter = ',')]
    pub features: Vec<String>,

    /// Team preset (planned).
    #[arg(long)]
    pub preset: Option<String>,

    /// Leave out OpenAPI and the Dev UI.
    #[arg(long)]
    pub minimal: bool,

    /// Folder to create the project in. Default: ./<name>.
    #[arg(long)]
    pub dir: Option<PathBuf>,

    /// Don't run `git init`.
    #[arg(long)]
    pub skip_git: bool,

    /// Leave out the Dockerfile. `marlin add docker` writes it later, with compose.yaml for the
    /// services the app uses by then.
    #[arg(long)]
    pub no_docker: bool,

    /// CI pipeline: github (GitHub Actions), gitlab (GitLab CI) or none. `marlin add
    /// github-actions` or `marlin add gitlab-ci` adds one later.
    #[arg(long, default_value = "none")]
    pub ci: String,

    /// Deploy from the pipeline (ADR 0068): kubernetes writes the Kubernetes files and a pipeline
    /// that deploys main to staging and v* tags to prod (GitHub Actions unless --ci gitlab), or none.
    /// `marlin add deployment` adds it later.
    #[arg(long, default_value = "none")]
    pub deploy: String,

    /// Make signed-in callers the default for routes that don't say who may call them, with
    /// @Authenticated on AppModule (ADR 0034). Needs security in --features. Without it, a route
    /// with no access rule fails the build.
    #[arg(long)]
    pub auth_default: bool,

    /// Create a workspace instead of an app: one repository and one Gradle build for several apps
    /// (apps/) and the libraries they share (libs/). See ADR 0056.
    #[arg(long)]
    pub workspace: bool,

    /// With --workspace: apps to create in it, comma-separated, such as `--apps orders,billing`.
    #[arg(long, value_delimiter = ',', requires = "workspace")]
    pub apps: Vec<String>,

    /// The workspace this app goes into (set by `marlin g app`): its build comes from the
    /// workspace's settings and build logic, so it has no settings, wrapper or git of its own.
    #[arg(skip)]
    pub inside: Option<PathBuf>,
}

pub fn run(mut args: NewArgs) -> Result<Output> {
    if args.workspace {
        return crate::workspace::create(&args);
    }
    if args.name.is_none() {
        wizard(&mut args)?;
    }
    let name = names::kebab(args.name.as_deref().unwrap_or_default());
    if name.is_empty() {
        bail!("give the project a name, for example `marlin new payment-service`");
    }
    if args.style != "modules" {
        bail!("the '{}' style is planned and comes after the NestJS style. Use --style modules (the default).", args.style);
    }
    if args.preset.is_some() {
        bail!("team presets are planned (`marlin preset create`). Create the project without --preset for now.");
    }
    let arch = Arch::parse(&args.arch)?;
    let log_format = args.log_format.trim().to_lowercase();
    if log_format != "text" && log_format != "json" {
        bail!("unknown log format '{}'. Use text (readable console lines) or json (one JSON object per line).", args.log_format);
    }
    let server = parse_server(&args.server)?;
    if args.auth_default && !args.features.iter().any(|f| f.trim() == "security") {
        bail!("--auth-default makes routes need a signed-in caller, which needs sign-in. Add security to --features, \
               such as `--features security --auth-default`.");
    }
    // Before anything is written, so a refused mix leaves no half-made app.
    let mut asked = args.features.clone();
    if args.db != "none" {
        asked.push("postgres".into());
    }
    capabilities::gateway_keeps_no_state_together(&asked)?;
    let (prefix, placeholder) = crate::defaults::package_prefix();
    let placeholder = placeholder && args.package.is_none();
    let package = args.package.clone().unwrap_or_else(|| format!("{prefix}.{}", names::package_segment(&name)));
    validate_package(&package)?;

    let dir = args.dir.clone().unwrap_or_else(|| PathBuf::from(&name));
    if args.inside.is_none() {
        let parent = std::path::absolute(&dir).ok().and_then(|d| d.parent().map(Path::to_path_buf));
        if let Some(workspace) = parent.as_deref().and_then(crate::workspace::containing) {
            bail!(
                "{} is inside the workspace at {}. Add apps to it with `marlin g app {name}`, which builds them with the \
                 workspace's settings.",
                dir.display(),
                workspace.display()
            );
        }
    }
    if dir.exists() && std::fs::read_dir(&dir).map(|mut d| d.next().is_some()).unwrap_or(true) {
        bail!("{} already exists and isn't empty", dir.display());
    }
    let pkg_path = package.replace('.', "/");
    let maven_local = maven_local_repository();
    let values = [
        ("name", name.as_str()),
        ("mavenLocal", maven_local),
        ("basePkg", package.as_str()),
        ("marlinVersion", t::MARLIN_VERSION),
        ("architecture", arch.key()),
        ("logFormat", log_format.as_str()),
        ("server", server),
        ("layoutRules", arch.agents_rules()),
    ];
    // The starter module follows the layout too: hello/HelloModule, the controller in its folder.
    let hello_folder = arch.folder(Role::Controller);
    let hello_dir = if hello_folder.is_empty() { "hello".to_string() } else { format!("hello/{hello_folder}") };
    let hello_pkg = format!("{package}.{}", hello_dir.replace('/', "."));
    let hello = |template: &str, pkg: &str| fill(template, &values).replace("{{pkg}}", pkg);
    let mut hello_module = hello(t::P_HELLO_MODULE, &format!("{package}.hello"));
    if !hello_folder.is_empty() {
        hello_module = generate::add_import(&hello_module, &format!("{hello_pkg}.HelloController"));
    }
    let inside = args.inside.is_some();
    let mut files: Vec<(String, String)> = vec![
        ("build.gradle.kts".into(), fill(if inside { t::W_APP_BUILD } else { t::P_BUILD }, &values)),
        ("marlin.yml".into(), fill(t::P_MARLIN, &values)),
        (".env.example".into(), t::P_ENV.into()),
        ("README.md".into(), fill(t::P_README, &values)),
        ("AGENTS.md".into(), fill(t::P_AGENTS, &values)),
        (format!("src/main/java/{pkg_path}/Main.java"), fill(t::P_MAIN, &values)),
        (format!("src/main/java/{pkg_path}/AppModule.java"), app_module(&values, args.auth_default)),
        (format!("src/main/java/{pkg_path}/hello/HelloModule.java"), hello_module),
        (format!("src/main/java/{pkg_path}/{hello_dir}/HelloController.java"), hello(t::P_HELLO_CONTROLLER, &hello_pkg)),
        (format!("src/test/java/{pkg_path}/{hello_dir}/HelloControllerTest.java"), hello(t::P_HELLO_TEST, &hello_pkg)),
        (format!("src/test/java/{pkg_path}/AccessTest.java"), fill(t::P_ACCESS_TEST, &values)),
        ("src/main/resources/application.yml".into(), fill(t::P_APPLICATION, &values)),
        ("src/main/resources/application-dev.yml".into(), fill(t::P_APPLICATION_DEV, &values)),
        ("src/main/resources/application-prod.yml".into(), fill(t::P_APPLICATION_PROD, &values)),
        ("src/main/resources/application-test.yml".into(), fill(t::P_APPLICATION_TEST, &values)),
    ];
    if !inside {
        // A workspace's apps share its settings, wrapper and .gitignore.
        files.extend([
            ("settings.gradle.kts".to_string(), fill(t::P_SETTINGS, &values)),
            (".gitignore".to_string(), t::P_GITIGNORE.to_string()),
            ("gradlew".to_string(), t::P_GRADLEW.to_string()),
            ("gradlew.bat".to_string(), t::P_GRADLEW_BAT.to_string()),
            ("gradle/wrapper/gradle-wrapper.properties".to_string(), t::GRADLE_WRAPPER_PROPERTIES.to_string()),
        ]);
    }
    for (rel, content) in &files {
        write(&dir.join(rel), content.as_bytes())?;
    }
    if !inside {
        write(&dir.join("gradle/wrapper/gradle-wrapper.jar"), t::GRADLE_WRAPPER_JAR)?;
        make_executable(&dir.join("gradlew"));
    }

    let project = Project::load(&dir)?;
    let mut features: Vec<String> = Vec::new();
    if !args.minimal {
        features.extend(["openapi".to_string(), "dev-ui".to_string()]);
    }
    match args.db.as_str() {
        "none" => {}
        "postgres" | "postgresql" => features.push("postgres".into()),
        other => bail!("unknown database '{other}'. Use none or postgres; more are planned."),
    }
    features.extend(args.features.iter().map(|f| f.trim().to_string()).filter(|f| !f.is_empty()));
    features.dedup();
    for feature in &features {
        capabilities::add(&project, feature, false)?;
    }
    generate::update_agents_md(&project)?;
    let deployment = crate::deploy::for_new(&project, !args.no_docker, args.ci.trim(), args.deploy.trim())?;
    if let Some(workspace) = &args.inside {
        let rel = dir.strip_prefix(workspace).unwrap_or(&dir).display().to_string();
        let text = format!(
            "Created the app {rel}\n  Package:   {package}\n  Layout:    {}\n  Server:    {server}\n  Features:  {}\n  Deploy:    {}\n",
            arch.summary(),
            if features.is_empty() { "none".to_string() } else { features.join(", ") },
            if deployment.is_empty() { "none (marlin add docker)".to_string() } else { deployment.join(", ") },
        );
        return Ok(Output::new(
            json!({ "name": name, "dir": rel, "package": package, "architecture": arch.key(), "server": server, "features": features,
                    "deployment": deployment }),
            text,
        ));
    }

    let mut git = false;
    let mut committed = false;
    if !args.skip_git && Command::new("git").arg("--version").output().is_ok() {
        // On main whatever init.defaultBranch says: deployments send main to prod (ADR 0068).
        git = run_git(&dir, &["init", "-q"]) && run_git(&dir, &["symbolic-ref", "HEAD", "refs/heads/main"]);
        // `marlin g` refuses to run on a dirty tree, so start from a commit; otherwise the first
        // generate after `marlin new` fails.
        committed = git && run_git(&dir, &["add", "-A"]) && run_git(&dir, &["commit", "-q", "-m", "Initial commit from marlin new"]);
    }
    let commit_hint = if git && !committed {
        "  git add -A && git commit -m \"Initial commit\"   # git couldn't commit (is user.name/user.email set?); `marlin g` needs a clean tree\n"
    } else {
        ""
    };

    let package_note = if placeholder {
        "\n             (a placeholder: rename it with `marlin package com.yourcompany.<app>`, and set your own default\n             with `marlin defaults set package-prefix com.yourcompany`)"
    } else {
        ""
    };
    let text = format!(
        "Created {name} in {}\n  Package:   {package}{package_note}\n  Style:     modules (NestJS style)\n  Layout:    {}\n  Server:    {}\n  Logs:      {}\n  Features:  {}\n  Deploy:    {}\n{}\nNext:\n  cd {}\n{commit_hint}  cp .env.example .env\n  marlin dev\n\nThen open http://localhost:6275/hello, /docs and /_marlin.\n{}",
        dir.display(),
        arch.summary(),
        if server == "helidon" { "helidon (Helidon WebServer)" } else { "jdk (the JDK's built-in server; switch to helidon for production traffic)" },
        if log_format == "json" { "json (one object per line; set marlin.log.format: text for readable lines)" } else { "text (set marlin.log.format: json for log collectors)" },
        if features.is_empty() { "none".to_string() } else { features.join(", ") },
        if deployment.is_empty() { "none (marlin add docker, marlin add github-actions)".to_string() } else { deployment.join(", ") },
        if args.auth_default { "  Access:    signed in by default (@Authenticated on AppModule)\n" } else { "" },
        dir.display(),
        if maven_local.is_empty() {
            "Black Marlin 0.x isn't on Maven Central yet: run `./gradlew publishToMavenLocal` in the black-marlin repository,\n\
             and add `mavenLocal()` above `mavenCentral()` in build.gradle.kts (`MARLIN_MAVEN_LOCAL=1 marlin new` writes it).\n"
        } else {
            "Black Marlin 0.x isn't on Maven Central yet: run `./gradlew publishToMavenLocal` in the black-marlin repository first.\n"
        }
    );
    Ok(Output::new(
        json!({ "name": name, "dir": dir.display().to_string(), "package": package, "style": "modules",
                "architecture": arch.key(), "server": server, "logFormat": log_format, "features": features, "deployment": deployment, "git": git, "committed": committed,
                "authDefault": args.auth_default }),
        text,
    ))
}

/// The root module; with `--auth-default`, `@Authenticated` on it makes signed-in callers the
/// default for routes without a rule of their own (ADR 0034).
fn app_module(values: &[(&str, &str)], auth_default: bool) -> String {
    let source = fill(t::P_APP_MODULE, values);
    if !auth_default {
        return source;
    }
    let source = source.replace(
        "@Module(",
        "// Routes that don't say who may call them need a signed-in caller. @Public, @Roles(...) and\n\
         // @Permission(...) on a controller or route change that; `marlin routes` shows which routes rely on it.\n\
         @Authenticated\n@Module(",
    );
    generate::add_import(&source, "dev.blackmarlin.annotations.Authenticated")
}

/// `MARLIN_MAVEN_LOCAL=1` makes new apps read the framework from Maven Local first: for working on
/// Black Marlin itself, after `./gradlew publishToMavenLocal`. Apps otherwise use Maven Central only.
pub(crate) fn maven_local_repository() -> &'static str {
    match std::env::var("MARLIN_MAVEN_LOCAL") {
        Ok(v) if !v.is_empty() && v != "0" => {
            "    // MARLIN_MAVEN_LOCAL was set: the framework from `./gradlew publishToMavenLocal` comes first.\n    mavenLocal()\n"
        }
        _ => "",
    }
}

fn parse_server(value: &str) -> Result<&'static str> {
    match value.trim().to_lowercase().as_str() {
        "helidon" => Ok("helidon"),
        "jdk" => Ok("jdk"),
        _ => bail!("unknown server '{value}'. Use helidon (production default) or jdk (no dependencies)."),
    }
}

fn run_git(dir: &Path, args: &[&str]) -> bool {
    Command::new("git").args(args).current_dir(dir).output().map(|o| o.status.success()).unwrap_or(false)
}

fn wizard(args: &mut NewArgs) -> Result<()> {
    if !std::io::stdin().is_terminal() {
        bail!("give the project a name, for example `marlin new payment-service`");
    }
    eprintln!("◆ Black Marlin: let's create your app.\n");
    let name = ask("Project name", Some("my-api"))?;
    let (prefix, placeholder) = crate::defaults::package_prefix();
    let default_pkg = format!("{prefix}.{}", names::package_segment(&name));
    if placeholder {
        eprintln!("Tip: `marlin defaults set package-prefix com.yourcompany` makes that the default instead of com.example.");
    }
    let package = ask("Base package", Some(&default_pkg))?;
    eprintln!("Style: modules (NestJS style). The Express style is planned.");
    let arch = loop {
        let answer = ask("Folder layout [layer, feature, hexagonal, modular]", Some("layer"))?;
        match Arch::parse(&answer) {
            Ok(a) => break a,
            Err(e) => eprintln!("{e}"),
        }
    };
    let log_format = loop {
        let answer = ask("Log format [text, json]", Some("text"))?.to_lowercase();
        if answer == "text" || answer == "json" {
            break answer;
        }
        eprintln!("Use text (readable console lines) or json (one JSON object per line).");
    };
    let server = loop {
        let answer = ask("HTTP server [helidon, jdk]", Some("helidon"))?;
        match parse_server(&answer) {
            Ok(s) => break s,
            Err(e) => eprintln!("{e}"),
        }
    };
    let db = ask("Database [none, postgres]", Some("none"))?;
    let features = ask("Capabilities to add, comma-separated, in order (such as security,redis,queue,kafka; `marlin add --help` lists them)", Some(""))?;
    let ci = loop {
        let answer = ask("CI pipeline [none, github, gitlab]", Some("none"))?.to_lowercase();
        if ["none", "github", "gitlab"].contains(&answer.as_str()) {
            break answer;
        }
        eprintln!("Use none, github (GitHub Actions) or gitlab (GitLab CI).");
    };
    args.name = Some(name);
    args.package = Some(package);
    args.arch = arch.key().to_string();
    args.log_format = log_format;
    args.server = server.to_string();
    args.db = db;
    args.features = features.split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect();
    args.ci = ci;
    Ok(())
}

fn ask(question: &str, default: Option<&str>) -> Result<String> {
    match default {
        Some(d) if !d.is_empty() => eprint!("{question} ({d}): "),
        _ => eprint!("{question}: "),
    }
    std::io::stderr().flush().ok();
    let mut line = String::new();
    std::io::stdin().lock().read_line(&mut line)?;
    let answer = line.trim();
    Ok(if answer.is_empty() { default.unwrap_or_default().to_string() } else { answer.to_string() })
}

pub fn validate_package(package: &str) -> Result<()> {
    let ok = package.split('.').all(|part| {
        let mut chars = part.chars();
        chars.next().is_some_and(|c| c.is_ascii_lowercase() || c == '_')
            && chars.all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '_')
    });
    if !ok {
        bail!("'{package}' isn't a valid Java package. Use lowercase parts separated by dots, e.g. com.acme.payments.");
    }
    Ok(())
}

fn write(path: &Path, content: &[u8]) -> Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?;
    }
    std::fs::write(path, content).with_context(|| format!("cannot write {}", path.display()))
}

#[cfg(unix)]
pub(crate) fn make_executable(path: &Path) {
    use std::os::unix::fs::PermissionsExt;
    if let Ok(meta) = std::fs::metadata(path) {
        let mut perms = meta.permissions();
        perms.set_mode(0o755);
        let _ = std::fs::set_permissions(path, perms);
    }
}

#[cfg(not(unix))]
pub(crate) fn make_executable(_path: &Path) {}

#[cfg(test)]
mod tests {
    #[test]
    fn auth_default_puts_authenticated_on_the_root_module() {
        let values = [("basePkg", "com.acme.shop")];
        let plain = super::app_module(&values, false);
        assert!(!plain.contains("@Authenticated"), "{plain}");
        let with = super::app_module(&values, true);
        assert!(with.contains("@Authenticated\n@Module(imports = HelloModule.class)"), "{with}");
        assert!(with.contains("import dev.blackmarlin.annotations.Authenticated;"), "{with}");
    }
}
