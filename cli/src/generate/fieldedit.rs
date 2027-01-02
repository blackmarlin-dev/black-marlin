//! `marlin g field <Record> <fields>`, `marlin remove field <Record> <names>` and
//! `marlin g entity --from-table <table>` (ADR 0070, phase 3). Records are edited with the parser
//! ADR 0067 added (`recordtools`): only the component list and imports change, so comments,
//! annotations and formatting elsewhere stay as they are.

use std::collections::BTreeSet;
use std::path::Path;

use anyhow::{bail, Context, Result};
use serde_json::{json, Value};

use super::records::{app_types, enum_dir, enum_files, relation_notes, uses_tenants};
use super::{add_import, check_clean_tree, next_migration_version, GenerateArgs, Plan};
use crate::fields::{self, Field, Spec, Target};
use crate::names;
use crate::output::Output;
use crate::project::Project;
use crate::recordtools::{annotations_before, blank_comments_and_strings, declaration, find_record, matching};

/// What a record is, from its annotations: it decides the field types and annotations.
#[derive(Clone, Debug, PartialEq)]
enum Shape {
    Table(String),
    Document(String),
    Config,
    Event,
    Request,
    Plain,
}

fn shape(text: &str, at: usize, record: &str) -> Shape {
    let block = annotations_before(text, at);
    let quoted = |marker: &str| block.split(marker).nth(1).and_then(|r| r.split('"').nth(1)).map(str::to_string);
    if let Some(table) = quoted("@Table(") {
        Shape::Table(table)
    } else if let Some(collection) = quoted("@Document(") {
        Shape::Document(collection)
    } else if block.contains("@Config(") {
        Shape::Config
    } else if block.contains("@Event(") {
        Shape::Event
    } else if record.ends_with("Request") || record.ends_with("Dto") || record.starts_with("Create") || record.starts_with("Update") {
        Shape::Request
    } else {
        Shape::Plain
    }
}

/// The component list's parentheses, and each component's span inside them, in `text`.
pub(super) struct Components {
    open: usize,
    close: usize,
    /// Start and end of each component, without the commas.
    spans: Vec<(usize, usize)>,
    pub(super) names: Vec<String>,
}

pub(super) fn components(text: &str, at: usize) -> Result<Components> {
    let code = blank_comments_and_strings(text);
    let bytes = code.as_bytes();
    let mut i = at + "record ".len();
    while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
        i += 1;
    }
    while i < bytes.len() && bytes[i].is_ascii_whitespace() {
        i += 1;
    }
    if bytes.get(i) == Some(&b'<') {
        i = matching(bytes, i, b'<', b'>').context("the record's type parameters have no closing '>'")? + 1;
    }
    let open = code[i..].find('(').map(|j| i + j).context("the record has no component list")?;
    let close = matching(bytes, open, b'(', b')').context("the record's component list has no closing ')'")?;
    let mut spans = Vec::new();
    let mut depth = 0;
    let mut start = open + 1;
    for j in open + 1..close {
        match bytes[j] {
            b'<' | b'(' | b'{' => depth += 1,
            b'>' | b')' | b'}' => depth -= 1,
            b',' if depth == 0 => {
                spans.push((start, j));
                start = j + 1;
            }
            _ => {}
        }
    }
    if !code[start..close].trim().is_empty() {
        spans.push((start, close));
    }
    let names = spans
        .iter()
        .map(|&(a, b)| code[a..b].split(|c: char| !c.is_ascii_alphanumeric() && c != '_').filter(|w| !w.is_empty()).last().unwrap_or("").to_string())
        .collect();
    Ok(Components { open, close, spans, names })
}

