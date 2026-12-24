//! Finds and describes a Black Marlin project from its `marlin.yml`.

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};

use crate::arch::Arch;

pub const PROJECT_FILE: &str = "marlin.yml";

pub struct Project {
    pub root: PathBuf,
    pub name: String,
    pub base_package: String,
    /// From `architecture:` in marlin.yml. Projects made before the key existed use `feature`,
    /// which matches the flat folders they were generated with.
    pub architecture: Arch,
    /// Whether marlin.yml names the architecture.
    pub architecture_set: bool,
    /// The workspace this project is in (ADR 0056): the folder above with a `workspace:` marlin.yml.
    pub workspace: Option<PathBuf>,
    /// `kind: library` in marlin.yml: modules for apps to import, with no Main.
    pub library: bool,
}

impl Project {
    /// Finds the nearest folder at or above `start` (default: the current folder) with a marlin.yml.
    pub fn find(start: Option<&Path>) -> Result<Project> {
        let cwd = std::env::current_dir().context("cannot read the current folder")?;
        let start = match start {
            Some(p) => {
                let path = if p.is_absolute() { p.to_path_buf() } else { cwd.join(p) };
                if path.exists() {
                    path
                } else {
                    return Self::named(p, &cwd);
                }
            }
            None => cwd,
        };
        let start = start.canonicalize().unwrap_or(start);
        let mut dir = Some(start.as_path());
        while let Some(d) = dir {
            if d.join(PROJECT_FILE).is_file() {
                if crate::workspace::is_workspace(d) {
                    bail!("{}", crate::workspace::not_a_project(d));
                }
                return Project::load(d);
            }
            dir = d.parent();
        }
        bail!(
            "no {PROJECT_FILE} found in {} or any folder above it. Run this inside a Black Marlin project, \
             pass --project <dir>, or create one with `marlin new`.",
            start.display()
        )
    }

    /// `--project orders` in a workspace: the app or library by its folder's name.
    fn named(given: &Path, cwd: &Path) -> Result<Project> {
        let Some(root) = crate::workspace::containing(cwd) else {
            bail!("--project {}: there's no such folder.", given.display());
        };
        if given.as_os_str() == crate::workspace::ALL {
            bail!(
                "--project all works with marlin add, remove, dev, build, test, lint and clean; this command runs in one project. {}",
                crate::workspace::members_sentence(&root)
            );
        }
        for dir in [root.join(given), root.join("apps").join(given), root.join("libs").join(given)] {
            if dir.join(PROJECT_FILE).is_file() && !crate::workspace::is_workspace(&dir) {
                return Project::load(&dir);
            }
        }
        bail!("--project {}: no app or library there. {}", given.display(), crate::workspace::members_sentence(&root))
    }

    pub fn load(root: &Path) -> Result<Project> {
        let text = std::fs::read_to_string(root.join(PROJECT_FILE))
            .with_context(|| format!("cannot read {}", root.join(PROJECT_FILE).display()))?;
        let values = crate::yaml::flatten(&text);
        let name = values.get("name").cloned().unwrap_or_else(|| {
            root.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_else(|| "app".into())
        });
        let Some(base_package) = values.get("base-package").cloned() else {
            bail!("{PROJECT_FILE} needs a base-package, for example `base-package: com.acme.payments`");
        };
        let architecture_set = values.contains_key("architecture");
        let architecture = match values.get("architecture") {
            Some(key) => Arch::parse(key).map_err(|e| anyhow::anyhow!("{PROJECT_FILE}: {e}"))?,
            None => Arch::Feature,
        };
        let workspace = root.parent().and_then(crate::workspace::containing);
        let library = values.get("kind").is_some_and(|k| k == "library");
        Ok(Project { root: root.to_path_buf(), name, base_package, architecture, architecture_set, workspace, library })
    }

    pub fn java_main(&self) -> PathBuf {
        self.root.join("src/main/java")
    }

    pub fn java_test(&self) -> PathBuf {
        self.root.join("src/test/java")
    }

    pub fn resources(&self) -> PathBuf {
        self.root.join("src/main/resources")
    }

    /// `src/main/java/com/acme/payments`.
    pub fn base_dir(&self) -> PathBuf {
        self.java_main().join(self.base_package.replace('.', "/"))
    }

    /// The module the others hang from: AppModule in an app; in a library, the module `marlin g
    /// library` wrote, such as AuthModule, which apps import.
    pub fn root_module(&self) -> String {
        if self.library { format!("{}Module", crate::names::pascal(&self.name)) } else { "AppModule".to_string() }
    }

    /// The root module's source file, in the base package.
    pub fn root_module_file(&self) -> PathBuf {
        self.base_dir().join(format!("{}.java", self.root_module()))
    }

    /// The Java package for a folder under src/main/java.
    pub fn package_of(&self, dir: &Path) -> String {
        dir.strip_prefix(self.java_main())
            .map(|rel| rel.components().map(|c| c.as_os_str().to_string_lossy().to_string()).collect::<Vec<_>>().join("."))
            .unwrap_or_else(|_| self.base_package.clone())
    }

    /// The test folder that mirrors a main folder.
    pub fn test_dir_for(&self, main_dir: &Path) -> PathBuf {
        match main_dir.strip_prefix(self.java_main()) {
            Ok(rel) => self.java_test().join(rel),
            Err(_) => self.java_test().join(self.base_package.replace('.', "/")),
        }
    }

    /// The path from the project root, with `/` on every OS: it's shown to people and agents, and
    /// Windows accepts `/` too.
    pub fn relative(&self, path: &Path) -> String {
        path.strip_prefix(&self.root).unwrap_or(path).display().to_string().replace('\\', "/")
    }
}
