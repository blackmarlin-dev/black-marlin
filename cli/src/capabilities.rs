//! `marlin add` / `marlin remove`: dependencies, plugins, config keys and .env entries for a
//! capability. Every change is tagged with a `marlin:<capability>` marker so `remove` can undo it.

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

struct Capability {
    name: &'static str,
    plugins: &'static [&'static str],
    dependencies: &'static [&'static str],
    build_block: &'static str,
    config: &'static str,
    /// Values for application-test.yml, so generated tests start without secrets in the environment.
    test_config: &'static str,
    env: &'static str,
    note: &'static str,
}

const CAPABILITIES: &[Capability] = &[
    Capability {
        name: "postgres",
        plugins: &[],
        dependencies: &[
            "implementation(\"dev.blackmarlin:marlin-data\")",
            "implementation(\"dev.blackmarlin:marlin-flyway\")",
            "runtimeOnly(\"org.postgresql:postgresql:42.7.7\")",
            "runtimeOnly(\"org.flywaydb:flyway-database-postgresql:13.15.0\")",
            "testImplementation(\"dev.blackmarlin:marlin-testcontainers\")",
        ],
        build_block: "",
        config: "db:\n  url: ${DB_URL:jdbc:postgresql://localhost:5432/{{name}}}\n  user: ${DB_USER:postgres}\n  password: ${DB_PASSWORD:postgres}\n  pool-size: 10\n",
        test_config: "",
        env: "DB_URL=jdbc:postgresql://localhost:5432/{{name}}\nDB_USER=postgres\nDB_PASSWORD=postgres\n",
        note: "Provide a Db in a module: @Provides static Db db(Config config) { return Db.builder().fromConfig(config, \"db\").build(); }. \
               Migrations in src/main/resources/db/migration run at startup, and /health/ready checks the database. \
               Tests get their own Postgres in Docker (Testcontainers).",
    },
    Capability {
        name: "security",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-security\")"],
        build_block: "",
        config: "auth:\n  jwt-secret: ${JWT_SECRET}\n",
        test_config: "auth:\n  jwt-secret: test-only-secret-not-for-production-0123456789\n",
        env: "# At least 32 random characters.\nJWT_SECRET=\n",
        note: "Provide a JwtGuard: JwtGuard.builder().secret(config.require(\"auth.jwt-secret\")).build(), then @UseGuards(JwtGuard.class).",
    },
    Capability {
        name: "openapi",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-openapi\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "The dev profile serves /openapi.json and Swagger UI at /docs. Enable elsewhere with marlin.openapi.ui: true.",
    },
    Capability {
        name: "ai",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-ai\")"],
        build_block: "",
        config: "ai:\n  anthropic:\n    api-key: ${ANTHROPIC_API_KEY:}\n    model: ${ANTHROPIC_MODEL:}\n",
        test_config: "",
        env: "ANTHROPIC_API_KEY=\n# A current model name from Anthropic's docs.\nANTHROPIC_MODEL=\n",
        note: "Build agents with Agent.builder(); expose tools to other agents with McpServer. Test with FakeChatModel.",
    },
    Capability {
        name: "dev-ui",
        plugins: &[],
        dependencies: &["runtimeOnly(\"dev.blackmarlin:marlin-dev\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "The Dev UI is at /_marlin in the dev profile.",
    },
    Capability {
        name: "native",
        plugins: &["id(\"org.graalvm.buildtools.native\") version \"0.10.6\""],
        dependencies: &[],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Build with `marlin build --native` on a GraalVM JDK 25.",
    },
    Capability {
        name: "format",
        plugins: &["id(\"com.diffplug.spotless\") version \"7.0.4\""],
        dependencies: &[],
        build_block: "spotless {\n    java {\n        palantirJavaFormat()\n        removeUnusedImports()\n    }\n}\n",
        config: "",
        test_config: "",
        env: "",
        note: "Run `marlin format`; `marlin lint` checks formatting.",
    },
];

const PLANNED: &[&str] = &["redis", "kafka", "rabbitmq", "graphql", "multitenancy", "websocket", "grpc"];

fn find(name: &str) -> Result<&'static Capability> {
    if let Some(c) = CAPABILITIES.iter().find(|c| c.name == name) {
        return Ok(c);
    }
    if PLANNED.contains(&name) {
        bail!("'{name}' is planned but not built yet. It arrives once it ships in the framework.");
    }
    let known: Vec<&str> = CAPABILITIES.iter().map(|c| c.name).collect();
    bail!("unknown capability '{name}'. Available: {}.", known.join(", "))
}

