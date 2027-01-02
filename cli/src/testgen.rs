//! `marlin g test c|s|res <Class>`: tests written from `marlin-metadata.json` (ADR 0031).
//!
//! - A controller gets, per route: the request an allowed caller makes (success), one 400 per
//!   constraint on the body and the parameters, 401 without credentials and 403 for a caller
//!   without the roles or permissions.
//! - A service gets one scaffold per public method: example arguments, the call, and an
//!   assertion that the result isn't null.
//! - A module (`res`) gets both, for its controllers and services.
//!
//! An existing test class keeps every method it has; only missing ones are added, with their
//! imports. Tests that need data the generator can't see are written with `@Disabled` and why.

use std::collections::{BTreeMap, BTreeSet};
use std::path::PathBuf;

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use crate::metadata;
use crate::names;
use crate::output::Output;
use crate::project::Project;

#[derive(Clone, Copy, PartialEq, Debug)]
enum Kind {
    Controller,
    Service,
    Module,
}

fn parse_kind(kind: &str) -> Result<Kind> {
    Ok(match kind.to_lowercase().as_str() {
        "c" | "co" | "controller" => Kind::Controller,
        "s" | "service" => Kind::Service,
        "res" | "resource" | "m" | "module" => Kind::Module,
        other => bail!("unknown test kind '{other}'. Use c (controller), s (service) or res (a module's controllers and services)."),
    })
}

pub fn run(project: &Project, kind: Option<&str>, name: &str, dry_run: bool) -> Result<Output> {
    let kind = kind.map(parse_kind).transpose()?;
    let meta = load(project)?;
    let targets = resolve(&meta, kind, name)?;
    let mut notes = Vec::new();
    let mut classes = Vec::new();
    for (kind, fqn) in targets {
        let class = match kind {
            Kind::Controller => controller_tests(&meta, &fqn, &mut notes)?,
            Kind::Service => service_tests(&meta, &fqn, &mut notes)?,
            Kind::Module => unreachable!("modules are expanded by resolve"),
        };
        classes.push(class);
    }

    let mut written = Vec::new();
    let mut text = String::new();
    for class in &classes {
        let file = test_file(project, &class.under_test);
        let existing = std::fs::read_to_string(&file).ok();
        let (content, added) = match &existing {
            Some(source) => extend(source, class),
            None => (render(class), class.methods.iter().map(|m| m.name.clone()).collect()),
        };
        let rel = project.relative(&file);
        if added.is_empty() {
            text.push_str(&format!("{rel} already has every test\n"));
            continue;
        }
        if !dry_run {
            if let Some(parent) = file.parent() {
                std::fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?;
            }
            std::fs::write(&file, &content).with_context(|| format!("cannot write {}", file.display()))?;
        }
        let verb = match (dry_run, existing.is_some()) {
            (true, true) => "Would add to",
            (true, false) => "Would create",
            (false, true) => "Added to",
            (false, false) => "Created",
        };
        text.push_str(&format!("{verb} {rel}: {}\n", added.join(", ")));
        let disabled: Vec<&str> =
            class.methods.iter().filter(|m| m.disabled && added.contains(&m.name)).map(|m| m.name.as_str()).collect();
        if !disabled.is_empty() {
            notes.push(format!(
                "in {}, {} start @Disabled; each says what it needs before you enable it",
                class.test_name(),
                disabled.join(", ")
            ));
        }
        if class.scaffold {
            notes.push(format!(
                "the tests in {} call each method with example arguments; add assertions for what it should return",
                class.test_name()
            ));
        }
        written.push(json!({ "file": rel, "created": existing.is_none(), "methods": added }));
    }
    for n in &notes {
        text.push_str(&format!("Note: {n}\n"));
    }
    if !dry_run && !written.is_empty() {
        text.push_str("Run them with `marlin test`.\n");
    }
    Ok(Output::new(json!({ "dryRun": dry_run, "tests": written, "notes": notes }), text))
}

fn load(project: &Project) -> Result<Value> {
    metadata::compiled(project, "write tests from", "marlin g test")
}

// ------------------------------------------------------------------ what to test

fn simple(fqn: &str) -> &str {
    fqn.rsplit(['.', '$']).next().unwrap_or(fqn)
}

fn modules(meta: &Value) -> Vec<&Value> {
    meta["modules"].as_array().map(|a| a.iter().collect()).unwrap_or_default()
}

fn strings(value: &Value) -> Vec<String> {
    value.as_array().map(|a| a.iter().filter_map(|v| v.as_str().map(str::to_string)).collect()).unwrap_or_default()
}

fn controllers(meta: &Value) -> BTreeSet<String> {
    modules(meta).iter().flat_map(|m| strings(&m["controllers"])).collect()
}

fn services(meta: &Value) -> BTreeSet<String> {
    meta["services"].as_object().map(|o| o.keys().cloned().collect()).unwrap_or_default()
}

/// The classes to write tests for, as (kind, fully qualified name).
fn resolve(meta: &Value, kind: Option<Kind>, name: &str) -> Result<Vec<(Kind, String)>> {
    let matches = |fqn: &str| fqn == name || simple(fqn) == name || simple(fqn).eq_ignore_ascii_case(name);
    let mut found = Vec::new();
    if kind.is_none() || kind == Some(Kind::Controller) {
        found.extend(controllers(meta).into_iter().filter(|c| matches(c)).map(|c| (Kind::Controller, c)));
    }
    if kind.is_none() || kind == Some(Kind::Service) {
        if kind == Some(Kind::Service) && meta.get("services").is_none() {
            bail!("this app was compiled by a Black Marlin older than `marlin g test s`. Update the framework version and build again.");
        }
        found.extend(services(meta).into_iter().filter(|s| matches(s)).map(|s| (Kind::Service, s)));
    }
    if kind.is_none() || kind == Some(Kind::Module) {
        for module in modules(meta) {
            let fqn = module["type"].as_str().unwrap_or_default();
            if !matches(fqn) {
                continue;
            }
            let known = services(meta);
            let mut parts: Vec<(Kind, String)> =
                strings(&module["controllers"]).into_iter().map(|c| (Kind::Controller, c)).collect();
            parts.extend(
                strings(&module["providers"])
                    .into_iter()
                    .filter(|p| {
                        known.contains(p)
                            && !simple(p).ends_with("Repository")
                            && meta["services"][p].as_array().is_some_and(|m| !m.is_empty())
                    })
                    .map(|p| (Kind::Service, p)),
            );
            if parts.is_empty() {
                bail!("{} has no controllers or services with public methods to test.", simple(fqn));
            }
            found.extend(parts);
        }
    }
    found.dedup();
    if found.is_empty() {
        let mut known: Vec<String> = Vec::new();
        if kind.is_none() || kind == Some(Kind::Controller) {
            known.extend(controllers(meta).iter().map(|c| simple(c).to_string()));
        }
        if kind.is_none() || kind == Some(Kind::Service) {
            known.extend(services(meta).iter().map(|s| simple(s).to_string()));
        }
        if kind.is_none() || kind == Some(Kind::Module) {
            known.extend(modules(meta).iter().map(|m| simple(m["type"].as_str().unwrap_or_default()).to_string()));
        }
        known.sort();
        known.dedup();
        bail!(
            "no {} named {name}. The app has: {}.",
            match kind {
                Some(Kind::Controller) => "controller",
                Some(Kind::Service) => "service",
                Some(Kind::Module) => "module",
                None => "controller, service or module",
            },
            if known.is_empty() { "none yet".to_string() } else { known.join(", ") }
        );
    }
    let distinct: BTreeSet<&String> = found.iter().map(|(_, f)| f).collect();
    if kind.is_none() && distinct.len() > 1 && found.iter().all(|(k, _)| *k != Kind::Module) {
        let names: Vec<String> = distinct.iter().map(|s| s.to_string()).collect();
        bail!("{name} matches {}. Give the kind (c, s or res) or the full class name.", names.join(" and "));
    }
    Ok(found)
}

/// The module tests start: the app's root module (the one nothing imports, `AppModule` when
/// there are several), like the tests `marlin g` writes.
fn root_module(meta: &Value) -> Option<String> {
    let imported: BTreeSet<String> = modules(meta).iter().flat_map(|m| strings(&m["imports"])).collect();
    let roots: Vec<String> = modules(meta)
        .iter()
        .filter_map(|m| m["type"].as_str())
        .filter(|t| !imported.contains(*t))
        .map(str::to_string)
        .collect();
    roots.iter().find(|r| simple(r) == "AppModule").or(roots.first()).cloned()
}

// ------------------------------------------------------------------ test classes

struct Method {
    name: String,
    code: String,
    disabled: bool,
}

struct TestClass {
    under_test: String,
    module: Option<String>,
    imports: BTreeSet<String>,
    methods: Vec<Method>,
    helpers: Vec<Method>,
    javadoc: String,
    scaffold: bool,
}

impl TestClass {
    fn new(under_test: &str, meta: &Value, javadoc: String) -> TestClass {
        let mut imports = BTreeSet::new();
        imports.insert("org.junit.jupiter.api.Test".to_string());
        imports.insert("dev.blackmarlin.testing.MarlinTest".to_string());
        TestClass {
            under_test: under_test.to_string(),
            module: root_module(meta),
            imports,
            methods: Vec::new(),
            helpers: Vec::new(),
            javadoc,
            scaffold: false,
        }
    }

