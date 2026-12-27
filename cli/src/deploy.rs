//! `marlin add docker | github-actions | gitlab-ci | kubernetes`: files to build, ship and run the
//! app, written from what the project uses.
//!
//! - docker: a Dockerfile and .dockerignore; with services the app needs (Postgres, Redis), also
//!   compose.yaml running them next to the app.
//! - kubernetes: Kustomize under k8s/: the app in base/, a dev overlay that also runs those
//!   services in the cluster, and a prod overlay that expects them from outside.
//! - github-actions, gitlab-ci: a pipeline that builds and tests, then publishes the image.
//! - publish (a workspace's libraries): see `workspace::publish`.
//!
//! In a workspace (ADR 0056), Dockerfiles and Kubernetes files go in each app's folder; one
//! compose.yaml at the root runs every app and one container per service (one Postgres with a
//! database per app), and one pipeline at the root builds everything and publishes an image for
//! each app with a Dockerfile.
//!
//! Every file ends with a `marlin:generated <hash>` line. Running the command again replaces a
//! file only while that hash still matches, so files you've edited are kept unless `--force`.

use std::path::{Path, PathBuf};

use anyhow::{bail, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

/// The names `marlin add` hands to this module.
pub const TARGETS: [&str; 7] = ["docker", "github-actions", "gitlab-ci", "kubernetes", "k8s", "deployment", "publish"];

/// A service the app connects to, recognised from build.gradle.kts.
struct Service {
    name: &'static str,
    /// Lines in build.gradle.kts that mean the app uses it.
    signs: &'static [&'static str],
    /// The capability that adds it, for messages.
    capability: &'static str,
}

const SERVICES: &[Service] = &[
    Service { name: "mongo", signs: &["// marlin:mongo", "dev.blackmarlin:marlin-mongo"], capability: "mongo" },
    Service { name: "postgres", signs: &["// marlin:postgres", "org.postgresql:postgresql"], capability: "postgres" },
    Service { name: "redis", signs: &["// marlin:redis", "dev.blackmarlin:marlin-redis"], capability: "redis" },
    Service { name: "consul", signs: &["// marlin:consul", "dev.blackmarlin:marlin-consul"], capability: "consul" },
    Service { name: "kafka", signs: &["// marlin:kafka", "dev.blackmarlin:marlin-kafka"], capability: "kafka" },
];

pub const POSTGRES_IMAGE: &str = "postgres:17-alpine";
pub const MONGO_IMAGE: &str = "mongo:8.0";
pub const REDIS_IMAGE: &str = "redis:8-alpine";
pub const CONSUL_IMAGE: &str = "hashicorp/consul:1.22";
/// The native (GraalVM) build: starts in about a second and has no JVM to size.
pub const KAFKA_IMAGE: &str = "apache/kafka-native:4.4.0";

const MONGO_COMPOSE: &str = r#"
  mongo:
    image: mongo:8.0
    command: ["mongod", "--replSet", "rs0", "--bind_ip_all"]
    ports:
      - "${MONGO_PORT:-27017}:27017"
    volumes:
      - mongo-data:/data/db
    healthcheck:
      test: ["CMD-SHELL", "mongosh --quiet --eval 'try { rs.status(); } catch (e) { rs.initiate({_id: \"rs0\", members: [{_id: 0, host: \"mongo:27017\"}]}); }'"]
      interval: 2s
      timeout: 5s
      retries: 30
"#;

/// The services the app uses, in a fixed order.
fn services(project: &Project) -> Vec<&'static Service> {
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    SERVICES.iter().filter(|s| s.signs.iter().any(|sign| build.contains(sign))).collect()
}

/// Whether the app has marlin-ops, whose metrics Prometheus can scrape.
fn has_ops(project: &Project) -> bool {
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    build.contains("dev.blackmarlin:marlin-ops")
}

/// Whether the app serves gRPC (marlin-grpc), which needs HTTP/2 from whatever sits in front of it.
fn has_grpc(project: &Project) -> bool {
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    build.contains("dev.blackmarlin:marlin-grpc")
}

/// The keys the dev overlay's secrets.env.example has and its secrets.env lacks, such as REDIS_URL
/// after `marlin add redis`, appended with the example's values: they're the addresses of the
/// services the dev overlay runs. Lines already there are never changed.
fn add_dev_settings(project: &Project, files: &[(PathBuf, String)], dry_run: bool) -> Result<Vec<String>> {
    let settings = project.root.join("k8s/overlays/dev/secrets.env");
    let Ok(existing) = std::fs::read_to_string(&settings) else { return Ok(Vec::new()) };
    let Some((_, example)) = files.iter().find(|(path, _)| path.ends_with("overlays/dev/secrets.env.example")) else {
        return Ok(Vec::new());
    };
    let has = |key: &str| existing.lines().any(|line| line.split_once('=').is_some_and(|(k, _)| k.trim() == key));
    let missing: Vec<&str> = example
        .lines()
        .filter(|line| !line.starts_with('#'))
        .filter(|line| line.split_once('=').is_some_and(|(key, _)| !has(key.trim())))
        .collect();
    if missing.is_empty() {
        return Ok(Vec::new());
    }
    if !dry_run {
        let mut text = existing.clone();
        if !text.is_empty() && !text.ends_with('\n') {
            text.push('\n');
        }
        for line in &missing {
            text.push_str(line);
            text.push('\n');
        }
        std::fs::write(&settings, text)?;
    }
    Ok(missing.iter().filter_map(|line| line.split_once('=').map(|(key, _)| key.trim().to_string())).collect())
}

/// Whether the app uses services that its own compose.yaml runs. A workspace app runs from the
/// workspace's compose.yaml instead.
pub(crate) fn has_compose_services(project: &Project) -> bool {
    project.workspace.is_none() && !services(project).is_empty()
}

fn uses(services: &[&Service], name: &str) -> bool {
    services.iter().any(|s| s.name == name)
}

/// The variables in .env that move the ports compose.yaml opens on your machine.
fn ports(services: &[&Service]) -> String {
    let mut names = vec!["APP_PORT".to_string()];
    names.extend(services.iter().map(|s| format!("{}_PORT", s.name.to_uppercase())));
    match names.split_last() {
        Some((last, rest)) if !rest.is_empty() => format!("{} and {last}", rest.join(", ")),
        _ => names.join(""),
    }
}

pub fn is_target(name: &str) -> bool {
    TARGETS.contains(&name)
}

/// Writes the files for `target`.
pub fn add(project: &Project, target: &str, force: bool, dry_run: bool) -> Result<Output> {
    add_in(project, target, force, dry_run, true)
}

pub(crate) fn add_in(project: &Project, target: &str, force: bool, dry_run: bool, workspace_compose_too: bool) -> Result<Output> {
    if target == "publish" {
        return crate::workspace::publish(project, dry_run);
    }
    if target == "deployment" {
        return crate::deployment::add_to_app(project, force, dry_run);
    }
    if let Some(workspace) = &project.workspace {
        if project.library {
            bail!(
                "{} is a library: apps that use it are what's deployed. Run `marlin add {target}` in an app's folder, or \
                 `marlin add publish` here to share the library with other repositories.",
                project.name
            );
        }
        // One pipeline builds the whole workspace, since its apps share libraries and the wrapper.
        if matches!(target, "github-actions" | "gitlab-ci") {
            bail!(
                "a workspace has one pipeline for all its apps. Run `marlin add {target}` at the workspace's root ({}): \
                 it builds and tests everything, then publishes an image for each app with a Dockerfile.",
                workspace.display()
            );
        }
    }
    let files = match target {
        "docker" => docker(project, true),
        "kubernetes" | "k8s" => kubernetes(project),
        "github-actions" => vec![github_actions(project)],
        "gitlab-ci" => vec![gitlab_ci(project)],
        _ => bail!("unknown target '{target}'. Use docker, kubernetes, github-actions or gitlab-ci."),
    };
    let mut report = Report::default();
    for (path, content) in files {
        write_generated(&project.root, &path, &content, force, dry_run, &mut report)?;
    }
    let mut stale = Vec::new();
    let mut dev_settings_added = Vec::new();
    if matches!(target, "kubernetes" | "k8s") {
        ignore(project, "k8s/overlays/*/secrets.env", dry_run, &mut report)?;
        let files = kubernetes(project);
        prune_k8s(project, &files, dry_run, &mut stale)?;
        dev_settings_added = add_dev_settings(project, &files, dry_run)?;
    }
    // A new Dockerfile joins the workspace's pipeline, which publishes an image per app; new
    // Kubernetes files join its k8s/dev, and its deployments when it deploys.
    let mut pipeline = Report::default();
    let mut compose_report = Report::default();
    let mut compose_deleted = Vec::new();
    if let (Some(root), "docker" | "kubernetes" | "k8s") = (&project.workspace, target) {
        refresh_pipelines(root, force, dry_run, &mut pipeline)?;
        if workspace_compose_too && target == "docker" {
            refresh_workspace_compose(root, force, dry_run, &mut compose_report, &mut compose_deleted)?;
        }
        if workspace_compose_too && target != "docker" {
            refresh_workspace_k8s(root, force, dry_run, &mut compose_report, &mut compose_deleted)?;
        }
    }
    let found = services(project);
    let next = match target {
        "docker" if project.workspace.is_some() => format!(
            "marlin build && docker build -t {} .   The workspace's compose.yaml runs this app with the others and the \
             services they use: docker compose up -d at its root for `marlin dev`.",
            image(project)
        ),
        "docker" if found.is_empty() => format!(
            "marlin build && docker build -t {} .   The app uses no services, so there's no compose.yaml; \
             rerun `marlin add docker` after `marlin add postgres`, `marlin add redis` or `marlin add kafka`.",
            image(project)
        ),
        "docker" => format!(
            "docker compose up -d {} runs the services for `marlin dev`; marlin build && docker compose up --build runs \
             everything as in production.",
            found.iter().map(|s| s.name).collect::<Vec<_>>().join(" ")
        ),
        "kubernetes" | "k8s" if project.workspace.is_some() => "at the workspace's root, marlin build && docker compose \
             --profile apps build && kubectl apply -k k8s/dev runs every app with Kubernetes files and their services. \
             `marlin add deployment` deploys to staging and prod."
            .to_string(),
        "kubernetes" | "k8s" => format!(
            "marlin build && docker build -t {} . && kubectl apply -k k8s/overlays/dev. `marlin add deployment` \
             deploys to staging and prod from your pipeline.",
            image(project)
        ),
        "gitlab-ci" => "Commit .gitlab-ci.yml. Until Black Marlin is on Maven Central, set the MARLIN_REPOSITORY_URL \
              CI/CD variable so the pipeline can build it from source (see the comment in the file)."
            .to_string(),
        _ => "Commit .github/workflows/ci.yml. Until Black Marlin is on Maven Central, set the MARLIN_REPOSITORY \
              variable so the pipeline can build it from source (see the comment in the file)."
            .to_string(),
    };
    let mut text = report.text(dry_run);
    if !dev_settings_added.is_empty() {
        text.push_str(&format!(
            "{} {} to k8s/overlays/dev/secrets.env, with the values of the services the dev overlay runs\n",
            if dry_run { "Would add" } else { "Added" },
            dev_settings_added.join(", ")
        ));
    }
    for f in &stale {
        text.push_str(&format!("{} {f}: {}\n", if dry_run { "Would delete" } else { "Deleted" },
            if project.workspace.is_some() { "the workspace's k8s/dev runs the services now" } else { "no longer needed" }));
    }
    for f in &pipeline.written {
        let why = if target == "docker" { "it publishes this app's image too" } else { "it deploys this app too" };
        text.push_str(&format!("{} the workspace's {f}: {why}\n", if dry_run { "Would update" } else { "Updated" }));
    }
    for f in &pipeline.kept {
        text.push_str(&format!("Kept the workspace's {f}: it has your edits. Add {} to its list of apps yourself.\n", name(project)));
    }
    if target == "docker" {
        text.push_str(&workspace_compose_text(&compose_report, &compose_deleted, dry_run));
    } else {
        text.push_str(&workspace_k8s_text(&compose_report, &compose_deleted, dry_run));
    }
    text.push_str(&format!("Next: {next}\n"));
    Ok(Output::new(
        json!({ "target": target, "dryRun": dry_run, "written": report.written, "unchanged": report.unchanged,
                "kept": report.kept, "deleted": stale, "devSettingsAdded": dev_settings_added, "services": found.iter().map(|s| s.name).collect::<Vec<_>>(), "next": next,
                "workspacePipeline": pipeline.written }),
        text,
    ))
}

