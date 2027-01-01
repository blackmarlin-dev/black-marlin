//! Running, building and testing through the project's Gradle wrapper.
//!
//! `marlin start [profile] --watch` builds the app's distribution, runs its launcher with
//! MARLIN_PROFILE set, and restarts it when a source file changes or r is pressed (see keys.rs).
//! In-JVM reload (keeping the JVM and swapping class loaders) is the planned next step.

use std::io::IsTerminal;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, SystemTime};

use anyhow::{bail, Context, Result};

use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::Arc;

use crate::keys::{self, Key, Keys, Shown};
use crate::project::Project;

pub fn gradle_command(project: &Project) -> Command {
    let script = if cfg!(windows) { "gradlew.bat" } else { "gradlew" };
    // A workspace's apps and libraries share the wrapper at its root (ADR 0056). Run from the
    // project's folder, Gradle picks the workspace's settings and runs the tasks of that project.
    let wrapper = std::iter::once(project.root.clone())
        .chain(project.workspace.clone())
        .map(|dir| dir.join(script))
        .find(|w| w.is_file());
    let mut cmd = match wrapper {
        Some(w) => Command::new(w),
        None => Command::new("gradle"),
    };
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
        bail!("gradle {} failed{}", tasks.join(" "), maven_local_hint(project));
    }
    Ok(())
}

/// When the app reads Maven Central only, a failed build may be its Black Marlin version not
/// being on Maven Central yet: say how to use Maven Local.
fn maven_local_hint(project: &Project) -> String {
    match maven_local_advice(project.workspace.as_deref().unwrap_or(&project.root)) {
        Some(advice) => format!(". If Gradle couldn't find dev.blackmarlin:marlin-bom: {advice}"),
        None => String::new(),
    }
}

/// How to build against Maven Local when the project's build reads Maven Central only, such as
/// "Black Marlin 0.1.0 isn't on Maven Central yet, but it's in Maven Local: add ...". None when the
/// build already reads Maven Local or names no Black Marlin version. `root` is an app's folder
/// or a workspace's root: a workspace lists its repositories in settings.gradle.kts and its
/// version in gradle/libs.versions.toml; an app lists both in build.gradle.kts.
pub(crate) fn maven_local_advice(root: &std::path::Path) -> Option<String> {
    let read = |name: &str| std::fs::read_to_string(root.join(name)).unwrap_or_default();
    let quoted = |text: &str, prefix: &str| {
        text.lines().find_map(|l| l.trim().strip_prefix(prefix).and_then(|v| v.strip_suffix('"')).map(str::to_string))
    };
    let (file, repositories, version) = match quoted(&read("gradle/libs.versions.toml"), "marlin = \"") {
        Some(version) if root.join("settings.gradle.kts").is_file() => ("settings.gradle.kts", read("settings.gradle.kts"), version),
        _ => {
            let build = read("build.gradle.kts");
            let version = quoted(&build, "val marlinVersion = \"")?;
            ("build.gradle.kts", build, version)
        }
    };
    if repositories.contains("mavenLocal()") {
        return None;
    }
    let home = std::env::var_os("HOME").or_else(|| std::env::var_os("USERPROFILE"));
    let local = home.map(|h| std::path::PathBuf::from(h).join(".m2/repository/dev/blackmarlin/marlin-bom").join(&version));
    Some(if local.is_some_and(|dir| dir.is_dir()) {
        format!(
            "Black Marlin {version} isn't on Maven Central yet, but it's in Maven Local: add `mavenLocal()` above \
             `mavenCentral()` in {file}"
        )
    } else {
        format!(
            "Black Marlin {version} isn't on Maven Central yet. Run `./gradlew publishToMavenLocal` in the black-marlin \
             repository, then add `mavenLocal()` above `mavenCentral()` in {file}"
        )
    })
}