    fn test_name(&self) -> String {
        format!("{}Test", simple(&self.under_test))
    }

    fn package(&self) -> String {
        package_and_ref(&self.under_test).0
    }

    /// Adds a test, renaming it when another has the same name.
    fn add(&mut self, name: String, params: &str, body: &str, disabled: Option<&str>) {
        self.add_throwing(name, params, body, disabled, false);
    }

    /// Like `add`, with `throws Exception` when the code calls a method that declares a checked exception.
    fn add_throwing(&mut self, name: String, params: &str, body: &str, disabled: Option<&str>, throws: bool) {
        let mut unique = name.clone();
        let mut n = 2;
        while self.methods.iter().any(|m| m.name == unique) {
            unique = format!("{name}{n}");
            n += 1;
        }
        let mut code = String::from("    @Test\n");
        if let Some(reason) = disabled {
            self.imports.insert("org.junit.jupiter.api.Disabled".into());
            code.push_str(&format!("    @Disabled({})\n", java_string(reason)));
        }
        let throws = if throws { " throws Exception" } else { "" };
        code.push_str(&format!("    void {unique}({params}){throws} {{\n{body}    }}\n"));
        self.methods.push(Method { name: unique, code, disabled: disabled.is_some() });
    }
}

/// The package and the name to write in code for a class: `com.acme.Reports.Summary` is
/// (`com.acme`, `Reports.Summary`), imported as `com.acme.Reports`.
fn package_and_ref(fqn: &str) -> (String, String) {
    let parts: Vec<&str> = fqn.split('.').collect();
    let first_class = parts.iter().position(|p| p.chars().next().is_some_and(char::is_uppercase)).unwrap_or(parts.len() - 1);
    (parts[..first_class].join("."), parts[first_class..].join("."))
}

/// The name to write for a type, importing its outermost class.
fn type_ref(fqn: &str, imports: &mut BTreeSet<String>) -> String {
    let (pkg, reference) = package_and_ref(fqn);
    if !pkg.is_empty() && pkg != "java.lang" {
        imports.insert(format!("{pkg}.{}", reference.split('.').next().unwrap_or(&reference)));
    }
    reference
}

fn test_file(project: &Project, under_test: &str) -> PathBuf {
    let (pkg, reference) = package_and_ref(under_test);
    let name = format!("{}Test.java", reference.split('.').next().unwrap_or(&reference));
    let expected = project.java_test().join(pkg.replace('.', "/")).join(&name);
    if expected.is_file() {
        return expected;
    }
    find_file(project.java_test(), &name).unwrap_or(expected)
}

fn find_file(root: PathBuf, name: &str) -> Option<PathBuf> {
    let mut stack = vec![root];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let path = e.path();
            if path.is_dir() {
                stack.push(path);
            } else if path.file_name().is_some_and(|f| f == name) {
                return Some(path);
            }
        }
    }
    None
}

fn render(class: &TestClass) -> String {
    let pkg = class.package();
    let mut imports = class.imports.clone();
    let module = class.module.as_ref().map(|m| {
        let (module_pkg, reference) = package_and_ref(m);
        if module_pkg != pkg {
            imports.insert(m.clone());
        }
        reference
    });
    let (statics, plain): (Vec<&String>, Vec<&String>) = imports.iter().partition(|i| i.starts_with("static "));
    let mut out = String::new();
    if !pkg.is_empty() {
        out.push_str(&format!("package {pkg};\n\n"));
    }
    for s in &statics {
        out.push_str(&format!("import {s};\n"));
    }
    if !statics.is_empty() {
        out.push('\n');
    }
    for i in plain.iter().filter(|i| i.rsplit_once('.').map(|(p, _)| p) != Some(pkg.as_str())) {
        out.push_str(&format!("import {i};\n"));
    }
    out.push_str(&format!("\n/** {} */\n", class.javadoc));
    if let Some(module) = module {
        out.push_str(&format!("@MarlinTest({module}.class)\n"));
    }
    out.push_str(&format!("class {} {{\n", class.test_name()));
    for m in class.methods.iter().chain(&class.helpers) {
        out.push('\n');
        out.push_str(&m.code);
    }
    out.push_str("}\n");
    out
}

/// Method names declared in a Java source: an identifier before `(` on a line that opens a body.
fn declared_methods(source: &str) -> BTreeSet<String> {
    const NOT_METHODS: [&str; 10] = ["if", "for", "while", "switch", "catch", "return", "new", "else", "try", "synchronized"];
    let mut names = BTreeSet::new();
    for line in source.lines() {
        let line = line.trim();
        if !line.ends_with('{') || line.starts_with('@') {
            continue;
        }
        let Some(open) = line.find('(') else { continue };
        let before = &line[..open];
        if before.contains('=') || before.contains('.') {
            continue;
        }
        let name: String = before.chars().rev().take_while(|c| c.is_alphanumeric() || *c == '_').collect::<Vec<_>>().into_iter().rev().collect();
        let first = before.split_whitespace().next().unwrap_or_default();
        if !name.is_empty() && !NOT_METHODS.contains(&first) && before.split_whitespace().count() >= 2 {
            names.insert(name);
        }
    }
    names
}

/// The existing test class with the missing tests and helpers added, and the tests added.
fn extend(source: &str, class: &TestClass) -> (String, Vec<String>) {
    let declared = declared_methods(source);
    let new_tests: Vec<&Method> = class.methods.iter().filter(|m| !declared.contains(&m.name)).collect();
    if new_tests.is_empty() {
        return (source.to_string(), Vec::new());
    }
    let helpers: Vec<&Method> = class
        .helpers
        .iter()
        .filter(|h| !declared.contains(&h.name) && new_tests.iter().any(|t| t.code.contains(&format!("{}(", h.name))))
        .collect();
    let mut out = source.to_string();

    // A test class without @MarlinTest gets it: the added tests take the client or the service as parameters.
    let mut imports: Vec<String> = Vec::new();
    if !out.contains("@MarlinTest") {
        if let Some(module) = &class.module {
            let class_line = out
                .lines()
                .position(|l| {
                    let t = l.trim_start();
                    t.starts_with(&format!("class {}", class.test_name()))
                        || t.contains(&format!(" class {}", class.test_name()))
                })
                .map(|i| out.lines().take(i).map(|l| l.len() + 1).sum::<usize>());
            if let Some(at) = class_line {
                let (module_pkg, reference) = package_and_ref(module);
                out.insert_str(at, &format!("@MarlinTest({reference}.class)\n"));
                if module_pkg != class.package() {
                    imports.push(module.clone());
                }
            }
        }
    }
    for import in &class.imports {
        let used = new_tests.iter().chain(&helpers).any(|m| uses_import(&m.code, import))
            || (import == "dev.blackmarlin.testing.MarlinTest" && out.contains("@MarlinTest"));
        if used && import.rsplit_once('.').map(|(p, _)| p) != Some(class.package().as_str()) {
            imports.push(import.clone());
        }
    }
    let missing: Vec<String> = imports
        .into_iter()
        .filter(|import| {
            let wildcard = import
                .rsplit_once('.')
                .is_some_and(|(pkg, _)| !import.starts_with("static ") && out.contains(&format!("import {pkg}.*;")));
            !out.contains(&format!("import {import};")) && !wildcard
        })
        .collect();
    out = with_imports(&out, &missing);
    let end = out.rfind('}').unwrap_or(out.len());
    let mut added = String::new();
    for m in new_tests.iter().chain(&helpers) {
        added.push('\n');
        added.push_str(&m.code);
    }
    let head = out[..end].trim_end().to_string();
    out = format!("{head}\n{added}}}\n");
    (out, new_tests.iter().map(|m| m.name.clone()).collect())
}

/// The source with `added` in its import block, which is rewritten sorted: static imports, then the rest.
fn with_imports(source: &str, added: &[String]) -> String {
    if added.is_empty() {
        return source.to_string();
    }
    let lines: Vec<&str> = source.lines().collect();
    let is_import = |l: &str| l.trim_start().starts_with("import ");
    let first = lines.iter().position(|l| is_import(l));
    let last = lines.iter().rposition(|l| is_import(l));
    let mut all: BTreeSet<String> = added.iter().map(|i| format!("import {i};")).collect();
    let (start, end) = match (first, last) {
        // Only imports and blank lines between the first and the last: the block can be rewritten.
        (Some(f), Some(l)) if lines[f..=l].iter().all(|x| is_import(x) || x.trim().is_empty()) => {
            all.extend(lines[f..=l].iter().filter(|x| is_import(x)).map(|x| x.trim().to_string()));
            (f, l + 1)
        }
        (Some(_), Some(l)) => (l + 1, l + 1),
        _ => {
            let after_package = lines.iter().position(|l| l.trim_start().starts_with("package ")).map_or(0, |p| p + 1);
            (after_package, after_package)
        }
    };
    let (statics, plain): (Vec<&String>, Vec<&String>) = all.iter().partition(|i| i.starts_with("import static "));
    let mut block: Vec<String> = statics.iter().map(|s| s.to_string()).collect();
    if !statics.is_empty() && !plain.is_empty() {
        block.push(String::new());
    }
    block.extend(plain.iter().map(|s| s.to_string()));
    let mut out: Vec<String> = lines[..start].iter().map(|s| s.to_string()).collect();
    if first.is_none() {
        out.push(String::new());
    }
    out.extend(block);
    if first.is_none() && lines.get(end).is_some_and(|l| !l.trim().is_empty()) {
        out.push(String::new());
    }
    out.extend(lines[end..].iter().map(|s| s.to_string()));
    let mut text = out.join("\n");
    if source.ends_with('\n') {
        text.push('\n');
    }
    text
}

