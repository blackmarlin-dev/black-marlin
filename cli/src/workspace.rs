//! Workspaces (ADR 0056): one repository and one Gradle build, with apps in `apps/` and libraries
//! in `libs/`. Each app and library is a Black Marlin project with its own marlin.yml, so every
//! command works inside it as in a single app; this module creates workspaces and adds projects.

use std::path::{Path, PathBuf};
use std::process::Command;

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::arch::Arch;
use crate::new_project::NewArgs;
use crate::output::Output;
use crate::project::{Project, PROJECT_FILE};
use crate::templates::{self as t, fill};
use crate::names;

/// Options for `marlin g app` and `marlin g library`.
#[derive(clap::Args, Default, Clone)]
pub struct ProjectOptions {
    /// For app and library: the Java package. Default: the workspace's base-package plus the name.
    #[arg(long)]
    pub package: Option<String>,

    /// For app and library: the folder layout (layer, feature, hexagonal or modular). Default: layer.
    #[arg(long)]
    pub arch: Option<String>,

    /// For app: the HTTP engine, helidon (default) or jdk.
    #[arg(long)]
    pub server: Option<String>,

    /// For app: capabilities to add, comma-separated, as `marlin new --features` takes them.
    #[arg(long, value_delimiter = ',')]
    pub features: Vec<String>,

    /// For an app with `--features gateway`: write its routes from these apps' routes and access,
    /// `all` or `orders,payment`.
    #[arg(long, value_name = "all|APPS")]
    pub routes_to: Option<String>,

    /// For library: the apps that use it, such as `--into orders,payment` (or apps/orders), or
    /// `--into all` for every app. Each depends on the library and its AppModule imports its module.
    #[arg(long, value_delimiter = ',', num_args = 1.., value_name = "APPS")]
    pub into: Vec<String>,

    /// For library: make it publishable to a Maven repository, so other repositories can use it
    /// (as `marlin add publish` does in its folder).
    #[arg(long)]
    pub publish: bool,
}

/// `marlin g app` and `marlin g library` add projects to a workspace rather than code to an app.
pub fn is_project_kind(kind: &str) -> bool {
    matches!(kind, "app" | "library" | "lib")
}

/// `marlin g app|library <name>`, run anywhere in a workspace.
pub fn generate(start: &Path, args: &crate::generate::GenerateArgs) -> Result<Output> {
    let Some(root) = containing(start) else {
        bail!(
            "`marlin g {}` adds a project to a workspace, and {} isn't in one. Create one with `marlin new <name> --workspace`, \
             or move this app into a workspace's apps/ folder.",
            args.kind,
            start.display()
        );
    };
    if args.name.trim().is_empty() {
        bail!("give the {} a name, for example `marlin g {} orders`", if args.kind == "app" { "app" } else { "library" }, args.kind);
    }
    if !args.force && !args.dry_run {
        clean_tree(&root)?;
    }
    if args.kind == "app" {
        if !args.workspace.into.is_empty() || args.workspace.publish {
            bail!("--into and --publish are for libraries: `marlin g library auth --into apps/orders --publish`.");
        }
        generate_app(&root, &args.name, &args.workspace, args.dry_run)
    } else {
        if args.workspace.server.is_some() || !args.workspace.features.is_empty() || args.workspace.routes_to.is_some() {
            bail!("--server, --features and --routes-to are for apps; a library takes the capabilities it needs with `marlin add` in its folder.");
        }
        generate_library(&root, &args.name, &args.workspace, args.dry_run)
    }
}

/// Whether any option only `marlin g app` and `marlin g library` take was given.
pub fn options_given(options: &ProjectOptions) -> bool {
    options.package.is_some()
        || options.arch.is_some()
        || options.server.is_some()
        || !options.features.is_empty()
        || !options.into.is_empty()
        || options.publish
        || options.routes_to.is_some()
}

/// The projects `--project apps/a,apps/b` names, relative to the current folder or the workspace
/// (`orders` finds apps/orders, and libs/orders for a library).
pub fn listed(spec: &Path, cwd: &Path) -> Result<Option<Vec<PathBuf>>> {
    let text = spec.to_string_lossy();
    let root = containing(cwd);
    if text.trim() == ALL {
        let Some(root) = root else { bail!("--project all means every app in a workspace, and {} isn't in one.", cwd.display()) };
        let apps: Vec<PathBuf> = projects(&root, "apps").into_iter().map(|d| d.canonicalize().unwrap_or(d)).collect();
        if apps.is_empty() {
            bail!("--project all: the workspace has no apps yet. Add one with `marlin g app <name>`.");
        }
        return Ok(Some(apps));
    }
    if !text.contains(',') {
        return Ok(None);
    }
    let mut found = Vec::new();
    for part in text.split(',').map(str::trim).filter(|p| !p.is_empty()) {
        let candidates = [
            Some(cwd.join(part)),
            root.as_ref().map(|r| r.join(part)),
            root.as_ref().map(|r| r.join("apps").join(part)),
            root.as_ref().map(|r| r.join("libs").join(part)),
        ];
        match candidates.into_iter().flatten().find(|d| d.join(PROJECT_FILE).is_file() && !is_workspace(d)) {
            Some(dir) => {
                let dir = dir.canonicalize().unwrap_or(dir);
                if !found.contains(&dir) {
                    found.push(dir);
                }
            }
            None => bail!(
                "--project {part}: no app or library there. {}",
                match &root {
                    Some(r) => format!("{} Name them by folder, comma-separated, such as --project orders,payment, or --project all for every app.", members_sentence(r)),
                    None => "Name apps by folder, such as --project apps/orders,apps/billing.".to_string(),
                }
            ),
        }
    }
    Ok(Some(found))
}

/// `--into all` and `--project all`: every app in the workspace. No app or library may take the name.
pub const ALL: &str = "all";

/// "Its apps: apps/orders, apps/payment." (and its libraries), for errors that ask for a name.
pub fn members_sentence(root: &Path) -> String {
    let names = |group: &str| projects(root, group).iter().map(|p| format!("{group}/{}", file_name(p))).collect::<Vec<_>>();
    let (apps, libs) = (names("apps"), names("libs"));
    match (apps.is_empty(), libs.is_empty()) {
        (true, true) => "The workspace has no apps yet; add one with `marlin g app <name>`.".to_string(),
        (false, true) => format!("Its apps: {}.", apps.join(", ")),
        (true, false) => format!("Its libraries: {}.", libs.join(", ")),
        (false, false) => format!("Its apps: {}; its libraries: {}.", apps.join(", "), libs.join(", ")),
    }
}