pub fn build(project: &Project, native: bool) -> Result<()> {
    if native {
        let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
        if !build.contains("org.graalvm.buildtools.native") {
            bail!("native builds need the GraalVM plugin: run `marlin add native` first.");
        }
        if !has_native_image() {
            bail!(
                "native builds need GraalVM for JDK 25, and native-image wasn't found in GRAALVM_HOME, JAVA_HOME or PATH. \
                 Install it (`sdk install java 25.0.1-graalce`, or from graalvm.org) and set GRAALVM_HOME to it."
            );
        }
        gradle(project, &["nativeCompile"])?;
        let name = root_project_name(project);
        eprintln!("Built build/native/nativeCompile/{name}. Run it with build/native/nativeCompile/{name}.");
        return Ok(());
    }
    gradle(project, &["build", "installDist"])?;
    crate::metadata::mark_built(project);
    if let Some(note) = crate::tsclient::refresh(project) {
        eprintln!("{note}");
    }
    crate::config_cmd::check_after_build(project)?;
    let name = root_project_name(project);
    eprintln!("Built build/install/{name}. Run it with build/install/{name}/bin/{name}, or `marlin start <profile>`.");
    Ok(())
}

/// native-image in GRAALVM_HOME or JAVA_HOME (where the GraalVM Gradle plugin looks), or on PATH.
fn has_native_image() -> bool {
    let exe = if cfg!(windows) { "native-image.cmd" } else { "native-image" };
    let in_home = |var: &str| std::env::var_os(var).is_some_and(|home| std::path::Path::new(&home).join("bin").join(exe).is_file());
    in_home("GRAALVM_HOME")
        || in_home("JAVA_HOME")
        || std::env::var_os("PATH").is_some_and(|path| std::env::split_paths(&path).any(|dir| dir.join(exe).is_file()))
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
    // In dev, a taken port of Marlin's range moves to the next free one, here as in the app, so
    // the addresses marlin prints and opens are the ones the app listens on.
    let moved = moved_dev_port(project, profile);
    let args: Vec<String> = moved.iter().map(|p| format!("--marlin.server.port={p}")).collect();
    let port = moved.map(|p| p.to_string()).unwrap_or_else(|| app_port(project, profile));
    watch_stop_signals();
    if !watch {
        let Spawned::Running(mut child) = spawn(project, &launcher, profile, None, &args, None, None)? else {
            bail!("the build failed");
        };
        let status = loop {
            if stop_requested() {
                stop_gracefully(&mut child);
                return Ok(());
            }
            if let Some(status) = child.try_wait()? {
                break status;
            }
            std::thread::sleep(Duration::from_millis(100));
        };
        if !status.success() {
            bail!("the app exited with {status}");
        }
        return Ok(());
    }
    let keys = Keys::listen();
    let shown = keys.as_ref().map(|k| Shown {
        dev_ui: has_module(project, "marlin-dev"),
        docs: has_module(project, "marlin-openapi"),
        line_mode: k.line_mode,
        workspace: false,
    });
    let color = crate::style::enabled(std::io::stdout().is_terminal());
    // The keys go under the app's banner: in full the first time, on one line after a restart.
    let ready: Option<Ready> = shown.map(|shown| {
        let first = Arc::new(AtomicBool::new(true));
        Arc::new(move || {
            Some(if first.swap(false, Ordering::SeqCst) { keys::block(&shown, color) } else { keys::summary(&shown, color) })
        }) as Ready
    });
    let mut snapshot = newest_source_change(project);
    let mut child = match spawn(project, &launcher, profile, keys.as_ref(), &args, None, ready.clone())? {
        Spawned::Running(c) => Some(c),
        Spawned::BuildFailed => {
            build_failed(keys.is_some());
            None
        }
        Spawned::Quit => return Ok(()),
    };
    match &keys {
        Some(_) => eprintln!("Watching src/ for changes. The keys show once the app is ready."),
        None => eprintln!("Watching src/ for changes. Press Ctrl+C to stop."),
    }
    loop {
        let pressed = match &keys {
            Some(k) => k.next(Duration::from_millis(500)),
            None => {
                std::thread::sleep(Duration::from_millis(500));
                None
            }
        };
        let pressed = if stop_requested() { Some(Key::Quit) } else { pressed };
        let reason = match pressed {
            Some(Key::Restart) => Some("Restarting"),
            Some(Key::Quit) => {
                eprintln!("\nStopping…");
                if let Some(mut c) = child.take() {
                    stop_gracefully(&mut c);
                }
                return Ok(());
            }
            Some(Key::Clear) => {
                eprint!("\x1b[2J\x1b[3J\x1b[H");
                None
            }
            Some(Key::Help) => {
                if let Some(shown) = &shown {
                    eprint!("\n{}", keys::block(shown, color));
                }
                None
            }
            Some(Key::OpenDevUi) => {
                open_page(project, &port, "marlin-dev", "dev-ui", "/_marlin", "Dev UI");
                None
            }
            Some(Key::OpenDocs) => {
                let path = config_value(project, profile, "marlin.openapi.ui-path").unwrap_or_else(|| "/docs".into());
                open_page(project, &port, "marlin-openapi", "openapi", &path, "API docs");
                None
            }
            None => {
                let now = newest_source_change(project);
                if now > snapshot {
                    snapshot = now;
                    Some("Change detected: rebuilding and restarting")
                } else {
                    if let Some(c) = child.as_mut() {
                        if let Ok(Some(status)) = c.try_wait() {
                            child = None;
                            eprintln!("\nThe app stopped ({status}). Save a file{} to start it again.",
                                if keys.is_some() { " or press r" } else { "" });
                        }
                    }
                    None
                }
            }
        };
        if let Some(reason) = reason {
            snapshot = snapshot.max(newest_source_change(project));
            eprintln!("\n{reason}…");
            if let Some(mut c) = child.take() {
                stop_gracefully(&mut c);
            }
            child = match spawn(project, &launcher, profile, keys.as_ref(), &args, None, ready.clone())? {
                Spawned::Running(c) => Some(c),
                Spawned::BuildFailed => {
                    build_failed(keys.is_some());
                    None
                }
                Spawned::Quit => return Ok(()),
            };
        }
    }
}