fn uses_import(code: &str, import: &str) -> bool {
    let name = import.rsplit('.').next().unwrap_or(import);
    code.contains(name)
}

// ------------------------------------------------------------------ example values

/// A Java expression for a value, and why a test using it can't run as written, if it can't.
struct Example {
    expr: String,
    blocker: Option<String>,
}

impl Example {
    fn ok(expr: impl Into<String>) -> Example {
        Example { expr: expr.into(), blocker: None }
    }
}

fn java_string(text: &str) -> String {
    format!("\"{}\"", text.replace('\\', "\\\\").replace('"', "\\\""))
}

/// `@jakarta.validation.constraints.NotBlank java.lang.String` -> `java.lang.String`.
pub(crate) fn clean_type(t: &str) -> String {
    let mut out = String::new();
    let mut chars = t.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '@' {
            let mut depth = 0;
            while let Some(&n) = chars.peek() {
                if n == '(' {
                    depth += 1;
                } else if n == ')' {
                    depth -= 1;
                } else if n == ' ' && depth == 0 {
                    chars.next();
                    break;
                }
                chars.next();
            }
            continue;
        }
        out.push(c);
    }
    out.trim().to_string()
}

/// `java.util.List<com.a.B>` -> (`java.util.List`, [`com.a.B`]).
pub(crate) fn split_type(t: &str) -> (String, Vec<String>) {
    let t = clean_type(t);
    let Some(lt) = t.find('<') else { return (t, Vec::new()) };
    let raw = t[..lt].to_string();
    let inner = &t[lt + 1..t.rfind('>').unwrap_or(t.len())];
    let mut args = Vec::new();
    let mut depth = 0;
    let mut current = String::new();
    for c in inner.chars() {
        match c {
            '<' => depth += 1,
            '>' => depth -= 1,
            ',' if depth == 0 => {
                args.push(current.trim().to_string());
                current.clear();
                continue;
            }
            _ => {}
        }
        current.push(c);
    }
    if !current.trim().is_empty() {
        args.push(current.trim().to_string());
    }
    (raw, args)
}

fn is_primitive(t: &str) -> bool {
    matches!(t, "int" | "long" | "short" | "byte" | "double" | "float" | "boolean" | "char")
}

fn number(c: &Value, key: &str) -> Option<i64> {
    c[key].as_i64().or_else(|| c[key].as_str().and_then(|s| s.parse().ok())).or_else(|| c[key].as_f64().map(|f| f as i64))
}

/// A whole number the constraints allow.
fn valid_number(c: &Value) -> i64 {
    let low = number(c, "minimum").or_else(|| number(c, "exclusiveMinimum").map(|m| m + 1));
    let high = number(c, "maximum");
    match (low, high) {
        (Some(l), _) => l,
        (None, Some(h)) if h < 1 => h,
        _ => 1,
    }
}

/// Text the constraints allow. Free text carries `System.nanoTime()` when the length allows it,
/// so rows a test creates don't collide on unique columns.
fn valid_text(field: &str, c: &Value) -> Example {
    let min = number(c, "minLength").unwrap_or(0).max(0) as usize;
    let max = number(c, "maxLength").map(|m| m.max(0) as usize);
    let fits = |len: usize| len >= min && max.map_or(true, |m| len <= m);
    if let Some(pattern) = c["pattern"].as_str() {
        return Example {
            expr: java_string("TODO"),
            blocker: Some(format!("{field} must match {pattern}: put a matching value where the test builds it")),
        };
    }
    if c["format"] == "email" {
        if fits(36) || max.is_none() {
            return Example::ok("\"user\" + System.nanoTime() + \"@example.com\"");
        }
        return Example::ok(java_string("a@example.com"));
    }
    let base = names::kebab(field);
    let base = if base.is_empty() { "text".to_string() } else { base };
    if max.map_or(true, |m| m >= base.len() + 21) && min <= base.len() + 2 {
        return Example::ok(format!("{} + System.nanoTime()", java_string(&format!("{base}-"))));
    }
    let mut text = base;
    while text.len() < min {
        text.push('x');
    }
    if let Some(m) = max {
        text.truncate(m);
    }
    Example::ok(java_string(&text))
}

const DATE_TIME: &str = "2026-01-01T10:00:00Z";

/// A value for a field as JSON sends it: what a request body or a query string holds.
fn json_value(meta: &Value, ty: &str, c: &Value, field: &str, imports: &mut BTreeSet<String>, depth: usize) -> Example {
    let (raw, args) = split_type(ty);
    match raw.as_str() {
        "java.lang.String" | "java.lang.CharSequence" => valid_text(field, c),
        "char" | "java.lang.Character" => Example::ok("\"a\""),
        "int" | "java.lang.Integer" | "long" | "java.lang.Long" | "short" | "java.lang.Short" | "byte" | "java.lang.Byte"
        | "java.math.BigInteger" | "double" | "java.lang.Double" | "float" | "java.lang.Float" | "java.math.BigDecimal" => {
            Example::ok(valid_number(c).to_string())
        }
        "boolean" | "java.lang.Boolean" => Example::ok("true"),
        "java.util.UUID" => {
            imports.insert("java.util.UUID".into());
            Example::ok("UUID.randomUUID().toString()")
        }
        "java.time.Instant" | "java.time.OffsetDateTime" | "java.time.ZonedDateTime" => Example::ok(java_string(DATE_TIME)),
        "java.time.LocalDateTime" => Example::ok(java_string("2026-01-01T10:00:00")),
        "java.time.LocalDate" => Example::ok(java_string("2026-01-01")),
        "java.time.LocalTime" => Example::ok(java_string("10:00:00")),
        "java.time.Duration" => Example::ok(java_string("PT1M")),
        "java.net.URI" | "java.net.URL" => Example::ok(java_string("https://example.com")),
        "byte[]" => Example::ok(java_string("aGVsbG8=")),
        "dev.blackmarlin.core.http.Upload" => Example::ok("TestClient.file(\"file.txt\", \"text/plain\", \"hello\".getBytes())"),
        "java.util.Optional" => json_value(meta, args.first().map(String::as_str).unwrap_or("java.lang.Object"), c, field, imports, depth),
        "java.util.List" | "java.util.Set" | "java.util.Collection" => {
            imports.insert("java.util.List".into());
            let item = json_value(meta, args.first().map(String::as_str).unwrap_or("java.lang.String"), &Value::Null, field, imports, depth);
            let count = number(c, "minItems").unwrap_or(1).max(1) as usize;
            Example { expr: format!("List.of({})", vec![item.expr; count].join(", ")), blocker: item.blocker }
        }
        "java.util.Map" => {
            imports.insert("java.util.Map".into());
            Example::ok("Map.of()")
        }
        _ if raw.ends_with("[]") => {
            imports.insert("java.util.List".into());
            let item = json_value(meta, raw.trim_end_matches("[]"), &Value::Null, field, imports, depth);
            Example { expr: format!("List.of({})", item.expr), blocker: item.blocker }
        }
        _ => {
            if let Some(constants) = meta["enums"][&raw].as_array() {
                if let Some(first) = constants.first().and_then(Value::as_str) {
                    return Example::ok(java_string(first));
                }
            }
            if let Some(fields) = meta["schemas"][&raw].as_array() {
                if depth < 4 {
                    imports.insert("java.util.Map".into());
                    let mut blocker = None;
                    let entries: Vec<(String, String)> = fields
                        .iter()
                        .map(|f| {
                            let name = f["name"].as_str().unwrap_or_default();
                            let v = json_value(meta, f["type"].as_str().unwrap_or_default(), &f["constraints"], name, imports, depth + 1);
                            blocker = blocker.take().or(v.blocker);
                            (java_string(name), v.expr)
                        })
                        .collect();
                    let expr = if entries.len() <= 10 {
                        format!("Map.of({})", entries.iter().map(|(k, v)| format!("{k}, {v}")).collect::<Vec<_>>().join(", "))
                    } else {
                        format!(
                            "Map.ofEntries({})",
                            entries.iter().map(|(k, v)| format!("Map.entry({k}, {v})")).collect::<Vec<_>>().join(", ")
                        )
                    };
                    return Example { expr, blocker };
                }
            }
            Example { expr: java_string("TODO"), blocker: Some(format!("{field} is a {}: put a value for it where the test builds it", simple(&raw))) }
        }
    }
}