/// `marlin g field Transaction reference:string(40):unique`.
pub(super) fn add(project: &Project, args: &GenerateArgs) -> Result<Output> {
    let record = args.name.as_str();
    if record.is_empty() || !record.starts_with(|c: char| c.is_ascii_uppercase()) || !record.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
        bail!("name the record as it's written in Java, then the fields: `marlin g field Transaction reference:string(40)`");
    }
    if args.fields.is_empty() {
        bail!("give the fields to add after the record, such as `marlin g field {record} reference:string(40):unique`");
    }
    if args.nested {
        bail!("--nested is for new records; `marlin g field` writes an enum a field declares to a file of its own");
    }
    if !args.dry_run && !args.force {
        check_clean_tree(project)?;
    }
    let file = find_record(project, record)?;
    let source = std::fs::read_to_string(&file).with_context(|| format!("cannot read {}", file.display()))?;
    let at = declaration(&source, record).context("the record's declaration moved")?;
    let shape = shape(&source, at, record);
    let target = match &shape {
        Shape::Table(_) => Target::Sql,
        Shape::Document(_) => Target::Mongo,
        Shape::Config => Target::Config,
        Shape::Event => Target::Event,
        Shape::Request => Target::Request,
        Shape::Plain => Target::Plain,
    };
    let dir = file.parent().map(Path::to_path_buf).unwrap_or_default();
    let edir = enum_dir(project, args, &dir);
    let enum_pkg = project.package_of(&edir);
    let owner = fields::owner(record);
    let app = app_types(project);
    let specs = args.fields.iter().map(|f| fields::parse_pair(f)).collect::<Result<Vec<_>>>()?;
    let resolver = fields::Resolve { owner: &owner, target, app: &app, allow_missing: args.allow_missing, nested: false, enum_package: &enum_pkg };
    let list = fields::resolve(&specs, &resolver)?;
    fields::require_money(&list, &std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default())?;
    let existing = components(&source, at)?;
    for f in &list {
        if existing.names.contains(&f.name) {
            bail!("{record} already has {}: give the new field another name, or change the component in {}", f.name, project.relative(&file));
        }
        if f.id {
            bail!("{record} already has its id; `marlin g field` adds other components");
        }
    }
    let tenants = matches!(shape, Shape::Table(_) | Shape::Document(_)) && uses_tenants(project);
    let role = match &shape {
        Shape::Table(_) => fields::Role::Stored { sql: true, plain: args.plain, tenants },
        Shape::Document(_) => fields::Role::Stored { sql: false, plain: args.plain, tenants },
        Shape::Config => fields::Role::Config,
        Shape::Event => fields::Role::Event,
        Shape::Request => fields::Role::Create,
        Shape::Plain => fields::Role::Plain,
    };
    let mut imports = BTreeSet::new();
    let mut added = Vec::new();
    for f in &list {
        let c = fields::component(f, role);
        imports.extend(c.imports);
        added.push(c.text);
    }
    let mut text = insert_components(&source, &existing, &added);
    let package = project.package_of(&dir);
    for import in &imports {
        let Some((pkg, simple)) = import.rsplit_once('.') else { continue };
        if pkg == package || pkg == "java.lang" || text.lines().any(|l| l.trim() == format!("import {import};") || l.trim() == format!("import {pkg}.*;")) {
            continue;
        }
        if text.lines().any(|l| l.trim().starts_with("import ") && l.trim().ends_with(&format!(".{simple};"))) {
            bail!("{} already imports another {simple}; add {} by hand with its full name, {import}", project.relative(&file), list.iter().find(|f| f.imports.contains(import)).map(|f| f.name.as_str()).unwrap_or(simple));
        }
        text = add_import(&text, import);
    }
    let mut plan = Plan::default();
    enum_files(&mut plan, &list, &owner, matches!(shape, Shape::Table(_) | Shape::Document(_)), false, &edir, &enum_pkg);
    if let Shape::Table(table) = &shape {
        let migrations = project.resources().join("db/migration");
        let columns = list.iter().map(|f| names::snake(&f.name)).collect::<Vec<_>>().join("_and_");
        plan.files.push((
            migrations.join(format!("V{}__add_{columns}_to_{table}.sql", next_migration_version(&migrations))),
            add_columns(table, record, &list, args.plain, tenants),
        ));
        relation_notes(&mut plan, record, &list);
    }
    let mut notes = plan.notes.clone();
    let created = creators(project, record, &file);
    if !created.is_empty() {
        notes.push(format!(
            "these create {record} and need a value for {}:\n  {}",
            list.iter().map(|f| f.name.as_str()).collect::<Vec<_>>().join(" and "),
            created.join("\n  ")
        ));
    }
    let requests: Vec<String> = [format!("Create{record}Request"), format!("Update{record}Request"), format!("{record}Request")]
        .into_iter()
        .filter(|r| app.0.contains_key(r))
        .collect();
    if !requests.is_empty() {
        notes.push(format!(
            "{} may want {} too: `marlin g field {} {}`",
            requests.join(" and "),
            list.iter().map(|f| f.name.as_str()).collect::<Vec<_>>().join(" and "),
            requests[0],
            args.fields.join(" ")
        ));
    }
    if matches!(shape, Shape::Table(_)) {
        notes.push("review the migration before it runs, then `marlin db sync` updates db/schema.json".into());
    }
    write(project, &file, &source, &text, &plan, notes, args.dry_run, record, "added", &list.iter().map(|f| f.name.clone()).collect::<Vec<_>>())
}

