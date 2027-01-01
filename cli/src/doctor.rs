//! `marlin doctor`: checks the setup and says how to fix each problem.

use std::process::Command;

use anyhow::Result;
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

#[derive(Clone, Copy, Debug, PartialEq)]
enum Status {
    Ok,
    Warn,
    Fail,
}

struct Check {
    name: &'static str,
    status: Status,
    detail: String,
}

pub fn run(project: &Project) -> Result<Output> {
    let mut checks = Vec::new();
    let mut add = |name, status, detail: String| checks.push(Check { name, status, detail });

    add("project", Status::Ok, format!("{} ({})", project.name, project.base_package));
    if project.architecture_set {
        add("architecture", Status::Ok, project.architecture.summary().to_string());
    } else {
        add(
            "architecture",
            Status::Warn,
            "marlin.yml has no `architecture`, so `marlin g` uses feature (flat folders, as before). Add \
             `architecture: feature` to keep that, or layer, hexagonal or modular for new code."
                .into(),
        );
    }

    use crate::java::{GRADLE_MIN, WANTED};
    match crate::java::current().map(|f| f.major) {
        Some(v) if v >= WANTED => add("jdk", Status::Ok, format!("Java {v}")),
        Some(v) if v >= GRADLE_MIN => add(
            "jdk",
            Status::Warn,
            format!(
                "Java {v}: Gradle downloads Java {WANTED} for the build, but `java` and your IDE use {v}. Run `marlin java install`, \
                 then `marlin java use {WANTED} --global`."
            ),
        ),
        Some(v) => add(
            "jdk",
            Status::Fail,
            format!("Java {v} is too old for Gradle, and the app needs Java {WANTED}. Run `marlin java install`, then `marlin java use {WANTED} --global`."),
        ),
        None => add("jdk", Status::Fail, format!("No Java found. Run `marlin java install` to install Java {WANTED}.")),
    }

    let wrapper = project.root.join(if cfg!(windows) { "gradlew.bat" } else { "gradlew" });
    if wrapper.is_file() {
        add("gradle wrapper", Status::Ok, "gradlew present".into());
    } else {
        add("gradle wrapper", Status::Warn, "No gradlew; marlin will use `gradle` from PATH.".into());
    }

    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    if build.contains("dev.blackmarlin:marlin-processor") {
        add("build", Status::Ok, "annotation processor configured".into());
    } else {
        add("build", Status::Fail, "build.gradle.kts has no annotationProcessor(\"dev.blackmarlin:marlin-processor\"); modules won't be wired.".into());
    }
    if !build.contains("// marlin:dependencies-end") {
        add("build markers", Status::Warn, "No `// marlin:dependencies-end` marker; `marlin add` can't edit dependencies.".into());
    }

    let resources = project.resources();
    if resources.join("application.yml").is_file() {
        let profiles: Vec<String> = std::fs::read_dir(&resources)
            .map(|d| {
                d.flatten()
                    .filter_map(|e| {
                        let n = e.file_name().to_string_lossy().to_string();
                        n.strip_prefix("application-").and_then(|r| r.strip_suffix(".yml")).map(str::to_string)
                    })
                    .collect()
            })
            .unwrap_or_default();
        add("config", Status::Ok, format!("application.yml; profiles: {}", if profiles.is_empty() { "none".into() } else { profiles.join(", ") }));
    } else {
        add("config", Status::Warn, "No src/main/resources/application.yml.".into());
    }

    if project.base_dir().join("AppModule.java").is_file() {
        add("root module", Status::Ok, "AppModule.java".into());
    } else {
        add("root module", Status::Warn, format!("No AppModule.java in {}; generators fall back to the nearest module.", project.base_package));
    }

    let tracked_env = tracked_env_files(&project.root);
    if !tracked_env.is_empty() {
        let (status, detail) = tracked_env_check(&tracked_env);
        add(".env", status, detail);
    } else if project.root.join(".env.example").is_file() {
        add(".env", Status::Ok, ".env not tracked; .env.example present".into());
    } else {
        add(".env", Status::Warn, "No .env.example to show which variables the app needs.".into());
    }

    if let Some((status, detail)) = compression(project) {
        add("compression", status, detail);
    }
    if let Some(file) = old_encryption_name(&project.resources()) {
        add(
            "encryption",
            Status::Warn,
            format!(
                "{file} sets marlin.data.encryption, the old name of marlin.encryption. It still works; rename the keys \
                 to marlin.encryption.* (in secrets files: `marlin secrets set` the new key, then `marlin secrets remove` the old)."
            ),
        );
    }

    if let Some(detail) = push_without_credentials(&project.root, &build) {
        add("firebase", Status::Warn, detail);
    }

    match crate::metadata::load(project) {
        Ok(m) if m.stale => add("metadata", Status::Warn, "marlin-metadata.json is older than the sources. Run `marlin build`.".into()),
        Ok(_) => add("metadata", Status::Ok, "marlin-metadata.json is up to date".into()),
        Err(_) => add("metadata", Status::Warn, "Not built yet; routes, graph and explain need `marlin build`.".into()),
    }

    let mut text = String::new();
    for c in &checks {
        let mark = match c.status {
            Status::Ok => "✓",
            Status::Warn => "!",
            Status::Fail => "✗",
        };
        text.push_str(&format!("{mark} {:<16} {}\n", c.name, c.detail));
    }
    let failures = checks.iter().filter(|c| c.status == Status::Fail).count();
    let warnings = checks.iter().filter(|c| c.status == Status::Warn).count();
    text.push_str(&format!("\n{failures} problem(s), {warnings} warning(s)\n"));
    let json_checks: Vec<_> = checks
        .iter()
        .map(|c| {
            json!({ "check": c.name, "status": match c.status { Status::Ok => "ok", Status::Warn => "warn", Status::Fail => "fail" },
                    "detail": c.detail })
        })
        .collect();
    Ok(Output::new(json!({ "checks": json_checks, "failures": failures, "warnings": warnings }), text))
}

