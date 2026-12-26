//! `marlin java` (ADR 0073): shows the Java that Gradle and the IDE will use, and installs Java 25
//! through the installer already on the machine: SDKMAN, Homebrew or winget, offering SDKMAN when
//! there's none. Every command is shown before it runs. Marlin doesn't download JDKs itself or
//! edit shell profiles.

use crate::output::Output;
use anyhow::{bail, Context, Result};
use serde_json::json;
use std::io::{BufRead, IsTerminal, Write};
use std::path::{Path, PathBuf};
use std::process::Command;

/// The Java Black Marlin apps are built for.
pub const WANTED: u32 = 25;
/// The oldest Java Gradle 9 starts on. The project's toolchain then downloads `WANTED` for the build.
pub const GRADLE_MIN: u32 = 17;

/// A Java found on this machine.
#[derive(Debug, Clone, PartialEq)]
pub struct Found {
    pub version: String,
    pub major: u32,
    pub vendor: String,
    pub home: String,
    /// Where it came from: SDKMAN, mise, JAVA_HOME or PATH.
    pub source: &'static str,
}

/// The Java Gradle would start with: `$JAVA_HOME/bin/java` when JAVA_HOME is set, else `java` on PATH.
pub fn current() -> Option<Found> {
    let java_home = std::env::var_os("JAVA_HOME").filter(|v| !v.is_empty()).map(PathBuf::from);
    let exe = match &java_home {
        Some(home) => home.join("bin").join(if cfg!(windows) { "java.exe" } else { "java" }),
        None => PathBuf::from("java"),
    };
    let out = Command::new(exe).args(["-XshowSettings:properties", "-version"]).output().ok()?;
    let text = String::from_utf8_lossy(&out.stderr).to_string() + &String::from_utf8_lossy(&out.stdout);
    parse_properties(&text, java_home.is_some())
}

/// Reads `java -XshowSettings:properties -version`.
fn parse_properties(text: &str, from_java_home: bool) -> Option<Found> {
    // "java.version.date = ..." also starts with "java.version": the '=' must come next.
    let prop = |key: &str| {
        text.lines()
            .find_map(|l| l.trim().strip_prefix(key)?.trim_start().strip_prefix('=').map(|v| v.trim().to_string()))
    };
    let version = prop("java.version")?;
    let home = prop("java.home").unwrap_or_default();
    let normalised = home.replace('\\', "/");
    let source = if normalised.contains("/.sdkman/candidates/java/") {
        "SDKMAN"
    } else if normalised.contains("/mise/installs/java/") {
        "mise"
    } else if from_java_home {
        "JAVA_HOME"
    } else {
        "PATH"
    };
    Some(Found { major: major_of(&version)?, version, vendor: prop("java.vendor").unwrap_or_default(), home, source })
}

/// 25 from "25.0.1", 8 from "1.8.0_422".
fn major_of(version: &str) -> Option<u32> {
    let version = version.strip_prefix("1.").unwrap_or(version);
    version.split(['.', '-', '+', '_']).next()?.parse().ok()
}

/// The installers marlin can drive.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Installer {
    Sdkman,
    Homebrew,
    Winget,
}

impl Installer {
    fn name(self) -> &'static str {
        match self {
            Installer::Sdkman => "SDKMAN",
            Installer::Homebrew => "Homebrew",
            Installer::Winget => "winget",
        }
    }

    fn parse(name: &str) -> Result<Self> {
        Ok(match name.trim().to_lowercase().as_str() {
            "sdkman" | "sdk" => Installer::Sdkman,
            "brew" | "homebrew" => Installer::Homebrew,
            "winget" => Installer::Winget,
            other => bail!("unknown installer '{other}'. Use sdkman, brew or winget (mise comes later)."),
        })
    }

    fn present(self) -> bool {
        match self {
            Installer::Sdkman => sdkman_dir().is_some(),
            Installer::Homebrew => on_path("brew"),
            Installer::Winget => on_path("winget"),
        }
    }
}