/// The component list with `added` after the last component, in the list's own layout: one a
/// line when it has them so, else on the same line, broken into lines when that grows past 100.
fn insert_components(source: &str, list: &Components, added: &[String]) -> String {
    let inner = &source[list.open + 1..list.close];
    let mut out = source.to_string();
    if list.spans.is_empty() {
        let one = added.join(", ");
        let line_start = source[..list.open].rfind('\n').map_or(0, |i| i + 1);
        if list.open - line_start + one.len() + 4 <= 100 {
            out.replace_range(list.open + 1..list.close, &one);
        } else {
            out.replace_range(list.open + 1..list.close, &format!("\n{}", added.iter().map(|a| format!("    {a}")).collect::<Vec<_>>().join(",\n")));
        }
        return out;
    }
    let last_end = list.spans.last().map(|&(_, b)| b).unwrap_or(list.close);
    let end = list.open + 1 + source[list.open + 1..last_end].trim_end().len();
    if inner.contains('\n') {
        let (first_start, _) = list.spans[list.spans.len() - 1];
        let last = &source[first_start..last_end];
        let indent: String = last.trim_start_matches('\n').chars().take_while(|c| *c == ' ' || *c == '\t').collect();
        let indent = if indent.is_empty() { "    ".to_string() } else { indent };
        out.insert_str(end, &added.iter().map(|a| format!(",\n{indent}{a}")).collect::<String>());
        return out;
    }
    let line_start = source[..list.open].rfind('\n').map_or(0, |i| i + 1);
    let line_end = source[list.close..].find('\n').map_or(source.len(), |i| list.close + i);
    let joined = added.iter().map(|a| format!(", {a}")).collect::<String>();
    if line_end - line_start + joined.len() <= 100 {
        out.insert_str(end, &joined);
        return out;
    }
    let mut all: Vec<String> = list.spans.iter().map(|&(a, b)| source[a..b].trim().to_string()).collect();
    all.extend(added.iter().cloned());
    out.replace_range(list.open + 1..list.close, &format!("\n{}", all.iter().map(|a| format!("    {a}")).collect::<Vec<_>>().join(",\n")));
    out
}

/// The migration that adds the fields' columns to a table that has rows. A not-null column
/// without a default is added nullable, then made required once the rows have a value.
fn add_columns(table: &str, record: &str, list: &[Field], plain: bool, tenants: bool) -> String {
    let what = list.iter().map(|f| format!("{record}.{}", f.name)).collect::<Vec<_>>().join(", ");
    let mut sql = format!("-- Adds the columns for {what} to {table}. Review it before it runs.\n");
    for f in list {
        let col = fields::column_name(f);
        let definition = fields::column(f, plain, tenants, 0);
        let definition = definition.trim_start_matches(&col).trim().to_string();
        let has_default = definition.contains(" default ");
        if f.optional || has_default {
            sql.push_str(&format!("alter table {table} add column {col} {};\n", definition.replace(" unique", "")));
        } else {
            let nullable = definition.replace(" not null", "").replace(" unique", "");
            sql.push_str(&format!(
                "alter table {table} add column {col} {nullable};\n\
                 -- Fill {col} on the rows already in {table}, such as:\n\
                 -- update {table} set {col} = ... where {col} is null;\n\
                 alter table {table} alter column {col} set not null;\n"
            ));
        }
        if f.unique {
            sql.push_str(&format!("alter table {table} add constraint {table}_{col}_key unique ({col});\n"));
        }
        if f.index {
            sql.push_str(&format!("create index {table}_{col}_idx on {table} ({col});\n"));
        }
    }
    sql
}

/// `file:line` for each `new <Record>(` in the app's main and test code.
fn creators(project: &Project, record: &str, _own: &Path) -> Vec<String> {
    let needle = format!("new {record}(");
    let mut found = Vec::new();
    for file in crate::capabilities::java_files(project) {
        let Ok(text) = std::fs::read_to_string(&file) else { continue };
        let code = blank_comments_and_strings(&text);
        for (n, line) in code.lines().enumerate() {
            if line.contains(&needle) {
                found.push(format!("{}:{}", project.relative(&file), n + 1));
            }
        }
    }
    found.sort();
    found
}

/// `file:line` for each call of `.<name>()` in the other files that mention the record, so a
/// response's `.status()` doesn't count as reading `Order.status`.
fn readers(project: &Project, record: &str, name: &str, own: &Path) -> Vec<String> {
    let needle = format!(".{name}()");
    let mut found = Vec::new();
    for file in crate::capabilities::java_files(project) {
        if file == own {
            continue;
        }
        let Ok(text) = std::fs::read_to_string(&file) else { continue };
        let code = blank_comments_and_strings(&text);
        if !code.split(|c: char| !c.is_ascii_alphanumeric() && c != '_').any(|w| w == record) {
            continue;
        }
        for (n, line) in code.lines().enumerate() {
            if line.contains(&needle) {
                found.push(format!("{}:{}", project.relative(&file), n + 1));
            }
        }
    }
    found.sort();
    found
}