fn build_failed(keys: bool) {
    eprintln!("Build failed. Fix the error and save{}; marlin will try again.", if keys { ", or press r" } else { "" });
}

/// How a build and start ended.
enum Spawned {
    Running(Child),
    /// The build failed; Gradle has printed why.
    BuildFailed,
    /// q was pressed during the build.
    Quit,
}

/// Opens a page of the running app, or says which capability serves it.
fn open_page(project: &Project, port: &str, module: &str, capability: &str, path: &str, what: &str) {
    if !has_module(project, module) {
        eprintln!("\nThis app has no {what}: run `marlin add {capability}`.");
        return;
    }
    let url = format!("http://localhost:{port}{path}");
    if crate::keys::open(&url) {
        eprintln!("\nOpened {url}");
    } else {
        eprintln!("\nOpen {url} in your browser.");
    }
}

/// Whether build.gradle.kts depends on a Black Marlin module (`marlin-dev`, not `marlin-devices`).
fn has_module(project: &Project, module: &str) -> bool {
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    depends_on(&build, module)
}

fn depends_on(build: &str, module: &str) -> bool {
    let id = format!("dev.blackmarlin:{module}");
    build.match_indices(&id).any(|(at, _)| matches!(build[at + id.len()..].chars().next(), Some('"' | ':')))
}

/// With the dev profile, when another program holds the app's port and it's in Marlin's range,
/// the next free port of the range; None when the port stays.
fn moved_dev_port(project: &Project, profile: Option<&str>) -> Option<u16> {
    if !profile.is_some_and(|p| p.split(',').any(|x| x == "dev")) {
        return None;
    }
    let wanted: u16 = app_port(project, profile).parse().ok()?;
    if !(DEFAULT_PORT..=LAST_PORT).contains(&wanted) || is_free(wanted) {
        return None;
    }
    let free = (wanted + 1..=LAST_PORT).find(|p| is_free(*p))?;
    eprintln!("Port {wanted} is taken, so the app listens on {free}. Set marlin.server.port to choose one.");
    Some(free)
}

/// The port the app listens on in `profile`: marlin.server.port, the default of a
/// `${PORT:6275}` placeholder, or Marlin's default port.
pub(crate) fn app_port(project: &Project, profile: Option<&str>) -> String {
    config_value(project, profile, "marlin.server.port")
        .and_then(|p| port_number(&p))
        .unwrap_or_else(|| DEFAULT_PORT.to_string())
}

/// Marlin's port (6275, "MARL" on a phone keypad) and the last of its range: new apps start at
/// the first, and workspace apps take the next free ones. The framework has the same numbers.
pub const DEFAULT_PORT: u16 = 6275;
pub const LAST_PORT: u16 = 6299;

/// `6275`, or the default of `${PORT:6275}`; None for anything else, such as 0.
pub(crate) fn port_number(value: &str) -> Option<String> {
    let value = value.trim();
    let digits = match value.strip_prefix("${").and_then(|v| v.strip_suffix('}')) {
        Some(inner) => inner.split_once(':')?.1.trim(),
        None => value,
    };
    (!digits.is_empty() && digits != "0" && digits.chars().all(|c| c.is_ascii_digit())).then(|| digits.to_string())
}