/// A value for a Java parameter: what a service method takes.
fn java_value(meta: &Value, ty: &str, field: &str, imports: &mut BTreeSet<String>, depth: usize) -> Example {
    let (raw, args) = split_type(ty);
    let none = Value::Null;
    let parse = |class: &str, text: &str, imports: &mut BTreeSet<String>| {
        imports.insert(format!("java.time.{class}"));
        Example::ok(format!("{class}.parse({})", java_string(text)))
    };
    match raw.as_str() {
        "java.lang.String" | "java.lang.CharSequence" => valid_text(field, &none),
        "char" | "java.lang.Character" => Example::ok("'a'"),
        "int" | "java.lang.Integer" | "short" | "java.lang.Short" | "byte" | "java.lang.Byte" => Example::ok("1"),
        "long" | "java.lang.Long" => Example::ok("1L"),
        "double" | "java.lang.Double" => Example::ok("1.0"),
        "float" | "java.lang.Float" => Example::ok("1.0f"),
        "boolean" | "java.lang.Boolean" => Example::ok("true"),
        "java.math.BigDecimal" => {
            imports.insert("java.math.BigDecimal".into());
            Example::ok("new BigDecimal(\"1.00\")")
        }
        "java.util.UUID" => {
            imports.insert("java.util.UUID".into());
            Example::ok("UUID.randomUUID()")
        }
        "java.time.Instant" => parse("Instant", DATE_TIME, imports),
        "java.time.OffsetDateTime" => parse("OffsetDateTime", DATE_TIME, imports),
        "java.time.ZonedDateTime" => parse("ZonedDateTime", DATE_TIME, imports),
        "java.time.LocalDateTime" => parse("LocalDateTime", "2026-01-01T10:00:00", imports),
        "java.time.LocalDate" => parse("LocalDate", "2026-01-01", imports),
        "java.time.Duration" => parse("Duration", "PT1M", imports),
        "java.util.Optional" => {
            imports.insert("java.util.Optional".into());
            let item = java_value(meta, args.first().map(String::as_str).unwrap_or("java.lang.Object"), field, imports, depth);
            Example { expr: format!("Optional.of({})", item.expr), blocker: item.blocker }
        }
        "java.util.List" | "java.util.Collection" | "java.lang.Iterable" => {
            imports.insert("java.util.List".into());
            let item = java_value(meta, args.first().map(String::as_str).unwrap_or("java.lang.String"), field, imports, depth);
            Example { expr: format!("List.of({})", item.expr), blocker: item.blocker }
        }
        "java.util.Set" => {
            imports.insert("java.util.Set".into());
            let item = java_value(meta, args.first().map(String::as_str).unwrap_or("java.lang.String"), field, imports, depth);
            Example { expr: format!("Set.of({})", item.expr), blocker: item.blocker }
        }
        "java.util.Map" => {
            imports.insert("java.util.Map".into());
            Example::ok("Map.of()")
        }
        _ => {
            if let Some(constants) = meta["enums"][&raw].as_array() {
                if let Some(first) = constants.first().and_then(Value::as_str) {
                    return Example::ok(format!("{}.{first}", type_ref(&raw, imports)));
                }
            }
            if let Some(fields) = meta["schemas"][&raw].as_array() {
                if depth < 4 {
                    let mut blocker = None;
                    let values: Vec<String> = fields
                        .iter()
                        .map(|f| {
                            let name = f["name"].as_str().unwrap_or_default();
                            let v = record_component(meta, f, name, imports, depth + 1);
                            blocker = blocker.take().or(v.blocker);
                            v.expr
                        })
                        .collect();
                    return Example { expr: format!("new {}({})", type_ref(&raw, imports), values.join(", ")), blocker };
                }
            }
            Example { expr: "null".into(), blocker: Some(format!("{field} is a {}: build one where the test calls the method", simple(&raw))) }
        }
    }
}

/// A record component's value in Java: like a parameter, but within its constraints.
fn record_component(meta: &Value, f: &Value, name: &str, imports: &mut BTreeSet<String>, depth: usize) -> Example {
    let ty = f["type"].as_str().unwrap_or_default();
    let c = &f["constraints"];
    let (raw, _) = split_type(ty);
    if raw == "java.lang.String" {
        return valid_text(name, c);
    }
    if c.is_object() && matches!(raw.as_str(), "int" | "java.lang.Integer" | "short" | "java.lang.Short") {
        return Example::ok(valid_number(c).to_string());
    }
    if c.is_object() && matches!(raw.as_str(), "long" | "java.lang.Long") {
        return Example::ok(format!("{}L", valid_number(c)));
    }
    java_value(meta, ty, name, imports, depth)
}

fn id_like(name: &str, ty: &str) -> bool {
    let (raw, _) = split_type(ty);
    let lower = name.to_lowercase();
    let numeric_or_uuid = matches!(raw.as_str(), "java.util.UUID" | "long" | "java.lang.Long" | "int" | "java.lang.Integer" | "java.lang.String");
    numeric_or_uuid && (lower == "id" || name.ends_with("Id") || lower.ends_with("_id"))
}

// ------------------------------------------------------------------ controllers

/// Who makes the request: the expression, and why the test can't run as written, if it can't.
struct Caller {
    expr: String,
    blocker: Option<String>,
    protected: bool,
    /// Something a signed-in stranger lacks: the route answers them 403.
    refuses_strangers: bool,
}

fn caller(access: &Value, imports: &mut BTreeSet<String>) -> Caller {
    if access["public"].as_bool().unwrap_or(false) {
        return Caller { expr: "client.anonymous()".into(), blocker: None, protected: false, refuses_strangers: false };
    }
    imports.insert("dev.blackmarlin.testing.TestUser".into());
    let pick = |names: Vec<String>, all: bool| if all { names } else { names.into_iter().take(1).collect() };
    let mut roles = pick(strings(&access["roles"]), access["rolesMatch"] == "ALL");
    let mut permissions = pick(strings(&access["permissions"]), access["permissionsMatch"] == "ALL");
    let mut blocker = None;
    for (key, matcher, into_roles) in [("roleGroups", "roleGroupsMatch", true), ("permissionGroups", "permissionGroupsMatch", false)] {
        let groups: Vec<&Value> = access[key].as_array().map(|a| a.iter().collect()).unwrap_or_default();
        let chosen: Vec<&Value> = if access[matcher] == "ALL" { groups } else { groups.into_iter().take(1).collect() };
        for group in chosen {
            let name = group["name"].as_str().unwrap_or_default();
            match strings(&group["members"]).into_iter().next() {
                Some(member) if !group["stored"].as_bool().unwrap_or(false) => {
                    if into_roles { roles.push(member) } else { permissions.push(member) }
                }
                _ => {
                    blocker = Some(format!("the group {name} is kept in the database: sign in as one of its members"));
                }
            }
        }
    }
    let rules = strings(&access["rules"]);
    if !rules.is_empty() {
        let names: Vec<&str> = rules.iter().map(|r| simple(r)).collect();
        blocker = Some(format!("{} decides with data the generator can't see: sign in as a caller it allows", names.join(" and ")));
    }
    let quoted = |names: &[String]| names.iter().map(|n| java_string(n)).collect::<Vec<_>>().join(", ");
    let mut user = String::from("TestUser.of(\"test-user\")");
    if !roles.is_empty() {
        user.push_str(&format!(".roles({})", quoted(&roles)));
    }
    if !permissions.is_empty() {
        user.push_str(&format!(".permissions({})", quoted(&permissions)));
    }
    if access.get("secondFactor").is_some_and(|s| !s.is_null()) {
        user.push_str(".secondFactor()");
    }
    let refuses_strangers = !roles.is_empty()
        || !permissions.is_empty()
        || access["roleGroups"].as_array().is_some_and(|a| !a.is_empty())
        || access["permissionGroups"].as_array().is_some_and(|a| !a.is_empty());
    Caller { expr: format!("client.as({user})"), blocker, protected: true, refuses_strangers }
}

fn handler_name(route: &Value) -> String {
    route["handler"].as_str().unwrap_or_default().rsplit('#').next().unwrap_or("route").to_string()
}

/// The request line: `client....post("/orders", body)`.
fn request(method: &str, client: &str, path: &str, body: Option<&str>, form: bool) -> String {
    match (method, body) {
        ("GET", _) => format!("{client}.get({path})"),
        ("DELETE", _) => format!("{client}.delete({path})"),
        ("POST", Some(b)) if form => format!("{client}.postForm({path}, {b})"),
        ("POST", b) => format!("{client}.post({path}, {})", b.unwrap_or("null")),
        ("PUT", b) => format!("{client}.put({path}, {})", b.unwrap_or("null")),
        (other, b) => format!("{client}.send({}, {path}, {})", java_string(other), b.unwrap_or("null")),
    }
}