/// The workspace-relative label of a project folder, such as apps/orders.
pub fn label(root: &Path, dir: &Path) -> String {
    let root = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    let dir = dir.canonicalize().unwrap_or_else(|_| dir.to_path_buf());
    dir.strip_prefix(&root).map(|p| p.to_string_lossy().replace('\\', "/")).unwrap_or_else(|_| dir.display().to_string())
}

/// Runs Gradle tasks for some of the workspace's projects (`:apps:orders:build`), through its
/// wrapper; Gradle builds the libraries they use as well. Libraries have no installDist.
pub fn gradle_some(root: &Path, dirs: &[PathBuf], tasks: &[&str]) -> Result<()> {
    let qualified = qualified_tasks(root, dirs, tasks);
    let tasks: Vec<&str> = qualified.iter().map(String::as_str).collect();
    gradle(root, &tasks)
}

/// `:apps:orders:build` and so on, for each project and task.
fn qualified_tasks(root: &Path, dirs: &[PathBuf], tasks: &[&str]) -> Vec<String> {
    let mut qualified = Vec::new();
    for dir in dirs {
        let label = label(root, dir);
        for task in tasks {
            if *task == "installDist" && label.starts_with("libs/") {
                continue;
            }
            qualified.push(format!(":{}:{task}", label.replace('/', ":")));
        }
    }
    qualified
}

/// Runs Gradle tasks for every project in the workspace, through its wrapper.
pub fn gradle(root: &Path, tasks: &[&str]) -> Result<()> {
    let script = root.join(if cfg!(windows) { "gradlew.bat" } else { "gradlew" });
    let mut cmd = if script.is_file() { Command::new(script) } else { Command::new("gradle") };
    let status = cmd.args(tasks).current_dir(root).status().context("cannot run Gradle. Is the gradlew script present and executable?")?;
    if !status.success() {
        let hint = crate::run::maven_local_advice(root)
            .map(|advice| format!(". If Gradle couldn't find dev.blackmarlin:marlin-bom: {advice}"))
            .unwrap_or_default();
        bail!("gradle {} failed in the {} workspace{hint}", tasks.join(" "), workspace_name(root));
    }
    Ok(())
}

fn clean_tree(root: &Path) -> Result<()> {
    let Ok(out) = Command::new("git").args(["status", "--porcelain"]).current_dir(root).output() else { return Ok(()) };
    if out.status.success() && !out.stdout.is_empty() {
        bail!("the git working tree has uncommitted changes. Commit or stash them so this change is easy to review, or pass --force.");
    }
    Ok(())
}

/// Whether `dir`'s marlin.yml describes a workspace rather than a project.
pub fn is_workspace(dir: &Path) -> bool {
    std::fs::read_to_string(dir.join(PROJECT_FILE)).is_ok_and(|text| crate::yaml::flatten(&text).contains_key("workspace"))
}

/// The workspace at or above `start`, if any.
pub fn containing(start: &Path) -> Option<PathBuf> {
    let start = start.canonicalize().unwrap_or_else(|_| start.to_path_buf());
    start.ancestors().find(|d| is_workspace(d)).map(Path::to_path_buf)
}

/// The workspace whose own marlin.yml is the nearest at or above `start`: `start` is the
/// workspace's root or a folder in it that isn't inside one of its projects.
pub fn at(start: &Path) -> Option<PathBuf> {
    // A folder that isn't there has no workspace at it, even if the current folder is one.
    let start = start.canonicalize().ok()?;
    let nearest = start.ancestors().find(|d| d.join(PROJECT_FILE).is_file())?;
    is_workspace(nearest).then(|| nearest.to_path_buf())
}

/// `--project orders` in a workspace: apps/orders (or libs/orders) when there's no `orders` folder
/// here. Lists (`a,b`), `all` and anything else are left for the command to read.
pub fn resolve(given: &Path, cwd: &Path) -> PathBuf {
    let text = given.to_string_lossy();
    if cwd.join(given).exists() || text.contains(',') || text.trim() == ALL {
        return given.to_path_buf();
    }
    let Some(root) = containing(cwd) else { return given.to_path_buf() };
    [root.join(given), root.join("apps").join(given), root.join("libs").join(given)]
        .into_iter()
        .find(|d| d.join(PROJECT_FILE).is_file() && !is_workspace(d))
        .unwrap_or_else(|| given.to_path_buf())
}

/// The apps (`group` "apps") or libraries ("libs") in a workspace, by folder name.
pub fn projects(root: &Path, group: &str) -> Vec<PathBuf> {
    crate::services::projects_in(&root.join(group))
}

/// Why a command that needs a project can't run at the workspace's root, and where it can.
pub fn not_a_project(root: &Path) -> String {
    let listed: Vec<String> = ["apps", "libs"]
        .iter()
        .flat_map(|group| projects(root, group).into_iter().map(move |p| format!("{group}/{}", file_name(&p))))
        .collect();
    let name = workspace_name(root);
    if listed.is_empty() {
        format!("{} is the {name} workspace, which has no apps yet. Add one with `marlin g app <name>`.", root.display())
    } else {
        format!(
            "{} is the {name} workspace, not an app. Run this in one of its projects, or here with --project: {}.",
            root.display(),
            listed.join(", ")
        )
    }
}

pub fn workspace_name(root: &Path) -> String {
    let text = std::fs::read_to_string(root.join(PROJECT_FILE)).unwrap_or_default();
    crate::yaml::flatten(&text).get("workspace").cloned().unwrap_or_else(|| file_name(root))
}

fn base_package(root: &Path) -> Result<String> {
    let text = std::fs::read_to_string(root.join(PROJECT_FILE)).unwrap_or_default();
    crate::yaml::flatten(&text)
        .get("base-package")
        .cloned()
        .ok_or_else(|| anyhow::anyhow!("{} needs a base-package for new apps and libraries, such as `base-package: com.acme`", root.join(PROJECT_FILE).display()))
}

fn file_name(path: &Path) -> String {
    path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default()
}