fn config_value(project: &Project, profile: Option<&str>, key: &str) -> Option<String> {
    let out = crate::config_cmd::run(project, profile).ok()?;
    out.json["values"].as_array()?.iter().find(|r| r["key"] == key)?["value"].as_str().map(str::to_string)
}

/// Set by SIGTERM or SIGHUP while marlin runs apps, such as `kill <pid>` or a closed terminal, so
/// the apps it started stop with it rather than keep their ports without it. (Ctrl+C reaches the
/// apps already: the terminal sends SIGINT to the whole process group.)
static STOP: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

#[cfg(unix)]
extern "C" fn request_stop(_: libc::c_int) {
    STOP.store(true, std::sync::atomic::Ordering::SeqCst);
}

/// From now on, SIGTERM and SIGHUP ask marlin to stop its apps and exit, instead of ending it at once.
fn watch_stop_signals() {
    #[cfg(unix)]
    // SAFETY: the handler only stores to an atomic, which is async-signal-safe.
    unsafe {
        libc::signal(libc::SIGTERM, request_stop as extern "C" fn(libc::c_int) as libc::sighandler_t);
        libc::signal(libc::SIGHUP, request_stop as extern "C" fn(libc::c_int) as libc::sighandler_t);
    }
}

fn stop_requested() -> bool {
    STOP.load(std::sync::atomic::Ordering::SeqCst)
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

/// Builds the app and starts it with `args`. With `keys`, q during the build cancels it and quits;
/// other keys typed meanwhile are dropped, since the build is already starting the app afresh.
/// With `prefix`, each line of the build's and the app's output is shown after it.
fn spawn(
    project: &Project,
    launcher: &Path,
    profile: Option<&str>,
    keys: Option<&Keys>,
    args: &[String],
    prefix: Option<&Prefix>,
    ready: Option<Ready>,
) -> Result<Spawned> {
    let mut gradle = gradle_command(project);
    gradle.args(["-q", "installDist"]);
    if keys.is_some() {
        gradle.stdin(Stdio::null());
    }
    if prefix.is_some() {
        gradle.stdout(Stdio::piped()).stderr(Stdio::piped());
    }
    let mut build = gradle.spawn().context("cannot run Gradle")?;
    if let Some(p) = prefix {
        forward(&mut build, Some(p), None);
    }
    let built = loop {
        if let Some(status) = build.try_wait().context("cannot run Gradle")? {
            break status;
        }
        if keys.and_then(Keys::poll) == Some(Key::Quit) {
            eprintln!("\nStopping the build…");
            let _ = build.kill();
            let _ = build.wait();
            return Ok(Spawned::Quit);
        }
        std::thread::sleep(Duration::from_millis(100));
    };
    if !built.success() {
        return Ok(Spawned::BuildFailed);
    }
    crate::metadata::mark_built(project);
    if let Some(note) = crate::tsclient::refresh(project) {
        match prefix {
            Some(p) => eprintln!("{} {note}", p.0),
            None => eprintln!("{note}"),
        }
    }
    let mut cmd = Command::new(launcher);
    cmd.current_dir(&project.root).stdin(if keys.is_some() { Stdio::null() } else { Stdio::inherit() });
    if let Some(p) = profile {
        cmd.env("MARLIN_PROFILE", p).arg(format!("--profile={p}"));
    }
    cmd.args(args);
    let piped = prefix.is_some() || ready.is_some();
    if piped {
        cmd.stdout(Stdio::piped()).stderr(Stdio::piped());
        // Through a pipe the app can't see the terminal, so it's told whether to use colour.
        if crate::style::enabled(std::io::stdout().is_terminal()) {
            cmd.env("FORCE_COLOR", "1");
        } else {
            cmd.env("NO_COLOR", "1");
        }
    }
    let mut child = cmd.spawn().with_context(|| format!("cannot start {}", launcher.display()))?;
    if piped {
        forward(&mut child, prefix, ready);
    }
    Ok(Spawned::Running(child))
}

pub fn launcher_path(project: &Project) -> PathBuf {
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

/// The newest modification time under src/ and of the build files. Template folders are left
/// out: the app reads them on each render in the dev profile, so an edit needs no restart.
/// In a workspace, the libraries an app uses count too: editing one restarts the app.
fn newest_source_change(project: &Project) -> SystemTime {
    let mut newest = SystemTime::UNIX_EPOCH;
    let skipped = [project.root.join("src/main/jte"), project.resources().join("templates")];
    let mut roots = vec![project.root.clone()];
    roots.extend(used_libraries(project));
    let mut stack: Vec<PathBuf> = roots.iter().map(|r| r.join("src")).collect();
    for root in &roots {
        for f in ["build.gradle.kts", "settings.gradle.kts"] {
            if let Ok(m) = std::fs::metadata(root.join(f)).and_then(|m| m.modified()) {
                newest = newest.max(m);
            }
        }
    }
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let p = e.path();
            if p.is_dir() {
                if !skipped.contains(&p) {
                    stack.push(p);
                }
            } else if let Ok(m) = e.metadata().and_then(|m| m.modified()) {
                newest = newest.max(m);
            }
        }
    }
    newest
}