/// A path as a Java expression, with each placeholder replaced by the expression given for it.
fn path_expr(path: &str, values: &BTreeMap<String, String>, query: &[(String, String)]) -> String {
    let mut parts: Vec<String> = Vec::new();
    let mut literal = String::new();
    let mut rest = path;
    while let Some(open) = rest.find('{') {
        let Some(close) = rest[open..].find('}') else { break };
        literal.push_str(&rest[..open]);
        let name = &rest[open + 1..open + close];
        parts.push(java_string(&literal));
        literal.clear();
        parts.push(values.get(name).cloned().unwrap_or_else(|| java_string("x")));
        rest = &rest[open + close + 1..];
    }
    literal.push_str(rest);
    for (i, (name, value)) in query.iter().enumerate() {
        literal.push_str(&format!("{}{name}=", if i == 0 { '?' } else { '&' }));
        parts.push(java_string(&literal));
        literal.clear();
        parts.push(value.clone());
    }
    if !literal.is_empty() || parts.is_empty() {
        parts.push(java_string(&literal));
    }
    // Drop empty literals between expressions, but keep a leading string so `+` concatenates text.
    let mut out: Vec<String> = Vec::new();
    for (i, p) in parts.iter().enumerate() {
        if p == "\"\"" && i > 0 {
            continue;
        }
        out.push(p.clone());
    }
    if out.len() > 1 && out[0] == "\"\"" {
        out.remove(0);
        if !out[0].starts_with('"') {
            out.insert(0, "\"\"".into());
        }
    }
    out.join(" + ")
}

/// A way to break one field's constraint: the test name's ending, and the bad value (None: leave it out).
fn violations(field: &Value) -> Vec<(String, Option<String>)> {
    let name = field["name"].as_str().unwrap_or_default();
    let ty = split_type(field["type"].as_str().unwrap_or_default()).0;
    let c = &field["constraints"];
    let pascal = names::pascal(name);
    let mut out = Vec::new();
    if field["required"].as_bool().unwrap_or(false) && !is_primitive(&ty) {
        out.push((format!("RejectsAMissing{pascal}"), None));
    }
    let is_list = matches!(ty.as_str(), "java.util.List" | "java.util.Set" | "java.util.Collection");
    if let Some(min) = number(c, "minLength").filter(|m| *m >= 1) {
        let value = if min == 1 { "\"\"".to_string() } else { format!("\"x\".repeat({})", min - 1) };
        out.push((format!("Rejects{}{pascal}", if min == 1 { "AnEmpty" } else { "AShort" }), Some(value)));
    }
    if let Some(max) = number(c, "maxLength") {
        out.push((format!("RejectsALong{pascal}"), Some(format!("\"x\".repeat({})", max + 1))));
    }
    if c["format"] == "email" {
        out.push((format!("RejectsAnInvalid{pascal}"), Some(java_string("not-an-email"))));
    }
    if let Some(min) = number(c, "minimum") {
        out.push((format!("RejectsATooSmall{pascal}"), Some((min - 1).to_string())));
    }
    if let Some(min) = number(c, "exclusiveMinimum") {
        out.push((format!("RejectsATooSmall{pascal}"), Some(min.to_string())));
    }
    if let Some(max) = number(c, "maximum") {
        out.push((format!("RejectsATooLarge{pascal}"), Some((max + 1).to_string())));
    }
    if is_list && number(c, "minItems").is_some_and(|m| m >= 1) {
        out.push((format!("RejectsAnEmpty{pascal}"), Some("List.of()".into())));
    }
    out.dedup_by(|a, b| a.0 == b.0);
    out
}

fn controller_tests(meta: &Value, controller: &str, notes: &mut Vec<String>) -> Result<TestClass> {
    let routes: Vec<&Value> = meta["routes"]
        .as_array()
        .map(|r| r.iter().filter(|r| r["handler"].as_str().is_some_and(|h| h.split('#').next() == Some(controller))).collect())
        .unwrap_or_default();
    if routes.is_empty() {
        bail!("{} has no routes to test.", simple(controller));
    }
    let mut class = TestClass::new(
        controller,
        meta,
        format!("Tests for {}'s routes, written by `marlin g test`. Change them as the routes change.", simple(controller)),
    );
    for import in ["dev.blackmarlin.testing.TestClient", "dev.blackmarlin.testing.TestResponse", "static org.junit.jupiter.api.Assertions.assertEquals"] {
        class.imports.insert(import.into());
    }
    let mut helpers: BTreeMap<String, String> = BTreeMap::new();
    let mut calls: BTreeMap<String, usize> = BTreeMap::new();

    for route in &routes {
        let method = route["method"].as_str().unwrap_or("GET");
        let path = route["path"].as_str().unwrap_or("/");
        let handler = handler_name(route);
        let status = route["status"].as_i64().unwrap_or(200);
        let mut imports = BTreeSet::new();
        let who = caller(&route["access"], &mut imports);
        let mut client = who.expr.clone();
        if route["idempotent"]["required"].as_bool().unwrap_or(false) {
            imports.insert("java.util.UUID".into());
            client.push_str(".withHeader(\"Idempotency-Key\", UUID.randomUUID().toString())");
        }
        let mut blocker = who.blocker.clone();
        let params: Vec<&Value> = route["params"].as_array().map(|p| p.iter().collect()).unwrap_or_default();
        for header in params.iter().filter(|p| p["in"] == "header" && p["required"].as_bool().unwrap_or(false)) {
            let name = header["name"].as_str().unwrap_or_default();
            let v = json_value(meta, header["type"].as_str().unwrap_or_default(), &header["constraints"], name, &mut imports, 0);
            client.push_str(&format!(".withHeader({}, {})", java_string(name), v.expr));
            blocker = blocker.or(v.blocker);
        }

        // Path parameters: an id needs a row that exists; anything else takes an example value.
        let mut path_values = BTreeMap::new();
        let mut setup = String::new();
        // Example values for every placeholder: enough for tests that are refused before the handler runs.
        let mut random_ids = BTreeMap::new();
        for p in params.iter().filter(|p| p["in"] == "path") {
            let name = p["name"].as_str().unwrap_or_default().to_string();
            let ty = p["type"].as_str().unwrap_or_default();
            let v = json_value(meta, ty, &p["constraints"], &name, &mut imports, 0);
            random_ids.insert(name.clone(), v.expr.clone());
            if !id_like(&name, ty) {
                path_values.insert(name, v.expr);
                continue;
            }
            match creator(meta, &routes, path, &name) {
                Some((create, returned)) => {
                    let mut create_imports = BTreeSet::new();
                    let create_who = caller(&create["access"], &mut create_imports);
                    imports.extend(create_imports);
                    let body_type = create["body"].as_str().unwrap_or_default();
                    let body = body_type_helper(meta, body_type, &mut helpers, &mut imports, &mut blocker);
                    let record = type_ref(&returned, &mut imports);
                    let parent = create["path"].as_str().unwrap_or("/");
                    let form = create["bodyMedia"].as_str().is_some_and(|m| m != "application/json");
                    // The create route's own requirements apply to the setup call too, or it answers 400.
                    let mut create_client = create_who.expr.clone();
                    if create["idempotent"]["required"].as_bool().unwrap_or(false) {
                        imports.insert("java.util.UUID".into());
                        create_client.push_str(".withHeader(\"Idempotency-Key\", UUID.randomUUID().toString())");
                    }
                    let call = request("POST", &create_client, &java_string(parent), body.as_deref(), form);
                    setup.push_str(&format!("        {record} created = {call}.json({record}.class);\n"));
                    path_values.insert(name.clone(), format!("created.{name}()"));
                    blocker = blocker.or(create_who.blocker);
                    *calls.entry(format!("POST {parent}")).or_default() += 1;
                }
                None => {
                    path_values.insert(name.clone(), v.expr);
                    blocker = blocker.or(Some(format!(
                        "it needs an existing {name}: create one first and put it in the path"
                    )));
                }
            }
        }
        let query: Vec<(String, String)> = params
            .iter()
            .filter(|p| p["in"] == "query" && p["required"].as_bool().unwrap_or(false))
            .map(|p| {
                let name = p["name"].as_str().unwrap_or_default();
                let v = json_value(meta, p["type"].as_str().unwrap_or_default(), &p["constraints"], name, &mut imports, 0);
                blocker = blocker.clone().or(v.blocker);
                (name.to_string(), v.expr)
            })
            .collect();

        let body_type = route["body"].as_str().filter(|b| !b.is_empty());
        let form = route["bodyMedia"].as_str().is_some_and(|m| m != "application/json");
        if form && method != "POST" {
            blocker = blocker.or(Some(format!("TestClient sends forms with POST only; send this {method} yourself")));
        }
        let body = body_type.and_then(|b| body_type_helper(meta, b, &mut helpers, &mut imports, &mut blocker));
        if let (Some(b), None) = (body_type, &body) {
            // A generic body such as List<Line> has no record schema to fill in.
            blocker = blocker.or(Some(format!(
                "its body is {}, which the generator can't fill in; build one and send it yourself",
                crate::metadata::simple_type(b)
            )));
        }
        if form {
            imports.insert("dev.blackmarlin.testing.TestClient".into());
        }

        // Success.
        let call = request(method, &client, &path_expr(path, &path_values, &query), body.as_deref(), form);
        let mut code = setup.clone();
        code.push_str(&format!("        TestResponse response = {call};\n"));
        code.push_str(&format!("        assertEquals({status}, response.status(), response.body());\n"));
        let returns = route["returns"].as_str().unwrap_or_default();
        if status != 204 && meta["schemas"][returns].is_array() {
            imports.insert("static org.junit.jupiter.api.Assertions.assertNotNull".into());
            code.push_str(&format!("        assertNotNull(response.json({}.class));\n", type_ref(returns, &mut imports)));
        }
        *calls.entry(format!("{method} {path}")).or_default() += 1;
        class.add(format!("{handler}Answers{status}"), "TestClient client", &code, blocker.as_deref());

        // Validation: the valid request with one thing broken. Ids needn't exist: validation runs first.
        let rule_blocker = who.blocker.clone();
        let fixed_path_values = random_ids;
        if let (Some(body_type), Some(body_call)) = (body_type, body.as_deref()) {
            let fields: Vec<&Value> = meta["schemas"][body_type].as_array().map(|a| a.iter().collect()).unwrap_or_default();
            for field in fields {
                let name = field["name"].as_str().unwrap_or_default();
                for (ending, bad) in violations(field) {
                    imports.insert("static org.junit.jupiter.api.Assertions.assertTrue".into());
                    imports.insert("java.util.Map".into());
                    if bad.as_deref().is_some_and(|b| b.starts_with("List.")) {
                        imports.insert("java.util.List".into());
                    }
                    let mut code = format!("        Map<String, Object> body = {body_call};\n");
                    match &bad {
                        None => code.push_str(&format!("        body.remove({});\n", java_string(name))),
                        Some(v) => code.push_str(&format!("        body.put({}, {v});\n", java_string(name))),
                    }
                    let call = request(method, &client, &path_expr(path, &fixed_path_values, &query), Some("body"), form);
                    code.push_str(&format!("        TestResponse response = {call};\n"));
                    code.push_str("        assertEquals(400, response.status(), response.body());\n");
                    code.push_str(&format!(
                        "        assertTrue(response.body().contains({}), response.body());\n",
                        java_string(&format!("\"field\":\"{name}\""))
                    ));
                    *calls.entry(format!("{method} {path}")).or_default() += 1;
                    class.add(format!("{handler}{ending}"), "TestClient client", &code, rule_blocker.as_deref());
                }
            }
        }
        for p in params.iter().filter(|p| p["in"] == "query" || p["in"] == "header") {
            let name = p["name"].as_str().unwrap_or_default();
            for (ending, bad) in violations(p) {
                imports.insert("static org.junit.jupiter.api.Assertions.assertTrue".into());
                let in_header = p["in"] == "header";
                let mut q: Vec<(String, String)> = query.iter().filter(|(n, _)| n != name).cloned().collect();
                let mut c = client.clone();
                match (&bad, in_header) {
                    (Some(v), false) => q.push((name.to_string(), v.clone())),
                    (Some(v), true) => {
                        c = c.replace(&format!(".withHeader({}, ", java_string(name)), ".withHeader(\"x-ignored\", ");
                        c.push_str(&format!(".withHeader({}, {v})", java_string(name)));
                    }
                    (None, true) => c = c.replace(&format!(".withHeader({}, ", java_string(name)), ".withHeader(\"x-ignored\", "),
                    (None, false) => {}
                }
                let call = request(method, &c, &path_expr(path, &fixed_path_values, &q), body.as_deref(), form);
                let code = format!(
                    "        TestResponse response = {call};\n        assertEquals(400, response.status(), response.body());\n        assertTrue(response.body().contains({}), response.body());\n",
                    java_string(&format!("\"field\":\"{name}\""))
                );
                *calls.entry(format!("{method} {path}")).or_default() += 1;
                class.add(format!("{handler}{ending}"), "TestClient client", &code, rule_blocker.as_deref());
            }
        }

        // Access.
        if who.protected {
            let call = request(method, "client.anonymous()", &path_expr(path, &fixed_path_values, &query), body.as_deref(), form);
            class.add(
                format!("{handler}Answers401WithoutCredentials"),
                "TestClient client",
                &format!("        assertEquals(401, {call}.status());\n"),
                None,
            );
            *calls.entry(format!("{method} {path}")).or_default() += 1;
        }
        if who.refuses_strangers {
            let stranger = "client.as(TestUser.of(\"someone-else\"))";
            let call = request(method, stranger, &path_expr(path, &fixed_path_values, &query), body.as_deref(), form);
            class.add(
                format!("{handler}Answers403ForOtherCallers"),
                "TestClient client",
                &format!("        assertEquals(403, {call}.status());\n"),
                None,
            );
            *calls.entry(format!("{method} {path}")).or_default() += 1;
        }
        class.imports.extend(imports);
        if let Some(limit) = route["rateLimit"]["requests"].as_i64() {
            let made = calls.get(&format!("{method} {path}")).copied().unwrap_or(0) as i64;
            if made > limit {
                notes.push(format!(
                    "{method} {path} allows {limit} requests per {}; its tests make {made}, so some may get 429",
                    route["rateLimit"]["per"].as_str().unwrap_or("period")
                ));
            }
        }
    }
    for (name, code) in helpers {
        class.helpers.push(Method { name, code, disabled: false });
    }
    Ok(class)
}