/// `marlin new <name> --workspace`: the workspace's settings, version catalog, shared build logic
/// and Gradle wrapper, then each app `--apps` names.
pub fn create(args: &NewArgs) -> Result<Output> {
    let name = names::kebab(args.name.as_deref().unwrap_or_default());
    if name.is_empty() {
        bail!("give the workspace a name, for example `marlin new acme --workspace`");
    }
    if !args.features.is_empty() || args.auth_default || args.db != "none" {
        bail!(
            "--features, --db and --auth-default are for apps. Create the workspace, then add apps with them, such as \
             `marlin g app orders --features security`."
        );
    }
    let (prefix, placeholder) = crate::defaults::package_prefix();
    let package = args.package.clone().unwrap_or_else(|| format!("{prefix}.{}", names::package_segment(&name)));
    crate::new_project::validate_package(&package)?;
    let dir = args.dir.clone().unwrap_or_else(|| PathBuf::from(&name));
    if dir.exists() && std::fs::read_dir(&dir).map(|mut d| d.next().is_some()).unwrap_or(true) {
        bail!("{} already exists and isn't empty", dir.display());
    }
    let maven_local = crate::new_project::maven_local_repository().replace("    ", "        ");
    let values = [("name", name.as_str()), ("basePkg", package.as_str()), ("marlinVersion", t::MARLIN_VERSION), ("mavenLocal", maven_local.as_str())];
    let files: Vec<(&str, String)> = vec![
        ("settings.gradle.kts", fill(t::W_SETTINGS, &values)),
        ("marlin.yml", fill(t::W_MARLIN, &values)),
        ("gradle/libs.versions.toml", fill(t::W_VERSIONS, &values)),
        ("build-logic/settings.gradle.kts", t::W_LOGIC_SETTINGS.into()),
        ("build-logic/build.gradle.kts", t::W_LOGIC_BUILD.into()),
        ("build-logic/src/main/kotlin/marlin.java.gradle.kts", t::W_LOGIC_JAVA.into()),
        ("build-logic/src/main/kotlin/marlin.app.gradle.kts", t::W_LOGIC_APP.into()),
        ("build-logic/src/main/kotlin/marlin.library.gradle.kts", t::W_LOGIC_LIBRARY.into()),
        (".gitignore", t::W_GITIGNORE.into()),
        ("README.md", fill(t::W_README, &values)),
        ("AGENTS.md", fill(t::W_AGENTS, &values)),
        ("gradlew", t::P_GRADLEW.into()),
        ("gradlew.bat", t::P_GRADLEW_BAT.into()),
        ("gradle/wrapper/gradle-wrapper.properties", t::GRADLE_WRAPPER_PROPERTIES.into()),
        ("apps/.gitkeep", String::new()),
        ("libs/.gitkeep", String::new()),
    ];
    for (rel, content) in &files {
        write(&dir.join(rel), content.as_bytes())?;
    }
    write(&dir.join("gradle/wrapper/gradle-wrapper.jar"), t::GRADLE_WRAPPER_JAR)?;
    crate::new_project::make_executable(&dir.join("gradlew"));

    let root = dir.canonicalize().unwrap_or(dir.clone());
    let mut apps = Vec::new();
    for app in args.apps.iter().map(|a| a.trim()).filter(|a| !a.is_empty()) {
        let options = ProjectOptions { arch: Some(args.arch.clone()), server: Some(args.server.clone()), ..Default::default() };
        create_app(&root, app, &options)?;
        apps.push(format!("apps/{}", names::kebab(app)));
    }

    let mut committed = false;
    if !args.skip_git && Command::new("git").arg("--version").output().is_ok() {
        // On main whatever init.defaultBranch says: deployments send main to prod (ADR 0068).
        committed = git(&dir, &["init", "-q"]) && git(&dir, &["symbolic-ref", "HEAD", "refs/heads/main"]) && git(&dir, &["add", "-A"])
            && git(&dir, &["commit", "-q", "-m", "Initial commit from marlin new --workspace"]);
    }
    let package_note = if placeholder && args.package.is_none() {
        " (a placeholder; pass --package com.yourcompany next time, or edit base-package in marlin.yml)"
    } else {
        ""
    };
    let next = if apps.is_empty() {
        "  marlin g app orders\n  marlin g library auth --into apps/orders\n  marlin dev\n".to_string()
    } else {
        "  marlin dev\n".to_string()
    };
    let text = format!(
        "Created the {name} workspace in {}\n  Package:   {package}{package_note}, for new apps and libraries\n  Apps:      {}\n\nNext:\n  cd {}\n{next}",
        dir.display(),
        if apps.is_empty() { "none yet".to_string() } else { apps.join(", ") },
        dir.display()
    );
    Ok(Output::new(
        json!({ "workspace": name, "dir": dir.display().to_string(), "package": package, "apps": apps, "committed": committed }),
        text,
    ))
}

/// `marlin g app <name>`: a Black Marlin app in apps/<name>, built with the workspace's settings.
pub fn generate_app(root: &Path, name: &str, options: &ProjectOptions, dry_run: bool) -> Result<Output> {
    let folder = root.join("apps").join(names::kebab(name));
    if dry_run {
        let rel = format!("apps/{}", names::kebab(name));
        return Ok(Output::new(json!({ "app": rel, "dryRun": true }), format!("Would create the app {rel}\n")));
    }
    // --routes-to: checked before the app exists, so a wrong app name changes nothing.
    if let Some(selection) = &options.routes_to {
        if !options.features.iter().any(|f| f.trim() == "gateway") {
            bail!("--routes-to is for a gateway: `marlin g app {name} --features gateway --routes-to {selection}`.");
        }
        crate::gateway_routes::check_in(root, &folder, &names::kebab(name), selection)?;
    }
    let created = create_app(root, name, options)?;
    let rel = format!("apps/{}", file_name(&folder));
    let mut text = format!(
        "{}\nNext:\n  marlin dev --project {rel}      # or cd {rel} && marlin dev\n  marlin g library <name> --into {rel}\n",
        created.text
    );
    let mut json = json!({ "app": rel, "result": created.json });
    if let Some(selection) = &options.routes_to {
        let gateway = Project::load(&folder)?;
        let routes = crate::gateway_routes::write(&gateway, selection, false).map_err(|e| {
            anyhow::anyhow!(
                "Created {rel}, but not its routes: {e}\nFix that, then write them with `cd {rel} && marlin add gateway --routes-to {selection}`."
            )
        })?;
        text = format!("{}\n\n{}\n", text.trim_end(), routes.text.trim_end());
        json["routes"] = routes.json;
    }
    Ok(Output::new(json, text))
}

