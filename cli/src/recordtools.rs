//! `marlin g builder|with <Record>` and `marlin remove builder|with <Record>` (ADR 0067): add or
//! take away `@Builder` and `@With` on a record, with the import and, for `@With`, the
//! `implements <Record>With` clause. Only the record's declaration and imports are edited.

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

const PACKAGE: &str = "dev.blackmarlin.annotations";

/// Whether `kind` is one of these: `builder` or `with`.
pub fn is_kind(kind: &str) -> bool {
    matches!(kind.to_lowercase().as_str(), "builder" | "with")
}

#[derive(Clone, Copy, PartialEq, Debug)]
enum Annotation {
    Builder,
    With,
}

impl Annotation {
    fn name(self) -> &'static str {
        match self {
            Annotation::Builder => "Builder",
            Annotation::With => "With",
        }
    }
}

/// `marlin g builder Order [--with]` or `marlin g with Order`.
pub fn add(project: &Project, kind: &str, record: &str, also_with: bool, dry_run: bool, force: bool) -> Result<Output> {
    let mut wanted = vec![parse(kind)?];
    if also_with {
        if wanted[0] == Annotation::With {
            bail!("--with is for `marlin g builder {record} --with`; `marlin g with {record}` already adds @With.");
        }
        wanted.push(Annotation::With);
    }
    change(project, &wanted, record, true, dry_run, force)
}

/// `marlin remove builder Order` or `marlin remove with Order`.
pub fn remove(project: &Project, kind: &str, record: &str, dry_run: bool, force: bool) -> Result<Output> {
    change(project, &[parse(kind)?], record, false, dry_run, force)
}

fn parse(kind: &str) -> Result<Annotation> {
    match kind.to_lowercase().as_str() {
        "builder" => Ok(Annotation::Builder),
        "with" => Ok(Annotation::With),
        other => bail!("unknown kind '{other}': use builder or with"),
    }
}

fn change(project: &Project, wanted: &[Annotation], record: &str, adding: bool, dry_run: bool, force: bool) -> Result<Output> {
    if record.is_empty() || !record.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') || !record.starts_with(|c: char| c.is_ascii_uppercase()) {
        bail!("name the record as it's written in Java, such as `marlin g builder Order`");
    }
    if !dry_run && !force {
        crate::generate::check_clean_tree(project)?;
    }
    let file = find_record(project, record)?;
    let source = std::fs::read_to_string(&file).with_context(|| format!("cannot read {}", file.display()))?;
    let mut text = source.clone();
    let mut done = Vec::new();
    let mut unchanged = Vec::new();
    for &annotation in wanted {
        let before = text.clone();
        text = if adding { add_to(&text, record, &file, annotation)? } else { remove_from(&text, record, &file, annotation)? };
        if text == before { unchanged.push(annotation) } else { done.push(annotation) }
    }
    let rel = project.relative(&file);
    if !dry_run && text != source {
        std::fs::write(&file, &text).with_context(|| format!("cannot write {}", file.display()))?;
    }
    let names = |list: &[Annotation]| list.iter().map(|a| format!("@{}", a.name())).collect::<Vec<_>>().join(" and ");
    let mut lines = Vec::new();
    if !done.is_empty() {
        let verb = match (adding, dry_run) {
            (true, true) => "Would add",
            (true, false) => "Added",
            (false, true) => "Would remove",
            (false, false) => "Removed",
        };
        lines.push(format!("{verb} {} on {record} in {rel}", names(&done)));
    }
    if !unchanged.is_empty() {
        lines.push(format!("{record} {} {}", if adding { "already has" } else { "doesn't have" }, names(&unchanged)));
    }
    if adding && done.contains(&Annotation::With) {
        lines.push(format!(
            "{record} now implements {}With, which the next build generates with a with...() method for each component.",
            prefix(&file, record)
        ));
    }
    if adding && done.contains(&Annotation::Builder) {
        lines.push(format!("The next build writes {}Builder: {}Builder.builder()...build().", prefix(&file, record), prefix(&file, record)));
    }
    Ok(Output::new(
        json!({ "file": rel, "record": record, "changed": done.iter().map(|a| a.name()).collect::<Vec<_>>(),
                "unchanged": unchanged.iter().map(|a| a.name()).collect::<Vec<_>>(), "dryRun": dry_run }),
        lines.join("\n") + "\n",
    ))
}

