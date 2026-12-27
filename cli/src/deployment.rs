//! `marlin add deployment` and `marlin remove deployment` (ADR 0068): the pipeline deploys an
//! environment per branch (develop to dev, staging to staging, main to prod), or with `--flow
//! trunk` main to staging and `v*` tags to prod, through `k8s/deploy.sh`.
//!
//! What it writes is what's missing of the Dockerfile and the Kubernetes files (`deploy.rs`),
//! `deploy: kubernetes` in marlin.yml, the script, and deploy jobs in the pipeline. In a workspace,
//! `deploy:` and the script are the workspace's, and its one pipeline deploys every app with a
//! Dockerfile and a staging overlay.

use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use anyhow::{bail, Result};
use serde_json::json;

use crate::deploy::{self, Report};
use crate::output::Output;
use crate::project::{Project, PROJECT_FILE};

const KEY: &str = "deploy";
const FLOW_KEY: &str = "deploy-flow";
const BRANCHES_KEY: &str = "deploy-branches";
const COMMENT: &str = "# How the pipeline deploys (ADR 0068); `marlin remove deployment` stops it.";
const BRANCHES_COMMENT: &str = "# The branch each environment follows: dev, staging, prod. Merging into one deploys it.";
const TRUNK_COMMENT: &str = "# A push to main deploys staging; a v* tag deploys the same image to prod.";

/// How the pipeline moves an image to production.
#[derive(Clone, Debug, PartialEq)]
pub enum Flow {
    /// An environment per branch, each merge deploying the next (the default).
    Branches(Branches),
    /// main deploys staging, a `v*` tag deploys prod.
    Trunk,
}

/// The branches dev, staging and prod follow.
#[derive(Clone, Debug, PartialEq)]
pub struct Branches {
    pub dev: String,
    pub staging: String,
    pub prod: String,
}

impl Default for Branches {
    fn default() -> Self {
        Branches { dev: "develop".into(), staging: "staging".into(), prod: "main".into() }
    }
}

impl Branches {
    fn all(&self) -> [&str; 3] {
        [&self.dev, &self.staging, &self.prod]
    }

    /// The branch `env` follows.
    fn of(&self, env: &str) -> &str {
        match env {
            "dev" => &self.dev,
            "staging" => &self.staging,
            _ => &self.prod,
        }
    }
}

/// `marlin add deployment --flow ... --dev-branch ... --staging-branch ... --prod-branch ...`.
#[derive(Clone, Debug, Default)]
pub struct Options {
    pub flow: Option<String>,
    pub dev_branch: Option<String>,
    pub staging_branch: Option<String>,
    pub prod_branch: Option<String>,
}

impl Options {
    pub fn given(&self) -> bool {
        self.flow.is_some() || self.dev_branch.is_some() || self.staging_branch.is_some() || self.prod_branch.is_some()
    }
}

static OPTIONS: OnceLock<Options> = OnceLock::new();

/// This run's flags, checked; they apply to every app and pipeline it writes.
pub fn use_options(options: Options) -> Result<()> {
    if let Some(flow) = options.flow.as_deref() {
        if !matches!(flow, "branches" | "trunk") {
            bail!("unknown --flow '{flow}'. Use branches (an environment per branch, the default) or trunk (main to staging, v* tags to prod).");
        }
        if flow == "trunk" && (options.dev_branch.is_some() || options.staging_branch.is_some() || options.prod_branch.is_some()) {
            bail!("--flow trunk deploys main and v* tags, so it takes no branch names. Leave out --dev-branch, --staging-branch and --prod-branch, or use --flow branches.");
        }
    }
    for (flag, branch) in [("--dev-branch", &options.dev_branch), ("--staging-branch", &options.staging_branch), ("--prod-branch", &options.prod_branch)] {
        if let Some(branch) = branch {
            check_branch(flag, branch)?;
        }
    }
    let _ = OPTIONS.set(options);
    Ok(())
}

/// Branch names become image tags too, so they keep to the characters both allow.
fn check_branch(what: &str, branch: &str) -> Result<()> {
    let valid = !branch.is_empty()
        && branch.len() <= 100
        && !branch.starts_with(['.', '-'])
        && branch.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'));
    if !valid {
        bail!(
            "{what} '{branch}' can't be used: a deployed branch's name is also an image tag, so it takes letters, digits, '.', '_' \
             and '-' (no '/'), and doesn't start with '.' or '-'. Name the branch like develop, staging or release."
        );
    }
    Ok(())
}

/// The flow recorded in the marlin.yml in `dir`, with this run's flags over it.
pub fn flow(dir: &Path) -> Flow {
    let text = std::fs::read_to_string(dir.join(PROJECT_FILE)).unwrap_or_default();
    let values = crate::yaml::flatten(&text);
    let options = OPTIONS.get().cloned().unwrap_or_default();
    let trunk = match options.flow.as_deref() {
        Some(flow) => flow == "trunk",
        None => !options.given() && values.get(FLOW_KEY).is_some_and(|v| v == "trunk"),
    };
    if trunk {
        return Flow::Trunk;
    }
    let recorded: Vec<String> = values.get(BRANCHES_KEY).map(|v| v.split_whitespace().map(str::to_string).collect()).unwrap_or_default();
    let mut branches = match recorded.as_slice() {
        [dev, staging, prod] => Branches { dev: dev.clone(), staging: staging.clone(), prod: prod.clone() },
        // Nothing recorded yet: prod follows main, or master in a repository that has no main.
        _ => {
            let has = |branch: &str| {
                std::process::Command::new("git")
                    .args(["rev-parse", "--verify", "--quiet", &format!("refs/heads/{branch}")])
                    .current_dir(dir)
                    .output()
                    .is_ok_and(|o| o.status.success())
            };
            let mut branches = Branches::default();
            if options.prod_branch.is_none() && !has("main") && has("master") {
                branches.prod = "master".into();
            }
            branches
        }
    };
    if let Some(b) = options.dev_branch {
        branches.dev = b;
    }
    if let Some(b) = options.staging_branch {
        branches.staging = b;
    }
    if let Some(b) = options.prod_branch {
        branches.prod = b;
    }
    Flow::Branches(branches)
}

/// The flow for `dir`, refused when two environments would follow one branch.
fn checked_flow(dir: &Path) -> Result<Flow> {
    let flow = flow(dir);
    if let Flow::Branches(b) = &flow {
        for branch in b.all() {
            check_branch(&format!("The branch {branch} in {BRANCHES_KEY}"), branch)?;
        }
        if b.dev == b.staging || b.staging == b.prod || b.dev == b.prod {
            bail!(
                "dev, staging and prod each follow their own branch, but they'd share one ({} {} {}). Pass \
                 --dev-branch, --staging-branch and --prod-branch with three names.",
                b.dev,
                b.staging,
                b.prod
            );
        }
    }
    Ok(flow)
}

/// Whether the marlin.yml in `dir` says the pipeline deploys.
pub fn is_on(dir: &Path) -> bool {
    let text = std::fs::read_to_string(dir.join(PROJECT_FILE)).unwrap_or_default();
    crate::yaml::flatten(&text).get(KEY).is_some_and(|v| v == "kubernetes")
}

/// Whether an app outside a workspace is deployed by its own pipeline.
pub fn deploys_app(project: &Project) -> bool {
    project.workspace.is_none() && is_on(&project.root) && project.root.join("k8s/overlays/staging/kustomization.yaml").is_file()
}

/// The workspace's apps its pipeline deploys: those with an image and a staging overlay.
pub fn deployed_apps(root: &Path) -> Vec<String> {
    deploy::imaged_apps(root)
        .into_iter()
        .filter(|app| root.join("apps").join(app).join("k8s/overlays/staging/kustomization.yaml").is_file())
        .collect()
}

/// The apps of a pipeline's deploy jobs.
pub enum Deployed {
    App(String),
    Workspace(Vec<String>),
}

/// `marlin remove docker | kubernetes | <pipeline>` while the pipeline deploys with them.
pub fn check_still_needed(dir: &Path, target: &str) -> Result<()> {
    if !is_on(dir) {
        return Ok(());
    }
    let other_pipeline = match target {
        "github-actions" => dir.join(".gitlab-ci.yml").is_file(),
        "gitlab-ci" => dir.join(".github/workflows/ci.yml").is_file(),
        _ => false,
    };
    if matches!(target, "docker" | "kubernetes" | "k8s" | "github-actions" | "gitlab-ci") && !other_pipeline {
        bail!(
            "the pipeline deploys with these files (`deploy: kubernetes` in marlin.yml). Run `marlin remove deployment` \
             first, then `marlin remove {target}`."
        );
    }
    Ok(())
}