fn create_app(root: &Path, name: &str, options: &ProjectOptions) -> Result<Output> {
    let segment = names::kebab(name);
    if segment.is_empty() {
        bail!("give the app a name, for example `marlin g app orders`");
    }
    if segment == ALL {
        bail!("`all` is taken: --into all and --project all mean every app. Pick another name.");
    }
    if root.join("libs").join(&segment).exists() {
        bail!("libs/{segment} exists; an app and a library with one name would share a Gradle project name. Pick another name.");
    }
    let package = match &options.package {
        Some(p) => p.clone(),
        None => format!("{}.{}", base_package(root)?, names::package_segment(&segment)),
    };
    // Each app gets a port of its own, so `marlin dev` runs them side by side as configured.
    let taken: Vec<u16> = crate::services::members_of(&projects(root, "apps"))?.iter().map(|m| m.port).collect();
    let Some(port) = (crate::run::DEFAULT_PORT..=crate::run::LAST_PORT).find(|p| !taken.contains(p)) else {
        bail!(
            "every port of Marlin's range ({}-{}) is taken by an app in this workspace. Give this app another with \
             marlin.server.port in its application.yml after creating it.",
            crate::run::DEFAULT_PORT,
            crate::run::LAST_PORT
        );
    };
    let args = NewArgs {
        name: Some(segment.clone()),
        package: Some(package),
        style: "modules".into(),
        arch: options.arch.clone().unwrap_or_else(|| "layer".into()),
        log_format: "text".into(),
        server: options.server.clone().unwrap_or_else(|| "helidon".into()),
        db: "none".into(),
        features: options.features.clone(),
        preset: None,
        minimal: false,
        dir: Some(root.join("apps").join(&segment)),
        skip_git: true,
        // A Dockerfile, as `marlin new` writes; the workspace's pipeline publishes its image.
        no_docker: false,
        ci: "none".into(),
        deploy: "none".into(),
        auth_default: false,
        workspace: false,
        apps: Vec::new(),
        inside: Some(root.to_path_buf()),
    };
    let mut created = crate::new_project::run(args)?;
    for file in crate::deploy::joined_pipelines(root)? {
        created.text.push_str(&format!("Updated {file}: it publishes this app's image too\n"));
    }
    if port != crate::run::DEFAULT_PORT {
        let default = crate::run::DEFAULT_PORT;
        let application = root.join("apps").join(&segment).join("src/main/resources/application.yml");
        let text = std::fs::read_to_string(&application)?;
        std::fs::write(&application, text.replacen(&format!("    port: {default}"), &format!("    port: {port}"), 1))?;
        let readme = root.join("apps").join(&segment).join("README.md");
        let text = std::fs::read_to_string(&readme)?;
        std::fs::write(&readme, text.replace(&format!("localhost:{default}"), &format!("localhost:{port}")))?;
    }
    Ok(Output::new(created.json, created.text.replacen("\n", &format!("\n  Port:      {port}\n"), 1)))
}

/// `marlin g library <name> [--into apps/<app>]`: a library of modules in libs/<name>, with a
/// module that exports a service and a test that starts it; `--into` makes an app use it.
pub fn generate_library(root: &Path, name: &str, options: &ProjectOptions, dry_run: bool) -> Result<Output> {
    let segment = names::kebab(name);
    if segment.is_empty() {
        bail!("give the library a name, for example `marlin g library auth`");
    }
    if segment == ALL {
        bail!("`all` is taken: --into all and --project all mean every app. Pick another name.");
    }
    if root.join("apps").join(&segment).exists() {
        bail!("apps/{segment} exists; an app and a library with one name would share a Gradle project name. Pick another name.");
    }
    let dir = root.join("libs").join(&segment);
    if dir.exists() {
        bail!("libs/{segment} already exists. Pick another name; marlin never overwrites files.");
    }
    let mut named: Vec<String> = Vec::new();
    for into in options.into.iter().map(|i| i.trim().trim_end_matches('/')).filter(|i| !i.is_empty()) {
        if into == ALL {
            named.extend(projects(root, "apps").iter().map(|p| file_name(p)));
            if named.is_empty() {
                bail!("--into all: the workspace has no apps yet. Add one with `marlin g app <name>`.");
            }
        } else {
            named.push(into.to_string());
        }
    }
    let mut apps: Vec<Project> = Vec::new();
    for into in &named {
        let app = app_for(root, into)?;
        if !apps.iter().any(|a| a.root == app.root) {
            apps.push(app);
        }
    }
    let package = match &options.package {
        Some(p) => p.clone(),
        None => format!("{}.{}", base_package(root)?, names::package_segment(&segment)),
    };
    crate::new_project::validate_package(&package)?;
    let arch = Arch::parse(options.arch.as_deref().unwrap_or("layer"))?;
    let class = names::pascal(&segment);
    let values = [
        ("name", segment.as_str()),
        ("Name", class.as_str()),
        ("basePkg", package.as_str()),
        ("architecture", arch.key()),
        ("marlinVersion", t::MARLIN_VERSION),
    ];
    let pkg_path = package.replace('.', "/");
    let build = fill(t::W_LIB_BUILD, &values);
    let build = match options.publish {
        true => publishable(&build, &segment)?.unwrap_or(build),
        false => build,
    };
    let files: Vec<(String, String)> = vec![
        ("build.gradle.kts".into(), build),
        ("marlin.yml".into(), fill(t::W_LIB_MARLIN, &values)),
        (format!("src/main/java/{pkg_path}/{class}Module.java"), fill(t::W_LIB_MODULE, &values)),
        (format!("src/main/java/{pkg_path}/{class}Service.java"), fill(t::W_LIB_SERVICE, &values)),
        (format!("src/test/java/{pkg_path}/{class}ServiceTest.java"), fill(t::W_LIB_TEST, &values)),
        ("src/test/resources/application-test.yml".into(), t::W_LIB_APPLICATION_TEST.into()),
    ];
    let rel = format!("libs/{segment}");
    let verb = if dry_run { "Would create" } else { "Created" };
    let mut text = String::new();
    for (file, _) in &files {
        text.push_str(&format!("{verb} {rel}/{file}\n"));
    }
    let mut changed = Vec::new();
    if !dry_run {
        for (file, content) in &files {
            write(&dir.join(file), content.as_bytes())?;
        }
    }
    for app in &apps {
        let used = use_library(app, &segment, &format!("{package}.{class}Module"), dry_run)?;
        let verb = if dry_run { "Would update" } else { "Updated" };
        for file in used {
            let file = format!("apps/{}/{}", file_name(&app.root), app.relative(&file));
            text.push_str(&format!("{verb} {file}\n"));
            changed.push(file);
        }
    }
    let users: Vec<String> = apps.iter().map(|a| format!("apps/{}", file_name(&a.root))).collect();
    text.push_str(&match users.as_slice() {
        [] => format!(
            "To use it from an app, add implementation(project(\":libs:{segment}\")) to the app's build.gradle.kts and \
             {class}Module to its AppModule's imports; `--into orders,payment` does both for each app named.\n"
        ),
        [one] => format!("{one} depends on {rel}, and its AppModule imports {class}Module.\n"),
        many => format!("{} depend on {rel}, and their AppModules import {class}Module.\n", many.join(", ")),
    });
    if options.publish {
        text.push_str(&format!(
            "./gradlew :libs:{segment}:publish puts it in build/repo, or in the Maven repository at MARLIN_REPO_URL; see the \
             end of {rel}/build.gradle.kts.\n"
        ));
    }
    Ok(Output::new(
        json!({ "library": rel, "package": package, "module": format!("{package}.{class}Module"), "dryRun": dry_run,
                "into": users, "updated": changed,
                "publish": options.publish }),
        text,
    ))
}