/// The app's enums and records named in `removed` that no file uses any more but their own.
fn orphans(project: &Project, removed: &str, own: &Path, edited: &str) -> Vec<String> {
    let app = app_types(project);
    let words: BTreeSet<&str> = removed.split(|c: char| !c.is_ascii_alphanumeric() && c != '_').filter(|w| app.0.contains_key(*w)).collect();
    let files = crate::capabilities::java_files(project);
    words
        .into_iter()
        .filter(|word| {
            let mention = |text: &str| blank_comments_and_strings(text).split(|c: char| !c.is_ascii_alphanumeric() && c != '_').any(|w| w == *word);
            !mention(edited)
                && !files.iter().filter(|f| f.as_path() != own && f.file_stem().is_none_or(|s| s != *word)).any(|f| std::fs::read_to_string(f).is_ok_and(|t| mention(&t)))
        })
        .map(str::to_string)
        .collect()
}

#[allow(clippy::too_many_arguments)]
fn write(
    project: &Project, file: &Path, source: &str, text: &str, plan: &Plan, notes: Vec<String>, dry_run: bool, record: &str, verb: &str,
    names: &[String],
) -> Result<Output> {
    for (path, _) in &plan.files {
        if path.exists() {
            bail!("{} already exists. marlin never overwrites files; remove it or rename the field.", project.relative(path));
        }
    }
    if !dry_run {
        for (path, content) in &plan.files {
            if let Some(parent) = path.parent() {
                std::fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?;
            }
            std::fs::write(path, content).with_context(|| format!("cannot write {}", path.display()))?;
        }
        if text != source {
            std::fs::write(file, text).with_context(|| format!("cannot write {}", file.display()))?;
        }
    }
    let rel = project.relative(file);
    let files: Vec<String> = plan.files.iter().map(|(p, _)| project.relative(p)).collect();
    let mut out = format!(
        "{} {} {} {record} in {rel}\n",
        if dry_run { "Would update" } else { "Updated" },
        names.join(", "),
        if verb == "added" { "on" } else { "from" }
    );
    let out_verb = if dry_run { "Would create" } else { "Created" };
    for f in &files {
        out.push_str(&format!("{out_verb} {f}\n"));
    }
    for n in &notes {
        out.push_str(&format!("Note: {n}\n"));
    }
    Ok(Output::new(
        json!({ "record": record, "file": rel, verb: names, "files": files, "notes": notes, "dryRun": dry_run }),
        out,
    ))
}