/// `marlin add <target>` at a workspace's root: one pipeline for the whole workspace, Docker or
/// Kubernetes files in each app, or publishing in each library.
pub fn add_to_workspace(root: &Path, target: &str, force: bool, dry_run: bool) -> Result<Output> {
    if target == "deployment" {
        return crate::deployment::add_to_workspace(root, force, dry_run);
    }
    if matches!(target, "github-actions" | "gitlab-ci") {
        let apps = imaged_apps(root);
        let (path, content) = workspace_pipeline(root, target, &apps);
        let mut report = Report::default();
        write_generated(root, &path, &content, force, dry_run, &mut report)?;
        let file = if target == "github-actions" { ".github/workflows/ci.yml" } else { ".gitlab-ci.yml" };
        let images = if apps.is_empty() {
            "No app has a Dockerfile yet, so it publishes no images; `marlin add docker` in an app adds that app's.".to_string()
        } else {
            format!("It publishes an image for {}; `marlin add docker` in another app adds that app's.", apps.join(", "))
        };
        let next = format!(
            "Commit {file}. {images} Until Black Marlin is on Maven Central, set the {} variable so the pipeline can \
             build it from source (see the comment in the file).",
            if target == "github-actions" { "MARLIN_REPOSITORY" } else { "MARLIN_REPOSITORY_URL CI/CD" }
        );
        let mut text = report.text(dry_run);
        text.push_str(&format!("Next: {next}\n"));
        return Ok(Output::new(
            json!({ "target": target, "dryRun": dry_run, "written": report.written, "unchanged": report.unchanged,
                    "kept": report.kept, "images": apps, "next": next }),
            text,
        ));
    }
    let group = if target == "publish" { "libs" } else { "apps" };
    let members = crate::workspace::projects(root, group);
    if members.is_empty() {
        bail!(
            "the workspace has no {} yet. Add one with `marlin g {} <name>`, then run `marlin add {target}` again.",
            if group == "libs" { "libraries" } else { "apps" },
            if group == "libs" { "library" } else { "app" }
        );
    }
    let mut texts = Vec::new();
    let mut results = Vec::new();
    for dir in members {
        let label = format!("{group}/{}", dir.file_name().unwrap_or_default().to_string_lossy());
        let project = Project::load(&dir)?;
        let out = add_in(&project, target, force, dry_run, false).map_err(|e| anyhow::anyhow!("{label}: {e:#}"))?;
        let body: Vec<String> = out.text.lines().map(|l| format!("  {l}")).collect();
        texts.push(format!("{label}:\n{}", body.join("\n")));
        results.push(json!({ "project": label, "result": out.json }));
    }
    if target == "docker" {
        let mut report = Report::default();
        let mut deleted = Vec::new();
        refresh_workspace_compose(root, force, dry_run, &mut report, &mut deleted)?;
        let mut body = workspace_compose_text(&report, &deleted, dry_run);
        if root.join("compose.yaml").exists() || (dry_run && !report.written.is_empty()) {
            body.push_str(&workspace_compose_next(root));
        }
        let lines: Vec<String> = body.lines().map(|l| format!("  {l}")).collect();
        texts.push(format!("The workspace:\n{}", lines.join("\n")));
        results.push(json!({ "project": ".", "result": { "written": report.written, "unchanged": report.unchanged,
                                                         "kept": report.kept, "deleted": deleted } }));
    }
    if matches!(target, "kubernetes" | "k8s") {
        let mut report = Report::default();
        let mut deleted = Vec::new();
        refresh_workspace_k8s(root, force, dry_run, &mut report, &mut deleted)?;
        refresh_pipelines(root, force, dry_run, &mut report)?;
        let mut body = workspace_k8s_text(&report, &deleted, dry_run);
        if !report.written.is_empty() || !report.unchanged.is_empty() {
            body.push_str("Next: marlin build && docker compose --profile apps build && kubectl apply -k k8s/dev\n");
        }
        let lines: Vec<String> = body.lines().map(|l| format!("  {l}")).collect();
        texts.push(format!("The workspace:\n{}", lines.join("\n")));
        results.push(json!({ "project": ".", "result": { "written": report.written, "unchanged": report.unchanged,
                                                         "kept": report.kept, "deleted": deleted } }));
    }
    Ok(Output::new(serde_json::Value::Array(results), texts.join("\n\n") + "\n"))
}

/// What happened to the workspace's compose.yaml (and the apps' old ones), one line each.
pub(crate) fn workspace_compose_text(report: &Report, deleted: &[String], dry_run: bool) -> String {
    let mut text = String::new();
    for f in &report.written {
        text.push_str(&format!("{} the workspace's {f}\n", if dry_run { "Would write" } else { "Wrote" }));
    }
    for f in &report.unchanged {
        text.push_str(&format!("Up to date: the workspace's {f}\n"));
    }
    for f in deleted {
        let why = if f.contains('/') { ": the workspace's compose.yaml runs every app now" } else { ": nothing is left to run" };
        text.push_str(&format!("{} {f}{why}\n", if dry_run { "Would delete" } else { "Deleted" }));
    }
    for f in &report.kept {
        let advice = if f.contains('/') {
            "the workspace's compose.yaml runs every app now, so delete it once you've moved your changes there"
        } else {
            "rerun with --force to rewrite it"
        };
        text.push_str(&format!("Kept {f}: it has your edits; {advice}.\n"));
    }
    text
}

fn workspace_compose_next(root: &Path) -> String {
    let services: Vec<&str> = SERVICES
        .iter()
        .filter(|s| compose_apps(root).iter().any(|a| uses(&a.found, s.name)))
        .map(|s| s.name)
        .collect();
    let mut next = String::from("Next: ");
    if !services.is_empty() {
        next.push_str(&format!("docker compose up -d starts {} for `marlin dev`; ", services.join(", ")));
    }
    next.push_str("marlin build && docker compose --profile apps up --build runs the apps too.\n");
    next
}

/// The apps in a workspace with a Dockerfile, whose images the workspace's pipeline publishes.
pub(crate) fn imaged_apps(root: &Path) -> Vec<String> {
    crate::workspace::projects(root, "apps")
        .iter()
        .filter(|dir| dir.join("Dockerfile").is_file())
        .filter_map(|dir| dir.file_name().map(|n| n.to_string_lossy().to_string()))
        .collect()
}

/// After `marlin g app`: the workspace's pipelines, rewritten to publish the new app's image too.
/// Returns the files it changed.
pub fn joined_pipelines(root: &Path) -> Result<Vec<String>> {
    let mut report = Report::default();
    refresh_pipelines(root, false, false, &mut report)?;
    Ok(report.written)
}

/// Rewrites the workspace's pipelines that exist, for the apps that now have a Dockerfile.
pub(crate) fn refresh_pipelines(root: &Path, force: bool, dry_run: bool, report: &mut Report) -> Result<()> {
    let apps = imaged_apps(root);
    for target in ["github-actions", "gitlab-ci"] {
        let (path, content) = workspace_pipeline(root, target, &apps);
        if path.exists() {
            write_generated(root, &path, &content, force, dry_run, report)?;
        }
    }
    Ok(())
}

/// After `marlin remove`: compose.yaml and k8s/ rewritten for the services the app still uses,
/// except files you've edited. compose.yaml goes when no service is left, and generated files under
/// k8s/ that are no longer written go, while unedited. Returns what changed, one line each.
pub fn refresh(project: &Project) -> Result<String> {
    let mut report = Report::default();
    let mut deleted = Vec::new();
    let compose_file = project.root.join("compose.yaml");
    let mut workspace_text = String::new();
    if let Some(root) = &project.workspace {
        if root.join("compose.yaml").exists() {
            let (mut r, mut d) = (Report::default(), Vec::new());
            refresh_workspace_compose(root, false, false, &mut r, &mut d)?;
            // An app's old compose.yaml you've edited is mentioned by `marlin add docker`, not here.
            r.unchanged.clear();
            r.kept.retain(|f| !f.contains('/'));
            workspace_text = workspace_compose_text(&r, &d, false);
        }
    } else if compose_file.exists() {
        let found = services(project);
        if found.is_empty() {
            let text = std::fs::read_to_string(&compose_file).unwrap_or_default();
            if unedited(&text) == Some(true) {
                std::fs::remove_file(&compose_file)?;
                deleted.push("compose.yaml: the app uses no services now".to_string());
            } else {
                report.kept.push("compose.yaml".to_string());
            }
        } else {
            write_generated(&project.root, &compose_file, &compose(project, &found), false, false, &mut report)?;
        }
    }
    let k8s = project.root.join("k8s");
    if k8s.join("base/kustomization.yaml").exists() {
        let files = kubernetes(project);
        for (path, content) in &files {
            write_generated(&project.root, path, content, false, false, &mut report)?;
        }
        prune_k8s(project, &files, false, &mut deleted)?;
        if let Some(root) = &project.workspace {
            let (mut r, mut d) = (Report::default(), Vec::new());
            refresh_workspace_k8s(root, false, false, &mut r, &mut d)?;
            r.unchanged.clear();
            workspace_text.push_str(&workspace_k8s_text(&r, &d, false));
        }
    }
    let mut text = String::new();
    for f in &report.written {
        text.push_str(&format!("Refreshed {f}\n"));
    }
    for f in &deleted {
        text.push_str(&format!("Deleted {f}\n"));
    }
    for f in &report.kept {
        text.push_str(&format!("Kept {f}: it has your edits, so take out what the app no longer uses yourself.\n"));
    }
    text.push_str(&workspace_text);
    Ok(text)
}

/// What `marlin new` writes: a Dockerfile, and a pipeline when asked for. Services come later,
/// with `marlin add docker`. With `--deploy kubernetes`, the Kubernetes files too, and a pipeline
/// that deploys (GitHub Actions unless `--ci gitlab`).
pub fn for_new(project: &Project, docker: bool, ci: &str, deploy: &str) -> Result<Vec<String>> {
    if !["none", "", "github", "github-actions", "gitlab", "gitlab-ci"].contains(&ci) {
        bail!("unknown CI '{ci}'. Use github, gitlab or none.");
    }
    let deploying = match deploy {
        "none" | "" => false,
        "kubernetes" | "k8s" => true,
        other => bail!("unknown deployment '{other}'. Use kubernetes or none; Helm, Argo CD and single servers are planned (ADR 0068)."),
    };
    if deploying && !docker {
        bail!("--deploy kubernetes ships the app's Docker image, so it needs the Dockerfile: leave out --no-docker.");
    }
    let ci = if deploying && matches!(ci, "none" | "") { "github" } else { ci };
    let mut report = Report::default();
    if docker {
        for (path, content) in self::docker(project, false) {
            write_generated(&project.root, &path, &content, false, false, &mut report)?;
        }
    }
    if deploying && project.workspace.is_none() {
        crate::deployment::for_new(project, &mut report)?;
    }
    // After the Dockerfile, so the pipeline sees it and publishes the image.
    let pipeline = match ci {
        "github" | "github-actions" => Some(github_actions(project)),
        "gitlab" | "gitlab-ci" => Some(gitlab_ci(project)),
        _ => None,
    };
    if let Some((path, content)) = pipeline {
        write_generated(&project.root, &path, &content, false, false, &mut report)?;
    }
    Ok(report.written)
}

/// When `marlin add <capability>` adds a service that compose.yaml or k8s/ don't run yet, the
/// command that updates them.
pub fn hint_after_capability(project: &Project, capability: &str) -> Option<String> {
    if capability == "ops" {
        return project.root.join("k8s/base/deployment.yaml").exists().then(|| {
            "Run `marlin add kubernetes` to add the Prometheus scrape annotations to k8s/base/deployment.yaml.".to_string()
        });
    }
    if capability == "grpc" {
        return project.root.join("k8s/base/service.yaml").exists().then(|| {
            "Run `marlin add kubernetes` so k8s/base/service.yaml tells ingresses and meshes to speak HTTP/2 to the app.".to_string()
        });
    }
    if !SERVICES.iter().any(|s| s.capability == capability) {
        return None;
    }
    let mut stale = Vec::new();
    for (file, command) in [("compose.yaml", "marlin add docker"), ("k8s/overlays/dev/kustomization.yaml", "marlin add kubernetes")] {
        let in_workspace = file == "compose.yaml" && project.workspace.as_ref().is_some_and(|w| w.join(file).exists());
        let has_file = in_workspace || project.root.join(file).exists() || (file == "compose.yaml" && project.root.join("Dockerfile").exists());
        if has_file {
            stale.push(command);
        }
    }
    (!stale.is_empty()).then(|| format!("Run `{}` to add {capability} to the deployment files.", stale.join("` and `")))
}

// ---------------------------------------------------------------------------------------------
// Docker