/// Response compression in prod (ADR 0052): a warning when a proxy in the deployment files already
/// compresses, so the app would spend CPU on work the proxy does. Nothing when compression is off.
fn compression(project: &Project) -> Option<(Status, String)> {
    let read = |file: &str| crate::yaml::flatten(&std::fs::read_to_string(project.resources().join(file)).unwrap_or_default());
    let key = "marlin.server.compression.enabled";
    let (base, prod) = (read("application.yml"), read("application-prod.yml"));
    if prod.get(key).or(base.get(key)).map(|v| v.trim()) != Some("true") {
        return None;
    }
    Some(match compressing_proxy(&project.root, &project.root, 0) {
        Some(file) => (
            Status::Warn,
            format!(
                "{key} is on for prod, and {file} compresses responses too, so the app spends CPU on the proxy's work. \
                 Set it to false in application-prod.yml, or turn the proxy's compression off."
            ),
        ),
        None => (Status::Ok, "on; no compressing proxy in the deployment files".into()),
    })
}

/// The first deployment file, relative to the project, that turns on a proxy's compression:
/// nginx's `gzip on`, a Caddyfile's `encode`, or Traefik's `compress` middleware.
fn compressing_proxy(root: &std::path::Path, dir: &std::path::Path, depth: usize) -> Option<String> {
    let mut entries: Vec<_> = std::fs::read_dir(dir).ok()?.flatten().map(|e| e.path()).collect();
    entries.sort();
    for path in entries {
        let name = path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
        if path.is_dir() {
            let skipped = name.starts_with('.') || ["build", "target", "node_modules", "src", "gradle"].contains(&name.as_str());
            if depth < 3 && !skipped {
                if let Some(found) = compressing_proxy(root, &path, depth + 1) {
                    return Some(found);
                }
            }
            continue;
        }
        let kind = if name == "Caddyfile" {
            "caddy"
        } else if name.ends_with(".conf") {
            "nginx"
        } else if name.ends_with(".yml") || name.ends_with(".yaml") || name.ends_with(".toml") {
            "traefik"
        } else {
            continue;
        };
        let text = std::fs::read_to_string(&path).unwrap_or_default();
        let compresses = text.lines().map(str::trim).filter(|l| !l.starts_with('#')).any(|l| match kind {
            "caddy" => l == "encode" || l.starts_with("encode "),
            "nginx" => l.starts_with("gzip on"),
            _ => (l.contains("traefik.http.middlewares.") && l.contains(".compress")) || l.starts_with("compress: {}"),
        });
        if compresses {
            // With / on every OS: it's shown in a message, and the same on Windows.
            return Some(path.strip_prefix(root).unwrap_or(&path).to_string_lossy().replace('\\', "/"));
        }
    }
    None
}