pub fn add(project: &Project, name: &str, dry_run: bool) -> Result<Output> {
    let cap = find(name)?;
    let build_file = project.root.join("build.gradle.kts");
    let build = std::fs::read_to_string(&build_file).context("cannot read build.gradle.kts")?;
    if build.contains(&format!("// marlin:{name}")) {
        return Ok(Output::new(json!({ "capability": name, "changed": [] }), format!("{name} is already added.")));
    }
    let tag = format!(" // marlin:{name}");
    let mut updated = build.clone();
    for plugin in cap.plugins {
        updated = insert_before(&updated, "// marlin:plugins-end", &format!("{plugin}{tag}"))
            .context("build.gradle.kts has no `// marlin:plugins-end` marker in its plugins block")?;
    }
    for dep in cap.dependencies {
        updated = insert_before(&updated, "// marlin:dependencies-end", &format!("{dep}{tag}"))
            .context("build.gradle.kts has no `// marlin:dependencies-end` marker in its dependencies block")?;
    }
    if !cap.build_block.is_empty() {
        updated = format!("{}\n// marlin:{name}:start\n{}// marlin:{name}:end\n", updated.trim_end(), cap.build_block);
    }
    let mut changed = vec!["build.gradle.kts".to_string()];

    let fill = |s: &str| s.replace("{{name}}", &crate::names::snake(&project.name));
    let app_yml = project.resources().join("application.yml");
    let mut new_yml = None;
    if !cap.config.is_empty() {
        let text = std::fs::read_to_string(&app_yml).unwrap_or_default();
        new_yml = Some(format!("{}\n\n# marlin:{name}:start\n{}# marlin:{name}:end\n", text.trim_end(), fill(cap.config)));
        changed.push(project.relative(&app_yml));
    }
    let test_yml = project.resources().join("application-test.yml");
    let mut new_test_yml = None;
    if !cap.test_config.is_empty() {
        let text = std::fs::read_to_string(&test_yml).unwrap_or_default();
        new_test_yml = Some(format!("{}\n\n# marlin:{name}:start\n{}# marlin:{name}:end\n", text.trim_end(), fill(cap.test_config)));
        changed.push(project.relative(&test_yml));
    }
    let env_file = project.root.join(".env.example");
    let mut new_env = None;
    if !cap.env.is_empty() {
        let text = std::fs::read_to_string(&env_file).unwrap_or_default();
        new_env = Some(format!("{}\n\n# marlin:{name}:start\n{}# marlin:{name}:end\n", text.trim_end(), fill(cap.env)));
        changed.push(".env.example".to_string());
    }

    if !dry_run {
        std::fs::write(&build_file, updated)?;
        if let Some(y) = new_yml {
            std::fs::write(&app_yml, y)?;
        }
        if let Some(t) = new_test_yml {
            std::fs::write(&test_yml, t)?;
        }
        if let Some(e) = new_env {
            std::fs::write(&env_file, e)?;
        }
    }
    let verb = if dry_run { "Would update" } else { "Updated" };
    let mut text: String = changed.iter().map(|c| format!("{verb} {c}\n")).collect();
    text.push_str(&format!("Next: {}\n", cap.note));
    Ok(Output::new(json!({ "capability": name, "dryRun": dry_run, "changed": changed, "next": cap.note }), text))
}

pub fn remove(project: &Project, name: &str, dry_run: bool) -> Result<Output> {
    find(name)?;
    let mut changed = Vec::new();
    for path in [
        project.root.join("build.gradle.kts"),
        project.resources().join("application.yml"),
        project.resources().join("application-test.yml"),
        project.root.join(".env.example"),
    ] {
        let Ok(text) = std::fs::read_to_string(&path) else { continue };
        let stripped = strip_markers(&text, name);
        if stripped != text {
            changed.push(project.relative(&path));
            if !dry_run {
                std::fs::write(&path, stripped)?;
            }
        }
    }
    if changed.is_empty() {
        return Ok(Output::new(json!({ "capability": name, "changed": [] }), format!("{name} isn't added; nothing to remove.")));
    }
    let verb = if dry_run { "Would update" } else { "Updated" };
    let text: String = changed.iter().map(|c| format!("{verb} {c}\n")).collect();
    Ok(Output::new(json!({ "capability": name, "dryRun": dry_run, "changed": changed }), text))
}

fn insert_before(text: &str, marker: &str, line: &str) -> Option<String> {
    let at = text.find(marker)?;
    let line_start = text[..at].rfind('\n').map(|i| i + 1).unwrap_or(0);
    let indent = &text[line_start..at];
    Some(format!("{}{indent}{line}\n{}", &text[..line_start], &text[line_start..]))
}

/// Removes lines tagged `marlin:<name>` and blocks between `marlin:<name>:start` and `:end`.
fn strip_markers(text: &str, name: &str) -> String {
    let tag = format!("marlin:{name}");
    let (start, end) = (format!("marlin:{name}:start"), format!("marlin:{name}:end"));
    let mut out = Vec::new();
    let mut skipping = false;
    for line in text.lines() {
        if line.contains(&start) {
            skipping = true;
            continue;
        }
        if skipping {
            if line.contains(&end) {
                skipping = false;
            }
            continue;
        }
        if line.trim_end().ends_with(&tag) {
            continue;
        }
        out.push(line);
    }
    let mut result = out.join("\n").trim_end().to_string();
    result.push('\n');
    result
}

#[cfg(test)]
mod tests {
    #[test]
    fn markers_round_trip() {
        let original = "plugins {\n    application\n    // marlin:plugins-end\n}\n";
        let added = super::insert_before(original, "// marlin:plugins-end", "id(\"x\") // marlin:native").unwrap();
        assert!(added.contains("    id(\"x\") // marlin:native\n    // marlin:plugins-end"));
        assert_eq!(super::strip_markers(&added, "native"), original);
    }
}