pub(crate) fn name(project: &Project) -> String {
    // In a workspace, the app's Gradle project is named after its folder, and so is
    // build/install/<name>.
    match &project.workspace {
        Some(_) => project.root.file_name().map_or_else(|| project.name.clone(), |n| n.to_string_lossy().to_string()),
        None => crate::run::root_project_name(project),
    }
}

fn image(project: &Project) -> String {
    name(project)
}

fn db_name(project: &Project) -> String {
    crate::names::snake(&project.name)
}

/// The port the prod profile listens on, which the image exposes and Kubernetes targets.
fn prod_port(project: &Project) -> String {
    crate::run::app_port(project, Some("prod"))
}

fn docker(project: &Project, with_compose: bool) -> Vec<(PathBuf, String)> {
    let n = name(project);
    let mut files = vec![
        (project.root.join("Dockerfile"), DOCKERFILE.replace("{{name}}", &n).replace("{{port}}", &prod_port(project))),
        (project.root.join(".dockerignore"), DOCKERIGNORE.replace("{{name}}", &n)),
    ];
    let found = services(project);
    // A workspace app runs from the workspace's compose.yaml instead.
    if with_compose && project.workspace.is_none() && !found.is_empty() {
        files.push((project.root.join("compose.yaml"), compose(project, &found)));
    }
    files
}

const DOCKERFILE: &str = r#"# The app's image. It packages the distribution `marlin build` writes to build/install/{{name}}:
#
#   marlin build && docker build -t {{name}} .
#
# Building inside Docker needs Black Marlin from Maven Central, which 0.x isn't on yet.
FROM eclipse-temurin:25-jre

RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY build/install/{{name}}/ ./
# A training run starts the app once and writes Java's AOT cache, so containers start with its
# classes already loaded and linked. It needs no database or settings and always succeeds.
RUN MARLIN_PROFILE=prod JAVA_OPTS="-XX:AOTCacheOutput=/app/app.aot" /app/bin/{{name}} --marlin.aot.train=true
USER 10001

# Containers run the prod profile; its settings come from environment variables (see .env.example).
ENV MARLIN_PROFILE=prod \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -XX:AOTCache=/app/app.aot"
EXPOSE {{port}}
# The image has no curl, so the check speaks HTTP through bash.
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=3 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/{{port}} && printf "GET /health/live HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n" >&3 && head -1 <&3 | grep -q " 200 "'
# The launcher execs java, so `docker stop` (SIGTERM) reaches the app and it shuts down gracefully.
ENTRYPOINT ["/app/bin/{{name}}"]
"#;

const DOCKERIGNORE: &str = "# Only the distribution `marlin build` writes goes into the image.\n*\n!build/install/{{name}}/\n";

fn compose(project: &Project, found: &[&Service]) -> String {
    let n = name(project);
    let db = db_name(project);
    let mut s = String::new();
    s.push_str("# The app and the services it uses, from build.gradle.kts. `marlin add docker` rewrites this\n");
    s.push_str("# file after `marlin add` or `marlin remove`, unless you've edited it.\n#\n");
    s.push_str(&format!(
        "#   docker compose up -d {}          # the services, for `marlin dev`\n",
        found.iter().map(|s| s.name).collect::<Vec<_>>().join(" ")
    ));
    s.push_str("#   marlin build && docker compose up --build   # everything, as in production\n#\n");
    s.push_str("# Values come from .env when it has them; the ports on your machine can be moved with\n");
    s.push_str(&format!("# {} there.\n", ports(found)));
    s.push_str(&format!("name: {n}\n\nservices:\n"));
    let port = prod_port(project);
    s.push_str(&format!("  app:\n    build: .\n    image: {n}:latest\n    ports:\n      - \"${{APP_PORT:-{port}}}:{port}\"\n"));
    s.push_str("    env_file:\n      - path: .env\n        required: false\n");
    s.push_str("    environment:\n      MARLIN_PROFILE: prod\n");
    if uses(found, "postgres") {
        s.push_str(&format!("      DB_URL: jdbc:postgresql://postgres:5432/{db}\n"));
        s.push_str("      DB_USER: ${DB_USER:-postgres}\n      DB_PASSWORD: ${DB_PASSWORD:-postgres}\n");
    }
    if uses(found, "mongo") {
        s.push_str("      MONGO_URL: mongodb://mongo:27017/?replicaSet=rs0\n");
        s.push_str(&format!("      MONGO_DATABASE: {db}\n"));
    }
    if uses(found, "redis") {
        s.push_str("      REDIS_URL: redis://redis:6379\n");
    }
    if uses(found, "consul") {
        s.push_str("      CONSUL_URL: http://consul:8500\n");
    }
    if uses(found, "kafka") {
        s.push_str("      KAFKA_BOOTSTRAP_SERVERS: kafka:29092\n");
        s.push_str("    # The prod profile expects topics to exist; this broker starts empty, so the app makes them.\n");
        s.push_str("    command: [\"--marlin.kafka.create-topics=true\"]\n");
    }
    s.push_str("    depends_on:\n");
    for service in found {
        s.push_str(&format!("      {}:\n        condition: service_healthy\n", service.name));
    }
    s.push_str("    restart: unless-stopped\n");
    s.push_str(&infrastructure(found, Some(&db)));
    s
}

/// The services' own containers, and their volumes, for compose.yaml. With `db`, Postgres starts
/// with that database; without, the workspace's `databases` job makes one per app.
fn infrastructure(found: &[&Service], db: Option<&str>) -> String {
    let mut s = String::new();
    if uses(found, "postgres") {
        s.push_str(&format!(
            "\n  postgres:\n    image: {POSTGRES_IMAGE}\n    environment:\n{db_line}      \
             POSTGRES_USER: ${{DB_USER:-postgres}}\n      POSTGRES_PASSWORD: ${{DB_PASSWORD:-postgres}}\n    ports:\n      \
             - \"${{POSTGRES_PORT:-5432}}:5432\"\n    volumes:\n      - postgres-data:/var/lib/postgresql/data\n    \
             healthcheck:\n      test: [\"CMD-SHELL\", \"pg_isready -U $${{POSTGRES_USER}}{db_check}\"]\n      \
             interval: 2s\n      timeout: 5s\n      retries: 30\n",
            db_line = db.map(|d| format!("      POSTGRES_DB: {d}\n")).unwrap_or_default(),
            db_check = if db.is_some() { " -d $${POSTGRES_DB}" } else { "" },
        ));
    }
    if uses(found, "mongo") {
        s.push_str(&MONGO_COMPOSE.replace("mongo:8.0", MONGO_IMAGE));
    }
    if uses(found, "redis") {
        s.push_str(&format!(
            "\n  redis:\n    image: {REDIS_IMAGE}\n    ports:\n      - \"${{REDIS_PORT:-6379}}:6379\"\n    volumes:\n      \
             - redis-data:/data\n    healthcheck:\n      test: [\"CMD\", \"redis-cli\", \"ping\"]\n      interval: 2s\n      \
             timeout: 5s\n      retries: 30\n"
        ));
    }
    if uses(found, "consul") {
        s.push_str(&format!(
            "\n  # One agent in dev mode, keeping nothing on disk; the UI is at http://localhost:8500.\n  \
             consul:\n    image: {CONSUL_IMAGE}\n    command: agent -dev -client 0.0.0.0\n    ports:\n      \
             - \"${{CONSUL_PORT:-8500}}:8500\"\n    healthcheck:\n      test: [\"CMD\", \"consul\", \"members\"]\n      \
             interval: 2s\n      timeout: 5s\n      retries: 30\n"
        ));
    }
    if uses(found, "kafka") {
        s.push_str(&format!(
            "\n  # One broker that is its own controller (KRaft). Containers reach it at kafka:29092, your\n  \
             # machine at localhost:9092. It keeps nothing on disk, so topics and events go with the container.\n  \
             kafka:\n    image: {KAFKA_IMAGE}\n    environment:\n      KAFKA_NODE_ID: 1\n      \
             KAFKA_PROCESS_ROLES: broker,controller\n      \
             KAFKA_LISTENERS: INTERNAL://:29092,EXTERNAL://:9092,CONTROLLER://:9093\n      \
             KAFKA_ADVERTISED_LISTENERS: INTERNAL://kafka:29092,EXTERNAL://localhost:${{KAFKA_PORT:-9092}}\n      \
             KAFKA_LISTENER_SECURITY_PROTOCOL_MAP: INTERNAL:PLAINTEXT,EXTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT\n      \
             KAFKA_INTER_BROKER_LISTENER_NAME: INTERNAL\n      KAFKA_CONTROLLER_LISTENER_NAMES: CONTROLLER\n      \
             KAFKA_CONTROLLER_QUORUM_VOTERS: 1@localhost:9093\n      KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR: 1\n      \
             KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR: 1\n      KAFKA_TRANSACTION_STATE_LOG_MIN_ISR: 1\n      \
             KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS: 0\n    ports:\n      - \"${{KAFKA_PORT:-9092}}:9092\"\n    \
             healthcheck:\n      test: [\"CMD-SHELL\", \"nc -z localhost 9092\"]\n      interval: 2s\n      \
             timeout: 5s\n      retries: 30\n"
        ));
    }
    if uses(found, "postgres") || uses(found, "redis") || uses(found, "mongo") {
        s.push_str("\nvolumes:\n");
    }
    if uses(found, "postgres") {
        s.push_str("  postgres-data:\n");
    }
    if uses(found, "redis") {
        s.push_str("  redis-data:\n");
    }
    if uses(found, "mongo") {
        s.push_str("  mongo-data:\n");
    }
    s
}

// ---------------------------------------------------------------------------------------------
// The workspace's compose.yaml

/// Names the services take in the workspace's compose.yaml; an app with one of them is `<name>-app`.
const INFRASTRUCTURE: [&str; 6] = ["postgres", "mongo", "redis", "consul", "kafka", "databases"];

/// A workspace app, as the workspace's compose.yaml sees it.
struct ComposeApp {
    /// Its folder, which is also its Gradle project and build/install/<folder>.
    folder: String,
    /// Its key in compose.yaml, which other containers reach it by.
    key: String,
    /// The name other apps' clients find it by (`service: <name>`), as `marlin dev` tells them.
    service: String,
    /// The port it listens on in its container (the prod profile's).
    port: String,
    /// The port it gets on your machine: its own, as in `marlin dev`, so the apps don't collide.
    host_port: String,
    db: String,
    found: Vec<&'static Service>,
    /// Whether it has a Dockerfile, so compose.yaml can build and run it.
    imaged: bool,
}

fn compose_apps(root: &Path) -> Vec<ComposeApp> {
    let mut apps = Vec::new();
    for dir in crate::workspace::projects(root, "apps") {
        let Ok(project) = Project::load(&dir) else { continue };
        let folder = name(&project);
        let values = crate::config_cmd::values(&project, "prod").unwrap_or_default();
        let service = values.get("app.name").filter(|s| !s.is_empty()).cloned().unwrap_or_else(|| project.name.clone());
        let key = if INFRASTRUCTURE.contains(&folder.as_str()) { format!("{folder}-app") } else { folder.clone() };
        apps.push(ComposeApp {
            key,
            service,
            port: prod_port(&project),
            host_port: crate::run::app_port(&project, None),
            db: db_name(&project),
            found: services(&project),
            imaged: dir.join("Dockerfile").is_file(),
            folder,
        });
    }
    apps
}

