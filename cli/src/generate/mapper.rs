//! `marlin g mapper order --from Order --to OrderView` (ADR 0091): a @Mapper interface for two
//! records that exist, both ways, registered in the nearest module, with a test.

use anyhow::{bail, Context, Result};

use super::fieldedit::components;
use super::{nearest_module, GenerateArgs, Plan, Registration};
use crate::names;
use crate::project::Project;
use crate::recordtools::{declaration, find_record};

/// A record found in the app: its simple name, package and component names.
struct Found {
    name: String,
    package: String,
    components: Vec<String>,
    dir: std::path::PathBuf,
}

fn found(project: &Project, record: &str, flag: &str) -> Result<Found> {
    if record.is_empty() || !record.starts_with(|c: char| c.is_ascii_uppercase()) || !record.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
        bail!("{flag} takes a record's name as it's written in Java, such as {flag} Order");
    }
    let file = find_record(project, record)?;
    let source = std::fs::read_to_string(&file).with_context(|| format!("cannot read {}", file.display()))?;
    let at = declaration(&source, record).context("the record's declaration moved")?;
    let dir = file.parent().map(std::path::Path::to_path_buf).unwrap_or_default();
    Ok(Found { name: record.to_string(), package: project.package_of(&dir), components: components(&source, at)?.names, dir })
}

/// The method that maps `from` into `to`, with `ignore` for what `from` doesn't have.
fn method(from: &Found, to: &Found) -> String {
    let missing: Vec<&String> = to.components.iter().filter(|c| !from.components.contains(c)).collect();
    let mut s = String::new();
    if !missing.is_empty() {
        s.push_str(&format!(
            "    // Not in {}, so left empty: map {} with from = \"...\", or remove this method.\n",
            from.name,
            if missing.len() == 1 { "it" } else { "them" }
        ));
        for c in &missing {
            s.push_str(&format!("    @Mapping(target = \"{c}\", ignore = true)\n"));
        }
    }
    let param = decapitalized(&from.name);
    s.push_str(&format!("    {} to{}({} {param});\n", to.name, to.name, from.name));
    s
}

/// Javadoc lines of `text`, each ` * ` and at most 100 wide.
fn wrapped(text: &str) -> String {
    let mut out = String::new();
    let mut line = String::from(" *");
    for word in text.split_whitespace() {
        if line.len() + 1 + word.len() > 100 {
            out.push_str(&line);
            out.push('\n');
            line = String::from(" *");
        }
        line.push(' ');
        line.push_str(word);
    }
    out.push_str(&line);
    out.push('\n');
    out
}

fn decapitalized(name: &str) -> String {
    let mut chars = name.chars();
    chars.next().map(|c| c.to_ascii_lowercase().to_string() + chars.as_str()).unwrap_or_default()
}

pub(super) fn plan(project: &Project, args: &GenerateArgs, mut plan: Plan) -> Result<Plan> {
    let simple = format!("{}Mapper", names::pascal(args.name.trim_end_matches("Mapper").trim_end_matches("-mapper")));
    let from_name = args.from.clone().unwrap_or_else(|| names::pascal(&args.name));
    let Some(to_name) = args.to.clone() else {
        bail!("name the record it maps to: `marlin g mapper {} --from {from_name} --to {from_name}View`", args.name);
    };
    if from_name == to_name {
        bail!("--from and --to are both {from_name}; a mapper copies one record into another. Name two records.");
    }
    let from = found(project, &from_name, "--from")?;
    let to = found(project, &to_name, "--to")?;
    if args.path.is_some() {
        bail!("a mapper goes in the module of {}, the record it maps from; leave out --path", from.name);
    }
    // In the module's own folder, beside its layout folders; else beside the record.
    let module = nearest_module(project, &from.dir);
    let dir = module
        .as_ref()
        .and_then(|m| m.parent())
        .filter(|d| from.dir.starts_with(d) && *d != project.java_main().as_path())
        .map(std::path::Path::to_path_buf)
        .unwrap_or_else(|| from.dir.clone());
    let package = project.package_of(&dir);
    let uses_mapping = to.components.iter().any(|c| !from.components.contains(c))
        || from.components.iter().any(|c| !to.components.contains(c));
    let mut imports = vec!["dev.blackmarlin.annotations.Mapper".to_string()];
    if uses_mapping {
        imports.push("dev.blackmarlin.annotations.Mapping".into());
    }
    for r in [&from, &to] {
        if r.package != package {
            imports.push(format!("{}.{}", r.package, r.name));
        }
    }
    imports.sort();
    let mut source = format!("package {package};\n\n");
    for i in &imports {
        source.push_str(&format!("import {i};\n"));
    }
    let doc = wrapped(&format!(
        "Maps {} to {} and back. The build writes {simple}_Impl, a constructor call per method, and fails while a \
         component of the result has nothing to fill it: add a @Mapping for it. Inject {simple} like any provider.",
        from.name, to.name
    ));
    source.push_str(&format!(
        "\n/**\n{doc} */\n@Mapper\npublic interface {simple} {{\n\n{}\n{}}}\n",
        method(&from, &to),
        method(&to, &from)
    ));
    plan.files.push((dir.join(format!("{simple}.java")), source));

    let test = format!(
        "package {package};\n\nimport static org.junit.jupiter.api.Assertions.assertNull;\n\nimport org.junit.jupiter.api.Test;\n\n\
         class {simple}Test {{\n\n    private final {simple} mapper = new {simple}_Impl();\n\n    \
         // The build already checks that every component is filled. Add a test per method with a\n    \
         // real {f}, for the values that are converted or ignored.\n    @Test\n    void nullMapsToNull() {{\n        \
         assertNull(mapper.to{t}(null));\n        assertNull(mapper.to{f}(null));\n    }}\n}}\n",
        f = from.name,
        t = to.name
    );
    plan.files.push((project.test_dir_for(&dir).join(format!("{simple}Test.java")), test));
    match module {
        Some(module) => plan.registrations.push(Registration {
            module_file: module,
            key: "providers",
            class_simple: simple.clone(),
            class_fqn: format!("{package}.{simple}"),
        }),
        None => plan.notes.push(format!("no module found near {}; list {simple} in a module's providers", project.relative(&dir))),
    }
    if uses_mapping {
        plan.notes.push(format!(
            "components that only one of {} and {} has are ignored; map them with @Mapping(target, from) where they \
             come from elsewhere",
            from.name, to.name
        ));
    }
    Ok(plan)
}