/// `marlin remove field Transaction reference`: the components go, with the imports only they
/// used; for a `@Table` record, a migration drops the columns. Code that reads them or creates the
/// record is listed first, and nothing changes without `force`, as `marlin remove` does for code
/// still in use. `allow_dirty` skips the clean-tree check.
pub fn remove(project: &Project, record: &str, fields: &[String], dry_run: bool, allow_dirty: bool, force: bool) -> Result<Output> {
    if fields.is_empty() {
        bail!("name the fields to remove after the record, such as `marlin remove field {record} reference`");
    }
    if !dry_run && !allow_dirty {
        check_clean_tree(project)?;
    }
    let file = find_record(project, record)?;
    let source = std::fs::read_to_string(&file).with_context(|| format!("cannot read {}", file.display()))?;
    let at = declaration(&source, record).context("the record's declaration moved")?;
    let shape = shape(&source, at, record);
    let list = components(&source, at)?;
    let mut doomed = Vec::new();
    for name in fields {
        let name = fields::camel(name);
        let Some(i) = list.names.iter().position(|n| *n == name) else {
            bail!("{record} has no component named {name}; it has {}", list.names.join(", "));
        };
        let text = &source[list.spans[i].0..list.spans[i].1];
        if text.contains("@Id") {
            bail!("{name} is {record}'s @Id, which a record can't do without");
        }
        doomed.push((i, name));
    }
    if doomed.len() == list.names.len() && matches!(shape, Shape::Table(_) | Shape::Document(_)) {
        bail!("that's every component of {record}; remove the record with `marlin remove en {record}` instead");
    }
    let mut uses = Vec::new();
    for (_, name) in &doomed {
        uses.extend(readers(project, record, name, &file).into_iter().map(|l| format!("{l} reads {name}")));
    }
    let created = creators(project, record, &file);
    uses.extend(created.iter().map(|l| format!("{l} creates {record}")));
    if !uses.is_empty() && !force {
        let names: Vec<&str> = doomed.iter().map(|(_, n)| n.as_str()).collect();
        bail!(
            "nothing was removed. This code reads {} or creates {record}, and needs changing with it:\n  {}\n\
             Change it first, or pass --force to remove {} anyway and fix what the build then reports.",
            names.join(" and "), uses.join("\n  "), names.join(" and ")
        );
    }
    // Columns, from @Column or the name in snake_case.
    let column_of = |i: usize| -> String {
        let text = &source[list.spans[i].0..list.spans[i].1];
        text.split("@Column(\"").nth(1).and_then(|r| r.split('"').next()).map(str::to_string)
            .unwrap_or_else(|| names::snake(&list.names[i]))
    };
    let columns: Vec<String> = doomed.iter().map(|(i, _)| column_of(*i)).collect();
    let removed_text: String = doomed.iter().map(|(i, _)| source[list.spans[*i].0..list.spans[*i].1].to_string()).collect::<Vec<_>>().join(" ");
    let mut text = remove_components(&source, &list, &doomed.iter().map(|(i, _)| *i).collect::<Vec<_>>());
    text = drop_unused_imports(&text, &removed_text);
    let mut plan = Plan::default();
    if let Shape::Table(table) = &shape {
        let migrations = project.resources().join("db/migration");
        let names_part = columns.join("_and_");
        let what = doomed.iter().map(|(_, n)| format!("{record}.{n}")).collect::<Vec<_>>().join(", ");
        let drops: String = columns.iter().map(|c| format!("alter table {table} drop column {c};\n")).collect();
        plan.files.push((
            migrations.join(format!("V{}__drop_{names_part}_from_{table}.sql", next_migration_version(&migrations))),
            format!("-- Drops the columns of {what} from {table}. Their values are gone once this runs: review it first.\n{drops}"),
        ));
    }
    let mut notes = Vec::new();
    if !uses.is_empty() {
        notes.push(format!("this code read or created them; the build points at what to change:\n  {}", uses.join("\n  ")));
    }
    let unused = orphans(project, &removed_text, &file, &text);
    if !unused.is_empty() {
        notes.push(format!("nothing uses {} now; `marlin remove` it or delete the file if you don't need it", unused.join(" or ")));
    }
    if matches!(shape, Shape::Table(_)) {
        notes.push("SQL in @Query methods and other migrations may name the columns too; `marlin db sync` and the build check them".into());
    }
    let names: Vec<String> = doomed.iter().map(|(_, n)| n.clone()).collect();
    write(project, &file, &source, &text, &plan, notes, dry_run, record, "removed", &names)
}

/// The source without the components at `indexes`, and the commas and line breaks around them.
fn remove_components(source: &str, list: &Components, indexes: &[usize]) -> String {
    let kept: Vec<(usize, usize)> = list.spans.iter().enumerate().filter(|(i, _)| !indexes.contains(i)).map(|(_, s)| *s).collect();
    let inner = &source[list.open + 1..list.close];
    let multiline = inner.contains('\n');
    let parts: Vec<String> = kept.iter().map(|&(a, b)| source[a..b].trim().to_string()).collect();
    let rebuilt = if parts.is_empty() {
        String::new()
    } else if multiline {
        let first = &source[list.spans[0].0..list.spans[0].1];
        let indent: String = first.trim_start_matches(['\n', '\r']).chars().take_while(|c| *c == ' ' || *c == '\t').collect();
        format!("\n{}", parts.iter().map(|p| format!("{indent}{p}")).collect::<Vec<_>>().join(",\n"))
    } else {
        parts.join(", ")
    };
    let mut out = source.to_string();
    out.replace_range(list.open + 1..list.close, &rebuilt);
    out
}

/// The source without the imports whose simple names appeared in `removed` and nowhere else now.
fn drop_unused_imports(text: &str, removed: &str) -> String {
    let words: BTreeSet<&str> = removed.split(|c: char| !c.is_ascii_alphanumeric() && c != '_').filter(|w| !w.is_empty()).collect();
    let code = blank_comments_and_strings(text);
    let body: String = code.lines().filter(|l| !l.trim_start().starts_with("import ")).collect::<Vec<_>>().join("\n");
    let used = |simple: &str| {
        body.split(|c: char| !c.is_ascii_alphanumeric() && c != '_').any(|w| w == simple)
    };
    text.split_inclusive('\n')
        .filter(|line| {
            let l = line.trim();
            let Some(fqn) = l.strip_prefix("import ").and_then(|r| r.strip_suffix(';')) else { return true };
            if fqn.starts_with("static ") {
                return true;
            }
            let simple = fqn.rsplit('.').next().unwrap_or(fqn);
            !(words.contains(simple) && !used(simple))
        })
        .collect()
}