/// The POST on the parent path that creates what `{param}` names, and the record it returns.
fn creator<'a>(meta: &Value, routes: &[&'a Value], path: &str, param: &str) -> Option<(&'a Value, String)> {
    let placeholder = format!("/{{{param}}}");
    let at = path.find(&placeholder)?;
    let parent = if at == 0 { "/" } else { &path[..at] };
    routes.iter().copied().find_map(|r| {
        if r["method"] != "POST" || r["path"].as_str() != Some(parent) || r["access"]["rules"].as_array().is_some_and(|rules| !rules.is_empty()) {
            return None;
        }
        let returned = r["returns"].as_str()?;
        let fields = meta["schemas"][returned].as_array()?;
        fields.iter().any(|f| f["name"] == param).then(|| (r, returned.to_string()))
    })
}

/// The helper that builds a valid body, `validCreateOrder()`, added once per record.
fn body_type_helper(
    meta: &Value,
    body_type: &str,
    helpers: &mut BTreeMap<String, String>,
    imports: &mut BTreeSet<String>,
    blocker: &mut Option<String>,
) -> Option<String> {
    let fields = meta["schemas"][body_type].as_array()?;
    let record = simple(body_type);
    let name = format!("valid{record}");
    let mut code = format!(
        "    /** The fields of a valid {record}; each test changes what it checks. */\n    private static Map<String, Object> {name}() {{\n        Map<String, Object> body = new LinkedHashMap<>();\n"
    );
    imports.insert("java.util.Map".into());
    imports.insert("java.util.LinkedHashMap".into());
    for f in fields {
        let field = f["name"].as_str().unwrap_or_default();
        let v = json_value(meta, f["type"].as_str().unwrap_or_default(), &f["constraints"], field, imports, 0);
        if blocker.is_none() {
            *blocker = v.blocker;
        }
        code.push_str(&format!("        body.put({}, {});\n", java_string(field), v.expr));
    }
    code.push_str("        return body;\n    }\n");
    helpers.entry(name.clone()).or_insert(code);
    Some(format!("{name}()"))
}

// ------------------------------------------------------------------ services

fn service_tests(meta: &Value, service: &str, notes: &mut Vec<String>) -> Result<TestClass> {
    let methods = meta["services"][service].as_array().cloned().unwrap_or_default();
    if methods.is_empty() {
        bail!("{} has no public methods to test.", simple(service));
    }
    let simple_name = simple(service).to_string();
    let mut class = TestClass::new(
        service,
        meta,
        format!(
            "Tests for {simple_name}, written by `marlin g test`: each calls a method with example arguments. Add the assertions that say what it should do."
        ),
    );
    class.scaffold = true;
    let variable = {
        let mut v = names::pascal(&simple_name);
        if let Some(first) = v.get(..1) {
            v = first.to_lowercase() + &v[1..];
        }
        v
    };
    for m in &methods {
        let name = m["name"].as_str().unwrap_or("method");
        let mut imports = BTreeSet::new();
        let mut blocker = None;
        let mut args = Vec::new();
        let mut setup = String::new();
        let mut setup_throws = false;
        for p in m["params"].as_array().cloned().unwrap_or_default() {
            let pname = p["name"].as_str().unwrap_or("value");
            let ty = p["type"].as_str().unwrap_or_default();
            let v = java_value(meta, ty, pname, &mut imports, 0);
            if id_like(pname, ty) {
                // Made by another method of the service, when one returns a record with this field.
                match service_creator(meta, &methods, name, pname, &mut imports) {
                    Some(call) if setup.is_empty() => {
                        let creator = call.split('(').next().unwrap_or_default();
                        setup_throws = methods.iter().any(|o| o["name"].as_str() == Some(creator) && o["throws"].as_bool().unwrap_or(false));
                        setup = format!("        var created = {variable}.{call};\n");
                        args.push(format!("created.{pname}()"));
                        continue;
                    }
                    _ => {
                        if blocker.is_none() {
                            blocker = Some(format!("it needs an existing {pname}: create one first and pass it here"));
                        }
                    }
                }
            }
            blocker = blocker.or(v.blocker);
            args.push(v.expr);
        }
        let returns = clean_type(m["returns"].as_str().unwrap_or("void"));
        let call = format!("{variable}.{name}({})", args.join(", "));
        let code = if returns == "void" {
            format!("{setup}        {call};\n")
        } else if !setup.is_empty() {
            imports.insert("static org.junit.jupiter.api.Assertions.assertNotNull".into());
            format!("{setup}        var result = {call};\n        assertNotNull(result);\n")
        } else {
            imports.insert("static org.junit.jupiter.api.Assertions.assertNotNull".into());
            format!("        var result = {call};\n        assertNotNull(result);\n")
        };
        class.imports.extend(imports);
        // The metadata says when the method, or the one that makes its argument, declares a checked exception.
        let throws = m["throws"].as_bool().unwrap_or(false) || setup_throws;
        class.add_throwing(name.to_string(), &format!("{simple_name} {variable}"), &code, blocker.as_deref(), throws);
    }
    let _ = notes;
    Ok(class)
}