/// The one file under src/main/java that declares `record <name>`.
pub(crate) fn find_record(project: &Project, record: &str) -> Result<PathBuf> {
    let main = project.java_main();
    let mut found = Vec::new();
    for file in crate::capabilities::java_files(project).into_iter().filter(|f| f.starts_with(&main)) {
        let Ok(text) = std::fs::read_to_string(&file) else { continue };
        if declaration(&text, record).is_some() {
            found.push(file);
        }
    }
    match found.len() {
        0 => bail!("no record named {record} in {}. Check the name, or make it a record first.", project.relative(&main)),
        1 => Ok(found.remove(0)),
        _ => bail!(
            "several records are named {record}: {}. Add the annotation by hand to the one you mean.",
            found.iter().map(|f| project.relative(f)).collect::<Vec<_>>().join(", ")
        ),
    }
}

/// Where `record <name>` starts in the source, outside comments and strings.
pub(crate) fn declaration(text: &str, record: &str) -> Option<usize> {
    let code = blank_comments_and_strings(text);
    let needle = format!("record {record}");
    let mut from = 0;
    while let Some(i) = code[from..].find(&needle) {
        let at = from + i;
        let before_ok = at == 0 || !code.as_bytes()[at - 1].is_ascii_alphanumeric() && code.as_bytes()[at - 1] != b'_';
        let after = code[at + needle.len()..].trim_start();
        if before_ok && (after.starts_with('(') || after.starts_with('<')) {
            return Some(at);
        }
        from = at + needle.len();
    }
    None
}

/// The source with comments, strings and char literals replaced by spaces, same length, so
/// positions found in it are positions in the source.
pub(crate) fn blank_comments_and_strings(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out = bytes.to_vec();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i..].starts_with(b"//") {
            while i < bytes.len() && bytes[i] != b'\n' {
                out[i] = b' ';
                i += 1;
            }
        } else if bytes[i..].starts_with(b"/*") {
            while i < bytes.len() && !bytes[i..].starts_with(b"*/") {
                if bytes[i] != b'\n' {
                    out[i] = b' ';
                }
                i += 1;
            }
            for _ in 0..2 {
                if i < bytes.len() {
                    out[i] = b' ';
                    i += 1;
                }
            }
        } else if bytes[i..].starts_with(b"\"\"\"") {
            out[i..i + 3].fill(b' ');
            i += 3;
            while i < bytes.len() && !bytes[i..].starts_with(b"\"\"\"") {
                if bytes[i] != b'\n' {
                    out[i] = b' ';
                }
                i += 1;
            }
            let end = (i + 3).min(bytes.len());
            out[i..end].fill(b' ');
            i = end;
        } else if bytes[i] == b'"' || bytes[i] == b'\'' {
            let quote = bytes[i];
            out[i] = b' ';
            i += 1;
            while i < bytes.len() && bytes[i] != quote && bytes[i] != b'\n' {
                if bytes[i] == b'\\' && i + 1 < bytes.len() {
                    out[i] = b' ';
                    i += 1;
                }
                out[i] = b' ';
                i += 1;
            }
            if i < bytes.len() {
                out[i] = b' ';
                i += 1;
            }
        } else {
            i += 1;
        }
    }
    // Every byte of a blanked character became a space, so the result is still UTF-8; the fallback
    // only guards against a cut inside a character outside comments and strings.
    String::from_utf8(out).unwrap_or_else(|e| e.into_bytes().iter().map(|&b| if b.is_ascii() { b as char } else { ' ' }).collect())
}

/// `Order`, or `ShopOrder` for a record nested in `Shop.java`: the generated names' prefix.
fn prefix(file: &Path, record: &str) -> String {
    let stem = file.file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_default();
    if stem == record { record.to_string() } else { format!("{stem}{record}") }
}