/// Sets `deploy: kubernetes` and the flow in the marlin.yml in `dir` (`Some`), or clears them
/// (`None`). Returns whether it changed.
fn set(dir: &Path, flow: Option<&Flow>, dry_run: bool) -> Result<bool> {
    let path = dir.join(PROJECT_FILE);
    let text = std::fs::read_to_string(&path)?;
    let ours = |l: &&str| {
        [COMMENT, BRANCHES_COMMENT, TRUNK_COMMENT].contains(l)
            || [KEY, FLOW_KEY, BRANCHES_KEY].iter().any(|k| l.starts_with(&format!("{k}:")))
    };
    let kept: Vec<&str> = text.lines().filter(|l| !ours(l)).collect();
    let kept = kept.join("\n");
    let new = match flow {
        Some(flow) => {
            let lines = match flow {
                Flow::Trunk => format!("{TRUNK_COMMENT}\n{FLOW_KEY}: trunk\n"),
                Flow::Branches(b) => format!("{BRANCHES_COMMENT}\n{BRANCHES_KEY}: {} {} {}\n", b.dev, b.staging, b.prod),
            };
            format!("{}\n\n{COMMENT}\n{KEY}: kubernetes\n{lines}", kept.trim_end())
        }
        None => format!("{}\n", kept.trim_end()),
    };
    if new == text || (flow.is_none() && !is_on(dir)) {
        return Ok(false);
    }
    if !dry_run {
        std::fs::write(&path, new)?;
    }
    Ok(true)
}

/// `marlin add deployment` in an app. In a workspace, the app gets its files and the workspace's
/// pipeline deploys it too.
pub fn add_to_app(project: &Project, force: bool, dry_run: bool) -> Result<Output> {
    if project.library {
        bail!("{} is a library: apps that use it are what's deployed. Run `marlin add deployment` in an app's folder.", project.name);
    }
    let mut text = app_files(project, force, dry_run, true)?;
    let (dir, apps) = match &project.workspace {
        Some(root) => (root.clone(), None),
        None => (project.root.clone(), Some(Deployed::App(deploy::name(project)))),
    };
    let (rest, json) = pipeline_part(&dir, apps, force, dry_run)?;
    text.push_str(&rest);
    Ok(Output::new(json, text))
}

/// `marlin add deployment` at a workspace's root: every app, then the workspace's pipeline.
pub fn add_to_workspace(root: &Path, force: bool, dry_run: bool) -> Result<Output> {
    let apps = crate::workspace::projects(root, "apps");
    if apps.is_empty() {
        bail!("the workspace has no apps yet. Add one with `marlin g app <name>`, then run `marlin add deployment` again.");
    }
    let mut text = String::new();
    let new_images = apps.iter().any(|dir| !dir.join("Dockerfile").is_file());
    for dir in apps {
        let label = format!("apps/{}", dir.file_name().unwrap_or_default().to_string_lossy());
        let project = Project::load(&dir)?;
        let body = app_files(&project, force, dry_run, false).map_err(|e| anyhow::anyhow!("{label}: {e:#}"))?;
        let body: Vec<String> = body.lines().map(|l| format!("  {l}")).collect();
        text.push_str(&format!("{label}:\n{}\n\n", body.join("\n")));
    }
    let mut report = Report::default();
    let mut deleted = Vec::new();
    deploy::refresh_workspace_k8s(root, force, dry_run, &mut report, &mut deleted)?;
    let mut done = deploy::workspace_k8s_text(&report, &deleted, dry_run);
    if new_images {
        let mut report = Report::default();
        let mut deleted = Vec::new();
        deploy::refresh_workspace_compose(root, force, dry_run, &mut report, &mut deleted)?;
        done.push_str(&deploy::workspace_compose_text(&report, &deleted, dry_run));
    }
    let (rest, json) = pipeline_part(root, None, force, dry_run)?;
    let rest = done + &rest;
    text.push_str("The workspace:\n");
    text.push_str(&rest.lines().map(|l| format!("  {l}")).collect::<Vec<_>>().join("\n"));
    text.push('\n');
    Ok(Output::new(json, text))
}

/// The Dockerfile when it's missing, compose.yaml for the app's services, and the Kubernetes
/// files, written or brought up to date (files you've edited are kept). The lines of each step that matter here: what was
/// written, deleted or kept.
fn app_files(project: &Project, force: bool, dry_run: bool, workspace_too: bool) -> Result<String> {
    let mut text = String::new();
    let wanted = |line: &&str| !line.starts_with("Next:") && !line.starts_with("Up to date:");
    if !project.root.join("Dockerfile").is_file() || deploy::has_compose_services(project) {
        let out = deploy::add_in(project, "docker", force, dry_run, workspace_too)?;
        text.extend(out.text.lines().filter(wanted).map(|l| format!("{l}\n")));
    }
    let out = deploy::add_in(project, "kubernetes", force, dry_run, workspace_too)?;
    text.extend(out.text.lines().filter(wanted).map(|l| format!("{l}\n")));
    if text.is_empty() {
        text.push_str("Up to date: the Dockerfile and k8s/\n");
    }
    Ok(text)
}

/// `deploy: kubernetes`, k8s/deploy.sh and the pipeline, in `dir` (the app's, or the workspace's).
fn pipeline_part(dir: &Path, app: Option<Deployed>, force: bool, dry_run: bool) -> Result<(String, serde_json::Value)> {
    let mut report = Report::default();
    let flow = checked_flow(dir)?;
    let was_on = is_on(dir);
    let changed = set(dir, Some(&flow), dry_run)?;
    deploy::write_generated(dir, &dir.join("k8s/deploy.sh"), DEPLOY_SH, force, dry_run, &mut report)?;
    let workspace = app.is_none();
    let mut pipelines = Vec::new();
    for (target, file) in [("github-actions", ".github/workflows/ci.yml"), ("gitlab-ci", ".gitlab-ci.yml")] {
        if dir.join(file).is_file() {
            pipelines.push(target);
        }
    }
    if pipelines.is_empty() {
        pipelines.push("github-actions");
    }
    for target in &pipelines {
        let (path, content) = pipeline(dir, target, workspace)?;
        deploy::write_generated(dir, &path, &content, force, dry_run, &mut report)?;
    }
    let mut text = String::new();
    if changed && !was_on {
        text.push_str(&format!("{} deploy: kubernetes to {PROJECT_FILE}\n", if dry_run { "Would add" } else { "Added" }));
    } else if changed {
        text.push_str(&format!("{} how the pipeline deploys in {PROJECT_FILE}\n", if dry_run { "Would update" } else { "Updated" }));
    }
    let verb = if dry_run { "Would write" } else { "Wrote" };
    for f in &report.written {
        text.push_str(&format!("{verb} {f}\n"));
    }
    for f in &report.unchanged {
        text.push_str(&format!("Up to date: {f}\n"));
    }
    for f in &report.kept {
        text.push_str(&format!("Kept {f}: it has your edits. Rerun with --force to replace it, or add the deploy jobs yourself.\n"));
    }
    let apps = if workspace { deployed_apps(dir) } else { Vec::new() };
    let secrets = if workspace {
        apps.iter().map(|a| secret_name(a)).collect::<Vec<_>>().join(", ")
    } else {
        "APP_SECRETS".to_string()
    };
    let (on_github, on_gitlab) = match &flow {
        Flow::Trunk => (
            format!(
                "in Settings > Environments, create staging and prod, and give each the secrets KUBE_CONFIG (a kubeconfig that \
                 may deploy) and {secrets} (the lines of k8s/overlays/<env>/secrets.env.example, filled in); add required \
                 reviewers to prod. A push to main then deploys to staging; a v* tag deploys the same image to prod. The cluster \
                 pulls from ghcr.io: make the package public, or give the cluster an image pull secret."
            ),
            format!(
                "in Settings > CI/CD > Variables, add KUBE_CONFIG (a kubeconfig that may deploy) and {secrets} (the lines of \
                 k8s/overlays/<env>/secrets.env.example, filled in) as File variables, once scoped to staging and once to prod. \
                 The default branch then deploys to staging; a v* tag deploys the same image to prod when someone starts the job."
            ),
        ),
        Flow::Branches(b) => (
            format!(
                "in Settings > Environments, create dev, staging and prod. Give each the secret KUBE_CONFIG (a kubeconfig that \
                 may deploy there), and staging and prod also {secrets} (the lines of k8s/overlays/<env>/secrets.env.example, \
                 filled in; dev uses its example's values unless you set it); add required reviewers to prod. Then merging into \
                 {dev} deploys dev, {dev} into {staging} deploys staging, and {staging} into {prod} deploys prod. The cluster \
                 pulls from ghcr.io: make the package public, or give the cluster an image pull secret.",
                dev = b.dev,
                staging = b.staging,
                prod = b.prod
            ),
            format!(
                "in Settings > CI/CD > Variables, add KUBE_CONFIG (a kubeconfig that may deploy) as a File variable scoped to \
                 each of dev, staging and prod, and {secrets} (the lines of k8s/overlays/<env>/secrets.env.example, filled in) \
                 scoped to staging and to prod. Then merging into {dev} deploys dev, {dev} into {staging} deploys staging, and \
                 {staging} into {prod} deploys prod when someone starts the job.",
                dev = b.dev,
                staging = b.staging,
                prod = b.prod
            ),
        ),
    };
    let next = match pipelines.as_slice() {
        ["gitlab-ci"] => on_gitlab,
        [_, _] => format!("on GitHub, {on_github} On GitLab, {on_gitlab}"),
        _ => on_github,
    };
    if let (Flow::Branches(b), false) = (&flow, dry_run) {
        text.push_str(&create_branches(dir, b));
    }
    text.push_str(&format!("Next: {next}\n"));
    Ok((
        text,
        json!({ "dryRun": dry_run, "deploy": "kubernetes", "written": report.written, "unchanged": report.unchanged,
                "kept": report.kept, "pipelines": pipelines, "apps": apps, "next": next }),
    ))
}