/// The workspace libraries `project`'s build.gradle.kts names with `project(":libs:<name>")`.
fn used_libraries(project: &Project) -> Vec<PathBuf> {
    let Some(workspace) = &project.workspace else { return Vec::new() };
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    build
        .split("project(\":libs:")
        .skip(1)
        .filter_map(|rest| rest.split('"').next())
        .map(|name| workspace.join("libs").join(name))
        .filter(|dir| dir.is_dir())
        .collect()
}

// ---------------------------------------------------------------------------------------------
// Several services: `marlin dev` in the folder that holds them

/// One service of the folder while `marlin dev` runs them all.
struct Runner {
    member: crate::services::Member,
    port: u16,
    args: Vec<String>,
    prefix: Prefix,
    launcher: PathBuf,
    child: Option<Child>,
    snapshot: SystemTime,
}

/// Each line a child prints, after its service's name.
#[derive(Clone)]
struct Prefix(String);

/// `marlin dev` in a folder of services: builds and starts each on a port of its own, tells each
/// where the others are (`marlin.discovery.services.<name>`, which clients with `service:` read),
/// shows each line of output after the service's name, and rebuilds only the service whose files
/// changed.
pub fn start_all(dir: &Path) -> Result<()> {
    let members = crate::services::members(dir)?;
    if members.is_empty() {
        bail!("{} has no Black Marlin projects in its subfolders.", dir.display());
    }
    start_members(members, dir)
}

/// Runs these projects together, as [`start_all`] runs a folder's: a workspace's apps, or the ones
/// `marlin dev --project apps/a,apps/b` names.
pub fn start_projects(roots: &[PathBuf], dir: &Path) -> Result<()> {
    let members = crate::services::members_of(roots)?;
    if members.is_empty() {
        bail!("{} has no apps yet. Add one with `marlin g app <name>`.", dir.display());
    }
    start_members(members, dir)
}