/// The app `--into` names: `apps/orders`, `orders`, or a path to it.
fn app_for(root: &Path, into: &str) -> Result<Project> {
    let candidates = [root.join(into), root.join("apps").join(into), PathBuf::from(into)];
    let Some(dir) = candidates.iter().find(|d| d.join(PROJECT_FILE).is_file() && !is_workspace(d)) else {
        let apps: Vec<String> = projects(root, "apps").iter().map(|p| file_name(p)).collect();
        bail!(
            "--into {into} isn't an app in this workspace. {}",
            if apps.is_empty() {
                "Add one with `marlin g app <name>`.".to_string()
            } else {
                format!("Its apps: {}. Name one or several, comma-separated: --into {}.", apps.join(", "), apps.join(","))
            }
        );
    };
    let project = Project::load(dir)?;
    if project.library {
        bail!("--into {into} is a library. Name an app; a library uses another library through its build.gradle.kts.");
    }
    Ok(project)
}

/// Makes `app` depend on the library and import its module. Returns the files it changes.
fn use_library(app: &Project, library: &str, module_fqn: &str, dry_run: bool) -> Result<Vec<PathBuf>> {
    let mut changed = Vec::new();
    let build = app.root.join("build.gradle.kts");
    let text = std::fs::read_to_string(&build).with_context(|| format!("cannot read {}", build.display()))?;
    let line = format!("implementation(project(\":libs:{library}\"))");
    if !text.contains(&line) {
        let Some(at) = text.find("// marlin:dependencies-end") else {
            bail!("{} has no `// marlin:dependencies-end` marker; add `{line}` to its dependencies by hand", app.relative(&build));
        };
        let line_start = text[..at].rfind('\n').map(|i| i + 1).unwrap_or(0);
        let indent = &text[line_start..at];
        let updated = format!("{}{indent}{line} // marlin:lib-{library}\n{}", &text[..line_start], &text[line_start..]);
        if !dry_run {
            std::fs::write(&build, updated)?;
        }
        changed.push(build);
    }
    let app_module = app.base_dir().join("AppModule.java");
    let source = std::fs::read_to_string(&app_module).with_context(|| format!("cannot read {}", app_module.display()))?;
    let module_pkg = app.base_package.clone();
    let simple = module_fqn.rsplit('.').next().unwrap_or(module_fqn);
    if let Some(updated) = crate::generate::register(&source, "imports", simple, module_fqn, &module_pkg)? {
        if !dry_run {
            std::fs::write(&app_module, updated)?;
        }
        changed.push(app_module);
    }
    Ok(changed)
}

// ---------------------------------------------------------------------------------------------
// Publishing a library (ADR 0056 phase 3)

const PUBLISH_PLUGIN: &str = "`maven-publish` // marlin:publish";
const PUBLISH_START: &str = "// marlin:publish (";
const PUBLISH_END: &str = "// marlin:publish-end";

/// What `marlin add publish` appends to a library's build.gradle.kts.
const PUBLISH_BLOCK: &str = r#"// marlin:publish (from `marlin add publish`; `marlin remove publish` takes it out)
// ./gradlew :libs:{{name}}:publish puts this library and its sources in the Maven repository at
// MARLIN_REPO_URL (or -PmarlinRepoUrl=...), or in build/repo when neither is set. Another repository
// then depends on it as "<group>:{{name}}:<version>", with the group and version above.
java {
    withSourcesJar()
}

publishing {
    publications {
        create<MavenPublication>("library") {
            from(components["java"])
            // The versions this build resolved go into the POM, so users need no Black Marlin BOM.
            versionMapping {
                allVariants { fromResolutionResult() }
            }
        }
    }
    repositories {
        maven {
            name = "library"
            val repo = providers.gradleProperty("marlinRepoUrl").orElse(providers.environmentVariable("MARLIN_REPO_URL")).orNull
            url = if (repo != null) uri(repo) else layout.buildDirectory.dir("repo").get().asFile.toURI()
            // A repository that needs a login reads MARLIN_REPO_USER and MARLIN_REPO_PASSWORD.
            providers.environmentVariable("MARLIN_REPO_USER").orNull?.let { user ->
                credentials {
                    username = user
                    password = providers.environmentVariable("MARLIN_REPO_PASSWORD").orNull
                }
            }
        }
    }
}
// marlin:publish-end
"#;

/// A library's build file with publishing added, or None when it already has it.
pub fn publishable(build: &str, library: &str) -> Result<Option<String>> {
    if build.contains(PUBLISH_START) {
        return Ok(None);
    }
    let Some(at) = build.find("// marlin:plugins-end") else {
        bail!("build.gradle.kts has no `// marlin:plugins-end` marker in its plugins block; put it back, then run `marlin add publish` again.");
    };
    let line_start = build[..at].rfind('\n').map(|i| i + 1).unwrap_or(0);
    let indent = &build[line_start..at];
    let with_plugin = format!("{}{indent}{PUBLISH_PLUGIN}\n{}", &build[..line_start], &build[line_start..]);
    Ok(Some(format!("{}\n\n{}", with_plugin.trim_end(), PUBLISH_BLOCK.replace("{{name}}", library))))
}

/// A library's build file without what `publishable` added, or None when it has none of it.
pub fn unpublishable(build: &str) -> Option<String> {
    if !build.contains(PUBLISH_START) && !build.contains(PUBLISH_PLUGIN) {
        return None;
    }
    let mut out = Vec::new();
    let mut inside = false;
    for line in build.lines() {
        let trimmed = line.trim();
        if trimmed.starts_with(PUBLISH_START) {
            inside = true;
        }
        if !inside && trimmed != PUBLISH_PLUGIN {
            out.push(line);
        }
        if inside && trimmed == PUBLISH_END {
            inside = false;
        }
    }
    Some(format!("{}\n", out.join("\n").trim_end()))
}

/// The value of `group = "..."` or `version = "..."` in a build file.
fn build_value(build: &str, key: &str) -> Option<String> {
    build.lines().find_map(|l| l.trim().strip_prefix(key)?.trim_start().strip_prefix('=')?.split('"').nth(1).map(str::to_string))
}

fn library_folder(project: &Project) -> Result<String> {
    if !project.library {
        bail!(
            "`marlin add publish` is for libraries in a workspace, which other repositories can then use. An app ships as an \
             image: `marlin add docker`."
        );
    }
    Ok(file_name(&project.root))
}