fn pipeline(dir: &Path, target: &str, workspace: bool) -> Result<(PathBuf, String)> {
    if workspace {
        return Ok(deploy::workspace_pipeline(dir, target, &deploy::imaged_apps(dir)));
    }
    let project = Project::load(dir)?;
    Ok(if target == "github-actions" { deploy::github_actions(&project) } else { deploy::gitlab_ci(&project) })
}

/// `marlin remove deployment` in an app outside a workspace.
pub fn remove_from_app(project: &Project, dry_run: bool) -> Result<Output> {
    if let Some(root) = &project.workspace {
        bail!(
            "the workspace's pipeline deploys its apps. Run `marlin remove deployment` at its root ({}) to stop it; to stop \
             deploying only {}, run `marlin remove kubernetes` here.",
            root.display(),
            project.name
        );
    }
    stop(&project.root, false, dry_run)
}

/// `marlin remove deployment` at a workspace's root.
pub fn remove_from_workspace(root: &Path, dry_run: bool) -> Result<Output> {
    stop(root, true, dry_run)
}

fn stop(dir: &Path, workspace: bool, dry_run: bool) -> Result<Output> {
    let changed = set(dir, None, dry_run)?;
    let mut report = Report::default();
    let mut deleted = Vec::new();
    deploy::remove_generated(dir, &dir.join("k8s/deploy.sh"), dry_run, &mut report, &mut deleted)?;
    let mut rewritten = Report::default();
    if !dry_run {
        for (target, file) in [("github-actions", ".github/workflows/ci.yml"), ("gitlab-ci", ".gitlab-ci.yml")] {
            if dir.join(file).is_file() {
                let (path, content) = pipeline(dir, target, workspace)?;
                deploy::write_generated(dir, &path, &content, false, false, &mut rewritten)?;
            }
        }
    }
    let mut text = String::new();
    if changed {
        text.push_str(&format!("{} deploy: kubernetes from {PROJECT_FILE}\n", if dry_run { "Would remove" } else { "Removed" }));
    }
    for f in &deleted {
        text.push_str(&format!("{} {f}\n", if dry_run { "Would delete" } else { "Deleted" }));
    }
    for f in &rewritten.written {
        text.push_str(&format!("Updated {f}: it builds and publishes images, and deploys nothing\n"));
    }
    for f in rewritten.kept.iter().chain(&report.kept) {
        text.push_str(&format!("Kept {f}: it has your edits, so take the deploy steps out yourself.\n"));
    }
    if text.is_empty() {
        text.push_str("The pipeline doesn't deploy; nothing to remove.\n");
    } else {
        text.push_str("The Dockerfile and k8s/ stay: `marlin remove docker` or `marlin remove kubernetes` removes them.\n");
    }
    Ok(Output::new(json!({ "dryRun": dry_run, "deleted": deleted, "updated": rewritten.written, "kept": rewritten.kept }), text))
}

/// `marlin new --deploy kubernetes`: the Kubernetes files, the script and `deploy:`, before the
/// pipeline is written.
pub fn for_new(project: &Project, report: &mut Report) -> Result<()> {
    set(&project.root, Some(&checked_flow(&project.root)?), false)?;
    let out = deploy::add_in(project, "kubernetes", false, false, true)?;
    report.written.extend(out.json["written"].as_array().into_iter().flatten().filter_map(|v| v.as_str().map(str::to_string)));
    deploy::write_generated(&project.root, &project.root.join("k8s/deploy.sh"), DEPLOY_SH, false, false, report)
}

/// Creates the dev and staging branches from the current commit when they're missing, in the git
/// repository at `dir`, and says how to publish them. It never pushes. A missing prod branch is
/// only named: it's usually the repository's main branch under another name.
fn create_branches(dir: &Path, b: &Branches) -> String {
    let git = |args: &[&str]| std::process::Command::new("git").args(args).current_dir(dir).output();
    let exists = |branch: &str| git(&["rev-parse", "--verify", "--quiet", &format!("refs/heads/{branch}")]).is_ok_and(|o| o.status.success());
    if !git(&["rev-parse", "--verify", "--quiet", "HEAD"]).is_ok_and(|o| o.status.success()) {
        return String::new();
    }
    let mut created = Vec::new();
    for branch in [&b.dev, &b.staging] {
        if !exists(branch) && git(&["branch", branch]).is_ok_and(|o| o.status.success()) {
            created.push(branch.as_str());
        }
    }
    let mut text = String::new();
    if !created.is_empty() {
        text.push_str(&format!(
            "Created the branch{} {} from the current commit. Publish {} with `git push -u origin {}`.\n",
            if created.len() > 1 { "es" } else { "" },
            created.join(" and "),
            if created.len() > 1 { "them" } else { "it" },
            created.join(" ")
        ));
    }
    if !exists(&b.prod) {
        text.push_str(&format!(
            "There's no branch {prod} here, which prod follows. If the main branch has another name, run `marlin add deployment \
             --prod-branch <name>`.\n",
            prod = b.prod
        ));
    }
    text
}

/// `ORDERS_SECRETS` for the app `orders`: the CI secret with its settings, in a workspace.
fn secret_name(app: &str) -> String {
    format!("{}_SECRETS", app.to_uppercase().replace('-', "_"))
}

/// The GitHub Actions workflow `s`, deploying the way `flow` says.
pub fn github(s: &str, deployed: &Deployed, flow: &Flow) -> String {
    match flow {
        Flow::Trunk => github_trunk(s, deployed),
        Flow::Branches(b) => github_branches(s, deployed, b),
    }
}

/// The GitLab pipeline `s`, deploying the way `flow` says.
pub fn gitlab(s: &str, deployed: &Deployed, flow: &Flow) -> String {
    match flow {
        Flow::Trunk => gitlab_trunk(s, deployed),
        Flow::Branches(b) => gitlab_branches(s, deployed, b),
    }
}

/// What each environment's deploy job says about itself, in the branch flow.
fn about(env: &str, b: &Branches) -> String {
    match env {
        "dev" => format!(
            "Merging into {} deploys dev: the app with the throwaway services of its dev overlay, in the\n  \
             # cluster. Settings are the dev overlay's secrets.env.example unless the dev environment sets them.",
            b.dev
        ),
        "staging" => format!("Merging {} into {} deploys staging, shaped like prod.", b.dev, b.staging),
        _ => format!(
            "Merging {} into {} deploys prod: the image staging ran when the source tree is the same.",
            b.staging, b.prod
        ),
    }
}