fn start_members(members: Vec<crate::services::Member>, dir: &Path) -> Result<()> {
    let ports = free_ports(&members.iter().map(|m| m.port).collect::<Vec<_>>());
    let width = members.iter().map(|m| m.service.len()).max().unwrap_or(4);
    let color = std::io::stdout().is_terminal() && std::env::var_os("NO_COLOR").is_none();
    let addresses: Vec<(String, u16)> = members.iter().zip(&ports).map(|(m, p)| (m.service.clone(), *p)).collect();

    eprintln!("Running {} services from {}:", members.len(), dir.display());
    let mut runners = Vec::new();
    for (i, (member, port)) in members.into_iter().zip(ports).enumerate() {
        let moved = if port != member.port { format!("  ({} is taken)", member.port) } else { String::new() };
        eprintln!("  {:width$}  http://localhost:{port}{moved}", member.service);
        let mut args = vec![format!("--marlin.server.port={port}")];
        for (name, p) in addresses.iter().filter(|(name, _)| *name != member.service) {
            args.push(format!("--marlin.discovery.services.{name}=http://localhost:{p}"));
        }
        let label = format!("{:width$} |", member.service);
        let prefix = Prefix(if color { format!("\x1b[{}m{label}\x1b[0m", COLORS[i % COLORS.len()]) } else { label });
        let launcher = launcher_path(&member.project);
        let snapshot = newest_source_change(&member.project);
        runners.push(Runner { member, port, args, prefix, launcher, child: None, snapshot });
    }
    eprintln!("Clients with `service: <name>` find these by name.\n");

    watch_stop_signals();
    let keys = Keys::listen();
    let shown = keys.as_ref().map(|k| Shown { dev_ui: true, docs: false, line_mode: k.line_mode, workspace: true });
    // The keys go under the last service's banner, once.
    let total = runners.len();
    let ready: Option<Ready> = shown.map(|shown| {
        let started = Arc::new(AtomicUsize::new(0));
        Arc::new(move || (started.fetch_add(1, Ordering::SeqCst) + 1 == total).then(|| keys::block(&shown, color))) as Ready
    });
    for r in &mut runners {
        if !restart(r, keys.as_ref(), ready.clone())? {
            stop_all(&mut runners);
            return Ok(());
        }
    }
    match &keys {
        Some(_) => eprintln!("Watching each service's src/. The keys show once the services are ready."),
        None => eprintln!("Watching each service's src/. Press Ctrl+C to stop."),
    }
    loop {
        let pressed = match &keys {
            Some(k) => k.next(Duration::from_millis(500)),
            None => {
                std::thread::sleep(Duration::from_millis(500));
                None
            }
        };
        let pressed = if stop_requested() { Some(Key::Quit) } else { pressed };
        match pressed {
            Some(Key::Quit) => {
                eprintln!("\nStopping…");
                stop_all(&mut runners);
                return Ok(());
            }
            Some(Key::Restart) => {
                eprintln!("\nRestarting every service…");
                for r in &mut runners {
                    if !restart(r, keys.as_ref(), ready.clone())? {
                        stop_all(&mut runners);
                        return Ok(());
                    }
                }
            }
            Some(Key::Clear) => eprint!("\x1b[2J\x1b[3J\x1b[H"),
            Some(Key::Help) => {
                if let Some(shown) = &shown {
                    eprint!("\n{}", keys::block(shown, color));
                }
            }
            Some(Key::OpenDevUi) | Some(Key::OpenDocs) => {
                eprintln!();
                for r in &runners {
                    eprintln!("  {:width$}  http://localhost:{}/_marlin", r.member.service, r.port);
                }
            }
            None => {
                for r in &mut runners {
                    let now = newest_source_change(&r.member.project);
                    if now > r.snapshot {
                        eprintln!("\n{}: change detected, rebuilding and restarting…", r.member.service);
                        if !restart(r, keys.as_ref(), ready.clone())? {
                            stop_all(&mut runners);
                            return Ok(());
                        }
                    } else if let Some(c) = r.child.as_mut() {
                        if let Ok(Some(status)) = c.try_wait() {
                            r.child = None;
                            eprintln!("\n{} stopped ({status}). Save one of its files{} to start it again.",
                                r.member.service, if keys.is_some() { " or press r" } else { "" });
                        }
                    }
                }
            }
        }
    }
}

/// ANSI colors for the services' names, in turn: cyan, magenta, yellow, green, blue, red.
const COLORS: [&str; 6] = ["36", "35", "33", "32", "34", "31"];

/// Stops a service if it runs, then builds and starts it. False when q was pressed during the build.
fn restart(r: &mut Runner, keys: Option<&Keys>, ready: Option<Ready>) -> Result<bool> {
    r.snapshot = r.snapshot.max(newest_source_change(&r.member.project));
    if let Some(mut c) = r.child.take() {
        stop_gracefully(&mut c);
    }
    match spawn(&r.member.project, &r.launcher, Some("dev"), keys, &r.args, Some(&r.prefix), ready)? {
        Spawned::Running(c) => r.child = Some(c),
        Spawned::BuildFailed => eprintln!("{}: the build failed. Fix the error and save; marlin will try again.", r.member.service),
        Spawned::Quit => return Ok(false),
    }
    Ok(true)
}

fn stop_all(runners: &mut [Runner]) {
    for r in runners.iter_mut().rev() {
        if let Some(mut c) = r.child.take() {
            stop_gracefully(&mut c);
        }
    }
}

/// A port for each service: the one it asks for, or the next free one when another service or
/// another program has it.
fn free_ports(wanted: &[u16]) -> Vec<u16> {
    let mut given = std::collections::HashSet::new();
    wanted
        .iter()
        .map(|&w| {
            let mut port = w;
            while given.contains(&port) || !is_free(port) {
                port = port.checked_add(1).unwrap_or(1024);
            }
            given.insert(port);
            port
        })
        .collect()
}