/// The workspace's compose.yaml: one container for each service any app uses (one Postgres with a
/// database per app), and each app with a Dockerfile. None when there is nothing to run.
fn workspace_compose(root: &Path) -> Option<String> {
    let apps = compose_apps(root);
    let found: Vec<&Service> = SERVICES.iter().filter(|s| apps.iter().any(|a| uses(&a.found, s.name))).collect();
    let imaged: Vec<&ComposeApp> = apps.iter().filter(|a| a.imaged).collect();
    if found.is_empty() && imaged.is_empty() {
        return None;
    }
    let env_name = |key: &str| format!("{}_PORT", key.to_uppercase().replace('-', "_"));
    let mut ports: Vec<String> = imaged.iter().map(|a| env_name(&a.key)).collect();
    ports.extend(found.iter().map(|s| format!("{}_PORT", s.name.to_uppercase())));
    let ports = match ports.split_last() {
        Some((last, rest)) if !rest.is_empty() => format!("{} and {last}", rest.join(", ")),
        _ => ports.join(""),
    };
    let databases: Vec<&str> = apps.iter().filter(|a| uses(&a.found, "postgres")).map(|a| a.db.as_str()).collect();

    let mut s = String::new();
    s.push_str("# The workspace's apps and the services they use, from each app's build.gradle.kts. `marlin add\n");
    s.push_str("# docker` rewrites this file after `marlin add` or `marlin remove` in an app, unless you've edited it.\n#\n");
    if !found.is_empty() {
        s.push_str("#   docker compose up -d                                       # the services, for `marlin dev`\n");
    }
    if !imaged.is_empty() {
        s.push_str("#   marlin build && docker compose --profile apps up --build   # the apps too, as in production\n");
    }
    s.push_str("#\n");
    if !databases.is_empty() {
        s.push_str("# One Postgres holds a database for each app that uses it; the other services are shared too.\n");
    }
    s.push_str("# Values come from .env when it has them; the ports on your machine can be moved with\n");
    s.push_str(&format!("# {ports} there.\n"));
    s.push_str(&format!("name: {}\n\nservices:\n", crate::workspace::workspace_name(root)));
    for (i, app) in imaged.iter().enumerate() {
        if i > 0 {
            s.push('\n');
        }
        let port = &app.port;
        s.push_str(&format!("  {}:\n    profiles: [apps]\n    build: apps/{}\n    image: {}:latest\n", app.key, app.folder, app.folder));
        s.push_str(&format!("    ports:\n      - \"${{{}:-{}}}:{port}\"\n", env_name(&app.key), app.host_port));
        s.push_str(&format!("    env_file:\n      - path: apps/{}/.env\n        required: false\n", app.folder));
        s.push_str("    environment:\n      MARLIN_PROFILE: prod\n");
        if uses(&app.found, "postgres") {
            s.push_str(&format!("      DB_URL: jdbc:postgresql://postgres:5432/{}\n", app.db));
            s.push_str("      DB_USER: ${DB_USER:-postgres}\n      DB_PASSWORD: ${DB_PASSWORD:-postgres}\n");
        }
        if uses(&app.found, "mongo") {
            s.push_str(&format!("      MONGO_URL: mongodb://mongo:27017/?replicaSet=rs0\n      MONGO_DATABASE: {}\n", app.db));
        }
        if uses(&app.found, "redis") {
            s.push_str("      REDIS_URL: redis://redis:6379\n");
        }
        if uses(&app.found, "consul") {
            s.push_str("      CONSUL_URL: http://consul:8500\n");
        }
        if uses(&app.found, "kafka") {
            s.push_str("      KAFKA_BOOTSTRAP_SERVERS: kafka:29092\n");
        }
        // The other apps by the names their clients use, as `marlin dev` passes them.
        let mut args: Vec<String> = imaged
            .iter()
            .filter(|other| other.key != app.key)
            .map(|other| format!("--marlin.discovery.services.{}=http://{}:{}", other.service, other.key, other.port))
            .collect();
        if uses(&app.found, "kafka") {
            args.push("--marlin.kafka.create-topics=true".to_string());
        }
        if !args.is_empty() {
            if uses(&app.found, "kafka") {
                s.push_str("    # The other apps by name, and topics made here: the prod profile expects them to exist.\n");
            } else {
                s.push_str("    # The other apps, by the names their clients use.\n");
            }
            s.push_str("    command:\n");
            for arg in &args {
                s.push_str(&format!("      - \"{arg}\"\n"));
            }
        }
        if !app.found.is_empty() {
            s.push_str("    depends_on:\n");
            for service in &app.found {
                let (key, condition) =
                    if service.name == "postgres" { ("databases", "service_completed_successfully") } else { (service.name, "service_healthy") };
                s.push_str(&format!("      {key}:\n        condition: {condition}\n"));
            }
        }
        s.push_str("    restart: unless-stopped\n");
    }
    s.push_str(&infrastructure(&found, None));
    if !databases.is_empty() {
        // Before the volumes, which infrastructure() ends with.
        let job = format!(
            "\n  # Makes each app's database when it's missing, then exits. It runs with every `up`, so an app\n  \
             # added later gets its database too.\n  databases:\n    image: {POSTGRES_IMAGE}\n    environment:\n      \
             PGHOST: postgres\n      PGUSER: ${{DB_USER:-postgres}}\n      PGPASSWORD: ${{DB_PASSWORD:-postgres}}\n    \
             command:\n      - sh\n      - -c\n      - |\n        for db in {}; do\n          \
             psql -tAc \"SELECT 1 FROM pg_database WHERE datname = '$$db'\" | grep -q 1 || psql -c \"CREATE DATABASE \\\"$$db\\\"\"\n        \
             done\n    depends_on:\n      postgres:\n        condition: service_healthy\n",
            databases.join(" ")
        );
        match s.find("\nvolumes:\n") {
            Some(at) => s.insert_str(at, &job),
            None => s.push_str(&job),
        }
    }
    Some(s)
}

/// Writes the workspace's compose.yaml for what its apps use now, or deletes it (while unedited)
/// when nothing is left. An app's own compose.yaml from before goes too, while unedited: the
/// workspace's runs everything. Adds what it did to `report` and `deleted`.
pub(crate) fn refresh_workspace_compose(root: &Path, force: bool, dry_run: bool, report: &mut Report, deleted: &mut Vec<String>) -> Result<()> {
    let path = root.join("compose.yaml");
    match workspace_compose(root) {
        Some(content) => write_generated(root, &path, &content, force, dry_run, report)?,
        None => remove_generated(root, &path, dry_run, report, deleted)?,
    }
    for dir in crate::workspace::projects(root, "apps") {
        remove_generated(root, &dir.join("compose.yaml"), dry_run, report, deleted)?;
    }
    Ok(())
}

/// Deletes a generated file you haven't edited; one you have goes into `report.kept`.
pub(crate) fn remove_generated(root: &Path, path: &Path, dry_run: bool, report: &mut Report, deleted: &mut Vec<String>) -> Result<()> {
    let Ok(text) = std::fs::read_to_string(path) else { return Ok(()) };
    let relative = path.strip_prefix(root).unwrap_or(path).display().to_string().replace('\\', "/");
    if unedited(&text) == Some(true) {
        if !dry_run {
            std::fs::remove_file(path)?;
        }
        deleted.push(relative);
    } else {
        report.kept.push(relative);
    }
    Ok(())
}

/// Removes empty folders from `dir` upwards, stopping at `root`.
pub(crate) fn prune_empty(root: &Path, dir: &Path) {
    let mut current = Some(dir);
    while let Some(d) = current {
        if d == root || !d.starts_with(root) || std::fs::remove_dir(d).is_err() {
            break;
        }
        current = d.parent();
    }
}

/// The files `marlin add <target>` writes in an app, as they're found on disk now.
fn target_files(project: &Project, target: &str) -> Vec<PathBuf> {
    let root = &project.root;
    match target {
        "docker" => vec![root.join("Dockerfile"), root.join(".dockerignore"), root.join("compose.yaml")],
        "github-actions" => vec![root.join(".github/workflows/ci.yml")],
        "gitlab-ci" => vec![root.join(".gitlab-ci.yml")],
        _ => {
            let mut files = Vec::new();
            let mut stack = vec![root.join("k8s")];
            while let Some(dir) = stack.pop() {
                let Ok(entries) = std::fs::read_dir(&dir) else { continue };
                for e in entries.flatten() {
                    let path = e.path();
                    if path.is_dir() { stack.push(path) } else { files.push(path) }
                }
            }
            files.sort();
            files
        }
    }
}

/// `marlin remove docker | kubernetes | github-actions | gitlab-ci`: deletes the files `marlin add`
/// wrote, except those you've edited and Kubernetes' secrets.env, which hold your own values.
pub fn remove(project: &Project, target: &str, dry_run: bool) -> Result<Output> {
    remove_in(project, target, dry_run, true)
}

fn remove_in(project: &Project, target: &str, dry_run: bool, workspace_compose_too: bool) -> Result<Output> {
    if target == "publish" {
        return crate::workspace::unpublish(project, dry_run);
    }
    if target == "deployment" {
        return crate::deployment::remove_from_app(project, dry_run);
    }
    // In a workspace, an app without Docker or Kubernetes files just leaves the pipeline's deployments.
    if project.workspace.is_none() {
        crate::deployment::check_still_needed(&project.root, target)?;
    }
    if let Some(workspace) = &project.workspace {
        if project.library {
            bail!("{} is a library and has no deployment files: apps that use it are what's deployed.", project.name);
        }
        if matches!(target, "github-actions" | "gitlab-ci") {
            bail!(
                "a workspace has one pipeline for all its apps. Run `marlin remove {target}` at the workspace's root ({}).",
                workspace.display()
            );
        }
    }
    let target = if target == "k8s" { "kubernetes" } else { target };
    let mut report = Report::default();
    let mut deleted = Vec::new();
    for path in target_files(project, target) {
        if path.file_name().is_some_and(|f| f == "secrets.env") {
            report.kept.push(project.relative(&path));
            continue;
        }
        remove_generated(&project.root, &path, dry_run, &mut report, &mut deleted)?;
    }
    if !dry_run {
        for dir in [project.root.join("k8s/overlays/dev"), project.root.join("k8s/overlays/staging"), project.root.join("k8s/overlays/prod"),
                    project.root.join("k8s/base"), project.root.join(".github/workflows")] {
            prune_empty(&project.root, &dir);
        }
    }
    // The workspace's pipelines stop publishing this app's image, and its compose.yaml stops running it.
    let mut workspace = Report::default();
    let mut workspace_deleted = Vec::new();
    if let (Some(root), "docker" | "kubernetes") = (&project.workspace, target) {
        refresh_pipelines(root, false, dry_run, &mut workspace)?;
        if workspace_compose_too && target == "docker" {
            refresh_workspace_compose(root, false, dry_run, &mut workspace, &mut workspace_deleted)?;
            workspace.kept.retain(|f| !f.contains('/'));
        }
        if workspace_compose_too && target == "kubernetes" && !dry_run {
            refresh_workspace_k8s(root, false, dry_run, &mut workspace, &mut workspace_deleted)?;
        }
    }
    let verb = if dry_run { "Would delete" } else { "Deleted" };
    let mut text = String::new();
    for f in &deleted {
        text.push_str(&format!("{verb} {f}\n"));
    }
    for f in &report.kept {
        if f.ends_with("secrets.env") {
            text.push_str(&format!("Kept {f}: it holds your values. Delete it yourself once you don't need them.\n"));
        } else {
            text.push_str(&format!("Kept {f}: it has your edits. Delete it yourself if you don't need it.\n"));
        }
    }
    for f in &workspace.written {
        text.push_str(&format!("Updated the workspace's {f}\n"));
    }
    for f in &workspace_deleted {
        text.push_str(&format!("{verb} the workspace's {f}\n"));
    }
    for f in &workspace.kept {
        text.push_str(&format!("Kept the workspace's {f}: it has your edits, so take {} out of it yourself.\n", name(project)));
    }
    if text.is_empty() {
        text.push_str(&format!("No {target} files here; nothing to remove.\n"));
    }
    Ok(Output::new(
        json!({ "target": target, "dryRun": dry_run, "deleted": deleted, "kept": report.kept,
                "workspace": { "written": workspace.written, "deleted": workspace_deleted, "kept": workspace.kept } }),
        text,
    ))
}