/// The start of the line the declaration is on, and that line's indentation.
fn line_start(text: &str, at: usize) -> (usize, String) {
    let start = text[..at].rfind('\n').map(|i| i + 1).unwrap_or(0);
    let indent: String = text[start..].chars().take_while(|c| *c == ' ' || *c == '\t').collect();
    (start, indent)
}

/// The annotations written on the lines just above the declaration, and on its own line.
pub(crate) fn annotations_before(text: &str, at: usize) -> String {
    let (start, _) = line_start(text, at);
    let mut block = text[start..at].to_string();
    let mut end = start;
    while end > 0 {
        let prev_start = text[..end - 1].rfind('\n').map(|i| i + 1).unwrap_or(0);
        let line = text[prev_start..end - 1].trim();
        if line.starts_with('@') {
            block.insert_str(0, &format!("{line}\n"));
            end = prev_start;
        } else {
            break;
        }
    }
    block
}

fn has_annotation(block: &str, name: &str) -> bool {
    [format!("@{name}"), format!("@{PACKAGE}.{name}")].iter().any(|a| {
        block.match_indices(a.as_str()).any(|(i, _)| {
            let after = block[i + a.len()..].chars().next();
            !after.is_some_and(|c| c.is_ascii_alphanumeric() || c == '_' || c == '.')
        })
    })
}

fn add_to(text: &str, record: &str, file: &Path, annotation: Annotation) -> Result<String> {
    let at = declaration(text, record).context("the record's declaration moved")?;
    let name = annotation.name();
    let mut out = text.to_string();
    let mut changed = false;
    if !has_annotation(&annotations_before(text, at), name) {
        let (start, indent) = line_start(text, at);
        let written = if imports_other(text, name) { format!("@{PACKAGE}.{name}") } else { format!("@{name}") };
        out.insert_str(start, &format!("{indent}{written}\n"));
        changed = true;
    }
    if annotation == Annotation::With {
        let with = format!("{}With", prefix(file, record));
        let at = declaration(&out, record).context("the record's declaration moved")?;
        if let Some(edited) = add_implements(&out, at, record, &with)? {
            out = edited;
            changed = true;
        }
    }
    if changed && !imports_other(&out, name) {
        out = add_import(&out, name);
    }
    Ok(out)
}

fn remove_from(text: &str, record: &str, file: &Path, annotation: Annotation) -> Result<String> {
    let at = declaration(text, record).context("the record's declaration moved")?;
    let name = annotation.name();
    let mut out = text.to_string();
    // The annotation, on its own line or among others on the declaration's lines.
    let (start, _) = line_start(text, at);
    let mut region_start = start;
    while region_start > 0 {
        let prev = text[..region_start - 1].rfind('\n').map(|i| i + 1).unwrap_or(0);
        if text[prev..region_start - 1].trim().starts_with('@') { region_start = prev } else { break }
    }
    let region = &text[region_start..at];
    let mut edited = String::new();
    for line in region.split_inclusive('\n') {
        let trimmed = line.trim();
        if trimmed == format!("@{name}") || trimmed == format!("@{PACKAGE}.{name}") {
            continue;
        }
        let mut kept = line.to_string();
        for written in [format!("@{PACKAGE}.{name} "), format!("@{name} ")] {
            kept = replace_token(&kept, &written);
        }
        edited.push_str(&kept);
    }
    out.replace_range(region_start..at, &edited);
    if annotation == Annotation::With {
        let with = format!("{}With", prefix(file, record));
        let at = declaration(&out, record).context("the record's declaration moved")?;
        out = remove_implements(&out, at, &with)?;
    }
    if out != text {
        out = remove_import_if_unused(&out, name);
    }
    Ok(out)
}

/// Removes `token` where it isn't the tail of a longer name (`@With ` but not `@WithFoo `).
fn replace_token(line: &str, token: &str) -> String {
    let mut out = String::new();
    let mut rest = line;
    while let Some(i) = rest.find(token) {
        let before = rest[..i].chars().last();
        out.push_str(&rest[..i]);
        if before.is_some_and(|c| c.is_ascii_alphanumeric() || c == '.') {
            out.push_str(token);
        }
        rest = &rest[i + token.len()..];
    }
    out.push_str(rest);
    out
}