fn is_free(port: u16) -> bool {
    std::net::TcpListener::bind(("127.0.0.1", port)).is_ok() && std::net::TcpListener::bind(("0.0.0.0", port)).is_ok()
}

/// Shows a child's output line by line after `prefix`, stdout to stdout and stderr to stderr.
fn forward(child: &mut Child, prefix: Option<&Prefix>, ready: Option<Ready>) {
    if let Some(out) = child.stdout.take() {
        let (p, r) = (prefix.map(|p| p.0.clone()), ready.clone());
        std::thread::spawn(move || pass(out, p, r, false));
    }
    if let Some(err) = child.stderr.take() {
        let p = prefix.map(|p| p.0.clone());
        std::thread::spawn(move || pass(err, p, ready, true));
    }
}

/// Copies an app's output line by line, as bytes (a line that isn't UTF-8 still gets through),
/// with the service's prefix in a workspace and the keys under the banner.
fn pass(from: impl std::io::Read, prefix: Option<String>, ready: Option<Ready>, to_stderr: bool) {
    use std::io::{BufRead, Write};
    let mut reader = std::io::BufReader::new(from);
    let mut watch = BannerWatch::default();
    let mut line = Vec::new();
    loop {
        line.clear();
        match reader.read_until(b'\n', &mut line) {
            Ok(0) | Err(_) => return,
            Ok(_) => {}
        }
        let place = match &ready {
            Some(_) => watch.line(String::from_utf8_lossy(&line).trim_end()),
            None => Place::Nowhere,
        };
        let keys = match place {
            Place::Nowhere => None,
            _ => ready.as_ref().and_then(|r| r()),
        };
        let mut out: Box<dyn Write> =
            if to_stderr { Box::new(std::io::stderr().lock()) } else { Box::new(std::io::stdout().lock()) };
        // Write errors (a closed terminal) are ignored: the pipe keeps draining, so the app never blocks.
        if let (Place::Before, Some(k)) = (place, &keys) {
            let _ = out.write_all(format!("{k}\n").as_bytes());
        }
        if let Some(p) = &prefix {
            let _ = out.write_all(format!("{p} ").as_bytes());
        }
        let _ = out.write_all(&line);
        if !line.ends_with(b"\n") {
            let _ = out.write_all(b"\n");
        }
        if let (Place::After, Some(k)) = (place, &keys) {
            let _ = out.write_all(format!("{k}\n").as_bytes());
        }
        let _ = out.flush();
    }
}

/// What to print once the app is ready; None prints nothing.
type Ready = Arc<dyn Fn() -> Option<String> + Send + Sync>;

/// Where the keys go, relative to the line just read.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Place {
    Nowhere,
    /// Before this line: the banner ended without a blank line.
    Before,
    /// After this line, the blank one that ends the banner.
    After,
}

/// Finds the end of the app's startup banner (`◆ Black Marlin 0.1.0 · shop · ready in 812 ms`,
/// then its indented rows) in the app's output.
#[derive(Default)]
struct BannerWatch {
    /// 0 before the banner, 1 after its first line, 2 in its rows.
    state: u8,
}

impl BannerWatch {
    fn line(&mut self, line: &str) -> Place {
        let plain = strip_ansi(line);
        let blank = plain.trim().is_empty();
        let row = plain.starts_with("    ");
        let (state, place) = match self.state {
            0 if plain.contains("Black Marlin") && plain.contains("ready in") => (1, Place::Nowhere),
            0 => (0, Place::Nowhere),
            1 if blank => (1, Place::Nowhere),
            1 | 2 if row => (2, Place::Nowhere),
            2 if blank => (0, Place::After),
            _ => (0, Place::Before),
        };
        self.state = state;
        place
    }
}

/// `line` without its colour codes (ESC [ ... letter).
fn strip_ansi(line: &str) -> String {
    let mut out = String::with_capacity(line.len());
    let mut chars = line.chars();
    while let Some(c) = chars.next() {
        if c == '\x1b' {
            if chars.next() == Some('[') {
                for c in chars.by_ref() {
                    if c.is_ascii_alphabetic() {
                        break;
                    }
                }
            }
        } else {
            out.push(c);
        }
    }
    out
}

#[cfg(test)]
mod tests {

