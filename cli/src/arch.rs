//! Project layouts. `marlin new --arch <key>` records one in marlin.yml as `architecture: <key>`,
//! and every `marlin g` after that puts files where that layout expects them. Marlin never moves
//! existing files from one layout to another.

use std::path::{Path, PathBuf};

use anyhow::{bail, Result};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Arch {
    /// Each feature package has its module at the root and one sub-package per kind.
    Layer,
    /// Each feature package holds all its classes side by side.
    Feature,
    /// Ports and adapters: domain, application, adapter.web, adapter.persistence.
    Hexagonal,
    /// Modular monolith: api (what other modules may use) and internal.
    Modular,
}

/// What a generated class is, which decides its folder.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Role {
    Module,
    Controller,
    Service,
    /// The repository other classes depend on: a class, or the port interface in hexagonal.
    Repository,
    /// A concrete repository: the same as `Repository`, except in hexagonal.
    RepositoryAdapter,
    Dto,
    Entity,
    Enum,
    Exception,
    Guard,
    Interceptor,
    Middleware,
    Validator,
    /// An @HttpClient interface for another service.
    Client,
    /// An @Event record: the payload of a Kafka topic, shared with the apps that consume it.
    Event,
    /// A provider with @Consumer methods: Kafka's way in, like a controller for HTTP.
    Consumer,
}

impl Arch {
    pub fn parse(s: &str) -> Result<Arch> {
        Ok(match s.trim().to_lowercase().as_str() {
            "layer" | "layered" => Arch::Layer,
            "feature" => Arch::Feature,
            "hexagonal" | "hexa" | "hex" => Arch::Hexagonal,
            "modular" | "mod" => Arch::Modular,
            other => bail!(
                "unknown architecture '{other}'. Use layer (the default), feature, hexagonal (hexa) or modular (mod)."
            ),
        })
    }