/// The image step that reuses the image of the same source tree, or builds it, in GitHub Actions.
fn github_reuse(image: &str, context: &str, prod: &str) -> String {
    format!(
        "      # An image is built once per source tree: a merge that changes nothing else reuses the image the\n      \
         # environment before ran, so prod gets what staging tested.\n      \
         - name: Reuse the image of this source tree\n        id: tree\n        run: |\n          \
         tree=$(git rev-parse 'HEAD^{{tree}}')\n          echo \"tree=$tree\" >> \"$GITHUB_OUTPUT\"\n          \
         if docker buildx imagetools inspect \"{image}:tree-$tree\" > /dev/null 2>&1; then\n            \
         docker buildx imagetools create --tag \"{image}:${{{{ github.sha }}}}\" --tag \"{image}:${{{{ github.ref_name }}}}\" \"{image}:tree-$tree\"\n            \
         echo \"reused=true\" >> \"$GITHUB_OUTPUT\"\n            \
         echo \"Reused the image built for this source tree.\"\n          \
         elif [ \"${{{{ github.ref_name }}}}\" = \"{prod}\" ]; then\n            \
         echo \"::warning::No image has this source tree, so prod gets a build staging didn't run.\"\n          \
         fi\n      \
         - uses: docker/build-push-action@v6\n        if: steps.tree.outputs.reused != 'true'\n        with:\n          \
         context: {context}\n          push: true\n          tags: |\n            \
         {image}:${{{{ github.sha }}}}\n            {image}:tree-${{{{ steps.tree.outputs.tree }}}}\n            \
         {image}:${{{{ github.ref_name }}}}\n"
    )
}

/// The GitHub Actions workflow `s` with an environment per branch: pushes to the three branches
/// build an image (or reuse one), and each branch's push deploys its environment.
fn github_branches(s: &str, deployed: &Deployed, b: &Branches) -> String {
    let single_build = "      - uses: docker/build-push-action@v6\n        with:\n          context: .\n          push: true\n          \
                        tags: |\n            ghcr.io/${{ github.repository }}:${{ github.sha }}\n            ghcr.io/${{ github.repository }}:latest\n";
    let workspace_build = "      - uses: docker/build-push-action@v6\n        with:\n          context: apps/${{ matrix.app }}\n          \
                           push: true\n          tags: |\n            ghcr.io/${{ github.repository }}/${{ matrix.app }}:${{ github.sha }}\n            \
                           ghcr.io/${{ github.repository }}/${{ matrix.app }}:latest\n";
    let mut s = s
        .replace("    branches: [main]\n", &format!("    branches: [{}]\n", b.all().join(", ")))
        .replace(
            "  cancel-in-progress: true\n",
            "  # A newer push cancels checks in progress, never a deployment.\n  cancel-in-progress: ${{ github.event_name == 'pull_request' }}\n",
        )
        .replace(
            "  image:\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n",
            "  image:\n    # A push to the branch of dev, staging or prod; pull requests only build and test.\n    if: github.event_name == 'push'\n",
        )
        .replace(single_build, &github_reuse("ghcr.io/${{ github.repository }}", ".", &b.prod))
        .replace(workspace_build, &github_reuse("ghcr.io/${{ github.repository }}/${{ matrix.app }}", "apps/${{ matrix.app }}", &b.prod));
    let login = "    steps:\n      - uses: actions/checkout@v5\n      - uses: docker/login-action@v3\n        with:\n          \
                 registry: ghcr.io\n          username: ${{ github.actor }}\n          password: ${{ secrets.GITHUB_TOKEN }}\n";
    for env in ["dev", "staging", "prod"] {
        let branch = b.of(env);
        s.push_str(&format!("\n  # {}\n", about(env, b)));
        if env == "prod" {
            s.push_str("  # Add required reviewers to the prod environment so someone approves it first.\n");
        }
        s.push_str(&format!(
            "  deploy-{env}:\n    if: github.event_name == 'push' && github.ref == 'refs/heads/{branch}'\n    needs: image\n    \
             runs-on: ubuntu-latest\n    environment: {env}\n"
        ));
        match deployed {
            Deployed::App(name) => {
                s.push_str(&format!("    concurrency: deploy-{env}\n    permissions:\n      contents: read\n      packages: read\n{login}"));
                s.push_str(&format!(
                    "      - name: Deploy\n        env:\n          KUBE_CONFIG: ${{{{ secrets.KUBE_CONFIG }}}}\n          \
                     APP_SECRETS: ${{{{ secrets.APP_SECRETS }}}}\n          KUBE_NAMESPACE: ${{{{ vars.KUBE_NAMESPACE }}}}\n        \
                     run: sh k8s/deploy.sh . {name} {env} ghcr.io/${{{{ github.repository }}}}:${{{{ github.sha }}}}\n"
                ));
            }
            Deployed::Workspace(apps) if env == "dev" => {
                // The workspace's dev runs its services once, for every app: one job applies k8s/dev.
                s.push_str(&format!("    concurrency: deploy-{env}\n    permissions:\n      contents: read\n      packages: read\n{login}"));
                s.push_str("      - name: Deploy every app with k8s/dev\n        env:\n          KUBE_CONFIG: ${{ secrets.KUBE_CONFIG }}\n");
                for app in apps {
                    let secret = secret_name(app);
                    s.push_str(&format!("          {secret}: ${{{{ secrets.{secret} }}}}\n"));
                }
                s.push_str(&format!(
                    "          KUBE_NAMESPACE: ${{{{ vars.KUBE_NAMESPACE }}}}\n        \
                     run: sh k8s/deploy.sh --workspace-dev ghcr.io/${{{{ github.repository }}}} ${{{{ github.sha }}}} {}\n",
                    apps.join(" ")
                ));
            }
            Deployed::Workspace(apps) => {
                s.push_str(&format!(
                    "    concurrency: deploy-{env}-${{{{ matrix.app }}}}\n    permissions:\n      contents: read\n      packages: read\n    \
                     strategy:\n      fail-fast: false\n      matrix:\n        # The apps with a Dockerfile and a staging overlay.\n        include:\n"
                ));
                for app in apps {
                    s.push_str(&format!("          - {{ app: {app}, secret: {} }}\n", secret_name(app).trim_end_matches("_SECRETS")));
                }
                s.push_str(login);
                s.push_str(&format!(
                    "      - name: Deploy ${{{{ matrix.app }}}}\n        env:\n          KUBE_CONFIG: ${{{{ secrets.KUBE_CONFIG }}}}\n          \
                     APP_SECRETS: ${{{{ secrets[format('{{0}}_SECRETS', matrix.secret)] }}}}\n          \
                     SECRETS_NAME: ${{{{ matrix.secret }}}}_SECRETS\n          KUBE_NAMESPACE: ${{{{ vars.KUBE_NAMESPACE }}}}\n        \
                     run: sh k8s/deploy.sh apps/${{{{ matrix.app }}}} ${{{{ matrix.app }}}} {env} ghcr.io/${{{{ github.repository }}}}/${{{{ matrix.app }}}}:${{{{ github.sha }}}}\n"
                ));
            }
        }
    }
    s
}