/// A call to another method of the service that makes what `param` names: its name starts like a
/// create, it needs no existing ids itself, and it returns a record with a component named `param`.
fn service_creator(meta: &Value, methods: &[Value], except: &str, param: &str, imports: &mut BTreeSet<String>) -> Option<String> {
    const CREATES: [&str; 6] = ["create", "add", "register", "save", "insert", "new"];
    methods.iter().find_map(|m| {
        let name = m["name"].as_str()?;
        if name == except || !CREATES.iter().any(|c| name.starts_with(c)) {
            return None;
        }
        let returned = split_type(m["returns"].as_str()?).0;
        meta["schemas"][&returned].as_array()?.iter().find(|f| f["name"] == param)?;
        let mut local = BTreeSet::new();
        let mut args = Vec::new();
        for p in m["params"].as_array()? {
            let pname = p["name"].as_str().unwrap_or("value");
            let ty = p["type"].as_str().unwrap_or_default();
            let v = java_value(meta, ty, pname, &mut local, 0);
            if id_like(pname, ty) || v.blocker.is_some() {
                return None;
            }
            args.push(v.expr);
        }
        imports.extend(local);
        Some(format!("{name}({})", args.join(", ")))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn meta() -> Value {
        json!({
            "modules": [
                { "name": "AppModule", "type": "com.acme.AppModule", "imports": ["com.acme.orders.OrdersModule"],
                  "providers": [], "controllers": [] },
                { "name": "OrdersModule", "type": "com.acme.orders.OrdersModule", "imports": [],
                  "providers": ["com.acme.orders.service.OrdersService", "com.acme.orders.Orders"],
                  "controllers": ["com.acme.orders.controller.OrdersController"] }
            ],
            "routes": [
                { "method": "POST", "path": "/orders", "handler": "com.acme.orders.controller.OrdersController#create",
                  "access": { "public": false, "roles": ["CLERK", "ADMIN"], "rolesMatch": "ANY", "permissions": [],
                              "permissionsMatch": "ANY", "rules": [], "roleGroups": [], "permissionGroups": [] },
                  "idempotent": { "required": true, "ttl": "PT24H" }, "rateLimit": null,
                  "params": [], "body": "com.acme.orders.CreateOrder", "bodyMedia": "application/json",
                  "returns": "com.acme.orders.Order", "status": 201 },
                { "method": "GET", "path": "/orders/{id}", "handler": "com.acme.orders.controller.OrdersController#findOne",
                  "access": { "public": false, "roles": [], "permissions": [], "rules": [], "roleGroups": [], "permissionGroups": [] },
                  "params": [{ "name": "id", "in": "path", "type": "java.util.UUID", "required": true }],
                  "body": null, "returns": "com.acme.orders.Order", "status": 200 },
                { "method": "GET", "path": "/orders", "handler": "com.acme.orders.controller.OrdersController#search",
                  "access": { "public": true },
                  "params": [{ "name": "email", "in": "query", "type": "java.lang.String", "required": false,
                               "constraints": { "format": "email" } }],
                  "body": null, "returns": "java.util.List<com.acme.orders.Order>", "status": 200 },
                { "method": "DELETE", "path": "/orders/{id}/notes/{noteId}", "handler": "com.acme.orders.controller.OrdersController#removeNote",
                  "access": { "public": false, "roles": [], "permissions": [], "rules": ["com.acme.orders.OwnsOrder"],
                              "roleGroups": [], "permissionGroups": [] },
                  "params": [{ "name": "id", "in": "path", "type": "java.util.UUID", "required": true },
                             { "name": "noteId", "in": "path", "type": "long", "required": true }],
                  "body": null, "returns": "void", "status": 204 }
            ],
            "schemas": {
                "com.acme.orders.CreateOrder": [
                    { "name": "customerEmail", "type": "java.lang.String", "required": true, "constraints": { "format": "email" } },
                    { "name": "note", "type": "java.lang.String", "required": true, "constraints": { "minLength": 1, "maxLength": 200 } },
                    { "name": "quantity", "type": "int", "required": true, "constraints": { "minimum": 1, "maximum": 99 } },
                    { "name": "status", "type": "com.acme.orders.Order.Status", "required": false }
                ],
                "com.acme.orders.Order": [
                    { "name": "id", "type": "java.util.UUID", "required": false },
                    { "name": "status", "type": "com.acme.orders.Order.Status", "required": false }
                ]
            },
            "enums": { "com.acme.orders.Order.Status": ["NEW", "PAID"] },
            "services": {
                "com.acme.orders.service.OrdersService": [
                    { "name": "create", "params": [{ "name": "request", "type": "com.acme.orders.CreateOrder" }], "returns": "com.acme.orders.Order" },
                    { "name": "cancel", "params": [{ "name": "orderId", "type": "java.util.UUID" }], "returns": "void" },
                    { "name": "ship", "params": [{ "name": "id", "type": "java.util.UUID" }], "returns": "com.acme.orders.Order" }
                ]
            }
        })
    }

    #[test]
    fn names_resolve_by_kind_or_alone() {
        let m = meta();
        assert_eq!(resolve(&m, Some(Kind::Controller), "OrdersController").unwrap(),
            vec![(Kind::Controller, "com.acme.orders.controller.OrdersController".to_string())]);
        assert_eq!(resolve(&m, None, "OrdersService").unwrap()[0].0, Kind::Service);
        let module = resolve(&m, Some(Kind::Module), "OrdersModule").unwrap();
        assert_eq!(module.len(), 2, "the controller and the service, not the repository: {:?}", module.iter().map(|t| &t.1).collect::<Vec<_>>());
        let missing = resolve(&m, Some(Kind::Service), "Payments").unwrap_err().to_string();
        assert!(missing.contains("no service named Payments") && missing.contains("OrdersService"), "{missing}");
        assert_eq!(root_module(&m).as_deref(), Some("com.acme.AppModule"));
    }

    #[test]
    fn a_controller_gets_success_validation_and_access_tests() {
        let m = meta();
        let class = controller_tests(&m, "com.acme.orders.controller.OrdersController", &mut Vec::new()).unwrap();
        let names: Vec<&str> = class.methods.iter().map(|t| t.name.as_str()).collect();
        assert_eq!(names, vec![
            "createAnswers201", "createRejectsAMissingCustomerEmail", "createRejectsAnInvalidCustomerEmail",
            "createRejectsAMissingNote", "createRejectsAnEmptyNote", "createRejectsALongNote",
            "createRejectsATooSmallQuantity", "createRejectsATooLargeQuantity",
            "createAnswers401WithoutCredentials", "createAnswers403ForOtherCallers",
            "findOneAnswers200", "findOneAnswers401WithoutCredentials",
            "searchAnswers200", "searchRejectsAnInvalidEmail",
            "removeNoteAnswers204", "removeNoteAnswers401WithoutCredentials",
        ]);
        let source = render(&class);
        assert!(source.contains("package com.acme.orders.controller;"), "{source}");
        assert!(source.contains("@MarlinTest(AppModule.class)") && source.contains("import com.acme.AppModule;"), "{source}");
        assert!(source.contains(
            "TestResponse response = client.as(TestUser.of(\"test-user\").roles(\"CLERK\")).withHeader(\"Idempotency-Key\", UUID.randomUUID().toString()).post(\"/orders\", validCreateOrder());"
        ), "{source}");
        assert!(source.contains("assertNotNull(response.json(Order.class));") && source.contains("import com.acme.orders.Order;"), "{source}");
        // The id comes from a created order.
        // The create route needs an Idempotency-Key, so the call that makes an order for GET needs it too.
        assert!(source.contains("Order created = client.as(TestUser.of(\"test-user\").roles(\"CLERK\")).withHeader(\"Idempotency-Key\", UUID.randomUUID().toString()).post(\"/orders\", validCreateOrder()).json(Order.class);"), "{source}");
        assert!(source.contains(".get(\"/orders/\" + created.id());"), "{source}");
        // Validation tests break one field.
        assert!(source.contains("body.put(\"customerEmail\", \"not-an-email\");"), "{source}");
        assert!(source.contains("body.put(\"note\", \"x\".repeat(201));"), "{source}");
        assert!(source.contains("body.put(\"quantity\", 0);") && source.contains("body.put(\"quantity\", 100);"), "{source}");
        assert!(source.contains("body.remove(\"note\");"), "{source}");
        assert!(!source.contains("RejectsAMissingQuantity"), "a primitive can't be missing");
        assert!(source.contains("assertTrue(response.body().contains(\"\\\"field\\\":\\\"note\\\"\"), response.body());"), "{source}");
        // The helper fills every field within its constraints.
        assert!(source.contains("body.put(\"customerEmail\", \"user\" + System.nanoTime() + \"@example.com\");"), "{source}");
        assert!(source.contains("body.put(\"note\", \"note-\" + System.nanoTime());"), "{source}");
        assert!(source.contains("body.put(\"quantity\", 1);") && source.contains("body.put(\"status\", \"NEW\");"), "{source}");
        // Query parameters go in the URL.
        assert!(source.contains("client.anonymous().get(\"/orders?email=\" + \"not-an-email\")"), "{source}");
        // Access.
        assert!(source.contains("assertEquals(401, client.anonymous().post(\"/orders\", validCreateOrder()).status());"), "{source}");
        assert!(source.contains("assertEquals(403, client.as(TestUser.of(\"someone-else\")).post(\"/orders\", validCreateOrder()).status());"), "{source}");
        // A rule needs data: the success test starts disabled, with the reason.
        assert!(source.contains("@Disabled(\"OwnsOrder decides with data the generator can't see: sign in as a caller it allows\")\n    void removeNoteAnswers204"), "{source}");
        assert!(source.contains(".delete(\"/orders/\" + UUID.randomUUID().toString() + \"/notes/\" + 1)"), "{source}");
    }

    #[test]
    fn a_generic_body_starts_disabled_with_the_reason() {
        let mut m = meta();
        m["routes"].as_array_mut().unwrap().push(json!({
            "method": "POST", "path": "/orders/bulk", "handler": "com.acme.orders.controller.OrdersController#bulk",
            "access": { "public": true }, "params": [],
            "body": "java.util.List<com.acme.orders.CreateOrder>", "bodyMedia": "application/json",
            "returns": "void", "status": 204 }));
        let class = controller_tests(&m, "com.acme.orders.controller.OrdersController", &mut Vec::new()).unwrap();
        let source = render(&class);
        assert!(source.contains("@Disabled(\"its body is List<CreateOrder>, which the generator can't fill in; build one and send it yourself\")\n    void bulkAnswers204"), "{source}");
    }

    #[test]
    fn a_service_gets_a_scaffold_per_method() {
        let m = meta();
        let class = service_tests(&m, "com.acme.orders.service.OrdersService", &mut Vec::new()).unwrap();
        let source = render(&class);
        assert!(source.contains("void create(OrdersService ordersService) {\n        var result = ordersService.create(new CreateOrder("), "{source}");
        assert!(source.contains("new CreateOrder(\"user\" + System.nanoTime() + \"@example.com\", \"note-\" + System.nanoTime(), 1, Order.Status.NEW)"), "{source}");
        assert!(source.contains("import com.acme.orders.CreateOrder;") && source.contains("import com.acme.orders.Order;"), "{source}");
        assert!(source.contains("    void ship(OrdersService ordersService) {\n        var created = ordersService.create(new CreateOrder("), "{source}");
        assert!(source.contains("        var result = ordersService.ship(created.id());\n"), "{source}");
        // cancel takes an orderId, and create returns an Order whose field is id, not orderId.
        assert!(source.contains("@Disabled(\"it needs an existing orderId: create one first and pass it here\")\n    void cancel(OrdersService ordersService) {\n        ordersService.cancel(UUID.randomUUID());\n"), "{source}");
    }

    #[test]
    fn a_method_with_a_checked_exception_gets_a_test_that_declares_it() {
        let mut m = meta();
        m["services"]["com.acme.timing.TimingInterceptor"] = json!([
            { "name": "intercept", "params": [{ "name": "invocation", "type": "dev.blackmarlin.core.http.Invocation" }],
              "returns": "java.lang.Object", "throws": true },
            { "name": "reset", "params": [], "returns": "void" }
        ]);
        let source = render(&service_tests(&m, "com.acme.timing.TimingInterceptor", &mut Vec::new()).unwrap());
        assert!(source.contains("void intercept(TimingInterceptor timingInterceptor) throws Exception {"), "{source}");
        assert!(source.contains("void reset(TimingInterceptor timingInterceptor) {"), "{source}");

        // A test whose setup calls a throwing create declares it too.
        m["services"]["com.acme.orders.service.OrdersService"][0]["throws"] = json!(true);
        let source = render(&service_tests(&m, "com.acme.orders.service.OrdersService", &mut Vec::new()).unwrap());
        assert!(source.contains("void ship(OrdersService ordersService) throws Exception {"), "{source}");
    }

    #[test]
    fn an_existing_test_class_gets_only_what_it_lacks() {
        let m = meta();
        let class = controller_tests(&m, "com.acme.orders.controller.OrdersController", &mut Vec::new()).unwrap();
        let existing = "package com.acme.orders.controller;\n\nimport static org.junit.jupiter.api.Assertions.assertEquals;\n\nimport com.acme.AppModule;\nimport dev.blackmarlin.testing.MarlinTest;\nimport dev.blackmarlin.testing.TestClient;\nimport org.junit.jupiter.api.Test;\n\n@MarlinTest(AppModule.class)\nclass OrdersControllerTest {\n\n    @Test\n    void createAnswers201(TestClient client) {\n        assertEquals(201, client.post(\"/orders\", java.util.Map.of()).status());\n    }\n}\n";
        let (out, added) = extend(existing, &class);
        assert!(!added.contains(&"createAnswers201".to_string()));
        assert!(added.contains(&"findOneAnswers200".to_string()));
        assert_eq!(out.matches("void createAnswers201").count(), 1, "{out}");
        assert!(out.contains("assertEquals(201, client.post(\"/orders\", java.util.Map.of()).status());"), "kept as written: {out}");
        assert!(out.contains("import dev.blackmarlin.testing.TestUser;\n") && out.contains("import java.util.UUID;\n"), "{out}");
        assert_eq!(out.matches("import dev.blackmarlin.testing.TestClient;").count(), 1, "{out}");
        assert!(out.contains("import static org.junit.jupiter.api.Assertions.assertEquals;\nimport static org.junit.jupiter.api.Assertions.assertNotNull;\nimport static org.junit.jupiter.api.Assertions.assertTrue;\n\nimport com.acme.AppModule;\nimport com.acme.orders.Order;\n"), "one sorted block: {out}");
        assert!(out.contains("private static Map<String, Object> validCreateOrder()"), "the helper the new tests use: {out}");
        assert!(out.trim_end().ends_with('}'));
        let (again, none) = extend(&out, &class);
        assert!(none.is_empty() && again == out, "a second run adds nothing");
    }

    #[test]
    fn a_plain_test_class_is_made_a_marlin_test() {
        let m = meta();
        let class = service_tests(&m, "com.acme.orders.service.OrdersService", &mut Vec::new()).unwrap();
        let existing = "package com.acme.orders.service;\n\nimport static org.junit.jupiter.api.Assertions.assertNotNull;\n\nimport org.junit.jupiter.api.Test;\n\nclass OrdersServiceTest {\n\n    @Test\n    void creates() {\n        assertNotNull(new OrdersService());\n    }\n}\n";
        let (out, added) = extend(existing, &class);
        assert_eq!(added, vec!["create", "cancel", "ship"]);
        assert!(out.contains("@MarlinTest(AppModule.class)\nclass OrdersServiceTest {"), "{out}");
        assert!(out.contains("import com.acme.AppModule;\n") && out.contains("import dev.blackmarlin.testing.MarlinTest;\n"), "{out}");
        assert!(out.contains("void creates()"), "{out}");
    }

    #[test]
    fn methods_are_found_in_java_source() {
        let names = declared_methods("class A {\n    @Test\n    void one(TestClient client) {\n        if (x) {\n        }\n    }\n    private static Map<String, Object> validX() {\n    }\n    List<String> list = List.of(\n    }\n");
        assert_eq!(names.into_iter().collect::<Vec<_>>(), vec!["one", "validX"]);
    }

    #[test]
    fn text_fits_its_constraints() {
        assert_eq!(valid_text("name", &json!({})).expr, "\"name-\" + System.nanoTime()");
        assert_eq!(valid_text("code", &json!({ "minLength": 3, "maxLength": 3 })).expr, "\"cod\"");
        assert_eq!(valid_text("ab", &json!({ "minLength": 5, "maxLength": 8 })).expr, "\"abxxx\"");
        assert!(valid_text("sku", &json!({ "pattern": "^[A-Z]{3}$" })).blocker.unwrap().contains("^[A-Z]{3}$"));
        assert_eq!(valid_number(&json!({ "exclusiveMinimum": 0 })), 1);
        assert_eq!(valid_number(&json!({ "minimum": 18 })), 18);
        assert_eq!(valid_number(&json!({ "maximum": -5 })), -5);
        assert_eq!(clean_type("@jakarta.validation.constraints.Size(max=3) java.lang.String"), "java.lang.String");
        assert_eq!(split_type("java.util.Map<java.lang.String,java.util.List<com.a.B>>").1, vec!["java.lang.String", "java.util.List<com.a.B>"]);
    }
}