/// The first config or secrets file, relative to the resources, that still sets keys under
/// `marlin.data.encryption` (ADR 0053 renamed it `marlin.encryption`).
fn old_encryption_name(resources: &std::path::Path) -> Option<String> {
    let mut files: Vec<_> = std::fs::read_dir(resources).ok()?.flatten().map(|e| e.path()).collect();
    files.sort();
    files.into_iter().find_map(|path| {
        let name = path.file_name()?.to_string_lossy().to_string();
        let config = (name.starts_with("application") || name.starts_with("secrets-"))
            && (name.ends_with(".yml") || name.ends_with(".yaml"));
        let text = if config { std::fs::read_to_string(&path).ok()? } else { return None };
        let flat = crate::yaml::flatten(&text);
        let secrets = flat.keys().filter_map(|k| k.strip_prefix("secrets.")).map(str::to_string);
        let old = flat.keys().cloned().chain(secrets).any(|k| k.starts_with("marlin.data.encryption."));
        old.then_some(name)
    })
}

/// The `.env` check for tracked env files: a failure with the exact remove commands.
fn tracked_env_check(tracked: &[String]) -> (Status, String) {
    let files = tracked.join(", ");
    let commands = tracked
        .iter()
        .map(|f| format!("git rm --cached -- {}", shell_quote(f)))
        .collect::<Vec<_>>()
        .join("; ");
    let (keep, secrets) = if tracked.len() == 1 {
        ("keep it", "the secrets it held")
    } else {
        ("keep them", "the secrets they held")
    };
    (
        Status::Fail,
        format!("{files} tracked by git and may leak secrets. Run `{commands}` and {keep} in .gitignore, then rotate {secrets}."),
    )
}

/// Quote a path for a POSIX shell, so a name with spaces or shell syntax is safe to copy.
fn shell_quote(path: &str) -> String {
    format!("'{}'", path.replace('\'', "'\\''"))
}

/// `.env` files in the git index: `.env` and `.env.*` except `.env.example`.
fn tracked_env_files(root: &std::path::Path) -> Vec<String> {
    let Ok(output) = Command::new("git")
        .args(["ls-files", "-z"])
        .current_dir(root)
        .output()
    else {
        return Vec::new();
    };
    if !output.status.success() {
        return Vec::new();
    }
    let mut files: Vec<String> = String::from_utf8_lossy(&output.stdout)
        .split('\0')
        .filter(|s| !s.is_empty())
        .filter(|s| {
            let name = s.rsplit('/').next().unwrap_or(s);
            name == ".env" || (name.starts_with(".env.") && name != ".env.example")
        })
        .map(str::to_string)
        .collect();
    files.sort();
    files.dedup();
    files
}

/// Push through FCM needs credentials (ADR 0063): a warning when the app builds a `Push` and `.env`
/// sets no `FIREBASE_CREDENTIALS`. Only whether it's set is read, never its value.
fn push_without_credentials(root: &std::path::Path, build: &str) -> Option<String> {
    if !build.contains("dev.blackmarlin:marlin-firebase") || !java_contains(&root.join("src/main/java"), "Push.builder(") {
        return None;
    }
    let env = std::fs::read_to_string(root.join(".env")).unwrap_or_default();
    let set = env.lines().filter_map(|l| l.trim().strip_prefix("FIREBASE_CREDENTIALS=")).any(|v| !v.trim().is_empty());
    (!set).then(|| "The app sends push messages through FCM, and .env sets no FIREBASE_CREDENTIALS. Set it to a service \
        account key's JSON or file path (Firebase console, Service accounts), unless the app runs on Google Cloud."
        .to_string())
}

