//! Reads the YAML subset Black Marlin uses (the same subset as the Java runtime's MiniYaml):
//! nested maps by indentation, scalars, lists of scalars, quotes and comments. Values are
//! flattened to dotted keys.

use std::collections::BTreeMap;

pub fn flatten(text: &str) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    let mut counters: BTreeMap<String, usize> = BTreeMap::new();
    let mut stack: Vec<(i64, String)> = vec![(-1, String::new())];
    for raw in text.lines() {
        let line = strip_comment(raw);
        if line.trim().is_empty() || line.trim() == "---" {
            continue;
        }
        let indent = (line.len() - line.trim_start().len()) as i64;
        let content = line.trim();
        while stack.last().is_some_and(|(i, _)| *i >= indent) {
            stack.pop();
        }
        let parent = stack.last().map(|(_, p)| p.clone()).unwrap_or_default();
        if let Some(item) = content.strip_prefix('-') {
            let n = counters.entry(parent.clone()).or_insert(0);
            out.insert(format!("{parent}[{n}]"), unquote(item.trim()));
            *n += 1;
            continue;
        }
        let Some(colon) = key_separator(content) else { continue };
        let key = unquote(content[..colon].trim());
        let value = content[colon + 1..].trim();
        let full = if parent.is_empty() { key } else { format!("{parent}.{key}") };
        if value.is_empty() {
            stack.push((indent, full));
        } else {
            out.insert(full, unquote(value));
        }
    }
    out
}

fn key_separator(content: &str) -> Option<usize> {
    let bytes = content.as_bytes();
    let (mut single, mut double) = (false, false);
    for (i, &b) in bytes.iter().enumerate() {
        match b {
            b'\'' if !double => single = !single,
            b'"' if !single => double = !double,
            b':' if !single && !double && (i + 1 == bytes.len() || bytes[i + 1] == b' ') => return Some(i),
            _ => {}
        }
    }
    None
}

fn strip_comment(line: &str) -> &str {
    let bytes = line.as_bytes();
    let (mut single, mut double) = (false, false);
    for (i, &b) in bytes.iter().enumerate() {
        match b {
            b'\'' if !double => single = !single,
            b'"' if !single => double = !double,
            b'#' if !single && !double && (i == 0 || bytes[i - 1].is_ascii_whitespace()) => return &line[..i],
            _ => {}
        }
    }
    line
}

fn unquote(value: &str) -> String {
    let v = value.trim();
    if v.len() >= 2 && ((v.starts_with('"') && v.ends_with('"')) || (v.starts_with('\'') && v.ends_with('\''))) {
        v[1..v.len() - 1].to_string()
    } else {
        v.to_string()
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn flattens_nested_maps_and_lists() {
        let map = super::flatten("a:\n  b: 1 # note\n  c: \"x: y\"\nlist:\n  - one\n  - two\n");
        assert_eq!(map["a.b"], "1");
        assert_eq!(map["a.c"], "x: y");
        assert_eq!(map["list[1]"], "two");
    }
}