/// The GitLab pipeline `s` with an environment per branch.
fn gitlab_branches(s: &str, deployed: &Deployed, b: &Branches) -> String {
    let rule = format!(
        "    - if: $CI_COMMIT_BRANCH =~ /^({})$/\n",
        b.all().iter().map(|x| x.replace('.', "\\.")).collect::<Vec<_>>().join("|")
    );
    let reuse = |image: &str, context: &str| {
        format!(
            "    # An image is built once per source tree: a merge that changes nothing else reuses the image the\n    \
             # environment before ran, so prod gets what staging tested.\n    \
             - apk add --no-cache git > /dev/null\n    \
             - tree=$(git rev-parse 'HEAD^{{tree}}')\n    \
             - |\n      \
             if docker manifest inspect \"{image}:tree-$tree\" > /dev/null 2>&1; then\n        \
             docker pull -q \"{image}:tree-$tree\"\n        \
             docker tag \"{image}:tree-$tree\" \"{image}:$CI_COMMIT_SHA\"\n        \
             docker tag \"{image}:tree-$tree\" \"{image}:$CI_COMMIT_REF_SLUG\"\n        \
             echo \"Reused the image built for this source tree.\"\n      \
             else\n        \
             if [ \"$CI_COMMIT_BRANCH\" = \"{prod}\" ]; then echo \"No image has this source tree, so prod gets a build staging didn't run.\"; fi\n        \
             docker build -t \"{image}:$CI_COMMIT_SHA\" -t \"{image}:tree-$tree\" -t \"{image}:$CI_COMMIT_REF_SLUG\" {context}\n      \
             fi\n",
            prod = b.prod
        )
    };
    let mut s = s
        .replace("stages: [build, image]\n", "stages: [build, image, deploy]\n")
        .replace("    - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH\n", &rule)
        .replace(
            "    - docker build -t \"$CI_REGISTRY_IMAGE:$CI_COMMIT_SHA\" -t \"$CI_REGISTRY_IMAGE:latest\" .\n",
            &reuse("$CI_REGISTRY_IMAGE", "."),
        )
        .replace(
            "    - docker build -t \"$CI_REGISTRY_IMAGE/$APP:$CI_COMMIT_SHA\" -t \"$CI_REGISTRY_IMAGE/$APP:latest\" \"apps/$APP\"\n",
            &reuse("$CI_REGISTRY_IMAGE/$APP", "\"apps/$APP\""),
        );
    let secrets = match deployed {
        Deployed::App(_) => "APP_SECRETS",
        Deployed::Workspace(_) => "<APP>_SECRETS (ORDERS_SECRETS\n# for apps/orders)",
    };
    s.push_str(&format!(
        "\n# Deploys go through k8s/deploy.sh, which checks the settings against secrets.env.example and\n\
         # rolls back a rollout that fails. In Settings > CI/CD > Variables, add KUBE_CONFIG as a File\n\
         # variable scoped to each of dev, staging and prod, and {secrets} scoped to staging and\n\
         # prod (dev uses its overlay's example values unless set); KUBE_NAMESPACE when the kubeconfig's\n\
         # namespace isn't the one.\n\
         .deploy:\n  stage: deploy\n  image: docker:27\n  services:\n    - docker:27-dind\n  before_script:\n    \
         # kubectl, and a registry login so deploy.sh can find the image's digest.\n    \
         - wget -qO /usr/local/bin/kubectl \"https://dl.k8s.io/release/$(wget -qO- https://dl.k8s.io/release/stable.txt)/bin/linux/amd64/kubectl\"\n    \
         - chmod +x /usr/local/bin/kubectl\n    \
         - docker login -u \"$CI_REGISTRY_USER\" -p \"$CI_REGISTRY_PASSWORD\" \"$CI_REGISTRY\"\n"
    ));
    for env in ["dev", "staging", "prod"] {
        let branch = b.of(env);
        s.push_str(&format!("\n# {}\n", about(env, b).replace("\n  #", "\n#")));
        if env == "prod" {
            s.push_str("# Someone starts the job; protected environments add approvers on paid tiers.\n");
        }
        s.push_str(&format!(
            "deploy-{env}:\n  extends: .deploy\n  environment: {env}\n  needs: [image]\n  rules:\n    - if: $CI_COMMIT_BRANCH == \"{branch}\"\n"
        ));
        if env == "prod" {
            s.push_str("      when: manual\n");
        }
        match deployed {
            Deployed::App(name) => s.push_str(&format!(
                "  resource_group: {env}\n  script:\n    - sh k8s/deploy.sh . {name} {env} \"$CI_REGISTRY_IMAGE:$CI_COMMIT_SHA\"\n"
            )),
            Deployed::Workspace(apps) if env == "dev" => s.push_str(&format!(
                "  resource_group: {env}\n  script:\n    \
                 # The workspace's dev runs its services once, for every app: one job applies k8s/dev.\n    \
                 - sh k8s/deploy.sh --workspace-dev \"$CI_REGISTRY_IMAGE\" \"$CI_COMMIT_SHA\" {}\n",
                apps.join(" ")
            )),
            Deployed::Workspace(apps) => s.push_str(&format!(
                "  parallel:\n    matrix:\n      # The apps with a Dockerfile and a staging overlay.\n      - APP: [{}]\n  script:\n    \
                 - export SECRETS_NAME=\"$(echo \"$APP\" | tr 'a-z-' 'A-Z_')_SECRETS\"\n    \
                 - eval \"export APP_SECRETS=\\\"\\${{$SECRETS_NAME:-}}\\\"\"\n    \
                 - sh k8s/deploy.sh \"apps/$APP\" \"$APP\" {env} \"$CI_REGISTRY_IMAGE/$APP:$CI_COMMIT_SHA\"\n",
                apps.join(", ")
            )),
        }
    }
    s
}

/// The GitHub Actions workflow `s` for `--flow trunk`: tags trigger it, a tag builds nothing, a
/// push to main doesn't cancel a deployment in progress, and the two deploy jobs at the end.
fn github_trunk(s: &str, deployed: &Deployed) -> String {
    let mut s = s
        .replace("    branches: [main]\n", "    branches: [main]\n    tags: [\"v*\"]\n")
        .replace(
            "  cancel-in-progress: true\n",
            "  # A newer push cancels checks in progress, never a deployment.\n  cancel-in-progress: ${{ github.event_name == 'pull_request' }}\n",
        )
        .replace(
            "  build:\n    runs-on: ubuntu-latest\n",
            "  build:\n    # A v* tag deploys the image main built for that commit; nothing is rebuilt.\n    if: \"!startsWith(github.ref, 'refs/tags/')\"\n    runs-on: ubuntu-latest\n",
        );
    let secrets = match deployed {
        Deployed::App(_) => "APP_SECRETS",
        Deployed::Workspace(_) => "<APP>_SECRETS\n  # (ORDERS_SECRETS for apps/orders)",
    };
    for env in ["staging", "prod"] {
        s.push('\n');
        if env == "staging" {
            s.push_str(&format!(
                "  # Deploys main to staging, by the digest of the image above. Give the staging environment\n  \
                 # (Settings > Environments) the secrets KUBE_CONFIG and {secrets}, and the variable\n  \
                 # KUBE_NAMESPACE when the kubeconfig's namespace isn't the one. k8s/deploy.sh checks the settings\n  \
                 # against secrets.env.example and rolls back a rollout that fails.\n"
            ));
        } else {
            s.push_str(
                "  # A v* tag deploys the image main built for that commit to prod: the digest staging ran. Add\n  \
                 # required reviewers to the prod environment so someone approves it first.\n",
            );
        }
        s.push_str(&format!("  deploy-{env}:\n"));
        if env == "staging" {
            s.push_str("    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n    needs: image\n");
        } else {
            s.push_str("    if: startsWith(github.ref, 'refs/tags/v')\n");
        }
        s.push_str(&format!("    runs-on: ubuntu-latest\n    environment: {env}\n"));
        match deployed {
            Deployed::App(_) => s.push_str(&format!("    concurrency: deploy-{env}\n")),
            Deployed::Workspace(_) => s.push_str(&format!("    concurrency: deploy-{env}-${{{{ matrix.app }}}}\n")),
        }
        s.push_str("    permissions:\n      contents: read\n      packages: read\n");
        if let Deployed::Workspace(apps) = deployed {
            s.push_str("    strategy:\n      fail-fast: false\n      matrix:\n        # The apps with a Dockerfile and a staging overlay.\n        include:\n");
            for app in apps {
                s.push_str(&format!("          - {{ app: {app}, secret: {} }}\n", secret_name(app).trim_end_matches("_SECRETS")));
            }
        }
        s.push_str(
            "    steps:\n      - uses: actions/checkout@v5\n      - uses: docker/login-action@v3\n        with:\n          \
             registry: ghcr.io\n          username: ${{ github.actor }}\n          password: ${{ secrets.GITHUB_TOKEN }}\n",
        );
        match deployed {
            Deployed::App(name) => s.push_str(&format!(
                "      - name: Deploy\n        env:\n          KUBE_CONFIG: ${{{{ secrets.KUBE_CONFIG }}}}\n          \
                 APP_SECRETS: ${{{{ secrets.APP_SECRETS }}}}\n          KUBE_NAMESPACE: ${{{{ vars.KUBE_NAMESPACE }}}}\n        \
                 run: sh k8s/deploy.sh . {name} {env} ghcr.io/${{{{ github.repository }}}}:${{{{ github.sha }}}}\n"
            )),
            Deployed::Workspace(_) => s.push_str(&format!(
                "      - name: Deploy ${{{{ matrix.app }}}}\n        env:\n          KUBE_CONFIG: ${{{{ secrets.KUBE_CONFIG }}}}\n          \
                 APP_SECRETS: ${{{{ secrets[format('{{0}}_SECRETS', matrix.secret)] }}}}\n          \
                 SECRETS_NAME: ${{{{ matrix.secret }}}}_SECRETS\n          KUBE_NAMESPACE: ${{{{ vars.KUBE_NAMESPACE }}}}\n        \
                 run: sh k8s/deploy.sh apps/${{{{ matrix.app }}}} ${{{{ matrix.app }}}} {env} ghcr.io/${{{{ github.repository }}}}/${{{{ matrix.app }}}}:${{{{ github.sha }}}}\n"
            )),
        }
    }
    s
}

