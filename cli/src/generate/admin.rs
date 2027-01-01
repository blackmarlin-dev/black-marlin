//! `marlin g admin Order Account` (ADR 0098): an @Admin class for each @Table record, beside the
//! module that provides its repository and listed in that module's controllers.

use std::path::{Path, PathBuf};

use anyhow::{bail, Context, Result};

use super::{collect_modules, contains_word, GenerateArgs, Plan, Registration};
use crate::names;
use crate::project::Project;
use crate::recordtools::{blank_comments_and_strings, declaration, find_record, matching, split_top_level};
use crate::templates::{self as t, fill};

/// Columns a new admin class lists, and text columns it searches.
const LISTED: usize = 6;
const SEARCHED: usize = 3;

/// One record component: its name, type and annotations.
struct Component {
    name: String,
    ty: String,
    annotations: String,
}

pub(super) fn plan(project: &Project, args: &GenerateArgs, mut plan: Plan) -> Result<Plan> {
    let mut entities = vec![args.name.clone()];
    entities.extend(args.fields.iter().cloned());
    let mut modules = Vec::new();
    collect_modules(&project.java_main(), &mut modules);
    modules.sort();
    for name in entities {
        let entity = names::pascal(&name);
        if entity.is_empty() {
            bail!("name the @Table record, such as `marlin g admin Order`");
        }
        let file = find_record(project, &entity)?;
        let source = std::fs::read_to_string(&file).with_context(|| format!("cannot read {}", file.display()))?;
        if !source.contains("@Table") {
            bail!("{entity} isn't a @Table record, so there are no rows to show. Admin screens are for @Table records with a repository.");
        }
        let entity_pkg = project.package_of(file.parent().unwrap_or(Path::new("")));
        let Some((repository, module)) = repository_module(project, &entity, &modules) else {
            bail!(
                "the admin reads {entity} through its repository, and no module provides one. Run `marlin g repo {}` first, then \
                 `marlin g admin {entity}` again.",
                names::kebab(&names::plural(&entity))
            );
        };
        let dir = module.parent().map(Path::to_path_buf).unwrap_or_default();
        let pkg = project.package_of(&dir);
        let class = format!("{entity}Admin");
        let path = dir.join(format!("{class}.java"));
        let components = components(&source, &entity)?;
        let entity_import = if entity_pkg == pkg { String::new() } else { format!("import {entity_pkg}.{entity};\n") };
        let source = fill(t::ADMIN_CLASS, &[
            ("pkg", pkg.as_str()), ("Entity", entity.as_str()), ("entityImport", entity_import.as_str()),
            ("lists", lists(&components).as_str()),
        ]);
        plan.files.push((path, super::sort_imports(&source)));
        plan.registrations.push(Registration {
            module_file: module.clone(),
            key: "controllers",
            class_simple: class.clone(),
            class_fqn: format!("{pkg}.{class}"),
        });
        plan.notes.push(format!(
            "{class} reads through {repository}. Staff with the admin role see it at /admin once marlin.admin.enabled is true; \
             change @Roles for who else may"
        ));
    }
    Ok(plan)
}

/// The repository of `entity` and the module whose providers list it.
fn repository_module(project: &Project, entity: &str, modules: &[PathBuf]) -> Option<(String, PathBuf)> {
    let main = project.java_main();
    for file in crate::capabilities::java_files(project).into_iter().filter(|f| f.starts_with(&main)) {
        let Ok(text) = std::fs::read_to_string(&file) else { continue };
        let code: String = text.split_whitespace().collect();
        if !["CrudRepository<", "SoftDeleteRepository<"].iter().any(|base| code.contains(&format!("extends{base}{entity},"))) {
            continue;
        }
        let repository = file.file_stem()?.to_string_lossy().to_string();
        let module = modules.iter().find(|m| {
            std::fs::read_to_string(m).is_ok_and(|s| contains_word(&s, &format!("{repository}.class")))
        });
        if let Some(module) = module {
            return Some((repository, module.clone()));
        }
    }
    None
}

fn components(source: &str, entity: &str) -> Result<Vec<Component>> {
    let at = declaration(source, entity).context("the record's declaration moved")?;
    let code = blank_comments_and_strings(source);
    let open = at + code[at..].find('(').context("the record has no component list")?;
    let close = matching(code.as_bytes(), open, b'(', b')').context("the record's component list has no closing ')'")?;
    let mut out = Vec::new();
    for part in split_top_level(&source[open + 1..close]) {
        // Annotations, with their arguments, come before the type.
        let mut annotations = String::new();
        let mut rest = part.trim();
        while let Some(after) = rest.strip_prefix('@') {
            let end = after.find(|c: char| !(c.is_ascii_alphanumeric() || c == '_' || c == '.')).unwrap_or(after.len());
            let mut taken = end;
            let tail = after[end..].trim_start();
            if tail.starts_with('(') {
                let offset = after.len() - tail.len();
                taken = matching(after.as_bytes(), offset, b'(', b')').map_or(after.len(), |c| c + 1);
            }
            annotations.push_str(&format!("@{} ", &after[..taken]));
            rest = after[taken..].trim_start();
        }
        let Some((ty, name)) = rest.rsplit_once(char::is_whitespace) else { continue };
        out.push(Component { name: name.trim().to_string(), ty: ty.trim().to_string(), annotations });
    }
    Ok(out)
}

/// ` list = {...}, search = {...}` for the first columns and text columns, one per line.
fn lists(components: &[Component]) -> String {
    // Tenant and deleted-at columns never show; a version number means nothing to staff.
    let hidden = |c: &&Component| ["@TenantId", "@DeletedAt", "@Version"].iter().any(|a| c.annotations.contains(a));
    let shown = |c: &&Component| {
        !hidden(c) && !["@Encrypt", "@Json"].iter().any(|a| c.annotations.contains(a))
            && !["byte[]", "List<", "Set<", "Map<"].iter().any(|t| c.ty.starts_with(t))
    };
    let quoted = |names: Vec<&str>| names.iter().map(|n| format!("\"{n}\"")).collect::<Vec<_>>().join(", ");
    let list: Vec<&str> = components.iter().filter(shown).take(LISTED).map(|c| c.name.as_str()).collect();
    let search: Vec<&str> = components.iter().filter(shown).filter(|c| c.ty == "String").take(SEARCHED)
        .map(|c| c.name.as_str()).collect();
    let mut out = format!("\n       list = {{{}}}", quoted(list));
    if !search.is_empty() {
        out.push_str(&format!(",\n       search = {{{}}}", quoted(search)));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn components_read_past_annotations() {
        let source = "public record Order(\n    @Id UUID id,\n    @Column(length = 20) String number,\n    \
                      @Mask(style = Mask.Style.EMAIL) String email,\n    @Encrypt String note,\n    @TenantId String tenantId,\n    \
                      List<String> tags,\n    @CreatedAt Instant createdAt) {}";
        let found = components(source, "Order").unwrap();
        let names: Vec<&str> = found.iter().map(|c| c.name.as_str()).collect();
        assert_eq!(names, ["id", "number", "email", "note", "tenantId", "tags", "createdAt"]);
        assert_eq!(found[2].ty, "String");
        assert!(found[2].annotations.contains("@Mask(style = Mask.Style.EMAIL)"));
        assert_eq!(
            lists(&found),
            "\n       list = {\"id\", \"number\", \"email\", \"createdAt\"},\n       search = {\"number\", \"email\"}"
        );
    }
}