/// `marlin remove <target>` at a workspace's root: its pipeline, or the Docker or Kubernetes files of
/// every app (and the workspace's compose.yaml), or publishing in every library.
pub fn remove_from_workspace(root: &Path, target: &str, dry_run: bool) -> Result<Output> {
    let target = if target == "k8s" { "kubernetes" } else { target };
    if target == "deployment" {
        return crate::deployment::remove_from_workspace(root, dry_run);
    }
    crate::deployment::check_still_needed(root, target)?;
    if matches!(target, "github-actions" | "gitlab-ci") {
        let file = if target == "github-actions" { root.join(".github/workflows/ci.yml") } else { root.join(".gitlab-ci.yml") };
        let mut report = Report::default();
        let mut deleted = Vec::new();
        remove_generated(root, &file, dry_run, &mut report, &mut deleted)?;
        if !dry_run {
            prune_empty(root, &root.join(".github/workflows"));
        }
        let verb = if dry_run { "Would delete" } else { "Deleted" };
        let mut text: String = deleted.iter().map(|f| format!("{verb} {f}\n")).collect();
        for f in &report.kept {
            text.push_str(&format!("Kept {f}: it has your edits. Delete it yourself if you don't need it.\n"));
        }
        if text.is_empty() {
            text.push_str(&format!("No {target} pipeline here; nothing to remove.\n"));
        }
        return Ok(Output::new(json!({ "target": target, "dryRun": dry_run, "deleted": deleted, "kept": report.kept }), text));
    }
    let group = if target == "publish" { "libs" } else { "apps" };
    let mut texts = Vec::new();
    let mut results = Vec::new();
    for dir in crate::workspace::projects(root, group) {
        let label = format!("{group}/{}", dir.file_name().unwrap_or_default().to_string_lossy());
        let project = Project::load(&dir)?;
        let out = match target {
            "publish" => crate::workspace::unpublish(&project, dry_run),
            _ => remove_in(&project, target, dry_run, false),
        }
        .map_err(|e| anyhow::anyhow!("{label}: {e:#}"))?;
        let body: Vec<String> = out.text.lines().map(|l| format!("  {l}")).collect();
        texts.push(format!("{label}:\n{}", body.join("\n")));
        results.push(json!({ "project": label, "result": out.json }));
    }
    if target == "docker" {
        let mut report = Report::default();
        let mut deleted = Vec::new();
        remove_generated(root, &root.join("compose.yaml"), dry_run, &mut report, &mut deleted)?;
        refresh_pipelines(root, false, dry_run, &mut report)?;
        let verb = if dry_run { "Would delete" } else { "Deleted" };
        let mut lines: Vec<String> = deleted.iter().map(|f| format!("  {verb} {f}")).collect();
        lines.extend(report.written.iter().map(|f| format!("  Updated {f}: it publishes no images now")));
        lines.extend(report.kept.iter().map(|f| format!("  Kept {f}: it has your edits. Delete it yourself if you don't need it.")));
        if !lines.is_empty() {
            texts.push(format!("The workspace:\n{}", lines.join("\n")));
        }
        results.push(json!({ "project": ".", "result": { "deleted": deleted, "kept": report.kept, "written": report.written } }));
    }
    if target == "kubernetes" {
        let mut report = Report::default();
        let mut deleted = Vec::new();
        for path in [root.join("k8s/dev/kustomization.yaml"), root.join("k8s/dev/postgres.yaml"), root.join("k8s/dev/databases.yaml"),
                     root.join("k8s/dev/redis.yaml"), root.join("k8s/dev/kafka.yaml"), root.join("k8s/dev/mongo.yaml")] {
            remove_generated(root, &path, dry_run, &mut report, &mut deleted)?;
        }
        if !dry_run {
            prune_empty(root, &root.join("k8s/dev"));
        }
        let verb = if dry_run { "Would delete" } else { "Deleted" };
        let mut lines: Vec<String> = deleted.iter().map(|f| format!("  {verb} {f}")).collect();
        lines.extend(report.kept.iter().map(|f| format!("  Kept {f}: it has your edits. Delete it yourself if you don't need it.")));
        if !lines.is_empty() {
            texts.push(format!("The workspace:\n{}", lines.join("\n")));
        }
        results.push(json!({ "project": ".", "result": { "deleted": deleted, "kept": report.kept } }));
    }
    if texts.is_empty() {
        texts.push(format!("The workspace has no {group} with {target} files; nothing to remove."));
    }
    Ok(Output::new(serde_json::Value::Array(results), texts.join("\n\n") + "\n"))
}

// ---------------------------------------------------------------------------------------------
// Kubernetes

fn kubernetes(project: &Project) -> Vec<(PathBuf, String)> {
    let n = name(project);
    let db = db_name(project);
    let found = services(project);
    let k8s = project.root.join("k8s");
    let mut files = Vec::new();

    let in_workspace = project.workspace.is_some();
    // How deploy.sh is run for this app: from the app's folder, or from the workspace's root.
    let deploy = |env: &str| if in_workspace {
        format!("sh k8s/deploy.sh apps/{n} {n} {env} <image>   (at the workspace's root)")
    } else {
        format!("sh k8s/deploy.sh . {n} {env} <image>")
    };
    files.push((k8s.join("base/kustomization.yaml"), format!(
        "# The app, the same in every environment. The overlays add what differs: k8s/overlays/dev for a\n\
         # development cluster, k8s/overlays/staging and k8s/overlays/prod with your own services.\n\
         apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nlabels:\n  - pairs:\n      \
         app.kubernetes.io/part-of: {n}\nresources:\n  - deployment.yaml\n  - service.yaml\n"
    )));
    let deployment = DEPLOYMENT.replace("{{name}}", &n);
    let deployment = if has_ops(project) {
        deployment.replace("      labels:\n        app.kubernetes.io/name: {n}\n    spec:".replace("{n}", &n).as_str(), &format!(
            "      labels:\n        app.kubernetes.io/name: {n}\n{SCRAPE}    spec:"))
    } else {
        deployment
    };
    let deployment = deployment.replace("{{port}}", &prod_port(project));
    files.push((k8s.join("base/deployment.yaml"), deployment));
    let service = SERVICE.replace("{{name}}", &n);
    let service = if has_grpc(project) {
        service.replace("      targetPort: http\n", "      targetPort: http\n      # gRPC and HTTP share the port: ingresses and meshes that read this speak HTTP/2 to it.\n      appProtocol: kubernetes.io/h2c\n")
    } else {
        service
    };
    files.push((k8s.join("base/service.yaml"), service));

    // Secrets: the keys of .env.example, so every setting the app reads has a place.
    let keys = env_keys(project);
    let mut dev_values: Vec<(String, String)> = Vec::new();
    for key in &keys {
        let value = match key.as_str() {
            "DB_URL" => format!("jdbc:postgresql://postgres:5432/{db}"),
            "DB_USER" => "postgres".into(),
            "DB_PASSWORD" => "postgres".into(),
            "MONGO_URL" => "mongodb://mongo:27017/?replicaSet=rs0".into(),
            "MONGO_DATABASE" => db.clone(),
            "REDIS_URL" => "redis://redis:6379".into(),
            "KAFKA_BOOTSTRAP_SERVERS" => "kafka:9092".into(),
            "JWT_SECRET" => "dev-only-secret-change-me-0123456789abcdef".into(),
            "MARLIN_OPS_TOKEN" => "dev-only-ops-token-change-me-0123456789".into(),
            _ => String::new(),
        };
        dev_values.push((key.clone(), value));
    }

    let mut dev = if in_workspace {
        format!(
            "# This app in a development cluster (kind, minikube, Docker Desktop): one replica and the image\n\
             # built on your machine. The services it uses run once for every app in the workspace's k8s/dev,\n\
             # which includes this overlay. At the workspace's root:\n#\n\
             #   marlin build && docker compose --profile apps build && kubectl apply -k k8s/dev\n#\n\
             # Settings come from secrets.env next to this file (git-ignored; secrets.env.example lists them).\n\
             apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../../base\n"
        )
    } else {
        format!(
            "# For a development cluster (kind, minikube, Docker Desktop): one replica, and the services\n\
             # the app uses running next to it.\n#\n#   marlin build && docker build -t {n} . && kubectl apply -k k8s/overlays/dev\n#\n\
             # Settings come from secrets.env next to this file (git-ignored; secrets.env.example lists them).\n\
             apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../../base\n"
        )
    };
    // Consul isn't run here: in Kubernetes, clients find services by their DNS names, and a
    // cluster that uses Consul installs it with its Helm chart. In a workspace, k8s/dev runs them.
    for service in found.iter().filter(|s| s.name != "consul" && !in_workspace) {
        dev.push_str(&format!("  - {}.yaml\n", service.name));
    }
    dev.push_str(&format!(
        "secretGenerator:\n  - name: {n}-secrets\n    envs:\n      - secrets.env\nreplicas:\n  - name: {n}\n    count: 1\n\
         images:\n  - name: {n}\n    newTag: latest\npatches:\n  # The image is built locally, so the cluster mustn't try to pull it.\n  \
         - target:\n      kind: Deployment\n      name: {n}\n    patch: |-\n      - op: add\n        \
         path: /spec/template/spec/containers/0/imagePullPolicy\n        value: IfNotPresent\n"
    ));
    if uses(&found, "kafka") {
        dev.push_str(&format!(
            "  # The prod profile expects topics to exist; the dev broker starts empty, so the app makes them.\n  \
             - target:\n      kind: Deployment\n      name: {n}\n    patch: |-\n      - op: add\n        \
             path: /spec/template/spec/containers/0/args\n        value: [\"--marlin.kafka.create-topics=true\"]\n"
        ));
    }
    files.push((k8s.join("overlays/dev/kustomization.yaml"), dev));
    files.push((k8s.join("overlays/dev/secrets.env.example"), secrets_env(&dev_values, true)));
    if !k8s.join("overlays/dev/secrets.env").exists() {
        files.push((k8s.join("overlays/dev/secrets.env"), secrets_env(&dev_values, true)));
    }
    if uses(&found, "postgres") && !in_workspace {
        files.push((k8s.join("overlays/dev/postgres.yaml"), POSTGRES_K8S.replace("{{name}}", &n).replace("{{db}}", &db)
            .replace("{{image}}", POSTGRES_IMAGE)));
    }
    if uses(&found, "redis") && !in_workspace {
        files.push((k8s.join("overlays/dev/redis.yaml"), REDIS_K8S.replace("{{image}}", REDIS_IMAGE)));
    }
    if uses(&found, "kafka") && !in_workspace {
        files.push((k8s.join("overlays/dev/kafka.yaml"), KAFKA_K8S.replace("{{image}}", KAFKA_IMAGE)));
    }
    if uses(&found, "mongo") && !in_workspace {
        files.push((k8s.join("overlays/dev/mongo.yaml"), MONGO_K8S.replace("{{image}}", MONGO_IMAGE)));
    }

    let prod_values: Vec<(String, String)> = keys.iter().map(|k| (k.clone(), String::new())).collect();
    files.push((k8s.join("overlays/staging/kustomization.yaml"), format!(
        "# Staging: shaped like production, with one replica. Postgres, Redis, Kafka and other services are\n\
         # your managed or shared ones; their URLs and passwords go in secrets.env next to this file, which\n\
         # is git-ignored (secrets.env.example lists the keys). The image is set when it's deployed, by its\n\
         # digest; the pipeline from `marlin add deployment` runs:\n#\n#   {}\n\
         apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../../base\n\
         secretGenerator:\n  - name: {n}-secrets\n    envs:\n      - secrets.env\nreplicas:\n  - name: {n}\n    count: 1\n",
        deploy("staging")
    )));
    files.push((k8s.join("overlays/staging/secrets.env.example"), secrets_env(&prod_values, false)));

    files.push((k8s.join("overlays/prod/kustomization.yaml"), format!(
        "# Production: two replicas or more, kept available during node maintenance. Postgres, Redis, Kafka\n\
         # and other services are your managed ones; their URLs and passwords go in secrets.env next to this\n\
         # file, which is git-ignored (secrets.env.example lists the keys). The image is set when it's\n\
         # deployed, by the digest staging ran; the pipeline from `marlin add deployment` runs:\n#\n#   {}\n\
         apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../../base\n  \
         - pod-disruption-budget.yaml\nsecretGenerator:\n  - name: {n}-secrets\n    envs:\n      - secrets.env\n",
        deploy("prod")
    )));
    files.push((k8s.join("overlays/prod/pod-disruption-budget.yaml"), format!(
        "apiVersion: policy/v1\nkind: PodDisruptionBudget\nmetadata:\n  name: {n}\nspec:\n  minAvailable: 1\n  selector:\n    \
         matchLabels:\n      app.kubernetes.io/name: {n}\n"
    )));
    files.push((k8s.join("overlays/prod/secrets.env.example"), secrets_env(&prod_values, false)));
    files
}

/// The generated files under the app's k8s/ that aren't in `files` any more, deleted while
/// unedited: the service files a workspace app's dev overlay had before k8s/dev ran them, or files
/// a removed service needed. deploy.sh belongs to `marlin add deployment` and stays.
fn prune_k8s(project: &Project, files: &[(PathBuf, String)], dry_run: bool, deleted: &mut Vec<String>) -> Result<()> {
    let mut stack = vec![project.root.join("k8s")];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let path = e.path();
            if path.is_dir() {
                stack.push(path);
            } else if !files.iter().any(|(p, _)| *p == path)
                && path != project.root.join("k8s/deploy.sh")
                && std::fs::read_to_string(&path).is_ok_and(|t| unedited(&t) == Some(true))
            {
                if !dry_run {
                    std::fs::remove_file(&path)?;
                }
                deleted.push(project.relative(&path));
            }
        }
    }
    Ok(())
}

/// The apps in a workspace with a dev overlay, which the workspace's k8s/dev includes.
fn k8s_apps(root: &Path) -> Vec<ComposeApp> {
    compose_apps(root)
        .into_iter()
        .filter(|a| root.join("apps").join(&a.folder).join("k8s/overlays/dev/kustomization.yaml").is_file())
        .collect()
}