    pub fn key(self) -> &'static str {
        match self {
            Arch::Layer => "layer",
            Arch::Feature => "feature",
            Arch::Hexagonal => "hexagonal",
            Arch::Modular => "modular",
        }
    }

    /// One line for `marlin new` and `marlin doctor`.
    pub fn summary(self) -> &'static str {
        match self {
            Arch::Layer => "layer (controller/, service/, repository/, dto/ ... inside each module)",
            Arch::Feature => "feature (each module's classes side by side)",
            Arch::Hexagonal => "hexagonal (domain/, application/, adapter/web/, adapter/persistence/)",
            Arch::Modular => "modular (api/ for other modules, internal/ for the rest)",
        }
    }

    /// The folder for `role`, relative to its module's folder; empty for the module folder itself.
    pub fn folder(self, role: Role) -> &'static str {
        use Role::*;
        match self {
            Arch::Feature => "",
            Arch::Layer => match role {
                Module => "",
                Controller => "controller",
                Service => "service",
                Repository | RepositoryAdapter => "repository",
                Dto => "dto",
                Entity => "entity",
                // `enum` is a Java keyword, so it can't be a package name.
                Enum => "enums",
                Exception => "exception",
                Guard => "guard",
                Interceptor => "interceptor",
                Middleware => "middleware",
                Validator => "validator",
                Client => "client",
                Event => "event",
                Consumer => "consumer",
            },
            Arch::Hexagonal => match role {
                Module => "",
                Entity | Enum | Repository | Event => "domain",
                Service | Exception | Validator => "application",
                Controller | Dto | Guard | Interceptor | Middleware => "adapter/web",
                RepositoryAdapter => "adapter/persistence",
                Client => "adapter/http",
                Consumer => "adapter/messaging",
            },
            Arch::Modular => match role {
                Module => "",
                Service | Dto | Entity | Enum | Exception | Event => "api",
                Controller | Repository | RepositoryAdapter | Guard | Interceptor | Middleware | Validator | Client | Consumer => "internal",
            },
        }
    }

    /// The folders this layout creates inside a module, longest first.
    fn folders(self) -> Vec<&'static str> {
        use Role::*;
        let mut all: Vec<&'static str> = [
            Controller, Service, Repository, RepositoryAdapter, Dto, Entity, Enum, Exception, Guard, Interceptor,
            Middleware, Validator, Client, Event, Consumer,
        ]
        .into_iter()
        .map(|r| self.folder(r))
        .filter(|f| !f.is_empty())
        .collect();
        if self == Arch::Hexagonal {
            all.push("adapter");
        }
        all.sort_by_key(|f| std::cmp::Reverse(f.len()));
        all.dedup();
        all
    }

    /// `dir` without a trailing layout folder: `payments/service` becomes `payments`.
    pub fn module_dir(self, dir: &Path) -> Option<PathBuf> {
        for folder in self.folders() {
            let parts: Vec<&str> = folder.split('/').collect();
            let mut d = dir.to_path_buf();
            let mut matched = true;
            for part in parts.iter().rev() {
                if d.file_name().is_some_and(|n| n == *part) {
                    d.pop();
                } else {
                    matched = false;
                    break;
                }
            }
            if matched {
                return Some(d);
            }
        }
        None
    }

    /// `module_dir` joined with the folder for `role`.
    pub fn place(self, module_dir: &Path, role: Role) -> PathBuf {
        self.folder(role).split('/').filter(|s| !s.is_empty()).fold(module_dir.to_path_buf(), |d, s| d.join(s))
    }

    /// The "Layout" paragraph of the generated AGENTS.md.
    pub fn agents_rules(self) -> &'static str {
        match self {
            Arch::Layer => {
                "Layout: **layer** (`architecture: layer` in marlin.yml). Each feature is a package with its\n\
                 `*Module` at the root and one sub-package per kind: `controller`, `service`, `repository`,\n\
                 `dto`, `entity`, `enums`, `exception`, `guard`, `validator`, `client`. Classes are public so the\n\
                 sub-packages can use each other."
            }
            Arch::Feature => {
                "Layout: **feature** (`architecture: feature` in marlin.yml). Each feature is one package that\n\
                 holds its module, controller, service, repository, DTOs and entities side by side."
            }
            Arch::Hexagonal => {
                "Layout: **hexagonal** (`architecture: hexagonal` in marlin.yml). Each feature has `domain`\n\
                 (entities and port interfaces such as `PaymentsRepository`, no framework imports),\n\
                 `application` (services that use the ports), `adapter.web` (controllers and request DTOs) and\n\
                 `adapter.persistence` (port implementations), and `adapter.http` for @HttpClient interfaces\n\
                 that call other services. Dependencies point inward: adapters use the\n\
                 application, the application uses the domain. A service asks for the port interface; the\n\
                 module lists the adapter in `providers`, and the build injects it."
            }
            Arch::Modular => {
                "Layout: **modular** (`architecture: modular` in marlin.yml). Each feature has `api` (what\n\
                 other modules may use: the exported service, DTOs, entities, exceptions) and `internal`\n\
                 (controllers, repositories, everything else). Other modules import the module and inject\n\
                 only what it exports. The build fails if a module exports an internal class or another\n\
                 module lists one."
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_keys_and_aliases() {
        assert_eq!(Arch::parse("hexa").unwrap(), Arch::Hexagonal);
        assert_eq!(Arch::parse("MOD").unwrap(), Arch::Modular);
        let err = Arch::parse("onion").unwrap_err().to_string();
        assert!(err.contains("layer (the default), feature, hexagonal (hexa) or modular (mod)"), "{err}");
    }

    #[test]
    fn finds_the_module_folder_from_a_layout_folder() {
        let m = Path::new("/app/payments");
        assert_eq!(Arch::Layer.module_dir(&m.join("service")).unwrap(), m);
        assert_eq!(Arch::Hexagonal.module_dir(&m.join("adapter/web")).unwrap(), m);
        assert_eq!(Arch::Hexagonal.module_dir(&m.join("adapter")).unwrap(), m);
        assert!(Arch::Layer.module_dir(m).is_none());
        assert!(Arch::Feature.module_dir(&m.join("service")).is_none());
    }

    #[test]
    fn places_each_role() {
        let m = Path::new("/app/payments");
        assert_eq!(Arch::Layer.place(m, Role::Enum), m.join("enums"));
        assert_eq!(Arch::Hexagonal.place(m, Role::RepositoryAdapter), m.join("adapter/persistence"));
        assert_eq!(Arch::Modular.place(m, Role::Service), m.join("api"));
        assert_eq!(Arch::Feature.place(m, Role::Controller), m);
        assert_eq!(Arch::Layer.place(m, Role::Module), m);
    }
}