/// SDKMAN's folder: SDKMAN_DIR, else ~/.sdkman, when it holds SDKMAN.
fn sdkman_dir() -> Option<PathBuf> {
    let dir = std::env::var_os("SDKMAN_DIR")
        .filter(|v| !v.is_empty())
        .map(PathBuf::from)
        .or_else(|| home_dir().map(|h| h.join(".sdkman")))?;
    dir.join("bin/sdkman-init.sh").is_file().then_some(dir)
}

fn home_dir() -> Option<PathBuf> {
    std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" }).map(PathBuf::from)
}

fn on_path(program: &str) -> bool {
    let Some(paths) = std::env::var_os("PATH") else { return false };
    std::env::split_paths(&paths).any(|dir| {
        dir.join(program).is_file() || (cfg!(windows) && dir.join(format!("{program}.exe")).is_file())
    })
}

/// The installer to use: the one asked for, else the first present (SDKMAN, Homebrew on macOS, winget on Windows).
fn choose(with: Option<&str>) -> Result<Option<Installer>> {
    if let Some(name) = with {
        let installer = Installer::parse(name)?;
        if !installer.present() {
            bail!("{} isn't installed here. Leave out --with to use what's installed, or install {} first.", installer.name(), installer.name());
        }
        return Ok(Some(installer));
    }
    let order: &[Installer] = if cfg!(windows) {
        &[Installer::Sdkman, Installer::Winget]
    } else if cfg!(target_os = "macos") {
        &[Installer::Sdkman, Installer::Homebrew]
    } else {
        &[Installer::Sdkman]
    };
    Ok(order.iter().copied().find(|i| i.present()))
}

/// `marlin java`: the Java in use, whether it's new enough, and the installer marlin would use.
pub fn status() -> Result<Output> {
    let found = current();
    let installer = choose(None)?;
    let (text, ok) = describe(found.as_ref(), installer);
    let json = json!({
        "java": found.as_ref().map(|f| json!({
            "version": f.version, "major": f.major, "vendor": f.vendor, "home": f.home, "source": f.source,
        })),
        "wanted": WANTED,
        "ok": ok,
        "installer": installer.map(Installer::name),
    });
    let out = Output::new(json, text);
    Ok(if found.as_ref().is_some_and(|f| f.major >= GRADLE_MIN) { out } else { out.failing() })
}

fn describe(found: Option<&Found>, installer: Option<Installer>) -> (String, bool) {
    let mut text = String::new();
    let ok = match found {
        None => {
            text.push_str("✗ No Java found: neither JAVA_HOME nor `java` on PATH.\n");
            text.push_str(&format!("  Run `marlin java install` to install Java {WANTED}.\n"));
            false
        }
        Some(f) => {
            let vendor = if f.vendor.is_empty() { String::new() } else { format!(" ({})", f.vendor) };
            text.push_str(&format!("Java {}{vendor}, from {}\n  {}\n", f.version, f.source, f.home));
            if f.major >= WANTED {
                text.push_str(&format!("✓ Black Marlin apps need Java {WANTED}; this one is new enough.\n"));
                true
            } else if f.major >= GRADLE_MIN {
                text.push_str(&format!(
                    "! Gradle starts on Java {} and downloads Java {WANTED} for the build, but `java` and your IDE use {}.\n  \
                     Run `marlin java install`, then `marlin java use {WANTED} --global`.\n",
                    f.major, f.major
                ));
                false
            } else {
                text.push_str(&format!(
                    "✗ Gradle needs Java {GRADLE_MIN} or newer to start, and Black Marlin apps need {WANTED}.\n  \
                     Run `marlin java install`, then `marlin java use {WANTED} --global`.\n"
                ));
                false
            }
        }
    };
    match installer {
        Some(i) => text.push_str(&format!("\nInstaller: {} (`marlin java install` uses it)\n", i.name())),
        None if cfg!(windows) => text.push_str("\nInstaller: none found. `marlin java install` explains where to download Java.\n"),
        None => text.push_str("\nInstaller: none found. `marlin java install` offers to install SDKMAN first.\n"),
    }
    (text, ok)
}

/// Options for `marlin java install`.
pub struct InstallArgs<'a> {
    pub version: u32,
    pub with: Option<&'a str>,
    pub yes: bool,
}

