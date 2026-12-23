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
//! In a workspace (ADR 0056), Docker and Kubernetes files go in each app's folder, and one
//! pipeline at the root builds everything and publishes an image for each app with a Dockerfile.
//!
//! Every file ends with a `marlin:generated <hash>` line. Running the command again replaces a
//! file only while that hash still matches, so files you've edited are kept unless `--force`.

use std::path::{Path, PathBuf};

use anyhow::{bail, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

/// The names `marlin add` hands to this module.
pub const TARGETS: [&str; 6] = ["docker", "github-actions", "gitlab-ci", "kubernetes", "k8s", "publish"];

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
    if target == "publish" {
        return crate::workspace::publish(project, dry_run);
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
    if matches!(target, "kubernetes" | "k8s") {
        ignore(project, "k8s/overlays/*/secrets.env", dry_run, &mut report)?;
    }
    // A new Dockerfile joins the workspace's pipeline, which publishes an image per app.
    let mut pipeline = Report::default();
    if let (Some(root), "docker") = (&project.workspace, target) {
        refresh_pipelines(root, force, dry_run, &mut pipeline)?;
    }
    let found = services(project);
    let next = match target {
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
        "kubernetes" | "k8s" => format!(
            "marlin build && docker build -t {} . && kubectl apply -k k8s/overlays/dev. For production, fill \
             k8s/overlays/prod/secrets.env (it's git-ignored) and set the image in k8s/overlays/prod/kustomization.yaml.",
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
    for f in &pipeline.written {
        text.push_str(&format!("{} the workspace's {f}: it publishes this app's image too\n", if dry_run { "Would update" } else { "Updated" }));
    }
    for f in &pipeline.kept {
        text.push_str(&format!("Kept the workspace's {f}: it has your edits. Add {} to its list of apps yourself.\n", name(project)));
    }
    text.push_str(&format!("Next: {next}\n"));
    Ok(Output::new(
        json!({ "target": target, "dryRun": dry_run, "written": report.written, "unchanged": report.unchanged,
                "kept": report.kept, "services": found.iter().map(|s| s.name).collect::<Vec<_>>(), "next": next,
                "workspacePipeline": pipeline.written }),
        text,
    ))
}

/// `marlin add <target>` at a workspace's root: one pipeline for the whole workspace, Docker or
/// Kubernetes files in each app, or publishing in each library.
pub fn add_to_workspace(root: &Path, target: &str, force: bool, dry_run: bool) -> Result<Output> {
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
        let out = add(&project, target, force, dry_run).map_err(|e| anyhow::anyhow!("{label}: {e:#}"))?;
        let body: Vec<String> = out.text.lines().map(|l| format!("  {l}")).collect();
        texts.push(format!("{label}:\n{}", body.join("\n")));
        results.push(json!({ "project": label, "result": out.json }));
    }
    Ok(Output::new(serde_json::Value::Array(results), texts.join("\n\n") + "\n"))
}

/// The apps in a workspace with a Dockerfile, whose images the workspace's pipeline publishes.
fn imaged_apps(root: &Path) -> Vec<String> {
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
fn refresh_pipelines(root: &Path, force: bool, dry_run: bool, report: &mut Report) -> Result<()> {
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
    if compose_file.exists() {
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
        let mut stack = vec![k8s];
        while let Some(dir) = stack.pop() {
            let Ok(entries) = std::fs::read_dir(&dir) else { continue };
            for e in entries.flatten() {
                let path = e.path();
                if path.is_dir() {
                    stack.push(path);
                } else if !files.iter().any(|(p, _)| *p == path)
                    && std::fs::read_to_string(&path).is_ok_and(|t| unedited(&t) == Some(true))
                {
                    std::fs::remove_file(&path)?;
                    deleted.push(project.relative(&path));
                }
            }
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
    Ok(text)
}

/// What `marlin new` writes: a Dockerfile, and a pipeline when asked for. Services come later,
/// with `marlin add docker`.
pub fn for_new(project: &Project, docker: bool, ci: &str) -> Result<Vec<String>> {
    if !["none", "", "github", "github-actions", "gitlab", "gitlab-ci"].contains(&ci) {
        bail!("unknown CI '{ci}'. Use github, gitlab or none.");
    }
    let mut report = Report::default();
    if docker {
        for (path, content) in self::docker(project, false) {
            write_generated(&project.root, &path, &content, false, false, &mut report)?;
        }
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
        let has_file = project.root.join(file).exists() || (file == "compose.yaml" && project.root.join("Dockerfile").exists());
        if has_file {
            stale.push(command);
        }
    }
    (!stale.is_empty()).then(|| format!("Run `{}` to add {capability} to the deployment files.", stale.join("` and `")))
}

// ---------------------------------------------------------------------------------------------
// Docker

fn name(project: &Project) -> String {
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
    if with_compose && !found.is_empty() {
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
USER 10001

# Containers run the prod profile; its settings come from environment variables (see .env.example).
ENV MARLIN_PROFILE=prod \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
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
    if uses(found, "postgres") {
        s.push_str(&format!(
            "\n  postgres:\n    image: {POSTGRES_IMAGE}\n    environment:\n      POSTGRES_DB: {db}\n      \
             POSTGRES_USER: ${{DB_USER:-postgres}}\n      POSTGRES_PASSWORD: ${{DB_PASSWORD:-postgres}}\n    ports:\n      \
             - \"${{POSTGRES_PORT:-5432}}:5432\"\n    volumes:\n      - postgres-data:/var/lib/postgresql/data\n    \
             healthcheck:\n      test: [\"CMD-SHELL\", \"pg_isready -U $${{POSTGRES_USER}} -d $${{POSTGRES_DB}}\"]\n      \
             interval: 2s\n      timeout: 5s\n      retries: 30\n"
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
// Kubernetes

fn kubernetes(project: &Project) -> Vec<(PathBuf, String)> {
    let n = name(project);
    let db = db_name(project);
    let found = services(project);
    let k8s = project.root.join("k8s");
    let mut files = Vec::new();

    files.push((k8s.join("base/kustomization.yaml"), format!(
        "# The app, the same in every environment. The overlays add what differs: k8s/overlays/dev runs\n\
         # the services it needs in the cluster, k8s/overlays/prod expects them from outside.\n\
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

    let mut dev = format!(
        "# For a development cluster (kind, minikube, Docker Desktop): one replica, and the services\n\
         # the app uses running next to it.\n#\n#   marlin build && docker build -t {n} . && kubectl apply -k k8s/overlays/dev\n#\n\
         # Settings come from secrets.env next to this file (git-ignored; secrets.env.example lists them).\n\
         apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../../base\n"
    );
    // Consul isn't run here: in Kubernetes, clients find services by their DNS names, and a
    // cluster that uses Consul installs it with its Helm chart.
    for service in found.iter().filter(|s| s.name != "consul") {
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
    if uses(&found, "postgres") {
        files.push((k8s.join("overlays/dev/postgres.yaml"), POSTGRES_K8S.replace("{{name}}", &n).replace("{{db}}", &db)
            .replace("{{image}}", POSTGRES_IMAGE)));
    }
    if uses(&found, "redis") {
        files.push((k8s.join("overlays/dev/redis.yaml"), REDIS_K8S.replace("{{image}}", REDIS_IMAGE)));
    }
    if uses(&found, "kafka") {
        files.push((k8s.join("overlays/dev/kafka.yaml"), KAFKA_K8S.replace("{{image}}", KAFKA_IMAGE)));
    }
    if uses(&found, "mongo") {
        files.push((k8s.join("overlays/dev/mongo.yaml"), MONGO_K8S.replace("{{image}}", MONGO_IMAGE)));
    }

    files.push((k8s.join("overlays/prod/kustomization.yaml"), format!(
        "# Production: two replicas or more, kept available during node maintenance. Postgres, Redis, Kafka\n\
         # and other services are your managed ones; their URLs and passwords go in secrets.env next to this\n\
         # file, which is git-ignored (secrets.env.example lists the keys). Point images: at your registry.\n#\n\
         #   kubectl apply -k k8s/overlays/prod\n\
         apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../../base\n  \
         - pod-disruption-budget.yaml\nsecretGenerator:\n  - name: {n}-secrets\n    envs:\n      - secrets.env\n\
         images:\n  - name: {n}\n    newName: registry.example.com/{n}\n    newTag: \"0.1.0\"\n"
    )));
    files.push((k8s.join("overlays/prod/pod-disruption-budget.yaml"), format!(
        "apiVersion: policy/v1\nkind: PodDisruptionBudget\nmetadata:\n  name: {n}\nspec:\n  minAvailable: 1\n  selector:\n    \
         matchLabels:\n      app.kubernetes.io/name: {n}\n"
    )));
    let prod_values: Vec<(String, String)> = keys.iter().map(|k| (k.clone(), String::new())).collect();
    files.push((k8s.join("overlays/prod/secrets.env.example"), secrets_env(&prod_values, false)));
    files
}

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

fn github_actions(project: &Project) -> (PathBuf, String) {
    let n = name(project);
    let mut s = GITHUB_ACTIONS
        .replace("{{about}}", "Builds and tests every push and pull request; on main, also publishes the image to GitHub's\n# container registry (ghcr.io) when the project has a Dockerfile.")
        .replace("{{reports}}", "build/reports/tests/")
        .replace("{{distribution}}", &format!("build/install/{n}/"));
    if project.root.join("Dockerfile").exists() {
        s.push_str(&GITHUB_IMAGE_JOB.replace("{{name}}", &n));
    }
    (project.root.join(".github/workflows/ci.yml"), s)
}

/// The workspace's pipeline (ADR 0056): one build for every app and library, then an image for
/// each app in `apps`.
fn workspace_pipeline(root: &Path, target: &str, apps: &[String]) -> (PathBuf, String) {
    if target == "github-actions" {
        let mut s = GITHUB_ACTIONS
            .replace("{{about}}", "Builds and tests the workspace on every push and pull request; on main, also publishes an\n# image to GitHub's container registry (ghcr.io) for each app with a Dockerfile.")
            .replace("{{reports}}", "\"**/build/reports/tests/\"")
            // settings.gradle.kts keeps the artifact's paths starting at the workspace's root.
            .replace("{{distribution}}", "|\n            settings.gradle.kts\n            apps/*/build/install/");
        if !apps.is_empty() {
            s.push_str(&GITHUB_IMAGES_JOB.replace("{{apps}}", &apps.join(", ")));
        }
        (root.join(".github/workflows/ci.yml"), s)
    } else {
        let mut s = GITLAB_CI
            .replace("{{about}}", "Builds and tests the workspace on every push and merge request; on the default branch, also\n# publishes an image to the project's container registry for each app with a Dockerfile.")
            .replace("{{artifacts}}", "[apps/*/build/install/, \"**/build/reports/tests/\"]");
        if !apps.is_empty() {
            s.push_str(&GITLAB_IMAGES_JOB.replace("{{apps}}", &apps.join(", ")));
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

fn gitlab_ci(project: &Project) -> (PathBuf, String) {
    let n = name(project);
    let mut s = GITLAB_CI
        .replace("{{about}}", "Builds and tests every push and merge request; on the default branch, also publishes the image\n# to the project's container registry when the project has a Dockerfile.")
        .replace("{{artifacts}}", &format!("[build/install/{n}/, build/reports/tests/]"));
    if project.root.join("Dockerfile").exists() {
        s.push_str(&GITLAB_IMAGE_JOB.replace("{{name}}", &n));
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
struct Report {
    written: Vec<String>,
    unchanged: Vec<String>,
    kept: Vec<String>,
}

impl Report {
    fn text(&self, dry_run: bool) -> String {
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
fn stamped(content: &str) -> String {
    format!("{}\n# {MARK}{} (rerun `marlin add` to update; edit and it's kept)\n", content.trim_end(), hash(content.trim_end()))
}

/// The generated part of `existing`, if it still matches its recorded hash.
fn unedited(existing: &str) -> Option<bool> {
    let trimmed = existing.trim_end();
    let (body, last) = trimmed.rsplit_once('\n')?;
    let recorded = last.split(MARK).nth(1)?.split_whitespace().next()?;
    Some(recorded == hash(body.trim_end()))
}

fn write_generated(root: &Path, path: &Path, content: &str, force: bool, dry_run: bool, report: &mut Report) -> Result<()> {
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