/// `marlin add publish` in a library: Maven publishing, so other repositories can use it.
pub fn publish(project: &Project, dry_run: bool) -> Result<Output> {
    let library = library_folder(project)?;
    let path = project.root.join("build.gradle.kts");
    let build = std::fs::read_to_string(&path).with_context(|| format!("cannot read {}", path.display()))?;
    let updated = publishable(&build, &library)?;
    if let (Some(text), false) = (&updated, dry_run) {
        std::fs::write(&path, text)?;
    }
    let coordinates = format!(
        "{}:{library}:{}",
        build_value(&build, "group").unwrap_or_else(|| "<group>".into()),
        build_value(&build, "version").unwrap_or_else(|| "<version>".into())
    );
    let next = format!(
        "./gradlew :libs:{library}:publish from the workspace's root puts {coordinates} in build/repo; set MARLIN_REPO_URL \
         (and MARLIN_REPO_USER, MARLIN_REPO_PASSWORD) to publish to your Maven repository instead. Another repository then \
         adds implementation(\"{coordinates}\") and imports the library's modules as usual."
    );
    let text = match updated {
        Some(_) => format!("{} build.gradle.kts: maven-publish, with sources\nNext: {next}\n", if dry_run { "Would update" } else { "Updated" }),
        None => format!("Up to date: build.gradle.kts already publishes {library}.\nNext: {next}\n"),
    };
    Ok(Output::new(json!({ "library": library, "coordinates": coordinates, "dryRun": dry_run, "next": next }), text))
}

/// `marlin remove publish` in a library: takes out what `marlin add publish` added.
pub fn unpublish(project: &Project, dry_run: bool) -> Result<Output> {
    let library = library_folder(project)?;
    let path = project.root.join("build.gradle.kts");
    let build = std::fs::read_to_string(&path).with_context(|| format!("cannot read {}", path.display()))?;
    let Some(updated) = unpublishable(&build) else {
        return Ok(Output::new(json!({ "library": library, "removed": false }), format!("{library} isn't published; nothing to remove.\n")));
    };
    if !dry_run {
        std::fs::write(&path, updated)?;
    }
    Ok(Output::new(
        json!({ "library": library, "removed": true, "dryRun": dry_run }),
        format!("{} build.gradle.kts: publishing removed\n", if dry_run { "Would update" } else { "Updated" }),
    ))
}

fn write(path: &Path, content: &[u8]) -> Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?;
    }
    std::fs::write(path, content).with_context(|| format!("cannot write {}", path.display()))
}