/// The GitLab pipeline `s` for `--flow trunk`: a deploy stage, a tag builds nothing, and the two
/// deploy jobs.
fn gitlab_trunk(s: &str, deployed: &Deployed) -> String {
    let mut s = s.replace("stages: [build, image]\n", "stages: [build, image, deploy]\n").replace(
        "build:\n  stage: build\n",
        "build:\n  stage: build\n  # A v* tag deploys the image the default branch built for that commit; nothing is rebuilt.\n  rules:\n    - if: $CI_COMMIT_TAG == null\n",
    );
    let secrets = match deployed {
        Deployed::App(_) => "APP_SECRETS",
        Deployed::Workspace(_) => "<APP>_SECRETS (ORDERS_SECRETS\n# for apps/orders)",
    };
    s.push_str(&format!(
        "\n# Deploys go through k8s/deploy.sh, which checks the settings against secrets.env.example and\n\
         # rolls back a rollout that fails. Add KUBE_CONFIG and {secrets} as File variables in Settings >\n\
         # CI/CD > Variables, once scoped to the staging environment and once to prod, and KUBE_NAMESPACE\n\
         # when the kubeconfig's namespace isn't the one.\n\
         .deploy:\n  stage: deploy\n  image: docker:27\n  services:\n    - docker:27-dind\n  before_script:\n    \
         # kubectl, and a registry login so deploy.sh can find the image's digest.\n    \
         - wget -qO /usr/local/bin/kubectl \"https://dl.k8s.io/release/$(wget -qO- https://dl.k8s.io/release/stable.txt)/bin/linux/amd64/kubectl\"\n    \
         - chmod +x /usr/local/bin/kubectl\n    \
         - docker login -u \"$CI_REGISTRY_USER\" -p \"$CI_REGISTRY_PASSWORD\" \"$CI_REGISTRY\"\n"
    ));
    for env in ["staging", "prod"] {
        s.push('\n');
        if env == "staging" {
            s.push_str("# The default branch, deployed to staging by the digest of the image above.\n");
        } else {
            s.push_str("# A v* tag deploys the image the default branch built for that commit to prod, when someone starts\n# this job: the digest staging ran.\n");
        }
        s.push_str(&format!("deploy-{env}:\n  extends: .deploy\n  environment: {env}\n"));
        if env == "staging" {
            s.push_str("  needs: [image]\n  rules:\n    - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH\n");
        } else {
            s.push_str("  needs: []\n  rules:\n    - if: $CI_COMMIT_TAG =~ /^v/\n      when: manual\n");
        }
        match deployed {
            Deployed::App(name) => s.push_str(&format!(
                "  resource_group: {env}\n  script:\n    - sh k8s/deploy.sh . {name} {env} \"$CI_REGISTRY_IMAGE:$CI_COMMIT_SHA\"\n"
            )),
            Deployed::Workspace(apps) => s.push_str(&format!(
                "  parallel:\n    matrix:\n      # The apps with a Dockerfile and a staging overlay.\n      - APP: [{}]\n  script:\n    \
                 - export SECRETS_NAME=\"$(echo \"$APP\" | tr 'a-z-' 'A-Z_')_SECRETS\"\n    \
                 - eval \"export APP_SECRETS=\\\"\\${{$SECRETS_NAME:-}}\\\"\"\n    \
                 - sh k8s/deploy.sh \"apps/$APP\" \"$APP\" {env} \"$CI_REGISTRY_IMAGE/$APP:$CI_COMMIT_SHA\"\n",
                apps.join(", ")
            )),
        }
    }
    s
}

/// The script both pipelines run, which also runs by hand.
pub const DEPLOY_SH: &str = r#"#!/bin/sh
# Deploys an app to an environment (ADR 0068): the steps the pipeline from `marlin add deployment`
# runs, which also work by hand.
#
#   sh k8s/deploy.sh <app folder> <app name> <dev|staging|prod> <image>
#   sh k8s/deploy.sh --workspace-dev <image prefix> <tag> <app>...   # a workspace's k8s/dev, every app
#
# <image> is image@sha256:<digest>, or image:<tag>, which is pulled to find its digest, so prod gets
# the exact image staging ran. A workspace's apps are <image prefix>/<app>:<tag>.
#
#   KUBE_CONFIG     the kubeconfig: its contents, or a file's path. Without it, kubectl's current
#                   context, which is printed first.
#   APP_SECRETS     the overlay's settings (secrets.env): their lines, or a file's path. Without it,
#                   the overlay's own secrets.env; for dev, its secrets.env.example's dev values.
#                   A workspace's dev reads <APP>_SECRETS (ORDERS_SECRETS for apps/orders).
#   KUBE_NAMESPACE  the namespace to deploy into, when it isn't the kubeconfig's.
#   ROLLOUT_TIMEOUT how long an app may take to become ready before it's rolled back (300s).
set -eu

usage="usage: sh k8s/deploy.sh <app folder> <app name> <dev|staging|prod> <image>, or sh k8s/deploy.sh --workspace-dev <image prefix> <tag> <app>..."
if [ "${1:-}" = "--workspace-dev" ]; then
  if [ "$#" -lt 4 ]; then echo "$usage" >&2; exit 2; fi
  mode=workspace
  prefix=$2
  tag=$3
  shift 3
  apps="$*"
  env=dev
  target=k8s/dev
  wrapper=k8s/.deploy-dev
  if [ ! -f "$target/kustomization.yaml" ]; then
    echo "error: there's no $target. Run marlin add kubernetes at the workspace's root to write it." >&2
    exit 1
  fi
else
  if [ "$#" -ne 4 ]; then echo "$usage" >&2; exit 2; fi
  mode=app
  dir=$1
  name=$2
  env=$3
  image=$4
  apps=$name
  target="$dir/k8s/overlays/$env"
  # Next to the overlay, not in it, which kustomize would read as a cycle.
  wrapper="$dir/k8s/overlays/.deploy-$env"
  if [ ! -f "$target/kustomization.yaml" ]; then
    echo "error: there's no $target. Run marlin add kubernetes in $dir to write it." >&2
    exit 1
  fi
fi

work=$(mktemp -d)
written=""
cleanup() {
  rm -rf "$work" "$wrapper"
  for file in $written; do rm -f "$file"; done
}
trap cleanup EXIT

# The cluster.
if [ -n "${KUBE_CONFIG:-}" ]; then
  if [ -f "$KUBE_CONFIG" ]; then cp "$KUBE_CONFIG" "$work/kubeconfig"; else printf '%s\n' "$KUBE_CONFIG" > "$work/kubeconfig"; fi
  chmod 600 "$work/kubeconfig"
  KUBECONFIG="$work/kubeconfig"
  export KUBECONFIG
elif [ -n "${CI:-}" ]; then
  echo "error: KUBE_CONFIG isn't set. Add it as a secret of the $env environment: a kubeconfig whose user may deploy there." >&2
  exit 1
fi
ns=""
if [ -n "${KUBE_NAMESPACE:-}" ]; then ns="--namespace=$KUBE_NAMESPACE"; fi
echo "Deploying $apps to $env on $(kubectl config current-context)${KUBE_NAMESPACE:+, namespace $KUBE_NAMESPACE}"

# settings <overlay> <value> <variable name>: the overlay's secrets.env, with every key its
# secrets.env.example lists.
settings() {
  overlay=$1
  value=$2
  secrets_name=$3
  if [ -n "$value" ]; then
    if [ -f "$overlay/secrets.env" ] && [ -z "${CI:-}" ]; then
      echo "error: $overlay/secrets.env exists and $secrets_name is set too. Unset $secrets_name to use the file." >&2
      exit 1
    fi
    if [ -f "$value" ]; then cp "$value" "$overlay/secrets.env"; else printf '%s\n' "$value" > "$overlay/secrets.env"; fi
    written="$written $overlay/secrets.env"
  elif [ ! -f "$overlay/secrets.env" ]; then
    if [ "$env" = dev ] && [ -f "$overlay/secrets.env.example" ]; then
      # dev's settings are its throwaway services' own, so the example's values work there.
      echo "Using $overlay/secrets.env.example's dev values; set $secrets_name to change them."
      cp "$overlay/secrets.env.example" "$overlay/secrets.env"
      written="$written $overlay/secrets.env"
    else
      echo "error: no settings for $env. Set $secrets_name as a secret of the $env environment: the lines of $overlay/secrets.env.example, filled in." >&2
      exit 1
    fi
  fi
  missing=""
  if [ -f "$overlay/secrets.env.example" ]; then
    while IFS= read -r line || [ -n "$line" ]; do
      case "$line" in ''|'#'*) continue ;; esac
      key=${line%%=*}
      if ! grep -q "^$key=" "$overlay/secrets.env"; then
        missing="$missing $key"
      elif grep -q "^$key=\$" "$overlay/secrets.env"; then
        echo "warning: $key is empty in the $env settings ($secrets_name)" >&2
      fi
    done < "$overlay/secrets.env.example"
  fi
  if [ -n "$missing" ]; then
    echo "error: the $env settings ($secrets_name) lack:$missing. Add them; $overlay/secrets.env.example lists every key." >&2
    exit 1
  fi
}

