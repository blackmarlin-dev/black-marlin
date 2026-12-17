//! Finds and describes a Black Marlin project from its `marlin.yml`.

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};

pub const PROJECT_FILE: &str = "marlin.yml";

pub struct Project {
    pub root: PathBuf,
    pub name: String,
    pub base_package: String,
}

impl Project {
    /// Finds the nearest folder at or above `start` (default: the current folder) with a marlin.yml.
    pub fn find(start: Option<&Path>) -> Result<Project> {
        let start = match start {
            Some(p) => p.to_path_buf(),
            None => std::env::current_dir().context("cannot read the current folder")?,
        };
        let start = start.canonicalize().unwrap_or(start);
        let mut dir = Some(start.as_path());
        while let Some(d) = dir {
            if d.join(PROJECT_FILE).is_file() {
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
        Ok(Project { root: root.to_path_buf(), name, base_package })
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

    pub fn relative(&self, path: &Path) -> String {
        path.strip_prefix(&self.root).unwrap_or(path).display().to_string()
    }
}