fn java_contains(dir: &std::path::Path, text: &str) -> bool {
    let Ok(entries) = std::fs::read_dir(dir) else { return false };
    entries.flatten().any(|e| {
        let path = e.path();
        if path.is_dir() {
            java_contains(&path, text)
        } else {
            path.extension().is_some_and(|x| x == "java") && std::fs::read_to_string(&path).is_ok_and(|t| t.contains(text))
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tracked_env_files_are_found_but_env_example_is_allowed() {
        let root = std::env::temp_dir().join(format!("marlin-doctor-env-{}", std::process::id()));
        std::fs::create_dir_all(root.join("config")).unwrap();
        let git = |args: &[&str]| {
            assert!(Command::new("git").args(args).current_dir(&root).output().unwrap().status.success(), "git {args:?}");
        };
        git(&["init", "-q"]);
        std::fs::write(root.join(".env.example"), "APP_KEY=\n").unwrap();
        std::fs::write(root.join(".env.local"), "APP_KEY=secret\n").unwrap();
        std::fs::write(root.join("config/.env.prod"), "APP_KEY=secret\n").unwrap();
        git(&["add", "-f", ".env.example", ".env.local", "config/.env.prod"]);
        assert_eq!(tracked_env_files(&root), vec![".env.local", "config/.env.prod"]);
        std::fs::write(root.join(".env"), "APP_KEY=secret\n").unwrap();
        git(&["add", "-f", ".env"]);
        assert_eq!(tracked_env_files(&root), vec![".env", ".env.local", "config/.env.prod"]);
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn tracked_env_check_fails_and_quotes_each_path() {
        let (status, detail) = tracked_env_check(&[".env".into(), ".env.x'; rm -rf ~ #".into()]);
        assert_eq!(status, Status::Fail);
        assert!(
            detail.contains("Run `git rm --cached -- '.env'; git rm --cached -- '.env.x'\\''; rm -rf ~ #'`"),
            "{detail}"
        );
        assert!(detail.contains("keep them in .gitignore"), "{detail}");
        assert!(detail.contains("the secrets they held"), "{detail}");
        let (status, detail) = tracked_env_check(&[".env.local".into()]);
        assert_eq!(status, Status::Fail);
        assert!(detail.contains("git rm --cached -- '.env.local'"), "{detail}");
        assert!(detail.contains("keep it in .gitignore"), "{detail}");
        assert!(detail.contains("the secrets it held"), "{detail}");
    }

    #[test]
    fn push_without_credentials_is_a_warning_until_env_sets_them() {
        let root = std::env::temp_dir().join(format!("marlin-doctor-push-{}", std::process::id()));
        std::fs::create_dir_all(root.join("src/main/java/com/acme/firebase")).unwrap();
        let build = "implementation(\"dev.blackmarlin:marlin-firebase\") // marlin:firebase\n";
        assert_eq!(push_without_credentials(&root, build), None, "no Push, no warning");
        std::fs::write(root.join("src/main/java/com/acme/firebase/PushModule.java"), "return Push.builder().fromConfig(config)").unwrap();
        let warning = push_without_credentials(&root, build).expect("a warning");
        assert!(warning.contains("sets no FIREBASE_CREDENTIALS"), "{warning}");
        std::fs::write(root.join(".env"), "FIREBASE_CREDENTIALS=\n").unwrap();
        assert!(push_without_credentials(&root, build).is_some(), "empty counts as unset");
        std::fs::write(root.join(".env"), "FIREBASE_CREDENTIALS=/keys/firebase.json\n").unwrap();
        assert_eq!(push_without_credentials(&root, build), None);
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn a_proxy_that_compresses_is_found_in_the_deployment_files() {
        let root = std::env::temp_dir().join(format!("marlin-doctor-proxy-{}", std::process::id()));
        std::fs::create_dir_all(root.join("deploy/nginx")).unwrap();
        std::fs::create_dir_all(root.join("src/main")).unwrap();
        std::fs::write(root.join("src/main/site.conf"), "gzip on;\n").unwrap();
        assert_eq!(compressing_proxy(&root, &root, 0), None, "sources aren't deployment files");
        std::fs::write(root.join("deploy/nginx/app.conf"), "server {\n  # gzip on;\n  listen 80;\n}\n").unwrap();
        assert_eq!(compressing_proxy(&root, &root, 0), None, "a commented line doesn't count");
        std::fs::write(root.join("deploy/nginx/app.conf"), "server {\n  gzip on;\n}\n").unwrap();
        assert_eq!(compressing_proxy(&root, &root, 0).as_deref(), Some("deploy/nginx/app.conf"));
        std::fs::write(root.join("Caddyfile"), "example.com {\n  encode gzip zstd\n}\n").unwrap();
        assert_eq!(compressing_proxy(&root, &root, 0).as_deref(), Some("Caddyfile"), "sorted, so the root's file first");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn the_old_encryption_name_is_found_in_config_and_secrets_files() {
        let dir = std::env::temp_dir().join(format!("marlin-doctor-encryption-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("application.yml"), "marlin:\n  encryption:\n    primary: k1\n").unwrap();
        assert_eq!(old_encryption_name(&dir), None, "the new name is fine");
        let sealed = "secrets:\n  marlin.data.encryption.keys.k1: |\n    -----BEGIN AGE ENCRYPTED FILE-----\n    YWdl\n";
        std::fs::write(dir.join("secrets-prod.yml"), format!("recipients:\n  - age1x\n{sealed}")).unwrap();
        assert_eq!(old_encryption_name(&dir).as_deref(), Some("secrets-prod.yml"));
        std::fs::write(dir.join("application-dev.yml"), "marlin.data.encryption.primary: k1\n").unwrap();
        assert_eq!(old_encryption_name(&dir).as_deref(), Some("application-dev.yml"), "sorted, so application files first");
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