/// The workspace's k8s/dev (ADR 0068): every app's dev overlay, and each service its apps use, run
/// once, with a Postgres database per app. Empty when no app has Kubernetes files.
fn workspace_k8s_dev(root: &Path) -> Vec<(PathBuf, String)> {
    let apps = k8s_apps(root);
    if apps.is_empty() {
        return Vec::new();
    }
    let dir = root.join("k8s/dev");
    let found: Vec<&Service> =
        SERVICES.iter().filter(|s| s.name != "consul" && apps.iter().any(|a| uses(&a.found, s.name))).collect();
    let databases: Vec<&str> = apps.iter().filter(|a| uses(&a.found, "postgres")).map(|a| a.db.as_str()).collect();
    let mut k = String::from(
        "# The workspace's apps in a development cluster (kind, minikube, Docker Desktop), and the services\n\
         # they use, run once for all of them: one Postgres with a database per app, as in compose.yaml.\n\
         # `marlin add kubernetes` in an app adds it here.\n#\n\
         #   marlin build && docker compose --profile apps build && kubectl apply -k k8s/dev\n\
         apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n",
    );
    for app in &apps {
        k.push_str(&format!("  - ../../apps/{}/k8s/overlays/dev\n", app.folder));
    }
    let mut files = Vec::new();
    for service in &found {
        k.push_str(&format!("  - {}.yaml\n", service.name));
        let content = match service.name {
            "postgres" => POSTGRES_K8S
                .replace("# Postgres for the dev overlay only: one pod with a small volume.",
                         "# One Postgres for every app in the dev cluster, with a small volume; databases.yaml makes each app's\n# database.")
                .replace("            - name: POSTGRES_DB\n              value: {{db}}\n", "")
                .replace(" -d \\\"$POSTGRES_DB\\\"", "")
                .replace("name: {{name}}-secrets\n                  key: DB_USER", "name: postgres-credentials\n                  key: POSTGRES_USER")
                .replace("name: {{name}}-secrets\n                  key: DB_PASSWORD", "name: postgres-credentials\n                  key: POSTGRES_PASSWORD")
                .replace("{{image}}", POSTGRES_IMAGE),
            "redis" => REDIS_K8S.replace("{{image}}", REDIS_IMAGE),
            "kafka" => KAFKA_K8S.replace("{{image}}", KAFKA_IMAGE),
            _ => MONGO_K8S.replace("{{image}}", MONGO_IMAGE),
        };
        files.push((dir.join(format!("{}.yaml", service.name)), content));
    }
    if !databases.is_empty() {
        k.push_str("  - databases.yaml\n");
        // A Job can't be changed once created, so its name follows the list: an app added later gets
        // a new Job, and finished ones delete themselves.
        let job = DATABASES_JOB
            .replace("{{hash}}", &hash(&databases.join(" "))[..8])
            .replace("{{image}}", POSTGRES_IMAGE)
            .replace("{{databases}}", &databases.join(" "));
        files.push((dir.join("databases.yaml"), job));
        k.push_str(
            "# The dev cluster's Postgres login, which each app's secrets.env (DB_USER, DB_PASSWORD) uses too.\n\
             secretGenerator:\n  - name: postgres-credentials\n    literals:\n      - POSTGRES_USER=postgres\n      \
             - POSTGRES_PASSWORD=postgres\n",
        );
    }
    files.insert(0, (dir.join("kustomization.yaml"), k));
    files
}

/// Writes the workspace's k8s/dev for the apps that have Kubernetes files now, and deletes its
/// generated files that are no longer needed (all of them when no app has any), while unedited.
pub(crate) fn refresh_workspace_k8s(root: &Path, force: bool, dry_run: bool, report: &mut Report, deleted: &mut Vec<String>) -> Result<()> {
    let files = workspace_k8s_dev(root);
    for (path, content) in &files {
        write_generated(root, path, content, force, dry_run, report)?;
    }
    let dir = root.join("k8s/dev");
    if let Ok(entries) = std::fs::read_dir(&dir) {
        let mut stale: Vec<PathBuf> = entries.flatten().map(|e| e.path()).filter(|p| p.is_file() && !files.iter().any(|(f, _)| f == p)).collect();
        stale.sort();
        for path in stale {
            remove_generated(root, &path, dry_run, report, deleted)?;
        }
    }
    if !dry_run {
        prune_empty(root, &dir);
    }
    Ok(())
}

/// What happened to the workspace's k8s/dev, one line each.
pub(crate) fn workspace_k8s_text(report: &Report, deleted: &[String], dry_run: bool) -> String {
    let mut text = String::new();
    for f in &report.written {
        text.push_str(&format!("{} the workspace's {f}\n", if dry_run { "Would write" } else { "Wrote" }));
    }
    for f in deleted {
        text.push_str(&format!("{} {f}\n", if dry_run { "Would delete" } else { "Deleted" }));
    }
    for f in &report.kept {
        text.push_str(&format!("Kept the workspace's {f}: it has your edits. Rerun with --force to rewrite it.\n"));
    }
    text
}

const DATABASES_JOB: &str = r#"# Makes each app's database in the dev cluster's Postgres when it's missing, then exits.
apiVersion: batch/v1
kind: Job
metadata:
  name: databases-{{hash}}
spec:
  ttlSecondsAfterFinished: 600
  backoffLimit: 30
  template:
    spec:
      restartPolicy: OnFailure
      containers:
        - name: databases
          image: {{image}}
          env:
            - name: PGHOST
              value: postgres
            - name: PGUSER
              valueFrom:
                secretKeyRef:
                  name: postgres-credentials
                  key: POSTGRES_USER
            - name: PGPASSWORD
              valueFrom:
                secretKeyRef:
                  name: postgres-credentials
                  key: POSTGRES_PASSWORD
          command:
            - sh
            - -c
            - |
              until pg_isready -q; do sleep 2; done
              for db in {{databases}}; do
                psql -tAc "SELECT 1 FROM pg_database WHERE datname = '$db'" | grep -q 1 || psql -c "CREATE DATABASE \"$db\""
              done
"#;

/// The variable names in .env.example, in order.
fn env_keys(project: &Project) -> Vec<String> {
    let text = std::fs::read_to_string(project.root.join(".env.example")).unwrap_or_default();
    let mut keys: Vec<String> = Vec::new();
    for line in text.lines() {
        let line = line.trim();
        if line.starts_with('#') {
            continue;
        }
        if let Some((key, _)) = line.split_once('=') {
            let key = key.trim().trim_start_matches("export ").to_string();
            if !key.is_empty() && !keys.contains(&key) {
                keys.push(key);
            }
        }
    }
    keys
}

fn secrets_env(values: &[(String, String)], dev: bool) -> String {
    let mut s = if dev {
        "# Settings for the dev overlay, read into a Secret. Values point at the services the overlay runs.\n".to_string()
    } else {
        "# Copy to secrets.env (git-ignored) and fill in: URLs and passwords of your managed services.\n".to_string()
    };
    for (key, value) in values {
        s.push_str(&format!("{key}={value}\n"));
    }
    s
}

/// Pod annotations for Prometheus's kubernetes_sd scrape jobs, when the app has marlin-ops.
const SCRAPE: &str = r#"      # Prometheus reads /_marlin/ops/metrics (marlin-ops). The scrape job must send the ops token:
      # authorization: { credentials_file: /etc/prometheus/marlin-ops-token } in its scrape config.
      annotations:
        prometheus.io/scrape: "true"
        prometheus.io/path: /_marlin/ops/metrics
        prometheus.io/port: "{{port}}"
"#;

const DEPLOYMENT: &str = r#"apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{name}}
  labels:
    app.kubernetes.io/name: {{name}}
spec:
  replicas: 2
  selector:
    matchLabels:
      app.kubernetes.io/name: {{name}}
  template:
    metadata:
      labels:
        app.kubernetes.io/name: {{name}}
    spec:
      # Longer than marlin.server.drain-delay plus marlin.server.shutdown-grace (10 s by default),
      # so requests in progress finish before the pod is killed.
      terminationGracePeriodSeconds: 30
      securityContext:
        runAsNonRoot: true
        runAsUser: 10001
        runAsGroup: 10001
        seccompProfile:
          type: RuntimeDefault
      containers:
        - name: app
          image: {{name}}
          ports:
            - name: http
              containerPort: {{port}}
          env:
            - name: MARLIN_PROFILE
              value: prod
            # Readiness turns off as soon as shutdown starts; this delay lets the Service stop
            # sending traffic before the app stops taking it.
            - name: MARLIN_SERVER_DRAIN_DELAY
              value: PT5S
          envFrom:
            - secretRef:
                name: {{name}}-secrets
          startupProbe:
            httpGet:
              path: /health/live
              port: http
            periodSeconds: 2
            failureThreshold: 60
          livenessProbe:
            httpGet:
              path: /health/live
              port: http
            periodSeconds: 10
          readinessProbe:
            httpGet:
              path: /health/ready
              port: http
            periodSeconds: 5
          resources:
            requests:
              cpu: 250m
              memory: 512Mi
            limits:
              memory: 512Mi
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: true
            capabilities:
              drop: [ALL]
          volumeMounts:
            - name: tmp
              mountPath: /tmp
      volumes:
        - name: tmp
          emptyDir: {}
"#;

const SERVICE: &str = r#"apiVersion: v1
kind: Service
metadata:
  name: {{name}}
spec:
  selector:
    app.kubernetes.io/name: {{name}}
  ports:
    - name: http
      port: 80
      targetPort: http
"#;

const POSTGRES_K8S: &str = r#"# Postgres for the dev overlay only: one pod with a small volume. Production uses a managed one.
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: postgres
spec:
  serviceName: postgres
  replicas: 1
  selector:
    matchLabels:
      app.kubernetes.io/name: postgres
  template:
    metadata:
      labels:
        app.kubernetes.io/name: postgres
    spec:
      containers:
        - name: postgres
          image: {{image}}
          env:
            - name: POSTGRES_DB
              value: {{db}}
            - name: POSTGRES_USER
              valueFrom:
                secretKeyRef:
                  name: {{name}}-secrets
                  key: DB_USER
            - name: POSTGRES_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: {{name}}-secrets
                  key: DB_PASSWORD
            - name: PGDATA
              value: /var/lib/postgresql/data/pgdata
          ports:
            - name: postgres
              containerPort: 5432
          readinessProbe:
            exec:
              command: ["sh", "-c", "pg_isready -U \"$POSTGRES_USER\" -d \"$POSTGRES_DB\""]
            periodSeconds: 2
          volumeMounts:
            - name: data
              mountPath: /var/lib/postgresql/data
  volumeClaimTemplates:
    - metadata:
        name: data
      spec:
        accessModes: [ReadWriteOnce]
        resources:
          requests:
            storage: 1Gi
---
apiVersion: v1
kind: Service
metadata:
  name: postgres
spec:
  selector:
    app.kubernetes.io/name: postgres
  ports:
    - name: postgres
      port: 5432
      targetPort: postgres
"#;

const REDIS_K8S: &str = r#"# Redis for the dev overlay only. Production uses a managed one.
apiVersion: apps/v1
kind: Deployment
metadata:
  name: redis
spec:
  replicas: 1
  selector:
    matchLabels:
      app.kubernetes.io/name: redis
  template:
    metadata:
      labels:
        app.kubernetes.io/name: redis
    spec:
      containers:
        - name: redis
          image: {{image}}
          ports:
            - name: redis
              containerPort: 6379
          readinessProbe:
            exec:
              command: ["redis-cli", "ping"]
            periodSeconds: 2
---
apiVersion: v1
kind: Service
metadata:
  name: redis
spec:
  selector:
    app.kubernetes.io/name: redis
  ports:
    - name: redis
      port: 6379
      targetPort: redis
"#;

const MONGO_K8S: &str = r#"# MongoDB replica set for the dev overlay only. Production uses a managed cluster.
apiVersion: apps/v1
kind: Deployment
metadata:
  name: mongo
spec:
  replicas: 1
  selector:
    matchLabels:
      app.kubernetes.io/name: mongo
  template:
    metadata:
      labels:
        app.kubernetes.io/name: mongo
    spec:
      containers:
        - name: mongo
          image: {{image}}
          command: ["mongod", "--replSet", "rs0", "--bind_ip_all"]
          ports:
            - name: mongo
              containerPort: 27017
          readinessProbe:
            exec:
              command:
                - mongosh
                - --quiet
                - --eval
                - 'try { rs.status(); } catch (e) { rs.initiate({_id: "rs0", members: [{_id: 0, host: "mongo:27017"}]}); }'
            periodSeconds: 2