/// `marlin java install [25]`.
pub fn install(args: &InstallArgs) -> Result<Output> {
    if args.version < GRADLE_MIN {
        bail!("Java {} is older than Gradle supports. Black Marlin apps need Java {WANTED}: run `marlin java install`.", args.version);
    }
    let installer = match choose(args.with)? {
        Some(i) => i,
        None if cfg!(windows) => bail!(
            "no installer found: winget comes with Windows 10 and 11 as \"App Installer\" from the Microsoft Store. Install it, or \
             download Java {v} from https://adoptium.net/temurin/releases/?version={v} and run the .msi (tick \"Set JAVA_HOME\").",
            v = args.version
        ),
        None => {
            install_sdkman(args.yes)?;
            Installer::Sdkman
        }
    };
    match installer {
        Installer::Sdkman => install_with_sdkman(args.version, args.yes),
        Installer::Homebrew => {
            let cask = format!("temurin@{}", args.version);
            run_shown(&["brew", "install", "--cask", &cask], args.yes, &format!("Install Java {} with Homebrew?", args.version))?;
            Ok(installed_output(
                installer,
                &cask,
                format!(
                    "macOS starts the newest JDK installed unless JAVA_HOME says otherwise. Run `marlin java use {} --global` to see \
                     the line that makes Java {} the default.",
                    args.version, args.version
                ),
            ))
        }
        Installer::Winget => {
            let id = format!("EclipseAdoptium.Temurin.{}.JDK", args.version);
            run_shown(&["winget", "install", "--exact", "--id", &id], args.yes, &format!("Install Java {} with winget?", args.version))?;
            Ok(installed_output(installer, &id, "Open a new terminal so `java -version` shows it.".into()))
        }
    }
}

fn installed_output(installer: Installer, what: &str, next: String) -> Output {
    Output::new(
        json!({ "installed": what, "installer": installer.name() }),
        format!("✓ Installed {what} with {}.\nNext: {next}\n", installer.name()),
    )
}

/// Installs SDKMAN with its own script, after showing it and asking.
fn install_sdkman(yes: bool) -> Result<()> {
    if !on_path("curl") {
        bail!("no installer found, and SDKMAN's installer needs curl. Install curl (and zip and unzip) with your system's package manager, then run `marlin java install` again.");
    }
    eprintln!("No Java installer found. SDKMAN installs and switches Java versions, like nvm does for Node.");
    eprintln!("Its installer adds itself to your shell profile; see https://sdkman.io/install.");
    run_shown(&["bash", "-c", "curl -s \"https://get.sdkman.io\" | bash"], yes, "Install SDKMAN?")?;
    if sdkman_dir().is_none() {
        bail!("SDKMAN's installer finished, but ~/.sdkman/bin/sdkman-init.sh isn't there. Read its output above, then run `marlin java install` again.");
    }
    Ok(())
}

fn install_with_sdkman(version: u32, yes: bool) -> Result<Output> {
    let dir = sdkman_dir().context("SDKMAN isn't installed")?;
    // Any build of the version will do, such as Corretto 25 installed earlier.
    if let Some(id) = installed_with_sdkman(&dir, version).into_iter().next() {
        return Ok(Output::new(
            json!({ "installed": id, "installer": "SDKMAN", "already": true }),
            format!("✓ Java {id} is already installed with SDKMAN.\nNext: run `marlin java use {version}` here, or `marlin java use {version} --global`.\n"),
        ));
    }
    let list = sdk(&dir, &["list", "java"]).context("couldn't run `sdk list java`")?;
    let Some(id) = newest_temurin(&list, version) else {
        bail!("`sdk list java` has no Temurin {version}. Run `sdk update`, then `marlin java install {version}` again.");
    };
    let shown = format!("sdk install java {id}");
    confirm(&shown, yes, &format!("Install Java {version} with SDKMAN?"))?;
    // sdk is a shell function: load it first. SDKMAN asks whether to make it the default when another
    // Java is installed; --yes answers yes.
    let auto = if yes { "sdkman_auto_answer=true; " } else { "" };
    let script = format!("source \"$1/bin/sdkman-init.sh\" && {auto}sdk install java \"$2\"");
    let status = Command::new("bash")
        .args(["-c", &script, "marlin"])
        .arg(&dir)
        .arg(&id)
        .status()
        .context("couldn't start bash to run SDKMAN")?;
    if !status.success() {
        bail!("`{shown}` failed; its output is above. Nothing else was changed.");
    }
    Ok(installed_output(
        Installer::Sdkman,
        &id,
        format!("open a new terminal so `java -version` shows it, or run `marlin java use {version}` in a project."),
    ))
}

