//! `marlin add deployment` and `marlin remove deployment` (ADR 0068): the pipeline deploys main
//! to staging and `v*` tags to prod, by the image's digest, through `k8s/deploy.sh`.
//!
//! What it writes is what's missing of the Dockerfile and the Kubernetes files (`deploy.rs`),
//! `deploy: kubernetes` in marlin.yml, the script, and deploy jobs in the pipeline. In a workspace,
//! `deploy:` and the script are the workspace's, and its one pipeline deploys every app with a
//! Dockerfile and a staging overlay.

use std::path::{Path, PathBuf};

use anyhow::{bail, Result};
use serde_json::json;

use crate::deploy::{self, Report};
use crate::output::Output;
use crate::project::{Project, PROJECT_FILE};

const KEY: &str = "deploy";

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

/// Sets or clears `deploy: kubernetes` in the marlin.yml in `dir`. Returns whether it changed.
fn set(dir: &Path, on: bool, dry_run: bool) -> Result<bool> {
    let path = dir.join(PROJECT_FILE);
    let text = std::fs::read_to_string(&path)?;
    if is_on(dir) == on {
        return Ok(false);
    }
    let comment = "# How the pipeline deploys (ADR 0068); `marlin remove deployment` stops it.";
    let new = if on {
        let kept: Vec<&str> = text.lines().filter(|l| !l.starts_with(&format!("{KEY}:"))).collect();
        format!("{}\n\n{comment}\n{KEY}: kubernetes\n", kept.join("\n").trim_end())
    } else {
        let kept: Vec<&str> = text.lines().filter(|l| *l != comment && !l.starts_with(&format!("{KEY}:"))).collect();
        format!("{}\n", kept.join("\n").trim_end())
    };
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

/// The Dockerfile when it's missing, and the Kubernetes files, written or brought up to date. The
/// lines of each step that matter here: what was written, deleted or kept.
fn app_files(project: &Project, force: bool, dry_run: bool, workspace_too: bool) -> Result<String> {
    let mut text = String::new();
    let wanted = |line: &&str| !line.starts_with("Next:") && !line.starts_with("Up to date:");
    if !project.root.join("Dockerfile").is_file() {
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
    let changed = set(dir, true, dry_run)?;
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
    if changed {
        text.push_str(&format!("{} deploy: kubernetes to {PROJECT_FILE}\n", if dry_run { "Would add" } else { "Added" }));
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
    let on_gitlab = format!(
        "in Settings > CI/CD > Variables, add KUBE_CONFIG (a kubeconfig that may deploy) and {secrets} (the lines of \
         k8s/overlays/<env>/secrets.env.example, filled in) as File variables, once scoped to staging and once to prod. \
         The default branch then deploys to staging; a v* tag deploys the same image to prod when someone starts the job."
    );
    let on_github = format!(
        "in Settings > Environments, create staging and prod, and give each the secrets KUBE_CONFIG (a kubeconfig that \
         may deploy) and {secrets} (the lines of k8s/overlays/<env>/secrets.env.example, filled in); add required \
         reviewers to prod. A push to main then deploys to staging; a v* tag deploys the same image to prod. The cluster \
         pulls from ghcr.io: make the package public, or give the cluster an image pull secret."
    );
    let next = match pipelines.as_slice() {
        ["gitlab-ci"] => on_gitlab,
        [_, _] => format!("on GitHub, {on_github} On GitLab, {on_gitlab}"),
        _ => on_github,
    };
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
    let changed = set(dir, false, dry_run)?;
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
    set(&project.root, true, false)?;
    let out = deploy::add_in(project, "kubernetes", false, false, true)?;
    report.written.extend(out.json["written"].as_array().into_iter().flatten().filter_map(|v| v.as_str().map(str::to_string)));
    deploy::write_generated(&project.root, &project.root.join("k8s/deploy.sh"), DEPLOY_SH, false, false, report)
}

/// `ORDERS_SECRETS` for the app `orders`: the CI secret with its settings, in a workspace.
fn secret_name(app: &str) -> String {
    format!("{}_SECRETS", app.to_uppercase().replace('-', "_"))
}

/// The GitHub Actions workflow `s`, deploying: tags trigger it, a tag builds nothing, a push to
/// main doesn't cancel a deployment in progress, and the two deploy jobs at the end.
pub fn github(s: &str, deployed: &Deployed) -> String {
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

/// The GitLab pipeline `s`, deploying: a deploy stage, a tag builds nothing, and the two deploy jobs.
pub fn gitlab(s: &str, deployed: &Deployed) -> String {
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
# Deploys one app to one environment (ADR 0068): the steps the pipeline from `marlin add deployment`
# runs, which also work by hand.
#
#   sh k8s/deploy.sh <app folder> <app name> <staging|prod> <image>
#
# <image> is image@sha256:<digest>, or image:<tag>, which is pulled to find its digest, so prod gets
# the exact image staging ran.
#
#   KUBE_CONFIG     the kubeconfig: its contents, or a file's path. Without it, kubectl's current
#                   context, which is printed first.
#   APP_SECRETS     the overlay's settings (secrets.env): their lines, or a file's path. Without it,
#                   the overlay's own secrets.env.
#   KUBE_NAMESPACE  the namespace to deploy into, when it isn't the kubeconfig's.
set -eu

if [ "$#" -ne 4 ]; then
  echo "usage: sh k8s/deploy.sh <app folder> <app name> <staging|prod> <image>" >&2
  exit 2
fi
dir=$1
name=$2
env=$3
image=$4
secrets_name=${SECRETS_NAME:-APP_SECRETS}
overlay="$dir/k8s/overlays/$env"
# Next to the overlay, not in it, which kustomize would read as a cycle.
wrapper="$dir/k8s/overlays/.deploy-$env"
if [ ! -f "$overlay/kustomization.yaml" ]; then
  echo "error: there's no $overlay. Run marlin add kubernetes in $dir to write it." >&2
  exit 1
fi

work=$(mktemp -d)
written=""
cleanup() {
  rm -rf "$work" "$wrapper"
  if [ -n "$written" ]; then rm -f "$overlay/secrets.env"; fi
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
echo "Deploying $name to $env on $(kubectl config current-context)${KUBE_NAMESPACE:+, namespace $KUBE_NAMESPACE}"

# The settings, with every key secrets.env.example lists.
if [ -n "${APP_SECRETS:-}" ]; then
  if [ -f "$overlay/secrets.env" ] && [ -z "${CI:-}" ]; then
    echo "error: $overlay/secrets.env exists and $secrets_name is set too. Unset $secrets_name to use the file." >&2
    exit 1
  fi
  if [ -f "$APP_SECRETS" ]; then cp "$APP_SECRETS" "$overlay/secrets.env"; else printf '%s\n' "$APP_SECRETS" > "$overlay/secrets.env"; fi
  written=1
elif [ ! -f "$overlay/secrets.env" ]; then
  echo "error: no settings for $env. Set $secrets_name as a secret of the $env environment: the lines of $overlay/secrets.env.example, filled in." >&2
  exit 1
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

# The image, by digest.
case "$image" in
  *@sha256:*) ;;
  *)
    if ! docker pull --quiet "$image" > /dev/null; then
      echo "error: there's no image $image. A deployment uses the image main's pipeline built for that commit: deploy a commit it built." >&2
      exit 1
    fi
    image=$(docker inspect --format '{{index .RepoDigests 0}}' "$image")
    ;;
esac

# The overlay, with that image and namespace.
mkdir -p "$wrapper"
cat > "$wrapper/kustomization.yaml" <<EOF
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - ../$env
images:
  - name: $name
    newName: ${image%@*}
    digest: ${image#*@}
EOF
if [ -n "${KUBE_NAMESPACE:-}" ]; then echo "namespace: $KUBE_NAMESPACE" >> "$wrapper/kustomization.yaml"; fi

kubectl apply -k "$wrapper"
if ! kubectl rollout status "deployment/$name" --timeout=300s $ns; then
  echo "error: $name didn't become ready in $env, so it's rolled back to the version before." >&2
  kubectl rollout undo "deployment/$name" $ns || true
  exit 1
fi
echo "Deployed $image to $env"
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

    #[test]
    fn an_app_deploys_from_its_pipeline_and_stops_again() {
        let root = temp("app");
        app(&root, "shop", true);
        let project = Project::load(&root).unwrap();
        let out = add_to_app(&project, false, false).unwrap();
        assert!(out.text.contains("Added deploy: kubernetes to marlin.yml"), "{}", out.text);
        assert!(is_on(&root));
        for file in ["k8s/overlays/staging/kustomization.yaml", "k8s/overlays/staging/secrets.env.example", "k8s/deploy.sh"] {
            assert!(root.join(file).is_file(), "{file}");
        }
        let staging = std::fs::read_to_string(root.join("k8s/overlays/staging/kustomization.yaml")).unwrap();
        assert!(staging.contains("replicas:\n  - name: shop\n    count: 1\n") && !staging.contains("images:"), "{staging}");
        let prod = std::fs::read_to_string(root.join("k8s/overlays/prod/kustomization.yaml")).unwrap();
        assert!(!prod.contains("registry.example.com"), "{prod}");
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(ci.contains("    tags: [\"v*\"]\n"), "{ci}");
        assert!(ci.contains("run: sh k8s/deploy.sh . shop staging ghcr.io/${{ github.repository }}:${{ github.sha }}"), "{ci}");
        assert!(ci.contains("  deploy-prod:\n    if: startsWith(github.ref, 'refs/tags/v')\n"), "{ci}");
        assert!(ci.contains("cancel-in-progress: ${{ github.event_name == 'pull_request' }}"), "{ci}");
        let again = add_to_app(&project, false, false).unwrap();
        assert!(again.text.contains("Up to date: .github/workflows/ci.yml"), "{}", again.text);

        let error = crate::deploy::remove(&project, "kubernetes", false).err().unwrap().to_string();
        assert!(error.contains("Run `marlin remove deployment` first"), "{error}");
        let out = remove_from_app(&project, false).unwrap();
        assert!(out.text.contains("Deleted k8s/deploy.sh"), "{}", out.text);
        assert!(!is_on(&root));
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
        assert!(out.text.contains("as File variables"), "{}", out.text);
        assert!(!root.join(".github").exists(), "no second pipeline");
        let ci = std::fs::read_to_string(root.join(".gitlab-ci.yml")).unwrap();
        assert!(ci.contains("stages: [build, image, deploy]\n"), "{ci}");
        assert!(ci.contains("    - sh k8s/deploy.sh . shop prod \"$CI_REGISTRY_IMAGE:$CI_COMMIT_SHA\"\n"), "{ci}");
        assert!(ci.contains("    - if: $CI_COMMIT_TAG =~ /^v/\n      when: manual\n"), "{ci}");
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

        // An app removed from Kubernetes leaves k8s/dev and the deployments; the workspace can't
        // drop Kubernetes while it deploys.
        let orders = Project::load(&root.join("apps/orders")).unwrap();
        crate::deploy::remove(&orders, "kubernetes", false).unwrap();
        let dev = std::fs::read_to_string(root.join("k8s/dev/kustomization.yaml")).unwrap();
        assert!(!dev.contains("apps/orders"), "{dev}");
        let ci = std::fs::read_to_string(root.join(".github/workflows/ci.yml")).unwrap();
        assert!(!ci.contains("app: orders,"), "{ci}");
        let error = crate::deploy::remove_from_workspace(&root, "kubernetes", false).err().unwrap().to_string();
        assert!(error.contains("marlin remove deployment"), "{error}");
        std::fs::remove_dir_all(&root).unwrap();
    }
}