---
apiVersion: v1
kind: Service
metadata:
  name: mongo
spec:
  selector:
    app.kubernetes.io/name: mongo
  ports:
    - name: mongo
      port: 27017
      targetPort: mongo
"#;

const KAFKA_K8S: &str = r#"# Kafka for the dev overlay only: one broker that is its own controller, keeping nothing on
# disk. Production uses a managed cluster.
apiVersion: apps/v1
kind: Deployment
metadata:
  name: kafka
spec:
  replicas: 1
  selector:
    matchLabels:
      app.kubernetes.io/name: kafka
  template:
    metadata:
      labels:
        app.kubernetes.io/name: kafka
    spec:
      # The image turns every KAFKA_* variable into a broker setting, so the ones Kubernetes adds
      # for the Service below (KAFKA_PORT and so on) must stay out.
      enableServiceLinks: false
      containers:
        - name: kafka
          image: {{image}}
          env:
            - { name: KAFKA_NODE_ID, value: "1" }
            - { name: KAFKA_PROCESS_ROLES, value: "broker,controller" }
            - { name: KAFKA_LISTENERS, value: "PLAINTEXT://:9092,CONTROLLER://:9093" }
            - { name: KAFKA_ADVERTISED_LISTENERS, value: "PLAINTEXT://kafka:9092" }
            - { name: KAFKA_LISTENER_SECURITY_PROTOCOL_MAP, value: "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT" }
            - { name: KAFKA_CONTROLLER_LISTENER_NAMES, value: "CONTROLLER" }
            - { name: KAFKA_CONTROLLER_QUORUM_VOTERS, value: "1@localhost:9093" }
            - { name: KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR, value: "1" }
            - { name: KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR, value: "1" }
            - { name: KAFKA_TRANSACTION_STATE_LOG_MIN_ISR, value: "1" }
            - { name: KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS, value: "0" }
          ports:
            - name: kafka
              containerPort: 9092
          readinessProbe:
            tcpSocket:
              port: kafka
            periodSeconds: 2
---
apiVersion: v1
kind: Service
metadata:
  name: kafka
spec:
  selector:
    app.kubernetes.io/name: kafka
  ports:
    - name: kafka
      port: 9092
      targetPort: kafka
"#;

// ---------------------------------------------------------------------------------------------
// CI

pub(crate) fn github_actions(project: &Project) -> (PathBuf, String) {
    let n = name(project);
    let mut s = GITHUB_ACTIONS
        .replace("{{about}}", "Builds and tests every push and pull request; on main, also publishes the image to GitHub's\n# container registry (ghcr.io) when the project has a Dockerfile.")
        .replace("{{reports}}", "build/reports/tests/")
        .replace("{{distribution}}", &format!("build/install/{n}/"));
    if project.root.join("Dockerfile").exists() {
        s.push_str(&GITHUB_IMAGE_JOB.replace("{{name}}", &n));
        if crate::deployment::deploys_app(project) {
            s = crate::deployment::github(&s, &crate::deployment::Deployed::App(n), &crate::deployment::flow(&project.root));
        }
    }
    (project.root.join(".github/workflows/ci.yml"), s)
}

/// The workspace's pipeline (ADR 0056): one build for every app and library, then an image for
/// each app in `apps`.
pub(crate) fn workspace_pipeline(root: &Path, target: &str, apps: &[String]) -> (PathBuf, String) {
    if target == "github-actions" {
        let mut s = GITHUB_ACTIONS
            .replace("{{about}}", "Builds and tests the workspace on every push and pull request; on main, also publishes an\n# image to GitHub's container registry (ghcr.io) for each app with a Dockerfile.")
            .replace("{{reports}}", "\"**/build/reports/tests/\"")
            // settings.gradle.kts keeps the artifact's paths starting at the workspace's root.
            .replace("{{distribution}}", "|\n            settings.gradle.kts\n            apps/*/build/install/");
        if !apps.is_empty() {
            s.push_str(&GITHUB_IMAGES_JOB.replace("{{apps}}", &apps.join(", ")));
            let deployed = crate::deployment::deployed_apps(root);
            if crate::deployment::is_on(root) && !deployed.is_empty() {
                s = crate::deployment::github(&s, &crate::deployment::Deployed::Workspace(deployed), &crate::deployment::flow(root));
            }
        }
        (root.join(".github/workflows/ci.yml"), s)
    } else {
        let mut s = GITLAB_CI
            .replace("{{about}}", "Builds and tests the workspace on every push and merge request; on the default branch, also\n# publishes an image to the project's container registry for each app with a Dockerfile.")
            .replace("{{artifacts}}", "[apps/*/build/install/, \"**/build/reports/tests/\"]");
        if !apps.is_empty() {
            s.push_str(&GITLAB_IMAGES_JOB.replace("{{apps}}", &apps.join(", ")));
            let deployed = crate::deployment::deployed_apps(root);
            if crate::deployment::is_on(root) && !deployed.is_empty() {
                s = crate::deployment::gitlab(&s, &crate::deployment::Deployed::Workspace(deployed), &crate::deployment::flow(root));
            }
        }
        (root.join(".gitlab-ci.yml"), s)
    }
}

const GITHUB_ACTIONS: &str = r#"# {{about}}
name: CI

on:
  push:
    branches: [main]
  pull_request:

permissions:
  contents: read

concurrency:
  group: ci-${{ github.ref }}
  cancel-in-progress: true

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v5
      - uses: actions/setup-java@v5
        with:
          distribution: temurin
          java-version: "25"
      - uses: gradle/actions/setup-gradle@v5

      # Black Marlin 0.x isn't on Maven Central yet, so the build needs it in the local Maven
      # repository. Set the MARLIN_REPOSITORY variable (owner/name of the black-marlin repository) in
      # Settings > Secrets and variables > Actions, and MARLIN_TOKEN if that repository is private.
      # Remove these two steps once Black Marlin is published.
      - uses: actions/checkout@v5
        if: vars.MARLIN_REPOSITORY != ''
        with:
          repository: ${{ vars.MARLIN_REPOSITORY }}
          token: ${{ secrets.MARLIN_TOKEN || github.token }}
          path: .black-marlin
      - name: Install Black Marlin
        if: vars.MARLIN_REPOSITORY != ''
        run: cd .black-marlin && ./gradlew --quiet publishToMavenLocal

      # Tests use Testcontainers for Postgres and Redis; the runner has Docker.
      - name: Build and test
        run: ./gradlew build installDist

      - name: Test reports
        if: failure()
        uses: actions/upload-artifact@v4
        with:
          name: test-reports
          path: {{reports}}
      - uses: actions/upload-artifact@v4
        with:
          name: distribution
          path: {{distribution}}
          retention-days: 3
"#;