/// Runs `sdk` with SDKMAN loaded and returns its output.
fn sdk(dir: &Path, args: &[&str]) -> Result<String> {
    let out = Command::new("bash")
        .args(["-c", "source \"$1/bin/sdkman-init.sh\" && shift && sdk \"$@\"", "marlin"])
        .arg(dir)
        .args(args)
        .stdin(std::process::Stdio::null())
        .output()?;
    if !out.status.success() {
        bail!("{}", String::from_utf8_lossy(&out.stderr).trim());
    }
    Ok(String::from_utf8_lossy(&out.stdout).to_string())
}

/// The newest Temurin build of `major` in `sdk list java`'s table (newest first).
fn newest_temurin(list: &str, major: u32) -> Option<String> {
    list.lines().find_map(|line| {
        let cells: Vec<&str> = line.split('|').map(str::trim).collect();
        let id = *cells.last()?;
        (cells.len() >= 4 && id.ends_with("-tem") && major_of(id) == Some(major)).then(|| id.to_string())
    })
}

/// SDKMAN's installed builds of `major`, Temurin first, then newest first.
fn installed_with_sdkman(dir: &Path, major: u32) -> Vec<String> {
    let mut ids: Vec<String> = std::fs::read_dir(dir.join("candidates/java"))
        .map(|entries| {
            entries
                .filter_map(|e| e.ok())
                .map(|e| e.file_name().to_string_lossy().to_string())
                .filter(|name| name != "current" && major_of(name) == Some(major))
                .collect()
        })
        .unwrap_or_default();
    sort_installed(&mut ids);
    ids
}

/// Temurin first, then the newest, comparing numbers (17.0.15 is newer than 17.0.9).
fn sort_installed(ids: &mut [String]) {
    let numbers = |id: &str| -> Vec<u64> { id.split(|c: char| !c.is_ascii_digit()).filter_map(|n| n.parse().ok()).collect() };
    ids.sort_by(|a, b| b.ends_with("-tem").cmp(&a.ends_with("-tem")).then_with(|| numbers(b).cmp(&numbers(a))));
}

/// Shows a command, asks, then runs it with the terminal attached.
fn run_shown(command: &[&str], yes: bool, question: &str) -> Result<()> {
    let shown = command.join(" ");
    confirm(&shown, yes, question)?;
    let status = Command::new(command[0])
        .args(&command[1..])
        .status()
        .with_context(|| format!("couldn't start `{}`", command[0]))?;
    if !status.success() {
        bail!("`{shown}` failed; its output is above. Nothing else was changed.");
    }
    Ok(())
}

/// Prints the command; asks unless --yes. Without a terminal, says to pass --yes.
fn confirm(shown: &str, yes: bool, question: &str) -> Result<()> {
    eprintln!("Runs: {shown}");
    if yes {
        return Ok(());
    }
    if !(std::io::stdin().is_terminal() && std::io::stderr().is_terminal()) {
        bail!("marlin asks before installing software, and there's no terminal to ask in. Pass --yes to run `{shown}`.");
    }
    eprint!("{question} [Y/n] ");
    std::io::stderr().flush().ok();
    let mut answer = String::new();
    std::io::stdin().lock().read_line(&mut answer)?;
    if !matches!(answer.trim().to_lowercase().as_str(), "" | "y" | "yes") {
        bail!("nothing was installed. Run the command above yourself, or answer y.");
    }
    Ok(())
}

