//! Running, building and testing through the project's Gradle wrapper.
//!
//! `marlin start [profile] --watch` builds the app's distribution, runs its launcher with
//! MARLIN_PROFILE set, and restarts it when a source file changes. In-JVM reload (keeping the JVM
//! and swapping class loaders) is the planned next step.

use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, SystemTime};

use anyhow::{bail, Context, Result};

use crate::project::Project;

pub fn gradle_command(project: &Project) -> Command {
    let wrapper = project.root.join(if cfg!(windows) { "gradlew.bat" } else { "gradlew" });
    let mut cmd = if wrapper.is_file() { Command::new(wrapper) } else { Command::new("gradle") };
    cmd.current_dir(&project.root);
    cmd
}

/// Runs Gradle tasks, streaming their output.
pub fn gradle(project: &Project, tasks: &[&str]) -> Result<()> {
    let status = gradle_command(project)
        .args(tasks)
        .status()
        .context("cannot run Gradle. Is the gradlew script present and executable?")?;
    if !status.success() {
        bail!("gradle {} failed", tasks.join(" "));
    }
    Ok(())
}

pub fn build(project: &Project, native: bool) -> Result<()> {
    if native {
        let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
        if !build.contains("org.graalvm.buildtools.native") {
            bail!("native builds need the GraalVM plugin: run `marlin add native` first.");
        }
        return gradle(project, &["nativeCompile"]);
    }
    gradle(project, &["build", "installDist"])?;
    crate::metadata::mark_built(project);
    let name = root_project_name(project);
    eprintln!("Built build/install/{name}. Run it with build/install/{name}/bin/{name}, or `marlin start <profile>`.");
    Ok(())
}

pub fn format(project: &Project) -> Result<()> {
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    if !build.contains("com.diffplug.spotless") {
        bail!("formatting needs Spotless: run `marlin add format` first.");
    }
    gradle(project, &["spotlessApply"])
}

pub fn start(project: &Project, profile: Option<&str>, watch: bool) -> Result<()> {
    if let Some(p) = profile {
        for part in p.split(',') {
            if part.is_empty() || !part.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_') {
                bail!("invalid profile name '{part}'. Use letters, digits, '-' and '_'.");
            }
        }
    }
    let launcher = launcher_path(project);
    let mut snapshot = newest_source_change(project);
    let mut child = build_and_spawn(project, &launcher, profile, watch)?;
    if !watch {
        let status = child.as_mut().map(|c| c.wait()).transpose()?;
        return match status {
            Some(s) if !s.success() => bail!("the app exited with {s}"),
            _ => Ok(()),
        };
    }
    eprintln!("Watching src/ for changes. Press Ctrl+C to stop.");
    loop {
        std::thread::sleep(Duration::from_millis(500));
        let now = newest_source_change(project);
        if now > snapshot {
            snapshot = now;
            eprintln!("\nChange detected: rebuilding and restarting…");
            if let Some(mut c) = child.take() {
                stop_gracefully(&mut c);
            }
            child = build_and_spawn(project, &launcher, profile, true)?;
        }
    }
}

/// Stops the app the way Ctrl+C or a container stop does (SIGTERM), so its graceful shutdown runs:
/// requests in progress finish and providers close. Kills it if it's still running after 15 s.
fn stop_gracefully(child: &mut Child) {
    #[cfg(unix)]
    {
        let asked = Command::new("kill").args(["-TERM", &child.id().to_string()]).status().is_ok_and(|s| s.success());
        if asked {
            let deadline = std::time::Instant::now() + Duration::from_secs(15);
            while std::time::Instant::now() < deadline {
                if let Ok(Some(_)) = child.try_wait() {
                    return;
                }
                std::thread::sleep(Duration::from_millis(100));
            }
            eprintln!("The app didn't stop within 15 s of SIGTERM; killing it.");
        }
    }
    let _ = child.kill();
    let _ = child.wait();
}

fn build_and_spawn(project: &Project, launcher: &Path, profile: Option<&str>, keep_going: bool) -> Result<Option<Child>> {
    let built = gradle_command(project).args(["-q", "installDist"]).status().context("cannot run Gradle")?;
    if !built.success() {
        if keep_going {
            eprintln!("Build failed. Fix the error and save; marlin will try again.");
            return Ok(None);
        }
        bail!("the build failed");
    }
    crate::metadata::mark_built(project);
    let mut cmd = Command::new(launcher);
    cmd.current_dir(&project.root).stdin(Stdio::inherit());
    if let Some(p) = profile {
        cmd.env("MARLIN_PROFILE", p).arg(format!("--profile={p}"));
    }
    Ok(Some(cmd.spawn().with_context(|| format!("cannot start {}", launcher.display()))?))
}

fn launcher_path(project: &Project) -> PathBuf {
    let name = root_project_name(project);
    let script = if cfg!(windows) { format!("{name}.bat") } else { name.clone() };
    project.root.join("build/install").join(&name).join("bin").join(script)
}

/// `rootProject.name` from settings.gradle.kts, else the project name.
pub fn root_project_name(project: &Project) -> String {
    let settings = std::fs::read_to_string(project.root.join("settings.gradle.kts")).unwrap_or_default();
    settings
        .lines()
        .find_map(|l| {
            let l = l.trim();
            l.strip_prefix("rootProject.name")
                .and_then(|rest| rest.split('"').nth(1))
                .map(str::to_string)
        })
        .unwrap_or_else(|| project.name.clone())
}

/// The newest modification time under src/ and of the build files.
fn newest_source_change(project: &Project) -> SystemTime {
    let mut newest = SystemTime::UNIX_EPOCH;
    let mut stack = vec![project.root.join("src")];
    for f in ["build.gradle.kts", "settings.gradle.kts"] {
        if let Ok(m) = std::fs::metadata(project.root.join(f)).and_then(|m| m.modified()) {
            newest = newest.max(m);
        }
    }
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let p = e.path();
            if p.is_dir() {
                stack.push(p);
            } else if let Ok(m) = e.metadata().and_then(|m| m.modified()) {
                newest = newest.max(m);
            }
        }
    }
    newest
}
