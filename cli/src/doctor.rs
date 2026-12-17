//! `marlin doctor`: checks the setup and says how to fix each problem.

use std::process::Command;

use anyhow::Result;
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

#[derive(Clone, Copy, PartialEq)]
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

    match java_major() {
        Some(v) if v >= 25 => add("jdk", Status::Ok, format!("Java {v}")),
        Some(v) => add("jdk", Status::Fail, format!("Java {v} found; Black Marlin needs JDK 25 or newer (the current LTS).")),
        None => add("jdk", Status::Fail, "No `java` on PATH. Install JDK 25 and set JAVA_HOME.".into()),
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

    let env_tracked = Command::new("git")
        .args(["ls-files", "--error-unmatch", ".env"])
        .current_dir(&project.root)
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false);
    if env_tracked {
        add(".env", Status::Fail, ".env is tracked by git and may leak secrets. Run `git rm --cached .env` and keep it in .gitignore.".into());
    } else if project.root.join(".env.example").is_file() {
        add(".env", Status::Ok, ".env not tracked; .env.example present".into());
    } else {
        add(".env", Status::Warn, "No .env.example to show which variables the app needs.".into());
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

fn java_major() -> Option<u32> {
    let out = Command::new("java").arg("-version").output().ok()?;
    let text = String::from_utf8_lossy(&out.stderr).to_string() + &String::from_utf8_lossy(&out.stdout);
    let line = text.lines().find(|l| l.contains("version \""))?;
    let version = line.split('"').nth(1)?;
    let major = version.strip_prefix("1.").unwrap_or(version);
    major.split(['.', '-', '+']).next()?.parse().ok()
}