/// `marlin java use 25 [--global]`.
pub fn use_version(version: u32, global: bool, start: &Path) -> Result<Output> {
    if let Some(dir) = sdkman_dir() {
        let Some(id) = installed_with_sdkman(&dir, version).into_iter().next() else {
            bail!("Java {version} isn't installed with SDKMAN yet. Run `marlin java install {version}` first.");
        };
        if global {
            let shown = format!("sdk default java {id}");
            eprintln!("Runs: {shown}");
            sdk(&dir, &["default", "java", &id]).with_context(|| format!("`{shown}` failed"))?;
            return Ok(Output::new(
                json!({ "default": id, "installer": "SDKMAN" }),
                format!("✓ Java {id} is SDKMAN's default.\nNext: open a new terminal so `java -version` shows it.\n"),
            ));
        }
        let root = project_root(start)?;
        let path = root.join(".sdkmanrc");
        let existing = std::fs::read_to_string(&path).unwrap_or_default();
        std::fs::write(&path, with_java_line(&existing, &id)).with_context(|| format!("couldn't write {}", path.display()))?;
        return Ok(Output::new(
            json!({ "file": path.display().to_string(), "java": id }),
            format!(
                "✓ Wrote .sdkmanrc (java={id}). Commit it so the team uses the same Java.\n\
                 Next: run `sdk env` in this folder to switch, or set sdkman_auto_env=true in ~/.sdkman/etc/config so \
                 SDKMAN switches when you cd into it.\n"
            ),
        ));
    }
    if !global {
        return Ok(Output::new(
            json!({ "file": null, "toolchain": version }),
            format!(
                "The build already uses Java {version}: build.gradle.kts pins it as a toolchain, and Gradle downloads it when it's \
                 missing. To pin the `java` command for this folder too, install SDKMAN (`marlin java install` offers it) and run \
                 `marlin java use {version}` again.\n"
            ),
        ));
    }
    if cfg!(target_os = "macos") {
        let found = Command::new("/usr/libexec/java_home").args(["-v", &version.to_string()]).output();
        if !found.is_ok_and(|o| o.status.success()) {
            bail!("Java {version} isn't installed. Run `marlin java install {version}` first.");
        }
        let line = format!("export JAVA_HOME=$(/usr/libexec/java_home -v {version})");
        return Ok(Output::new(
            json!({ "line": line, "profile": "~/.zshrc" }),
            format!("Add this line to ~/.zshrc (or your shell's profile), then open a new terminal:\n\n  {line}\n"),
        ));
    }
    if cfg!(windows) {
        return Ok(Output::new(
            json!({ "line": null }),
            format!(
                "Set JAVA_HOME to the JDK's folder, such as C:\\Program Files\\Eclipse Adoptium\\jdk-{version}.0.x-hotspot, and put its \
                 bin folder first on PATH (System Properties → Environment Variables), then open a new terminal.\n"
            ),
        ));
    }
    bail!("without SDKMAN, marlin can't tell where Java {version} lives. Run `marlin java install {version}` (it offers SDKMAN), then try again.")
}

/// .sdkmanrc with its java line set to `id`, keeping the other lines (gradle=..., comments).
fn with_java_line(existing: &str, id: &str) -> String {
    let mut lines: Vec<String> = existing.lines().filter(|l| !l.trim_start().starts_with("java=")).map(String::from).collect();
    lines.insert(0, format!("java={id}"));
    lines.join("\n") + "\n"
}

/// The nearest folder upwards with a marlin.yml: the project, or the workspace's root.
fn project_root(start: &Path) -> Result<PathBuf> {
    let mut dir = Some(start);
    while let Some(d) = dir {
        if d.join("marlin.yml").is_file() {
            return Ok(d.to_path_buf());
        }
        dir = d.parent();
    }
    bail!("no marlin.yml here or above. Run it in a project's folder, or add --global to change the default everywhere.")
}