fn git(dir: &Path, args: &[&str]) -> bool {
    Command::new("git").args(args).current_dir(dir).output().map(|o| o.status.success()).unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scratch(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("marlin-ws-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir.canonicalize().unwrap()
    }

    fn new_workspace(dir: &Path, apps: &[&str]) -> PathBuf {
        let root = dir.join("acme");
        let args = NewArgs {
            name: Some("acme".into()),
            package: Some("com.acme".into()),
            style: "modules".into(),
            arch: "layer".into(),
            log_format: "text".into(),
            server: "jdk".into(),
            db: "none".into(),
            features: Vec::new(),
            preset: None,
            minimal: false,
            dir: Some(root.clone()),
            skip_git: true,
            no_docker: false,
            ci: "none".into(),
            deploy: "none".into(),
            auth_default: false,
            workspace: true,
            apps: apps.iter().map(|a| a.to_string()).collect(),
            inside: None,
        };
        create(&args).unwrap();
        root
    }

    #[test]
    fn a_workspace_holds_apps_that_build_with_its_settings() {
        let root = new_workspace(&scratch("create"), &["orders", "billing"]);
        for file in ["settings.gradle.kts", "gradlew", "gradle/libs.versions.toml", "build-logic/src/main/kotlin/marlin.app.gradle.kts"] {
            assert!(root.join(file).is_file(), "{file}");
        }
        assert!(is_workspace(&root));
        let orders = root.join("apps/orders");
        // The workspace's settings and wrapper serve its apps; an app has none of its own.
        assert!(!orders.join("settings.gradle.kts").exists() && !orders.join("gradlew").exists());
        let build = std::fs::read_to_string(orders.join("build.gradle.kts")).unwrap();
        assert!(build.contains("id(\"marlin.app\")") && build.contains("marlin-server-jdk"), "{build}");
        assert!(orders.join("src/main/java/com/acme/orders/AppModule.java").is_file());
        // Each app gets a port of its own: billing came after orders.
        let billing = std::fs::read_to_string(root.join("apps/billing/src/main/resources/application.yml")).unwrap();
        assert!(billing.contains("port: 6276"), "{billing}");

        let project = Project::find(Some(&orders.join("src"))).unwrap();
        assert_eq!(project.workspace.as_deref(), Some(root.as_path()));
        assert!(!project.library);
        let at_root = Project::find(Some(&root)).err().unwrap().to_string();
        assert!(at_root.contains("is the acme workspace") && at_root.contains("apps/billing, apps/orders"), "{at_root}");
        assert_eq!(at(&root).as_deref(), Some(root.as_path()));
        assert_eq!(at(&orders), None);
    }

    #[test]
    fn a_library_goes_into_the_app_that_uses_it() {
        let root = new_workspace(&scratch("library"), &["orders"]);
        let options = ProjectOptions { into: vec!["orders".into()], ..Default::default() };
        let out = generate_library(&root, "auth", &options, false).unwrap();
        assert!(out.text.contains("apps/orders depends on libs/auth"), "{}", out.text);
        let lib = root.join("libs/auth");
        assert!(lib.join("src/main/java/com/acme/auth/AuthModule.java").is_file());
        assert!(lib.join("src/test/java/com/acme/auth/AuthServiceTest.java").is_file());
        assert!(Project::load(&lib).unwrap().library);
        let build = std::fs::read_to_string(root.join("apps/orders/build.gradle.kts")).unwrap();
        assert!(build.contains("implementation(project(\":libs:auth\")) // marlin:lib-auth\n    // marlin:dependencies-end"), "{build}");
        let app_module = std::fs::read_to_string(root.join("apps/orders/src/main/java/com/acme/orders/AppModule.java")).unwrap();
        assert!(app_module.contains("import com.acme.auth.AuthModule;") && app_module.contains("AuthModule.class"), "{app_module}");

        // Code generated in the library hangs from its own module; its tests start that module.
        let library = Project::load(&lib).unwrap();
        assert_eq!(library.root_module(), "AuthModule");
        let args = crate::generate::GenerateArgs { kind: "co".into(), name: "tokens".into(), force: true, ..Default::default() };
        crate::generate::run(&library, &args).unwrap();
        let module = std::fs::read_to_string(lib.join("src/main/java/com/acme/auth/AuthModule.java")).unwrap();
        assert!(module.contains("controllers = TokensController.class"), "{module}");
        let test = std::fs::read_to_string(lib.join("src/test/java/com/acme/auth/tokens/controller/TokensControllerTest.java")).unwrap();
        assert!(test.contains("import com.acme.auth.AuthModule;") && test.contains("@MarlinTest(AuthModule.class)"), "{test}");
        assert!(!test.contains("AppModule"), "{test}");

        let again = generate_library(&root, "auth", &ProjectOptions::default(), false).err().unwrap().to_string();
        assert!(again.contains("libs/auth already exists"), "{again}");
        let clash = generate_app(&root, "auth", &ProjectOptions::default(), false).err().unwrap().to_string();
        assert!(clash.contains("share a Gradle project name"), "{clash}");
        let into_lib = generate_library(&root, "audit", &ProjectOptions { into: vec!["libs/auth".into()], ..Default::default() }, false);
        assert!(into_lib.err().unwrap().to_string().contains("is a library"));
    }

    #[test]
    fn apps_are_added_with_g_app_not_marlin_new() {
        let root = new_workspace(&scratch("refuse"), &[]);
        let args = NewArgs {
            name: Some("orders".into()),
            package: None,
            style: "modules".into(),
            arch: "layer".into(),
            log_format: "text".into(),
            server: "jdk".into(),
            db: "none".into(),
            features: Vec::new(),
            preset: None,
            minimal: true,
            dir: Some(root.join("apps/orders")),
            skip_git: true,
            no_docker: true,
            ci: "none".into(),
            deploy: "none".into(),
            auth_default: false,
            workspace: false,
            apps: Vec::new(),
            inside: None,
        };
        let error = crate::new_project::run(args).err().unwrap().to_string();
        assert!(error.contains("marlin g app orders"), "{error}");
        let empty = Project::find(Some(&root)).err().unwrap().to_string();
        assert!(empty.contains("has no apps yet"), "{empty}");
    }

    #[test]
    fn project_lists_name_apps_by_folder() {
        let root = new_workspace(&scratch("listed"), &["orders", "billing"]);
        assert!(listed(Path::new("apps/orders"), &root).unwrap().is_none());
        let both = listed(Path::new("apps/orders,billing"), &root).unwrap().unwrap();
        assert_eq!(both, vec![root.join("apps/orders"), root.join("apps/billing")]);
        let missing = listed(Path::new("apps/orders,apps/nope"), &root).err().unwrap().to_string();
        assert!(missing.contains("--project apps/nope") && missing.contains("Its apps: apps/billing, apps/orders"), "{missing}");
        let mut all = listed(Path::new("all"), &root).unwrap().unwrap();
        all.sort();
        assert_eq!(all, vec![root.join("apps/billing"), root.join("apps/orders")]);
        let twice = listed(Path::new("orders,apps/orders,"), &root).unwrap().unwrap();
        assert_eq!(twice, vec![root.join("apps/orders")], "named twice, added once");
    }

    #[test]
    fn a_library_goes_into_several_apps_or_all() {
        let root = new_workspace(&scratch("into-all"), &["orders", "billing", "notify"]);
        let some = ProjectOptions { into: vec!["orders".into(), "apps/billing".into(), "".into()], ..Default::default() };
        let out = generate_library(&root, "events", &some, false).unwrap();
        assert!(out.text.contains("apps/orders, apps/billing depend on libs/events, and their AppModules import EventsModule"), "{}", out.text);
        assert!(!std::fs::read_to_string(root.join("apps/notify/build.gradle.kts")).unwrap().contains(":libs:events"));

        let out = generate_library(&root, "auth", &ProjectOptions { into: vec!["all".into()], ..Default::default() }, false).unwrap();
        for app in ["orders", "billing", "notify"] {
            let build = std::fs::read_to_string(root.join(format!("apps/{app}/build.gradle.kts"))).unwrap();
            assert!(build.contains("implementation(project(\":libs:auth\"))"), "{app}: {build}");
        }
        assert_eq!(out.json["into"].as_array().unwrap().len(), 3, "{}", out.json);

        let wrong = generate_library(&root, "x", &ProjectOptions { into: vec!["order".into()], ..Default::default() }, false);
        let wrong = wrong.err().unwrap().to_string();
        assert!(wrong.contains("--into order isn't an app") && wrong.contains("--into billing,notify,orders"), "{wrong}");
        let taken = generate_app(&root, "all", &ProjectOptions::default(), false).err().unwrap().to_string();
        assert!(taken.contains("`all` is taken"), "{taken}");
    }
    #[test]
    fn a_library_publishes_and_unpublishes() {
        let root = new_workspace(&scratch("publish"), &["orders"]);
        let options = ProjectOptions { publish: true, ..Default::default() };
        let out = generate_library(&root, "auth", &options, false).unwrap();
        assert!(out.text.contains("./gradlew :libs:auth:publish"), "{}", out.text);
        let path = root.join("libs/auth/build.gradle.kts");
        let build = std::fs::read_to_string(&path).unwrap();
        assert!(build.contains("    `maven-publish` // marlin:publish\n    // marlin:plugins-end"), "{build}");
        assert!(build.contains("create<MavenPublication>(\"library\")") && build.ends_with("// marlin:publish-end\n"), "{build}");
        assert!(build.contains("./gradlew :libs:auth:publish"), "{build}");
        assert_eq!(publishable(&build, "auth").unwrap(), None);

        let library = Project::load(&root.join("libs/auth")).unwrap();
        let again = publish(&library, false).unwrap();
        assert!(again.text.starts_with("Up to date") && again.text.contains("com.acme.auth:auth:0.1.0"), "{}", again.text);
        unpublish(&library, false).unwrap();
        let plain = std::fs::read_to_string(&path).unwrap();
        let fresh = fill(t::W_LIB_BUILD, &[("basePkg", "com.acme.auth")]);
        assert_eq!(plain, fresh, "remove publish leaves the file as generated");
        publish(&library, false).unwrap();
        assert_eq!(std::fs::read_to_string(&path).unwrap(), build);

        // Apps ship as images; libraries are what's published.
        let app = Project::load(&root.join("apps/orders")).unwrap();
        assert!(publish(&app, false).err().unwrap().to_string().contains("`marlin add docker`"));
        let docker = crate::deploy::add(&library, "docker", false, false).err().unwrap().to_string();
        assert!(docker.contains("is a library"), "{docker}");
    }

    #[test]
    fn a_workspace_has_one_pipeline_with_an_image_per_app() {
        let root = new_workspace(&scratch("pipeline"), &["orders", "billing"]);
        // Workspace apps start with a Dockerfile, as `marlin new` writes.
        let dockerfile = std::fs::read_to_string(root.join("apps/orders/Dockerfile")).unwrap();
        assert!(dockerfile.contains("COPY build/install/orders/ ./"), "{dockerfile}");
        let orders = Project::load(&root.join("apps/orders")).unwrap();
        let in_app = crate::deploy::add(&orders, "github-actions", false, false).err().unwrap().to_string();
        assert!(in_app.contains("workspace's root"), "{in_app}");

        let out = crate::deploy::add_to_workspace(&root, "github-actions", false, false).unwrap();
        assert!(out.text.contains("billing, orders"), "{}", out.text);
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(ci.contains("app: [billing, orders]") && ci.contains("context: apps/${{ matrix.app }}"), "{ci}");
        assert!(ci.contains("path: |\n            settings.gradle.kts\n            apps/*/build/install/"), "{ci}");

        // A new app with a Dockerfile joins the pipeline.
        let added = generate_app(&root, "shipping", &ProjectOptions::default(), false).unwrap();
        assert!(added.text.contains("Updated .github/workflows/ci.yml"), "{}", added.text);
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(ci.contains("app: [billing, orders, shipping]"), "{ci}");

        let gitlab = crate::deploy::add_to_workspace(&root, "gitlab-ci", false, false).unwrap();
        assert!(gitlab.text.contains("Wrote .gitlab-ci.yml"), "{}", gitlab.text);
        let ci = std::fs::read_to_string(root.join(".gitlab-ci.yml")).unwrap();
        assert!(ci.contains("- APP: [billing, orders, shipping]") && ci.contains("\"apps/$APP\""), "{ci}");

        let k8s = crate::deploy::add_to_workspace(&root, "kubernetes", false, false).unwrap();
        assert!(k8s.text.contains("apps/billing:\n") && root.join("apps/shipping/k8s/base/deployment.yaml").is_file(), "{}", k8s.text);
    }

    #[test]
    fn a_workspace_has_one_compose_file_for_its_apps_and_services() {
        let root = new_workspace(&scratch("compose"), &["orders", "billing"]);
        let app = |name: &str| Project::load(&root.join("apps").join(name)).unwrap();
        for name in ["orders", "billing"] {
            crate::capabilities::add(&app(name), "postgres", false).unwrap();
        }
        crate::capabilities::add(&app("orders"), "redis", false).unwrap();
        // Compose files apps got before: one marlin wrote and one you've edited.
        std::fs::write(root.join("apps/orders/compose.yaml"), crate::deploy::stamped("name: orders\n")).unwrap();
        std::fs::write(root.join("apps/billing/compose.yaml"), "name: billing # mine\n").unwrap();

        let out = crate::deploy::add_to_workspace(&root, "docker", false, false).unwrap();
        assert!(out.text.contains("The workspace:\n  Wrote the workspace's compose.yaml"), "{}", out.text);
        assert!(out.text.contains("Deleted apps/orders/compose.yaml") && out.text.contains("Kept apps/billing/compose.yaml"), "{}", out.text);
        assert!(!root.join("apps/orders/compose.yaml").exists() && root.join("apps/billing/compose.yaml").exists());
        let compose = std::fs::read_to_string(root.join("compose.yaml")).unwrap();
        for expected in [
            "name: acme\n",
            "  orders:\n    profiles: [apps]\n    build: apps/orders\n",
            "\"${ORDERS_PORT:-6275}:6275\"",
            "\"${BILLING_PORT:-6276}:6275\"",
            "DB_URL: jdbc:postgresql://postgres:5432/orders",
            "DB_URL: jdbc:postgresql://postgres:5432/billing",
            "- \"--marlin.discovery.services.billing=http://billing:6275\"",
            "databases:\n        condition: service_completed_successfully",
            "for db in billing orders; do",
            "\n  redis:\n",
        ] {
            assert!(compose.contains(expected), "{expected}\n{compose}");
        }
        assert!(!compose.contains("POSTGRES_DB"), "one database per app, made by the databases job: {compose}");

        // marlin remove in an app rewrites the workspace's compose.yaml.
        crate::capabilities::remove(&app("orders"), "redis", false).unwrap();
        let compose = std::fs::read_to_string(root.join("compose.yaml")).unwrap();
        assert!(!compose.contains("\n  redis:\n") && !compose.contains("REDIS_URL"), "{compose}");
        let out = crate::deploy::remove(&app("billing"), "docker", false).unwrap();
        assert!(out.text.contains("Deleted Dockerfile") && out.text.contains("Kept compose.yaml: it has your edits"), "{}", out.text);
        let compose = std::fs::read_to_string(root.join("compose.yaml")).unwrap();
        assert!(!compose.contains("build: apps/billing") && compose.contains("for db in billing orders"), "{compose}");

        // At the root, every app's Docker files go, and the workspace's compose.yaml with them.
        let out = crate::deploy::remove_from_workspace(&root, "docker", false).unwrap();
        assert!(out.text.contains("The workspace:\n  Deleted compose.yaml"), "{}", out.text);
        assert!(!root.join("compose.yaml").exists() && !root.join("apps/orders/Dockerfile").exists());
        let nothing = crate::deploy::remove(&app("orders"), "kubernetes", false).unwrap();
        assert!(nothing.text.contains("No kubernetes files here"), "{}", nothing.text);
    }

    #[test]
    fn project_names_resolve_in_a_workspace_and_libraries_refuse_connections() {
        let root = new_workspace(&scratch("resolve"), &["orders"]);
        assert_eq!(resolve(Path::new("orders"), &root), root.join("apps/orders"));
        assert_eq!(resolve(Path::new("all"), &root), PathBuf::from("all"));
        assert_eq!(resolve(Path::new("nope"), &root), PathBuf::from("nope"));
        assert!(at(&root.join("nope")).is_none(), "a missing folder isn't the workspace's root");
        let tasks = qualified_tasks(&root, &[root.join("apps/orders"), root.join("libs/shared")], &["build", "installDist"]);
        assert_eq!(tasks, vec![":apps:orders:build", ":apps:orders:installDist", ":libs:shared:build"]);

        generate_library(&root, "shared", &ProjectOptions::default(), false).unwrap();
        let library = Project::load(&root.join("libs/shared")).unwrap();
        let refused = crate::capabilities::add(&library, "postgres", false).err().unwrap().to_string();
        assert!(refused.contains("a library can't hold it") && refused.contains("marlin add postgres --project all"), "{refused}");
        assert!(crate::capabilities::add(&library, "grpc", false).is_ok(), "a library can hold gRPC contracts");
    }
}