/// A table from db/schema.json as fields: its table name, the specs, each field's `@Column` and
/// whether it's the id, whether the table is split by tenant (a tenant_id column), and notes on
/// what was left out.
#[derive(Debug)]
pub(super) struct FromTable {
    pub table: String,
    pub specs: Vec<Spec>,
    pub columns: Vec<(Option<String>, bool)>,
    pub tenants: bool,
    pub notes: Vec<String>,
}

pub(super) fn from_table(project: &Project, wanted: &str) -> Result<FromTable> {
    let path = project.root.join("db/schema.json");
    let text = std::fs::read_to_string(&path)
        .map_err(|_| anyhow::anyhow!("--from-table reads db/schema.json, and there isn't one: run `marlin db sync` first"))?;
    let schema: Value = serde_json::from_str(&text).context("db/schema.json isn't valid JSON: run `marlin db sync` again")?;
    let (want_schema, want_name) = wanted.split_once('.').map_or(("public", wanted), |(s, n)| (s, n));
    let tables = schema["tables"].as_array().cloned().unwrap_or_default();
    let Some(table) = tables.iter().find(|t| t["name"] == want_name && t["schema"].as_str().unwrap_or("public") == want_schema) else {
        let names: Vec<&str> = tables.iter().filter_map(|t| t["name"].as_str()).collect();
        bail!("db/schema.json has no table {wanted}; it has {}. Run `marlin db sync` after adding a migration", names.join(", "));
    };
    let pk: Vec<&str> = table["primaryKey"].as_array().map(|a| a.iter().filter_map(Value::as_str).collect()).unwrap_or_default();
    if pk.len() > 1 {
        bail!("{wanted}'s primary key is {} columns; marlin-data's @Id is one column", pk.len());
    }
    let unique: Vec<String> = table["unique"].as_array().into_iter().flatten()
        .filter_map(|u| u.as_array().filter(|cols| cols.len() == 1).and_then(|c| c[0].as_str().map(str::to_string)))
        .collect();
    let indexed: Vec<String> = table["indexes"].as_array().into_iter().flatten()
        .filter(|i| i["unique"] != true && i["where"].is_null() && i["method"] == "btree")
        .filter_map(|i| i["columns"].as_array().filter(|c| c.len() == 1).and_then(|c| c[0].as_str().map(str::to_string)))
        .collect();
    let mut specs = Vec::new();
    let mut columns = Vec::new();
    let mut notes = Vec::new();
    let mut skipped = Vec::new();
    for c in table["columns"].as_array().into_iter().flatten() {
        let name = c["name"].as_str().unwrap_or_default();
        let ty = c["type"].as_str().unwrap_or_default();
        // db sync records sizes since ADR 0083: character varying(80), numeric(19,4).
        let (ty, size) = match ty.split_once('(') {
            Some((base, rest)) if !ty.ends_with("[]") => (base.trim_end(), rest.trim_end_matches(')')),
            _ => (ty, ""),
        };
        let string_n = (ty == "character varying" && !size.is_empty()).then(|| format!("string({size})"));
        let short = match ty {
            "character varying" if string_n.is_some() => string_n.as_deref().unwrap_or("string"),
            "uuid" => "uuid",
            "text" | "citext" => "text",
            "character varying" | "character" => "string",
            "integer" => "int",
            "bigint" => "long",
            "smallint" => "Short",
            "double precision" => "double",
            "real" => "Float",
            "numeric" => "decimal",
            "boolean" => "bool",
            "timestamp with time zone" => "instant",
            "timestamp without time zone" => "LocalDateTime",
            "date" => "date",
            "time without time zone" => "time",
            "bytea" => "bytes",
            "jsonb" | "json" => "json",
            "text[]" | "character varying[]" | "citext[]" => "list<string>",
            "uuid[]" => "list<uuid>",
            "integer[]" => "list<Integer>",
            "bigint[]" => "list<Long>",
            _ if c["enum"] == true => "string",
            _ => {
                skipped.push(format!("{name} ({ty})"));
                continue;
            }
        };
        let field = fields::camel(name);
        let is_id = pk.first() == Some(&name);
        // A version counter starting at 0 is an optimistic lock; a version without a default, such
        // as a workflow's version number, is data.
        let default = c["default"].as_str().unwrap_or_default().trim_matches('\'');
        let version = name == "version" && matches!(ty, "integer" | "bigint") && c["nullable"] != true && default == "0";
        specs.push(Spec {
            name: field.clone(),
            ty: short.to_string(),
            optional: c["nullable"] == true && !is_id,
            unique: unique.iter().any(|u| u == name) && !is_id,
            index: indexed.iter().any(|i| i == name) && !is_id,
            version,
            ..Spec::default()
        });
        let column = (names::snake(&field) != name).then(|| name.to_string());
        columns.push((column, is_id));
    }
    if !skipped.is_empty() {
        notes.push(format!("marlin-data has no Java type for {}, so the record leaves {} out", skipped.join(", "),
            if skipped.len() == 1 { "it" } else { "them" }));
    }
    if table["foreignKeys"].as_array().is_some_and(|f| !f.is_empty()) {
        notes.push("the table's foreign keys are plain components; read related rows with a result shape (see the relations guide)".into());
    }
    let others = table["indexes"].as_array().map_or(0, |i| i.len()).saturating_sub(unique.len() + indexed.len());
    if others > 0 {
        notes.push("the table has indexes on several columns or partial ones: `marlin g migration --list-undeclared` lists them, to declare with @Index".into());
    }
    let tenants = specs.iter().any(|s| s.name == "tenantId");
    Ok(FromTable { table: want_name.to_string(), specs, columns, tenants, notes })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn insert(source: &str, record: &str, added: &[&str]) -> String {
        let at = declaration(source, record).unwrap();
        let list = components(source, at).unwrap();
        insert_components(source, &list, &added.iter().map(|a| a.to_string()).collect::<Vec<_>>())
    }

    fn remove_at(source: &str, record: &str, names: &[&str]) -> String {
        let at = declaration(source, record).unwrap();
        let list = components(source, at).unwrap();
        let indexes: Vec<usize> = names.iter().map(|n| list.names.iter().position(|x| x == n).unwrap()).collect();
        remove_components(source, &list, &indexes)
    }

    #[test]
    fn components_go_in_the_lists_own_layout() {
        let one = "public record Order(UUID id, String note) {\n}\n";
        assert_eq!(insert(one, "Order", &["int count"]), "public record Order(UUID id, String note, int count) {\n}\n");
        let lines = "public record Order(\n    @Id UUID id,\n    String note) implements OrderWith {\n}\n";
        assert_eq!(insert(lines, "Order", &["@Unique String reference"]),
            "public record Order(\n    @Id UUID id,\n    String note,\n    @Unique String reference) implements OrderWith {\n}\n");
        assert_eq!(insert("record Empty() {}", "Empty", &["int a"]), "record Empty(int a) {}");
        // A line that would pass 100 columns is broken into one component a line.
        let long = insert(one, "Order", &["Map<String, List<String>> attributesByLocaleAndChannel", "BigDecimal amountInMinorUnits"]);
        assert!(long.starts_with("public record Order(\n    UUID id,\n    String note,\n    Map<String, List<String>>"), "{long}");
        // Comments and generics in components don't confuse the commas.
        let tricky = "record Pair(Map<String, Integer> counts /* a, b */, String name) {}";
        assert_eq!(remove_at(tricky, "Pair", &["name"]), "record Pair(Map<String, Integer> counts /* a, b */) {}");
    }

    #[test]
    fn components_come_out_with_their_commas() {
        let one = "public record Order(UUID id, String note, int count) {\n}\n";
        assert_eq!(remove_at(one, "Order", &["note"]), "public record Order(UUID id, int count) {\n}\n");
        assert_eq!(remove_at(one, "Order", &["count"]), "public record Order(UUID id, String note) {\n}\n");
        let lines = "public record Order(\n    @Id UUID id,\n    String note,\n    int count) {\n}\n";
        assert_eq!(remove_at(lines, "Order", &["note", "count"]), "public record Order(\n    @Id UUID id) {\n}\n");
        let imports = "import a.Unique;\nimport java.util.List;\n\nrecord R(List<String> tags) {}\n";
        assert_eq!(drop_unused_imports(imports, "@Unique String email"), "import java.util.List;\n\nrecord R(List<String> tags) {}\n");
    }

    #[test]
    fn a_required_column_is_added_then_made_not_null() {
        let app = fields::AppTypes::default();
        let r = fields::Resolve { owner: "Order", target: Target::Sql, app: &app, allow_missing: false, nested: false, enum_package: "x" };
        let specs = ["reference:string(40):unique", "note:text?", "count:int=0"].map(|p| fields::parse_pair(p).unwrap());
        let list = fields::resolve(&specs, &r).unwrap();
        let sql = add_columns("orders", "Order", &list, false, false);
        assert!(sql.contains("alter table orders add column reference varchar(40);\n-- Fill reference on the rows already in orders, such as:"), "{sql}");
        assert!(sql.contains("alter table orders alter column reference set not null;\nalter table orders add constraint orders_reference_key unique (reference);"), "{sql}");
        assert!(sql.contains("alter table orders add column note text;\nalter table orders add column count integer not null default 0;"), "{sql}");
    }

    #[test]
    fn a_table_reads_as_fields() {
        let root = std::env::temp_dir().join(format!("marlin-from-table-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("db")).unwrap();
        std::fs::create_dir_all(root.join("src/main/java/com/acme/shop")).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        let column = |name: &str, ty: &str, nullable: bool| json!({ "name": name, "type": ty, "enum": false, "nullable": nullable });
        let schema = json!({ "tables": [{ "schema": "public", "name": "orders", "primaryKey": ["code"], "unique": [["email"]],
            "indexes": [{ "columns": ["email"], "unique": true, "method": "btree", "where": null },
                        { "columns": ["placed_on"], "unique": false, "method": "btree", "where": null }],
            "foreignKeys": [],
            "columns": [column("code", "bigint", false), column("email", "character varying(120)", false), column("placed_on", "date", true),
                        column("Total2", "numeric(19,4)", false), column("shape", "point", true)] }] });
        std::fs::write(root.join("db/schema.json"), schema.to_string()).unwrap();
        let p = Project::load(&root).unwrap();
        let read = from_table(&p, "orders").unwrap();
        let pairs: Vec<(String, String, bool, bool, bool)> = read.specs.iter().map(|s| (s.name.clone(), s.ty.clone(), s.optional, s.unique, s.index)).collect();
        assert_eq!(pairs, [
            ("code".into(), "long".into(), false, false, false),
            ("email".into(), "string(120)".into(), false, true, false),
            ("placedOn".into(), "date".into(), true, false, true),
            ("total2".into(), "decimal".into(), false, false, false),
        ]);
        assert_eq!(read.columns, [(None, true), (None, false), (None, false), (Some("Total2".into()), false)]);
        assert!(read.notes.iter().any(|n| n.contains("shape (point)")), "{:?}", read.notes);
        assert!(from_table(&p, "invoices").unwrap_err().to_string().contains("has no table invoices; it has orders"));
    }

    #[test]
    fn a_tables_version_counter_and_tenant_get_their_annotations() {
        let root = std::env::temp_dir().join(format!("marlin-from-table-version-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("db")).unwrap();
        std::fs::create_dir_all(root.join("src/main/java/com/acme/shop")).unwrap();
        std::fs::write(root.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        let column = |name: &str, ty: &str, default: Option<&str>| json!({ "name": name, "type": ty, "enum": false, "nullable": false, "default": default });
        let schema = json!({ "tables": [
            { "schema": "public", "name": "runs", "primaryKey": ["id"], "unique": [], "indexes": [], "foreignKeys": [],
              "columns": [column("id", "uuid", None), column("tenant_id", "uuid", None), column("version", "integer", Some("0"))] },
            { "schema": "public", "name": "releases", "primaryKey": ["id"], "unique": [], "indexes": [], "foreignKeys": [],
              "columns": [column("id", "uuid", None), column("version", "integer", None)] }] });
        std::fs::write(root.join("db/schema.json"), schema.to_string()).unwrap();
        let p = Project::load(&root).unwrap();
        let runs = from_table(&p, "runs").unwrap();
        assert!(runs.tenants);
        let app = fields::AppTypes::default();
        let r = fields::Resolve { owner: "Run", target: Target::Sql, app: &app, allow_missing: false, nested: false, enum_package: "x" };
        let list = fields::resolve(&runs.specs, &r).unwrap();
        let stored = fields::Role::Stored { sql: true, plain: false, tenants: runs.tenants };
        let texts: Vec<String> = list.iter().map(|f| fields::component(f, stored).text).collect();
        assert_eq!(texts, ["@Id UUID id", "@TenantId UUID tenantId", "@Version int version"]);
        // A version with no default is a number the app sets, such as a release's.
        let releases = from_table(&p, "releases").unwrap();
        assert!(!releases.tenants);
        let list = fields::resolve(&releases.specs, &r).unwrap();
        let stored = fields::Role::Stored { sql: true, plain: false, tenants: false };
        assert_eq!(fields::component(&list[1], stored).text, "int version");
        let _ = std::fs::remove_dir_all(&root);
    }
}