/// What `marlin new` says when Java is missing or too old; None when it's fine.
pub fn new_project_note(found: Option<&Found>) -> Option<String> {
    match found {
        Some(f) if f.major >= WANTED => None,
        Some(f) => Some(format!(
            "! Java {} is installed; Black Marlin apps need Java {WANTED}. Run `marlin java install`, then `marlin java use {WANTED} --global`.",
            f.major
        )),
        None => Some(format!("! No Java found; the app needs Java {WANTED} to build. Run `marlin java install`.")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SDK_LIST: &str = include_str!("java_sdk_list.txt");

    #[test]
    fn the_newest_temurin_of_a_version_comes_from_sdk_list() {
        assert_eq!(newest_temurin(SDK_LIST, 25).as_deref(), Some("25.0.5.1+2-tem"));
        assert_eq!(newest_temurin(SDK_LIST, 21).as_deref(), Some("21.0.13.1+2-tem"));
        assert_eq!(newest_temurin(SDK_LIST, 99), None);
    }

    #[test]
    fn properties_say_which_java_and_where_it_came_from() {
        let text = "Property settings:\n    java.home = /Users/ada/.sdkman/candidates/java/25.0.5.1+2-tem\n    \
                    java.vendor = Eclipse Adoptium\n    java.vendor.url = https://adoptium.net/\n    \
                    java.version = 25.0.5\n    java.version.date = 2026-10-21\n\nopenjdk version \"25.0.5\"\n";
        let found = parse_properties(text, true).unwrap();
        assert_eq!(found.version, "25.0.5");
        assert_eq!(found.major, 25);
        assert_eq!(found.vendor, "Eclipse Adoptium");
        assert_eq!(found.source, "SDKMAN", "SDKMAN sets JAVA_HOME too; the folder says who installed it");
        let brew = text.replace("/Users/ada/.sdkman/candidates/java/25.0.5.1+2-tem", "/Library/Java/JavaVirtualMachines/temurin-25.jdk/Contents/Home");
        assert_eq!(parse_properties(&brew, false).unwrap().source, "PATH");
        assert_eq!(parse_properties(&brew, true).unwrap().source, "JAVA_HOME");
    }

    #[test]
    fn major_versions_read_old_and_new_numbering() {
        assert_eq!(major_of("25.0.1"), Some(25));
        assert_eq!(major_of("1.8.0_422"), Some(8));
        assert_eq!(major_of("25.0.5.1+2-tem"), Some(25));
        assert_eq!(major_of("26-ea"), Some(26));
        assert_eq!(major_of("current"), None);
    }

    #[test]
    fn the_status_names_the_fix() {
        let (text, ok) = describe(None, None);
        assert!(!ok);
        assert!(text.contains("marlin java install"), "{text}");
        let old = Found { version: "21.0.6".into(), major: 21, vendor: "Amazon.com Inc.".into(), home: "/x".into(), source: "PATH" };
        let (text, ok) = describe(Some(&old), Some(Installer::Sdkman));
        assert!(!ok);
        assert!(text.contains("marlin java use 25 --global") && text.contains("Installer: SDKMAN"), "{text}");
        let new = Found { major: 25, version: "25.0.5".into(), ..old };
        assert!(describe(Some(&new), None).1);
    }

    #[test]
    fn installed_builds_sort_temurin_first_then_newest() {
        let mut ids: Vec<String> = ["17.0.9-amzn", "17.0.15-amzn", "17.0.11-tem"].map(String::from).to_vec();
        sort_installed(&mut ids);
        assert_eq!(ids, ["17.0.11-tem", "17.0.15-amzn", "17.0.9-amzn"]);
    }

    #[test]
    fn sdkmanrc_keeps_its_other_lines() {
        assert_eq!(with_java_line("", "25.0.5.1+2-tem"), "java=25.0.5.1+2-tem\n");
        assert_eq!(with_java_line("# pinned\njava=21.0.6-amzn\ngradle=9.1.0\n", "25.0.5.1+2-tem"), "java=25.0.5.1+2-tem\n# pinned\ngradle=9.1.0\n");
    }

    #[test]
    fn new_projects_mention_java_only_when_it_needs_attention() {
        let ok = Found { version: "25.0.5".into(), major: 25, vendor: String::new(), home: String::new(), source: "PATH" };
        assert_eq!(new_project_note(Some(&ok)), None);
        assert!(new_project_note(None).unwrap().contains("marlin java install"));
        let old = Found { major: 21, ..ok };
        assert!(new_project_note(Some(&old)).unwrap().contains("Java 21"));
    }
}