/// The header after `record <name>`: (type parameter names, the index of the body's `{`).
fn header(text: &str, at: usize, record: &str) -> Result<(Vec<String>, usize)> {
    let code = blank_comments_and_strings(text);
    let bytes = code.as_bytes();
    let mut i = at + "record ".len() + record.len();
    let mut params = Vec::new();
    while i < bytes.len() && bytes[i].is_ascii_whitespace() {
        i += 1;
    }
    if i < bytes.len() && bytes[i] == b'<' {
        let close = matching(bytes, i, b'<', b'>').context("the record's type parameters have no closing '>'")?;
        params = split_top_level(&code[i + 1..close]).iter().filter_map(|p| p.split_whitespace().next().map(str::to_string)).collect();
        i = close + 1;
    }
    let open = code[i..].find('(').map(|j| i + j).context("the record has no component list")?;
    let close = matching(bytes, open, b'(', b')').context("the record's component list has no closing ')'")?;
    let body = code[close..].find('{').map(|j| close + j).context("the record has no body '{'")?;
    Ok((params, body))
}

pub(crate) fn matching(bytes: &[u8], open_at: usize, open: u8, close: u8) -> Option<usize> {
    let mut depth = 0;
    for (j, &b) in bytes.iter().enumerate().skip(open_at) {
        if b == open {
            depth += 1;
        } else if b == close {
            depth -= 1;
            if depth == 0 {
                return Some(j);
            }
        }
    }
    None
}

pub(crate) fn split_top_level(list: &str) -> Vec<String> {
    let mut parts = Vec::new();
    let mut depth = 0;
    let mut current = String::new();
    for c in list.chars() {
        match c {
            '<' | '(' => depth += 1,
            '>' | ')' => depth -= 1,
            ',' if depth == 0 => {
                parts.push(current.trim().to_string());
                current.clear();
                continue;
            }
            _ => {}
        }
        current.push(c);
    }
    if !current.trim().is_empty() {
        parts.push(current.trim().to_string());
    }
    parts
}

/// The source with `with` (and the record's type parameters) added to its `implements` list, or
/// None when it's already there.
fn add_implements(text: &str, at: usize, record: &str, with: &str) -> Result<Option<String>> {
    let (params, body) = header(text, at, record)?;
    let code = blank_comments_and_strings(text);
    let close = code[..body].rfind(')').context("the record has no component list")?;
    let between = &code[close + 1..body];
    let entry = if params.is_empty() { with.to_string() } else { format!("{with}<{}>", params.join(", ")) };
    if let Some(i) = between.find("implements") {
        let list_start = close + 1 + i + "implements".len();
        let listed = split_top_level(&code[list_start..body]);
        if listed.iter().any(|l| l.split('<').next().unwrap_or("").trim().rsplit('.').next() == Some(with)) {
            return Ok(None);
        }
        let end = list_start + code[list_start..body].trim_end().len();
        let mut out = text.to_string();
        out.insert_str(end, &format!(", {entry}"));
        return Ok(Some(out));
    }
    let end = close + 1 + between.trim_end().len();
    let mut out = text.to_string();
    out.insert_str(end, &format!(" implements {entry}"));
    Ok(Some(out))
}

fn remove_implements(text: &str, at: usize, with: &str) -> Result<String> {
    let code = blank_comments_and_strings(text);
    let record = code[at + "record ".len()..].split(|c: char| !c.is_ascii_alphanumeric() && c != '_').next().unwrap_or("").to_string();
    let (_, body) = header(text, at, &record)?;
    let close = code[..body].rfind(')').context("the record has no component list")?;
    let Some(i) = code[close + 1..body].find("implements") else { return Ok(text.to_string()) };
    let keyword = close + 1 + i;
    let list_start = keyword + "implements".len();
    let listed = split_top_level(&text[list_start..body]);
    let kept: Vec<&String> =
        listed.iter().filter(|l| l.split('<').next().unwrap_or("").trim().rsplit('.').next() != Some(with)).collect();
    if kept.len() == listed.len() {
        return Ok(text.to_string());
    }
    let mut out = text.to_string();
    let replacement = if kept.is_empty() {
        String::new()
    } else {
        format!("implements {} ", kept.iter().map(|s| s.as_str()).collect::<Vec<_>>().join(", "))
    };
    // From the space before `implements` to the body, so `) implements OrderWith {` becomes `) {`.
    let from = text[..keyword].trim_end().len();
    out.replace_range(from..body, &format!(" {replacement}"));
    Ok(out)
}

