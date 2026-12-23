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

    /// For library: the app that uses it, such as apps/orders. The app depends on the library and
    /// its AppModule imports the library's module.
    #[arg(long)]
    pub into: Option<String>,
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
        if args.workspace.into.is_some() {
            bail!("--into is for libraries: `marlin g library auth --into apps/orders`.");
        }
        generate_app(&root, &args.name, &args.workspace, args.dry_run)
    } else {
        if args.workspace.server.is_some() || !args.workspace.features.is_empty() {
            bail!("--server and --features are for apps; a library takes the capabilities it needs with `marlin add` in its folder.");
        }
        generate_library(&root, &args.name, &args.workspace, args.dry_run)
    }
}

/// Whether any option only `marlin g app` and `marlin g library` take was given.
pub fn options_given(options: &ProjectOptions) -> bool {
    options.package.is_some() || options.arch.is_some() || options.server.is_some() || !options.features.is_empty() || options.into.is_some()
}

/// The projects `--project apps/a,apps/b` names, relative to the current folder or the workspace.
pub fn listed(spec: &Path, cwd: &Path) -> Result<Option<Vec<PathBuf>>> {
    let text = spec.to_string_lossy();
    if !text.contains(',') {
        return Ok(None);
    }
    let root = containing(cwd);
    let mut found = Vec::new();
    for part in text.split(',').map(str::trim).filter(|p| !p.is_empty()) {
        let candidates = [Some(cwd.join(part)), root.as_ref().map(|r| r.join(part)), root.as_ref().map(|r| r.join("apps").join(part))];
        match candidates.into_iter().flatten().find(|d| d.join(PROJECT_FILE).is_file() && !is_workspace(d)) {
            Some(dir) => found.push(dir.canonicalize().unwrap_or(dir)),
            None => bail!("--project {part}: no app there. Name apps by folder, such as --project apps/orders,apps/billing."),
        }
    }
    Ok(Some(found))
}

/// Runs Gradle tasks for every project in the workspace, through its wrapper.
pub fn gradle(root: &Path, tasks: &[&str]) -> Result<()> {
    let script = root.join(if cfg!(windows) { "gradlew.bat" } else { "gradlew" });
    let mut cmd = if script.is_file() { Command::new(script) } else { Command::new("gradle") };
    let status = cmd.args(tasks).current_dir(root).status().context("cannot run Gradle. Is the gradlew script present and executable?")?;
    if !status.success() {
        bail!("gradle {} failed in the {} workspace", tasks.join(" "), workspace_name(root));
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
    let start = start.canonicalize().unwrap_or_else(|_| start.to_path_buf());
    let nearest = start.ancestors().find(|d| d.join(PROJECT_FILE).is_file())?;
    is_workspace(nearest).then(|| nearest.to_path_buf())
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

fn workspace_name(root: &Path) -> String {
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
        committed = git(&dir, &["init", "-q"]) && git(&dir, &["add", "-A"])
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
    let created = create_app(root, name, options)?;
    let rel = format!("apps/{}", file_name(&folder));
    let text = format!(
        "{}\nNext:\n  marlin dev --project {rel}      # or cd {rel} && marlin dev\n  marlin g library <name> --into {rel}\n",
        created.text
    );
    Ok(Output::new(json!({ "app": rel, "result": created.json }), text))
}

fn create_app(root: &Path, name: &str, options: &ProjectOptions) -> Result<Output> {
    let segment = names::kebab(name);
    if segment.is_empty() {
        bail!("give the app a name, for example `marlin g app orders`");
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
        no_docker: true,
        ci: "none".into(),
        auth_default: false,
        workspace: false,
        apps: Vec::new(),
        inside: Some(root.to_path_buf()),
    };
    let created = crate::new_project::run(args)?;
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
    if root.join("apps").join(&segment).exists() {
        bail!("apps/{segment} exists; an app and a library with one name would share a Gradle project name. Pick another name.");
    }
    let dir = root.join("libs").join(&segment);
    if dir.exists() {
        bail!("libs/{segment} already exists. Pick another name; marlin never overwrites files.");
    }
    let app = match &options.into {
        Some(into) => Some(app_for(root, into)?),
        None => None,
    };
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
    let files: Vec<(String, String)> = vec![
        ("build.gradle.kts".into(), fill(t::W_LIB_BUILD, &values)),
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
    if let Some(app) = &app {
        let used = use_library(app, &segment, &format!("{package}.{class}Module"), dry_run)?;
        let verb = if dry_run { "Would update" } else { "Updated" };
        for file in used {
            text.push_str(&format!("{verb} {}\n", app.relative(&file)));
            changed.push(format!("apps/{}/{}", file_name(&app.root), app.relative(&file)));
        }
    }
    text.push_str(&match &app {
        Some(a) => format!("apps/{} depends on {rel}, and its AppModule imports {class}Module.\n", file_name(&a.root)),
        None => format!(
            "To use it from an app, add implementation(project(\":libs:{segment}\")) to the app's build.gradle.kts and \
             {class}Module to its AppModule's imports; `--into apps/<app>` does both.\n"
        ),
    });
    Ok(Output::new(
        json!({ "library": rel, "package": package, "module": format!("{package}.{class}Module"), "dryRun": dry_run,
                "into": app.as_ref().map(|a| format!("apps/{}", file_name(&a.root))), "updated": changed }),
        text,
    ))
}

/// The app `--into` names: `apps/orders`, `orders`, or a path to it.
fn app_for(root: &Path, into: &str) -> Result<Project> {
    let candidates = [root.join(into), root.join("apps").join(into), PathBuf::from(into)];
    let Some(dir) = candidates.iter().find(|d| d.join(PROJECT_FILE).is_file() && !is_workspace(d)) else {
        let apps: Vec<String> = projects(root, "apps").iter().map(|p| format!("apps/{}", file_name(p))).collect();
        bail!(
            "--into {into} isn't an app in this workspace. {}",
            if apps.is_empty() { "Add one with `marlin g app <name>`.".to_string() } else { format!("Its apps: {}.", apps.join(", ")) }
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
        let options = ProjectOptions { into: Some("orders".into()), ..Default::default() };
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
        let args = crate::generate::GenerateArgs {
            kind: "co".into(), name: "tokens".into(), target: None, path: None, flat: false, dry_run: false, force: true,
            empty: false, list_undeclared: false, log: false, topic: None, event: None, proto: None, encrypt: None,
            workspace: ProjectOptions::default(),
        };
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
        let into_lib = generate_library(&root, "audit", &ProjectOptions { into: Some("libs/auth".into()), ..Default::default() }, false);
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
        assert!(missing.contains("--project apps/nope"), "{missing}");
    }
}