    #[test]
    fn the_keys_go_under_the_banner() {
        use super::{BannerWatch, Place};
        let mut watch = BannerWatch::default();
        // The banner as marlin-logging paints it, then a request.
        let lines = [
            "18:34:08.731  INFO    marlin.migrations         Database is up to date at version 2",
            "",
            "  \x1b[1;36m◆\x1b[0m \x1b[1mBlack Marlin\x1b[0m \x1b[2m0.1.0\x1b[0m  ·  inventory  ·  \x1b[32mready in 2159 ms\x1b[0m",
            "",
            "    \x1b[2mlistening\x1b[0m  \x1b[36mhttp://127.0.0.1:6276\x1b[0m",
            "    \x1b[2mroutes   \x1b[0m  5 routes",
            "",
            "18:34:23.145  GET     /_marlin                  200     43 ms",
        ];
        let places: Vec<Place> = lines.iter().map(|l| watch.line(l)).collect();
        assert_eq!(places[6], Place::After, "after the blank line that ends the banner");
        assert!(places.iter().enumerate().all(|(i, p)| i == 6 || *p == Place::Nowhere));
        // Without marlin-logging the banner has no blank line after it.
        let mut plain = BannerWatch::default();
        assert_eq!(plain.line("  Black Marlin 0.1.0 - ready in 812 ms"), Place::Nowhere);
        assert_eq!(plain.line(""), Place::Nowhere);
        assert_eq!(plain.line("    listening  http://127.0.0.1:6275"), Place::Nowhere);
        assert_eq!(plain.line("Jan 01, 2027 INFO Started"), Place::Before);
        assert_eq!(plain.line("    indented, but no banner"), Place::Nowhere);
    }

    #[test]
    fn the_dev_ui_module_is_not_marlin_devices() {
        use super::depends_on;
        let devices = "implementation(\"dev.blackmarlin:marlin-devices\")";
        assert!(!depends_on(devices, "marlin-dev"));
        assert!(depends_on("runtimeOnly(\"dev.blackmarlin:marlin-dev\")", "marlin-dev"));
        assert!(depends_on("runtimeOnly(\"dev.blackmarlin:marlin-dev:0.1.0\")", "marlin-dev"));
    }

    #[test]
    fn a_build_on_maven_central_only_is_told_how_to_use_maven_local() {
        let root = std::env::temp_dir().join(format!("marlin-maven-local-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        // A workspace: the version in the catalog, the repositories in settings.gradle.kts.
        std::fs::create_dir_all(root.join("ws/gradle")).unwrap();
        std::fs::write(root.join("ws/gradle/libs.versions.toml"), "[versions]\nmarlin = \"9.9.9-test\"\n").unwrap();
        std::fs::write(root.join("ws/settings.gradle.kts"), "dependencyResolutionManagement {\n    repositories {\n        mavenCentral()\n    }\n}\n").unwrap();
        let advice = super::maven_local_advice(&root.join("ws")).unwrap();
        assert!(advice.starts_with("Black Marlin 9.9.9-test isn't on Maven Central yet. Run `./gradlew publishToMavenLocal`"), "{advice}");
        assert!(advice.ends_with("in settings.gradle.kts"), "{advice}");
        std::fs::write(root.join("ws/settings.gradle.kts"), "repositories {\n    mavenLocal()\n    mavenCentral()\n}\n").unwrap();
        assert_eq!(super::maven_local_advice(&root.join("ws")), None, "it already reads Maven Local");

        // An app: both in build.gradle.kts.
        std::fs::create_dir_all(root.join("app")).unwrap();
        std::fs::write(root.join("app/build.gradle.kts"), "val marlinVersion = \"9.9.9-test\"\nrepositories {\n    mavenCentral()\n}\n").unwrap();
        assert!(super::maven_local_advice(&root.join("app")).unwrap().ends_with("in build.gradle.kts"));
        std::fs::create_dir_all(root.join("other")).unwrap();
        assert_eq!(super::maven_local_advice(&root.join("other")), None, "no Black Marlin version, no advice");
        std::fs::remove_dir_all(&root).unwrap();
    }
    #[test]
    fn a_port_is_a_number_or_a_placeholders_default() {
        assert_eq!(super::port_number("6275").as_deref(), Some("6275"));
        assert_eq!(super::port_number("${PORT:8080}").as_deref(), Some("8080"), "older apps keep their port");
        assert_eq!(super::port_number("0"), None);
        assert_eq!(super::port_number("${PORT}"), None);
        assert_eq!(super::port_number("${PORT:abc}"), None);
    }
}