/// Whether the file imports a different `name`, such as `lombok.Builder`, so ours must be written in full.
fn imports_other(text: &str, name: &str) -> bool {
    text.lines().any(|l| {
        let l = l.trim();
        l.starts_with("import ") && !l.starts_with("import static ") && l.ends_with(&format!(".{name};"))
            && l != format!("import {PACKAGE}.{name};")
    })
}

fn imports_ours(text: &str, name: &str) -> bool {
    text.lines().any(|l| {
        let l = l.trim();
        l == format!("import {PACKAGE}.{name};") || l == format!("import {PACKAGE}.*;")
    })
}

fn add_import(text: &str, name: &str) -> String {
    if imports_ours(text, name) {
        return text.to_string();
    }
    let import = format!("import {PACKAGE}.{name};\n");
    let lines: Vec<(usize, &str)> = text.split_inclusive('\n').scan(0, |pos, l| { let at = *pos; *pos += l.len(); Some((at, l)) }).collect();
    // Before the first plain import that sorts after it, else after the last import, else after
    // the package line, else at the top.
    let plain = |l: &str| l.trim_start().starts_with("import ") && !l.trim_start().starts_with("import static ");
    if let Some((at, _)) = lines.iter().find(|(_, l)| plain(l) && l.trim() > import.trim()) {
        let mut out = text.to_string();
        out.insert_str(*at, &import);
        return out;
    }
    if let Some((at, line)) = lines.iter().rev().find(|(_, l)| plain(l)) {
        let mut out = text.to_string();
        out.insert_str(at + line.len(), &import);
        return out;
    }
    if let Some((at, line)) = lines.iter().rev().find(|(_, l)| l.trim_start().starts_with("import ")) {
        let mut out = text.to_string();
        out.insert_str(at + line.len(), &import);
        return out;
    }
    if let Some((at, line)) = lines.iter().find(|(_, l)| l.trim_start().starts_with("package ")) {
        let mut out = text.to_string();
        out.insert_str(at + line.len(), &format!("\n{import}"));
        return out;
    }
    format!("{import}\n{text}")
}

fn remove_import_if_unused(text: &str, name: &str) -> String {
    let import = format!("import {PACKAGE}.{name};");
    let without: String = text.split_inclusive('\n').filter(|l| l.trim() != import).collect();
    let code = blank_comments_and_strings(&without);
    if has_annotation(&code, name) {
        return text.to_string();
    }
    without
}

#[cfg(test)]
mod tests {
    use super::*;

    fn add(text: &str, file: &str, record: &str, a: Annotation) -> String {
        add_to(text, record, Path::new(file), a).unwrap()
    }

    fn remove(text: &str, file: &str, record: &str, a: Annotation) -> String {
        remove_from(text, record, Path::new(file), a).unwrap()
    }

    const ORDER: &str = "package shop;\n\nimport java.util.UUID;\n\n/** An order. */\npublic record Order(UUID id, String customer) {\n}\n";

    #[test]
    fn adds_builder_with_its_import() {
        let out = add(ORDER, "Order.java", "Order", Annotation::Builder);
        assert_eq!(
            out,
            "package shop;\n\nimport dev.blackmarlin.annotations.Builder;\nimport java.util.UUID;\n\n/** An order. */\n@Builder\npublic record Order(UUID id, String customer) {\n}\n"
        );
        assert_eq!(add(&out, "Order.java", "Order", Annotation::Builder), out, "a second run changes nothing");
    }