const GITHUB_IMAGE_JOB: &str = r#"
  image:
    if: github.event_name == 'push' && github.ref == 'refs/heads/main'
    needs: build
    runs-on: ubuntu-latest
    permissions:
      contents: read
      packages: write
    steps:
      - uses: actions/checkout@v5
      - uses: actions/download-artifact@v4
        with:
          name: distribution
          path: build/install/{{name}}/
      - name: Make the launcher executable
        run: chmod +x build/install/{{name}}/bin/*
      - uses: docker/login-action@v3
        with:
          registry: ghcr.io
          username: ${{ github.actor }}
          password: ${{ secrets.GITHUB_TOKEN }}
      - uses: docker/build-push-action@v6
        with:
          context: .
          push: true
          tags: |
            ghcr.io/${{ github.repository }}:${{ github.sha }}
            ghcr.io/${{ github.repository }}:latest
"#;

const GITHUB_IMAGES_JOB: &str = r#"
  image:
    if: github.event_name == 'push' && github.ref == 'refs/heads/main'
    needs: build
    runs-on: ubuntu-latest
    permissions:
      contents: read
      packages: write
    strategy:
      matrix:
        # The apps with a Dockerfile. `marlin add docker` in an app adds it here.
        app: [{{apps}}]
    steps:
      - uses: actions/checkout@v5
      - uses: actions/download-artifact@v4
        with:
          name: distribution
      - name: Make the launcher executable
        run: chmod +x apps/${{ matrix.app }}/build/install/${{ matrix.app }}/bin/*
      - uses: docker/login-action@v3
        with:
          registry: ghcr.io
          username: ${{ github.actor }}
          password: ${{ secrets.GITHUB_TOKEN }}
      - uses: docker/build-push-action@v6
        with:
          context: apps/${{ matrix.app }}
          push: true
          tags: |
            ghcr.io/${{ github.repository }}/${{ matrix.app }}:${{ github.sha }}
            ghcr.io/${{ github.repository }}/${{ matrix.app }}:latest
"#;

pub(crate) fn gitlab_ci(project: &Project) -> (PathBuf, String) {
    let n = name(project);
    let mut s = GITLAB_CI
        .replace("{{about}}", "Builds and tests every push and merge request; on the default branch, also publishes the image\n# to the project's container registry when the project has a Dockerfile.")
        .replace("{{artifacts}}", &format!("[build/install/{n}/, build/reports/tests/]"));
    if project.root.join("Dockerfile").exists() {
        s.push_str(&GITLAB_IMAGE_JOB.replace("{{name}}", &n));
        if crate::deployment::deploys_app(project) {
            s = crate::deployment::gitlab(&s, &crate::deployment::Deployed::App(n), &crate::deployment::flow(&project.root));
        }
    }
    (project.root.join(".gitlab-ci.yml"), s)
}

const GITLAB_CI: &str = r#"# {{about}}
stages: [build, image]

variables:
  GRADLE_USER_HOME: "$CI_PROJECT_DIR/.gradle"
  # Testcontainers reaches Docker through the docker:dind service.
  DOCKER_HOST: tcp://docker:2375
  DOCKER_TLS_CERTDIR: ""
  TESTCONTAINERS_HOST_OVERRIDE: docker

build:
  stage: build
  image: eclipse-temurin:25-jdk
  services:
    - docker:27-dind
  cache:
    key: gradle
    paths: [.gradle/caches, .gradle/wrapper]
  script:
    # Black Marlin 0.x isn't on Maven Central yet, so the build needs it in the local Maven
    # repository. Set MARLIN_REPOSITORY_URL (a clone URL, with a token if it's private) in
    # Settings > CI/CD > Variables. Remove this once Black Marlin is published.
    - |
      if [ -n "$MARLIN_REPOSITORY_URL" ]; then
        apt-get update -qq && apt-get install -y -qq git > /dev/null
        git clone --depth 1 "$MARLIN_REPOSITORY_URL" /tmp/black-marlin
        (cd /tmp/black-marlin && ./gradlew --quiet publishToMavenLocal)
      fi
    - ./gradlew build installDist
  artifacts:
    when: always
    paths: {{artifacts}}
    expire_in: 3 days
"#;

const GITLAB_IMAGE_JOB: &str = r#"
image:
  stage: image
  image: docker:27
  services:
    - docker:27-dind
  rules:
    - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH
  needs: [build]
  script:
    - docker login -u "$CI_REGISTRY_USER" -p "$CI_REGISTRY_PASSWORD" "$CI_REGISTRY"
    - docker build -t "$CI_REGISTRY_IMAGE:$CI_COMMIT_SHA" -t "$CI_REGISTRY_IMAGE:latest" .
    - docker push --all-tags "$CI_REGISTRY_IMAGE"
"#;

const GITLAB_IMAGES_JOB: &str = r#"
image:
  stage: image
  image: docker:27
  services:
    - docker:27-dind
  rules:
    - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH
  needs: [build]
  parallel:
    matrix:
      # The apps with a Dockerfile. `marlin add docker` in an app adds it here.
      - APP: [{{apps}}]
  script:
    - docker login -u "$CI_REGISTRY_USER" -p "$CI_REGISTRY_PASSWORD" "$CI_REGISTRY"
    - docker build -t "$CI_REGISTRY_IMAGE/$APP:$CI_COMMIT_SHA" -t "$CI_REGISTRY_IMAGE/$APP:latest" "apps/$APP"
    - docker push --all-tags "$CI_REGISTRY_IMAGE/$APP"
"#;

// ---------------------------------------------------------------------------------------------
// Writing, without losing edits

#[derive(Default)]
pub(crate) struct Report {
    pub(crate) written: Vec<String>,
    pub(crate) unchanged: Vec<String>,
    pub(crate) kept: Vec<String>,
}

impl Report {
    pub(crate) fn text(&self, dry_run: bool) -> String {
        let verb = if dry_run { "Would write" } else { "Wrote" };
        let mut s = String::new();
        for f in &self.written {
            s.push_str(&format!("{verb} {f}\n"));
        }
        for f in &self.unchanged {
            s.push_str(&format!("Up to date: {f}\n"));
        }
        for f in &self.kept {
            s.push_str(&format!("Kept {f}: it has your edits. Rerun with --force to replace it.\n"));
        }
        s
    }
}

/// FNV-1a: enough to tell whether a generated file was edited.
pub(crate) fn hash(text: &str) -> String {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    for b in text.as_bytes() {
        h ^= u64::from(*b);
        h = h.wrapping_mul(0x0100_0000_01b3);
    }
    format!("{h:016x}")
}

const MARK: &str = "marlin:generated ";

/// `content` with the line that records it was generated. Every file this writes takes `#` comments.
pub(crate) fn stamped(content: &str) -> String {
    format!("{}\n# {MARK}{} (rerun `marlin add` to update; edit and it's kept)\n", content.trim_end(), hash(content.trim_end()))
}

/// The generated part of `existing`, if it still matches its recorded hash.
fn unedited(existing: &str) -> Option<bool> {
    let trimmed = existing.trim_end();
    let (body, last) = trimmed.rsplit_once('\n')?;
    let recorded = last.split(MARK).nth(1)?.split_whitespace().next()?;
    Some(recorded == hash(body.trim_end()))
}

pub(crate) fn write_generated(root: &Path, path: &Path, content: &str, force: bool, dry_run: bool, report: &mut Report) -> Result<()> {
    let relative = path.strip_prefix(root).unwrap_or(path).display().to_string().replace('\\', "/");
    let is_secrets = path.file_name().is_some_and(|f| f == "secrets.env");
    let new = if is_secrets { content.to_string() } else { stamped(content) };
    if let Ok(existing) = std::fs::read_to_string(path) {
        if existing == new {
            report.unchanged.push(relative);
            return Ok(());
        }
        // secrets.env holds the developer's values: never replaced.
        if is_secrets || (!force && unedited(&existing) != Some(true)) {
            report.kept.push(relative);
            return Ok(());
        }
    }
    if !dry_run {
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir)?;
        }
        std::fs::write(path, &new)?;
    }
    report.written.push(relative);
    Ok(())
}

/// Adds `pattern` to .gitignore when it's missing.
fn ignore(project: &Project, pattern: &str, dry_run: bool, report: &mut Report) -> Result<()> {
    let path = project.root.join(".gitignore");
    let text = std::fs::read_to_string(&path).unwrap_or_default();
    if text.lines().any(|l| l.trim() == pattern) {
        return Ok(());
    }
    if !dry_run {
        std::fs::write(&path, format!("{}\n\n# Kubernetes settings with secrets (marlin add kubernetes)\n{pattern}\n", text.trim_end()))?;
    }
    report.written.push(".gitignore".into());
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_generated_file_knows_whether_it_was_edited() {
        let file = stamped("name: shop\nservices: {}\n");
        assert_eq!(unedited(&file), Some(true));
        assert_eq!(unedited(&file.replace("shop", "store")), Some(false));
        assert_eq!(unedited("name: shop\n"), None, "a file marlin didn't write counts as edited");
    }

    #[test]
    fn a_service_added_later_reaches_the_dev_settings_without_changing_yours() {
        let root = std::env::temp_dir().join(format!("marlin-deploy-dev-settings-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        std::fs::write(root.join("build.gradle.kts"), "dependencies {\n    implementation(\"org.postgresql:postgresql\")\n}\n").unwrap();
        std::fs::write(root.join(".env.example"), "DB_URL=x\nDB_USER=x\nDB_PASSWORD=x\n").unwrap();
        let project = Project::load(&root).unwrap();
        add(&project, "kubernetes", false, false).unwrap();
        let settings = root.join("k8s/overlays/dev/secrets.env");
        let mine = std::fs::read_to_string(&settings).unwrap().replace("DB_PASSWORD=postgres", "DB_PASSWORD=mine");
        std::fs::write(&settings, &mine).unwrap();

        std::fs::write(root.join("build.gradle.kts"),
            "dependencies {\n    implementation(\"org.postgresql:postgresql\")\n    implementation(\"dev.blackmarlin:marlin-redis\")\n}\n").unwrap();
        std::fs::write(root.join(".env.example"), "DB_URL=x\nDB_USER=x\nDB_PASSWORD=x\nREDIS_URL=x\nREDIS_PASSWORD=\n").unwrap();
        let project = Project::load(&root).unwrap();
        let out = add(&project, "kubernetes", false, false).unwrap();
        let after = std::fs::read_to_string(&settings).unwrap();
        assert!(after.starts_with(&mine), "{after}");
        assert!(after.contains("\nREDIS_URL=redis://redis:6379\n"), "{after}");
        assert!(out.text.contains("Added REDIS_URL, REDIS_PASSWORD to k8s/overlays/dev/secrets.env"), "{}", out.text);
        let again = add(&project, "kubernetes", false, false).unwrap();
        assert!(!again.text.contains("to k8s/overlays/dev/secrets.env"), "{}", again.text);
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn prometheus_scrapes_apps_with_marlin_ops() {
        let root = std::env::temp_dir().join(format!("marlin-deploy-ops-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        std::fs::write(root.join("build.gradle.kts"), "dependencies {\n}\n").unwrap();
        let project = Project::load(&root).unwrap();
        let deployment = |p: &Project| kubernetes(p).into_iter().find(|(f, _)| f.ends_with("base/deployment.yaml")).unwrap().1;
        assert!(!deployment(&project).contains("prometheus.io"));
        assert_eq!(hint_after_capability(&project, "ops"), None, "no k8s files yet");

        std::fs::write(root.join("build.gradle.kts"), "dependencies {\n    implementation(\"dev.blackmarlin:marlin-ops\") // marlin:ops\n}\n").unwrap();
        let with_ops = deployment(&project);
        assert!(with_ops.contains("  template:\n    metadata:\n      labels:\n        app.kubernetes.io/name: shop\n      # Prometheus"), "{with_ops}");
        assert!(with_ops.contains("        prometheus.io/path: /_marlin/ops/metrics\n        prometheus.io/port: \"6275\"\n    spec:\n"), "{with_ops}");
        std::fs::create_dir_all(root.join("k8s/base")).unwrap();
        std::fs::write(root.join("k8s/base/deployment.yaml"), "").unwrap();
        assert!(hint_after_capability(&project, "ops").unwrap().contains("marlin add kubernetes"));
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn the_kubernetes_service_speaks_http2_to_apps_with_marlin_grpc() {
        let root = std::env::temp_dir().join(format!("marlin-deploy-grpc-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        std::fs::write(root.join("build.gradle.kts"), "dependencies {\n}\n").unwrap();
        let project = Project::load(&root).unwrap();
        let service = |p: &Project| kubernetes(p).into_iter().find(|(f, _)| f.ends_with("base/service.yaml")).unwrap().1;
        assert!(!service(&project).contains("appProtocol"));
        assert_eq!(hint_after_capability(&project, "grpc"), None, "no k8s files yet");

        std::fs::write(root.join("build.gradle.kts"), "dependencies {\n    implementation(\"dev.blackmarlin:marlin-grpc\") // marlin:grpc\n}\n").unwrap();
        let with_grpc = service(&project);
        assert!(with_grpc.contains("      targetPort: http\n      # gRPC and HTTP share the port"), "{with_grpc}");
        assert!(with_grpc.ends_with("      appProtocol: kubernetes.io/h2c\n"), "{with_grpc}");
        std::fs::create_dir_all(root.join("k8s/base")).unwrap();
        std::fs::write(root.join("k8s/base/service.yaml"), "").unwrap();
        assert!(hint_after_capability(&project, "grpc").unwrap().contains("marlin add kubernetes"));
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn compose_runs_consul_for_apps_with_marlin_consul() {
        let root = std::env::temp_dir().join(format!("marlin-deploy-consul-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        std::fs::write(root.join("build.gradle.kts"),
            "dependencies {\n    implementation(\"dev.blackmarlin:marlin-consul\") // marlin:consul\n}\n").unwrap();
        let project = Project::load(&root).unwrap();
        let found = services(&project);
        let file = compose(&project, &found);
        assert!(file.contains("      CONSUL_URL: http://consul:8500\n"), "{file}");
        assert!(file.contains("  consul:\n    image: hashicorp/consul:1.22\n    command: agent -dev -client 0.0.0.0\n"), "{file}");
        assert!(file.contains("# APP_PORT and CONSUL_PORT there."), "{file}");
        assert!(!file.contains("volumes:"), "Consul keeps nothing: {file}");
        let dev = kubernetes(&project).into_iter().find(|(f, _)| f.ends_with("overlays/dev/kustomization.yaml")).unwrap().1;
        assert!(!dev.contains("consul.yaml"), "{dev}");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn compose_and_kubernetes_run_kafka_for_apps_with_marlin_kafka() {
        let root = std::env::temp_dir().join(format!("marlin-deploy-kafka-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("build.gradle.kts"),
            "dependencies {\n    implementation(\"dev.blackmarlin:marlin-kafka\")\n}\n").unwrap();
        std::fs::write(root.join(".env.example"), "KAFKA_BOOTSTRAP_SERVERS=localhost:9092\n").unwrap();
        std::fs::write(root.join("marlin.yml"), "name: orders\nbase-package: com.acme.orders\n").unwrap();
        let project = Project::load(&root).unwrap();
        let file = compose(&project, &services(&project));
        assert!(file.contains("      KAFKA_BOOTSTRAP_SERVERS: kafka:29092\n"), "{file}");
        assert!(file.contains("    command: [\"--marlin.kafka.create-topics=true\"]\n"), "{file}");
        assert!(file.contains("  kafka:\n    image: apache/kafka-native:4.4.0\n"), "{file}");
        assert!(file.contains("EXTERNAL://localhost:${KAFKA_PORT:-9092}"), "{file}");
        assert!(file.contains("      kafka:\n        condition: service_healthy\n"), "{file}");
        assert!(!file.contains("\nvolumes:"), "the broker keeps nothing on disk: {file}");
        let files = kubernetes(&project);
        let find = |end: &str| files.iter().find(|(p, _)| p.ends_with(end)).map(|(_, c)| c.clone()).unwrap();
        let dev = find("overlays/dev/kustomization.yaml");
        assert!(dev.contains("  - kafka.yaml\n"), "{dev}");
        assert!(dev.contains("value: [\"--marlin.kafka.create-topics=true\"]"), "{dev}");
        assert!(find("overlays/dev/kafka.yaml").contains("enableServiceLinks: false"));
        assert!(find("overlays/dev/secrets.env.example").contains("KAFKA_BOOTSTRAP_SERVERS=kafka:9092\n"));
        assert!(find("overlays/prod/secrets.env.example").contains("KAFKA_BOOTSTRAP_SERVERS=\n"));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn compose_and_kubernetes_run_a_mongo_replica_set_for_apps_with_marlin_mongo() {
        let root = std::env::temp_dir().join(format!("marlin-deploy-mongo-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        std::fs::write(
            root.join("build.gradle.kts"),
            "dependencies {\n    implementation(\"dev.blackmarlin:marlin-mongo\") // marlin:mongo\n}\n",
        )
        .unwrap();
        std::fs::write(root.join(".env.example"), "MONGO_URL=mongodb://localhost:27017/?directConnection=true\nMONGO_DATABASE=shop\n").unwrap();
        let project = Project::load(&root).unwrap();
        let file = compose(&project, &services(&project));
        assert!(file.contains("MONGO_URL: mongodb://mongo:27017/?replicaSet=rs0\n"), "{file}");
        assert!(file.contains(&format!("image: {MONGO_IMAGE}")), "{file}");
        assert!(file.contains("--replSet"), "{file}");
        assert!(file.contains("mongo-data:/data/db"), "{file}");
        assert!(file.contains("mongo:\n        condition: service_healthy"), "{file}");
        let files = kubernetes(&project);
        let dev = files.iter().find(|(path, _)| path.ends_with("overlays/dev/kustomization.yaml")).unwrap().1.clone();
        assert!(dev.contains("  - mongo.yaml\n"), "{dev}");
        let mongo = files.iter().find(|(path, _)| path.ends_with("overlays/dev/mongo.yaml")).unwrap().1.clone();
        assert!(mongo.contains("--replSet"), "{mongo}");
        let secrets = files.iter().find(|(path, _)| path.ends_with("overlays/dev/secrets.env.example")).unwrap().1.clone();
        assert!(secrets.contains("MONGO_URL=mongodb://mongo:27017/?replicaSet=rs0\n"), "{secrets}");
        std::fs::remove_dir_all(&root).unwrap();
    }

}