# digest <image>: image@sha256:<digest>, pulling a tag to find it.
digest() {
  case "$1" in
    *@sha256:*) echo "$1" ;;
    *)
      if ! docker pull --quiet "$1" > /dev/null; then
        echo "error: there's no image $1. A deployment uses the image the pipeline built for that commit: deploy a commit it built." >&2
        exit 1
      fi
      docker inspect --format '{{index .RepoDigests 0}}' "$1"
      ;;
  esac
}

mkdir -p "$wrapper"
if [ "$mode" = app ]; then
  settings "$target" "${APP_SECRETS:-}" "${SECRETS_NAME:-APP_SECRETS}"
  image=$(digest "$image")
  printf 'apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../%s\nimages:\n' "$env" > "$wrapper/kustomization.yaml"
  printf '  - name: %s\n    newName: %s\n    digest: %s\n' "$name" "${image%@*}" "${image#*@}" >> "$wrapper/kustomization.yaml"
else
  printf 'apiVersion: kustomize.config.k8s.io/v1beta1\nkind: Kustomization\nresources:\n  - ../dev\nimages:\n' > "$wrapper/kustomization.yaml"
  for app in $apps; do
    variable="$(echo "$app" | tr 'a-z-' 'A-Z_')_SECRETS"
    eval "value=\${$variable:-}"
    settings "apps/$app/k8s/overlays/dev" "$value" "$variable"
    image=$(digest "$prefix/$app:$tag")
    printf '  - name: %s\n    newName: %s\n    digest: %s\n' "$app" "${image%@*}" "${image#*@}" >> "$wrapper/kustomization.yaml"
  done
fi
if [ -n "${KUBE_NAMESPACE:-}" ]; then echo "namespace: $KUBE_NAMESPACE" >> "$wrapper/kustomization.yaml"; fi

kubectl apply -k "$wrapper"
failed=""
for app in $apps; do
  if ! kubectl rollout status "deployment/$app" --timeout="${ROLLOUT_TIMEOUT:-300s}" $ns; then
    echo "error: $app didn't become ready in $env, so it's rolled back to the version before." >&2
    kubectl rollout undo "deployment/$app" $ns || true
    failed="$failed $app"
  fi
done
if [ -n "$failed" ]; then exit 1; fi
echo "Deployed $apps to $env"
"#;

#[cfg(test)]
mod tests {
    use super::*;