    #[test]
    fn adds_with_and_implements_keeping_other_interfaces() {
        let out = add(ORDER, "Order.java", "Order", Annotation::With);
        assert!(out.contains("@With\npublic record Order(UUID id, String customer) implements OrderWith {"), "{out}");
        assert!(out.contains("import dev.blackmarlin.annotations.With;\n"), "{out}");
        let listed = "package shop;\n\npublic record Order(String a)\n        implements Comparable<Order>, java.io.Serializable {\n}\n";
        let out = add(listed, "Order.java", "Order", Annotation::With);
        assert!(out.contains("implements Comparable<Order>, java.io.Serializable, OrderWith {"), "{out}");
        assert_eq!(add(&out, "Order.java", "Order", Annotation::With), out);
    }

    #[test]
    fn generic_and_nested_records_get_type_parameters_and_the_outer_name() {
        let page = "package shop;\n\npublic class Shop {\n    public record Page<T extends Comparable<T>, K>(List<T> items, Map<K, T> byKey) {\n    }\n}\n";
        let out = add(page, "Shop.java", "Page", Annotation::With);
        assert!(out.contains("    @With\n    public record Page<T extends Comparable<T>, K>(List<T> items, Map<K, T> byKey) implements ShopPageWith<T, K> {"), "{out}");
    }

    #[test]
    fn existing_annotations_and_a_wildcard_import_are_respected() {
        let text = "package shop;\n\nimport dev.blackmarlin.annotations.*;\n\n@Builder @Table(\"orders\")\npublic record Order(String a) {\n}\n";
        assert_eq!(add(text, "Order.java", "Order", Annotation::Builder), text);
        let out = add(text, "Order.java", "Order", Annotation::With);
        assert!(!out.contains("import dev.blackmarlin.annotations.With;"), "{out}");
    }

    #[test]
    fn another_builder_import_means_writing_ours_in_full() {
        let text = "package shop;\n\nimport lombok.Builder;\n\npublic record Order(String a) {\n}\n";
        let out = add(text, "Order.java", "Order", Annotation::Builder);
        assert!(out.contains("@dev.blackmarlin.annotations.Builder\npublic record Order"), "{out}");
        assert!(!out.contains("import dev.blackmarlin.annotations.Builder;"), "{out}");
    }

    #[test]
    fn comments_and_strings_mentioning_the_record_are_skipped() {
        let text = "package shop;\n\n// record Order(old) was here\nclass Notes { String s = \"record Order(\"; }\n\nrecord Order(String a) {\n}\n";
        let out = add(text, "Order.java", "Order", Annotation::Builder);
        assert!(out.contains("@Builder\nrecord Order(String a) {"), "{out}");
        assert!(out.contains("// record Order(old) was here\n"), "{out}");
    }

    #[test]
    fn remove_takes_away_the_annotation_import_and_implements_entry() {
        let added = add(&add(ORDER, "Order.java", "Order", Annotation::Builder), "Order.java", "Order", Annotation::With);
        let out = remove(&added, "Order.java", "Order", Annotation::With);
        assert!(!out.contains("@With") && !out.contains("OrderWith") && !out.contains("annotations.With;"), "{out}");
        assert!(out.contains("@Builder\npublic record Order(UUID id, String customer) {"), "{out}");
        let out = remove(&out, "Order.java", "Order", Annotation::Builder);
        assert_eq!(out, ORDER);
        let listed = "package shop;\n\nimport dev.blackmarlin.annotations.With;\n\n@With @Table(\"t\")\npublic record Order(String a) implements Comparable<Order>, OrderWith {\n}\n";
        let out = remove(listed, "Order.java", "Order", Annotation::With);
        assert!(out.contains("@Table(\"t\")\npublic record Order(String a) implements Comparable<Order> {"), "{out}");
        assert!(!out.contains("import dev.blackmarlin.annotations.With;"), "{out}");
    }

    #[test]
    fn finds_the_declaration_and_the_prefix() {
        assert!(declaration("record Orders(String a) {}", "Order").is_none());
        assert!(declaration("record Order (String a) {}", "Order").is_some());
        assert_eq!(prefix(Path::new("a/Shop.java"), "Order"), "ShopOrder");
        assert_eq!(prefix(Path::new("a/Order.java"), "Order"), "Order");
    }
}