    fn temp(label: &str) -> PathBuf {
        let root = std::env::temp_dir().join(format!("marlin-deployment-{label}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        root
    }

    fn app(dir: &Path, name: &str, postgres: bool) {
        std::fs::create_dir_all(dir).unwrap();
        std::fs::write(dir.join("marlin.yml"), format!("name: {name}\nbase-package: com.acme.{name}\n")).unwrap();
        let deps = if postgres { "    implementation(\"dev.blackmarlin:marlin-data\") // marlin:postgres\n" } else { "" };
        std::fs::write(dir.join("build.gradle.kts"), format!("rootProject.name = \"{name}\"\ndependencies {{\n{deps}}}\n")).unwrap();
        std::fs::write(dir.join(".env.example"), if postgres { "DB_URL=x\nDB_USER=x\nDB_PASSWORD=x\n" } else { "JWT_SECRET=x\n" }).unwrap();
        std::fs::write(dir.join("Dockerfile"), "FROM scratch\n").unwrap();
    }

    fn git(dir: &Path, args: &[&str]) {
        let status = std::process::Command::new("git")
            .args(["-c", "user.name=t", "-c", "user.email=t@example.com"])
            .args(args)
            .current_dir(dir)
            .output()
            .unwrap()
            .status;
        assert!(status.success(), "git {args:?}");
    }

    #[test]
    fn services_added_after_the_dockerfile_reach_compose_yaml() {
        let root = temp("compose");
        app(&root, "shop", true);
        git(&root, &["init", "-q", "-b", "main"]);
        git(&root, &["add", "-A"]);
        git(&root, &["commit", "-q", "-m", "init"]);
        let project = Project::load(&root).unwrap();
        let out = add_to_app(&project, false, false).unwrap();
        let compose = std::fs::read_to_string(root.join("compose.yaml")).unwrap_or_default();
        assert!(compose.contains("postgres:"), "{}", out.text);
        assert_eq!(std::fs::read_to_string(root.join("Dockerfile")).unwrap(), "FROM scratch\n");
        // Redis later: compose.yaml is brought up to date, as k8s/ is.
        let build = std::fs::read_to_string(root.join("build.gradle.kts")).unwrap();
        let build = build.replace("dependencies {\n", "dependencies {\n    implementation(\"dev.blackmarlin:marlin-redis\")\n");
        std::fs::write(root.join("build.gradle.kts"), build).unwrap();
        git(&root, &["add", "-A"]);
        git(&root, &["commit", "-q", "-m", "redis"]);
        let project = Project::load(&root).unwrap();
        let out = add_to_app(&project, false, false).unwrap();
        let compose = std::fs::read_to_string(root.join("compose.yaml")).unwrap();
        assert!(compose.contains("redis:") && compose.contains("postgres:"), "{}", out.text);
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn an_app_deploys_an_environment_per_branch_and_stops_again() {
        let root = temp("app");
        app(&root, "shop", true);
        git(&root, &["init", "-q", "-b", "main"]);
        git(&root, &["add", "-A"]);
        git(&root, &["commit", "-q", "-m", "init"]);
        let project = Project::load(&root).unwrap();
        let out = add_to_app(&project, false, false).unwrap();
        assert!(out.text.contains("Added deploy: kubernetes to marlin.yml"), "{}", out.text);
        assert!(out.text.contains("Created the branches develop and staging from the current commit"), "{}", out.text);
        assert!(out.text.contains("merging into develop deploys dev, develop into staging deploys staging"), "{}", out.text);
        assert!(is_on(&root));
        let yml = std::fs::read_to_string(root.join("marlin.yml")).unwrap();
        assert!(yml.contains("deploy: kubernetes\n") && yml.contains("deploy-branches: develop staging main\n"), "{yml}");
        for file in ["k8s/overlays/staging/kustomization.yaml", "k8s/overlays/staging/secrets.env.example", "k8s/deploy.sh"] {
            assert!(root.join(file).is_file(), "{file}");
        }
        let staging = std::fs::read_to_string(root.join("k8s/overlays/staging/kustomization.yaml")).unwrap();
        assert!(staging.contains("replicas:\n  - name: shop\n    count: 1\n") && !staging.contains("images:"), "{staging}");
        let prod = std::fs::read_to_string(root.join("k8s/overlays/prod/kustomization.yaml")).unwrap();
        assert!(!prod.contains("registry.example.com"), "{prod}");
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(ci.contains("    branches: [develop, staging, main]\n") && !ci.contains("tags: [\"v*\"]"), "{ci}");
        assert!(ci.contains("  image:\n    # A push to the branch of dev, staging or prod; pull requests only build and test.\n    if: github.event_name == 'push'\n"), "{ci}");
        assert!(ci.contains("docker buildx imagetools inspect \"ghcr.io/${{ github.repository }}:tree-$tree\""), "{ci}");
        assert!(ci.contains("        if: steps.tree.outputs.reused != 'true'\n") && !ci.contains(":latest"), "{ci}");
        for (env, branch) in [("dev", "develop"), ("staging", "staging"), ("prod", "main")] {
            assert!(ci.contains(&format!("  deploy-{env}:\n    if: github.event_name == 'push' && github.ref == 'refs/heads/{branch}'\n")), "{ci}");
            assert!(ci.contains(&format!("run: sh k8s/deploy.sh . shop {env} ghcr.io/${{{{ github.repository }}}}:${{{{ github.sha }}}}")), "{ci}");
        }
        assert!(ci.contains("cancel-in-progress: ${{ github.event_name == 'pull_request' }}"), "{ci}");
        let again = add_to_app(&project, false, false).unwrap();
        assert!(again.text.contains("Up to date: .github/workflows/ci.yml") && !again.text.contains("Created"), "{}", again.text);

        let error = crate::deploy::remove(&project, "kubernetes", false).err().unwrap().to_string();
        assert!(error.contains("Run `marlin remove deployment` first"), "{error}");
        let out = remove_from_app(&project, false).unwrap();
        assert!(out.text.contains("Deleted k8s/deploy.sh"), "{}", out.text);
        assert!(!is_on(&root));
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(!ci.contains("deploy-") && ci.contains("    branches: [main]\n"), "{ci}");
        assert!(!std::fs::read_to_string(root.join("marlin.yml")).unwrap().contains("deploy"));
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn the_branches_come_from_marlin_yml_and_must_differ() {
        let root = temp("branches");
        app(&root, "shop", false);
        let yml = std::fs::read_to_string(root.join("marlin.yml")).unwrap();
        std::fs::write(root.join("marlin.yml"), format!("{yml}deploy-branches: dev qa master\n")).unwrap();
        let project = Project::load(&root).unwrap();
        let out = add_to_app(&project, false, false).unwrap();
        assert!(out.text.contains("merging into dev deploys dev"), "{}", out.text);
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(ci.contains("    branches: [dev, qa, master]\n"), "{ci}");
        assert!(ci.contains("  deploy-staging:\n    if: github.event_name == 'push' && github.ref == 'refs/heads/qa'\n"), "{ci}");
        assert!(ci.contains("elif [ \"${{ github.ref_name }}\" = \"master\" ]; then"), "{ci}");
        let yml = std::fs::read_to_string(root.join("marlin.yml")).unwrap();
        assert_eq!(yml.matches("deploy-branches:").count(), 1, "{yml}");

        std::fs::write(root.join("marlin.yml"), yml.replace("deploy-branches: dev qa master", "deploy-branches: main main main")).unwrap();
        let error = add_to_app(&project, false, false).err().unwrap().to_string();
        assert!(error.contains("--dev-branch, --staging-branch and --prod-branch with three names"), "{error}");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn bad_flags_name_the_fix() {
        let error = |options: Options| use_options(options).err().unwrap().to_string();
        let flow = error(Options { flow: Some("gitflow".into()), ..Options::default() });
        assert!(flow.contains("Use branches") && flow.contains("or trunk"), "{flow}");
        let both = error(Options { flow: Some("trunk".into()), dev_branch: Some("dev".into()), ..Options::default() });
        assert!(both.contains("Leave out --dev-branch"), "{both}");
        let slash = error(Options { staging_branch: Some("release/1".into()), ..Options::default() });
        assert!(slash.contains("--staging-branch 'release/1' can't be used") && slash.contains("(no '/')"), "{slash}");
        assert!(check_branch("x", "-x").is_err() && check_branch("x", "release-1.2_a").is_ok());
    }

    #[test]
    fn trunk_deploys_main_to_staging_and_tags_to_prod() {
        let root = temp("trunk");
        app(&root, "shop", true);
        let yml = std::fs::read_to_string(root.join("marlin.yml")).unwrap();
        std::fs::write(root.join("marlin.yml"), format!("{yml}deploy-flow: trunk\n")).unwrap();
        let project = Project::load(&root).unwrap();
        let out = add_to_app(&project, false, false).unwrap();
        assert!(out.text.contains("A push to main then deploys to staging") && !out.text.contains("Created"), "{}", out.text);
        let yml = std::fs::read_to_string(root.join("marlin.yml")).unwrap();
        assert!(yml.contains("deploy-flow: trunk\n") && !yml.contains("deploy-branches"), "{yml}");
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(ci.contains("    tags: [\"v*\"]\n") && !ci.contains("deploy-dev"), "{ci}");
        assert!(ci.contains("run: sh k8s/deploy.sh . shop staging ghcr.io/${{ github.repository }}:${{ github.sha }}"), "{ci}");
        assert!(ci.contains("  deploy-prod:\n    if: startsWith(github.ref, 'refs/tags/v')\n"), "{ci}");
        remove_from_app(&project, false).unwrap();
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(!ci.contains("deploy-") && !ci.contains("tags: [\"v*\"]"), "{ci}");
        assert!(!std::fs::read_to_string(root.join("marlin.yml")).unwrap().contains("deploy"));
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn gitlab_deploys_when_its_pipeline_is_there() {
        let root = temp("gitlab");
        app(&root, "shop", false);
        let project = Project::load(&root).unwrap();
        crate::deploy::add(&project, "gitlab-ci", false, false).unwrap();
        let out = add_to_app(&project, false, false).unwrap();
        assert!(out.text.contains("as a File variable scoped to"), "{}", out.text);
        assert!(!root.join(".github").exists(), "no second pipeline");
        let ci = std::fs::read_to_string(root.join(".gitlab-ci.yml")).unwrap();
        assert!(ci.contains("stages: [build, image, deploy]\n"), "{ci}");
        assert!(ci.contains("    - if: $CI_COMMIT_BRANCH =~ /^(develop|staging|main)$/\n"), "{ci}");
        assert!(ci.contains("if docker manifest inspect \"$CI_REGISTRY_IMAGE:tree-$tree\""), "{ci}");
        assert!(ci.contains("    - docker push --all-tags \"$CI_REGISTRY_IMAGE\"\n"), "{ci}");
        assert!(ci.contains("    - sh k8s/deploy.sh . shop prod \"$CI_REGISTRY_IMAGE:$CI_COMMIT_SHA\"\n"), "{ci}");
        assert!(ci.contains("    - if: $CI_COMMIT_BRANCH == \"main\"\n      when: manual\n"), "{ci}");
        assert!(ci.contains("    - if: $CI_COMMIT_BRANCH == \"develop\"\n  resource_group: dev\n"), "{ci}");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn a_workspace_runs_each_service_once_and_deploys_every_app() {
        let root = temp("workspace");
        std::fs::write(root.join("marlin.yml"), "workspace: biz\nbase-package: com.acme\n").unwrap();
        app(&root.join("apps/orders"), "orders", true);
        app(&root.join("apps/user-service"), "user-service", true);
        let out = add_to_workspace(&root, false, false).unwrap();
        assert!(out.text.contains("ORDERS_SECRETS, USER_SERVICE_SECRETS"), "{}", out.text);
        assert!(is_on(&root) && !is_on(&root.join("apps/orders")));
        assert!(!root.join("apps/orders/k8s/overlays/dev/postgres.yaml").exists(), "the app's dev overlay runs no Postgres");
        let dev = std::fs::read_to_string(root.join("k8s/dev/kustomization.yaml")).unwrap();
        assert!(dev.contains("  - ../../apps/orders/k8s/overlays/dev\n  - ../../apps/user-service/k8s/overlays/dev\n  - postgres.yaml\n"), "{dev}");
        let postgres = std::fs::read_to_string(root.join("k8s/dev/postgres.yaml")).unwrap();
        assert!(!postgres.contains("POSTGRES_DB") && postgres.contains("name: postgres-credentials"), "{postgres}");
        let job = std::fs::read_to_string(root.join("k8s/dev/databases.yaml")).unwrap();
        assert!(job.contains("for db in orders user_service; do"), "{job}");
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(ci.contains("          - { app: user-service, secret: USER_SERVICE }\n"), "{ci}");
        assert!(ci.contains("APP_SECRETS: ${{ secrets[format('{0}_SECRETS', matrix.secret)] }}"), "{ci}");
        // dev runs the services once for every app: one job applies k8s/dev with each app's image.
        assert!(ci.contains("          USER_SERVICE_SECRETS: ${{ secrets.USER_SERVICE_SECRETS }}\n"), "{ci}");
        assert!(ci.contains("run: sh k8s/deploy.sh --workspace-dev ghcr.io/${{ github.repository }} ${{ github.sha }} orders user-service\n"), "{ci}");

        // An app removed from Kubernetes leaves k8s/dev and the deployments; the workspace can't
        // drop Kubernetes while it deploys.
        let orders = Project::load(&root.join("apps/orders")).unwrap();
        crate::deploy::remove(&orders, "kubernetes", false).unwrap();
        let dev = std::fs::read_to_string(root.join("k8s/dev/kustomization.yaml")).unwrap();
        assert!(!dev.contains("apps/orders"), "{dev}");
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(!ci.contains("app: orders,") && ci.contains("${{ github.sha }} user-service\n"), "{ci}");
        let error = crate::deploy::remove_from_workspace(&root, "kubernetes", false).err().unwrap().to_string();
        assert!(error.contains("marlin remove deployment"), "{error}");
        std::fs::remove_dir_all(&root).unwrap();
    }
}
