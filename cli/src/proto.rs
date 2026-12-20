//! A reader for the parts of a `.proto` file the CLI needs (ADR 0037): the package, the Java
//! options, the top-level types, each service's rpcs, and each message's fields and reserved
//! numbers. `marlin g grpc-client` uses it to name the classes protoc will generate, and
//! `marlin contract check` to compare a client's copy with the serving project's. It isn't a full
//! parser: it skips what it doesn't need, such as options, enums' values and extensions.

use anyhow::{bail, Result};

#[derive(Debug, Default, PartialEq)]
pub struct Proto {
    pub package: Option<String>,
    pub java_package: Option<String>,
    pub java_multiple_files: bool,
    pub java_outer_classname: Option<String>,
    pub imports: Vec<String>,
    /// Top-level messages and enums.
    pub types: Vec<String>,
    pub services: Vec<Service>,
    /// Every message, nested ones named `Outer.Inner`.
    pub messages: Vec<Message>,
}

#[derive(Debug, PartialEq)]
pub struct Message {
    pub name: String,
    pub fields: Vec<Field>,
    /// Reserved numbers, as inclusive ranges.
    pub reserved: Vec<(u32, u32)>,
    pub reserved_names: Vec<String>,
}

#[derive(Debug, PartialEq)]
pub struct Field {
    pub name: String,
    pub number: u32,
    /// As written, with `repeated ` in front for lists and `map<K, V>` for maps; `optional` and
    /// `required` are left out, since they don't change what's on the wire.
    pub ty: String,
}

impl Message {
    pub fn reserves(&self, number: u32, name: &str) -> bool {
        self.reserved.iter().any(|(from, to)| (*from..=*to).contains(&number)) || self.reserved_names.iter().any(|n| n == name)
    }
}

#[derive(Debug, PartialEq)]
pub struct Service {
    pub name: String,
    pub rpcs: Vec<Rpc>,
}

#[derive(Debug, PartialEq)]
pub struct Rpc {
    pub name: String,
    pub request: String,
    pub response: String,
    pub streams_in: bool,
    pub streams_out: bool,
}

impl Rpc {
    /// grpc-java's method name: `SayHello` → `sayHello`, `list_orders` → `listOrders`.
    pub fn java_name(&self) -> String {
        let mut out = String::new();
        let mut upper = false;
        for c in self.name.chars() {
            if c == '_' {
                upper = true;
            } else if upper {
                out.extend(c.to_uppercase());
                upper = false;
            } else {
                out.push(c);
            }
        }
        let mut chars = out.chars();
        match chars.next() {
            Some(first) => first.to_lowercase().chain(chars).collect(),
            None => out,
        }
    }
}

impl Proto {
    /// The Java package protoc writes to: `java_package`, else the proto package.
    pub fn java_package(&self) -> String {
        self.java_package.clone().or_else(|| self.package.clone()).unwrap_or_default()
    }

    /// The Java name of a message defined in this file, given the file's name: `ChargeRequest`,
    /// or `BillingProto.ChargeRequest` when the messages are nested in the outer class. None for a
    /// type from another file or package.
    pub fn message_class(&self, type_name: &str, file_name: &str) -> Option<String> {
        let local = match &self.package {
            Some(p) => type_name.strip_prefix(&format!("{p}.")).unwrap_or(type_name),
            None => type_name,
        };
        let local = local.trim_start_matches('.');
        if local.contains('.') || !self.types.iter().any(|t| t == local) {
            return None;
        }
        if self.java_multiple_files {
            Some(local.to_string())
        } else {
            Some(format!("{}.{local}", self.outer_class(file_name)))
        }
    }

    /// The outer class protoc generates: `java_outer_classname`, else the file name in camel
    /// case, with `OuterClass` added when a type or service has that name.
    pub fn outer_class(&self, file_name: &str) -> String {
        if let Some(name) = &self.java_outer_classname {
            return name.clone();
        }
        let stem = file_name.rsplit('/').next().unwrap_or(file_name).trim_end_matches(".proto");
        let mut out = String::new();
        let mut upper = true;
        for c in stem.chars() {
            if c.is_ascii_alphanumeric() {
                if upper && c.is_ascii_alphabetic() {
                    out.push(c.to_ascii_uppercase());
                } else {
                    out.push(c);
                }
                upper = c.is_ascii_digit();
            } else {
                upper = true;
            }
        }
        if self.types.contains(&out) || self.services.iter().any(|s| s.name == out) {
            out.push_str("OuterClass");
        }
        out
    }
}

/// Words, strings and the symbols that matter, without comments.
fn tokens(text: &str) -> Vec<String> {
    let chars: Vec<char> = text.chars().collect();
    let mut out = Vec::new();
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if c == '/' && chars.get(i + 1) == Some(&'/') {
            while i < chars.len() && chars[i] != '\n' {
                i += 1;
            }
        } else if c == '/' && chars.get(i + 1) == Some(&'*') {
            i += 2;
            while i + 1 < chars.len() && !(chars[i] == '*' && chars[i + 1] == '/') {
                i += 1;
            }
            i += 2;
        } else if c == '"' || c == '\'' {
            let mut s = String::new();
            i += 1;
            while i < chars.len() && chars[i] != c {
                if chars[i] == '\\' {
                    i += 1;
                }
                if i < chars.len() {
                    s.push(chars[i]);
                }
                i += 1;
            }
            i += 1;
            out.push(format!("\"{s}"));
        } else if c.is_alphanumeric() || c == '_' || c == '.' {
            let mut word = String::new();
            while i < chars.len() && (chars[i].is_alphanumeric() || chars[i] == '_' || chars[i] == '.') {
                word.push(chars[i]);
                i += 1;
            }
            out.push(word);
        } else {
            if "{}();=<>,[]".contains(c) {
                out.push(c.to_string());
            }
            i += 1;
        }
    }
    out
}

/// Reads `text`; `file` names it in errors.
pub fn parse(text: &str, file: &str) -> Result<Proto> {
    let t = tokens(text);
    let mut proto = Proto::default();
    let mut i = 0;
    let at = |i: usize| t.get(i).map(String::as_str).unwrap_or("");
    let string = |s: &str| s.strip_prefix('"').unwrap_or(s).to_string();
    while i < t.len() {
        match at(i) {
            "package" => {
                proto.package = Some(at(i + 1).to_string());
                i += 2;
            }
            "import" => {
                let mut j = i + 1;
                if matches!(at(j), "public" | "weak") {
                    j += 1;
                }
                proto.imports.push(string(at(j)));
                i = j + 1;
            }
            "option" => {
                let value = string(at(i + 3));
                match at(i + 1) {
                    "java_package" => proto.java_package = Some(value),
                    "java_multiple_files" => proto.java_multiple_files = value == "true",
                    "java_outer_classname" => proto.java_outer_classname = Some(value),
                    _ => {}
                }
                i += 4;
            }
            "message" => {
                proto.types.push(at(i + 1).to_string());
                i = message(&t, i, "", &mut proto.messages);
            }
            "enum" => {
                proto.types.push(at(i + 1).to_string());
                i = skip_block(&t, i + 2);
            }
            "service" => {
                let name = at(i + 1).to_string();
                let (rpcs, next) = rpcs(&t, i + 2, &name, file)?;
                proto.services.push(Service { name, rpcs });
                i = next;
            }
            "{" => i = skip_block(&t, i),
            _ => i += 1,
        }
    }
    Ok(proto)
}

/// The index after the block that opens at or after `i`.
fn skip_block(t: &[String], mut i: usize) -> usize {
    while i < t.len() && t[i] != "{" {
        i += 1;
    }
    let mut depth = 0;
    while i < t.len() {
        match t[i].as_str() {
            "{" => depth += 1,
            "}" => {
                depth -= 1;
                if depth == 0 {
                    return i + 1;
                }
            }
            _ => {}
        }
        i += 1;
    }
    i
}

/// The largest field number protobuf allows, which `max` in a reserved range stands for.
const MAX_FIELD: u32 = 536_870_911;

/// Reads the message that starts at `i` (its `message` word) and the ones nested in it into
/// `out`; returns the index after its block.
fn message(t: &[String], i: usize, prefix: &str, out: &mut Vec<Message>) -> usize {
    let at = |i: usize| t.get(i).map(String::as_str).unwrap_or("");
    let name = format!("{prefix}{}", at(i + 1));
    let end = skip_block(t, i + 2);
    let mut m = Message { name: name.clone(), fields: Vec::new(), reserved: Vec::new(), reserved_names: Vec::new() };
    let mut j = i + 2;
    while j < end && at(j) != "{" {
        j += 1;
    }
    j += 1;
    // Up to the message's closing brace; a oneof's braces are stepped over, its fields kept.
    let until = |j: usize, stop: &str| (j..end).find(|&k| at(k) == stop).unwrap_or(end);
    while j + 1 < end {
        match at(j) {
            "message" => j = message(t, j, &format!("{name}."), out),
            "enum" | "extend" => j = skip_block(t, j),
            "oneof" => j += 3,
            "}" | ";" => j += 1,
            "option" | "extensions" => j = until(j, ";") + 1,
            "reserved" => {
                let semi = until(j, ";");
                let mut k = j + 1;
                while k < semi {
                    let word = at(k);
                    if let Some(name) = word.strip_prefix('"') {
                        m.reserved_names.push(name.to_string());
                    } else if let Ok(from) = word.parse::<u32>() {
                        let to = if at(k + 1) == "to" {
                            k += 2;
                            if at(k) == "max" { MAX_FIELD } else { at(k).parse().unwrap_or(from) }
                        } else {
                            from
                        };
                        m.reserved.push((from, to));
                    }
                    k += 1;
                }
                j = semi + 1;
            }
            _ => {
                let semi = until(j, ";");
                let brace = until(j, "{");
                if brace < semi {
                    // A proto2 group, or something else with a body: not a plain field.
                    j = skip_block(t, j);
                    continue;
                }
                let w: Vec<&str> = (j..semi).map(at).collect();
                let w = match w.first() {
                    Some(&"optional") | Some(&"required") => &w[1..],
                    _ => &w[..],
                };
                let parsed = if w.first() == Some(&"map") && w.len() >= 9 && w[5] == ">" && w[7] == "=" {
                    w[8].parse().ok().map(|n| Field { name: w[6].into(), number: n, ty: format!("map<{}, {}>", w[2], w[4]) })
                } else if w.first() == Some(&"repeated") && w.len() >= 5 && w[3] == "=" {
                    w[4].parse().ok().map(|n| Field { name: w[2].into(), number: n, ty: format!("repeated {}", w[1]) })
                } else if w.len() >= 4 && w[2] == "=" {
                    w[3].parse().ok().map(|n| Field { name: w[1].into(), number: n, ty: w[0].into() })
                } else {
                    None
                };
                if let Some(field) = parsed {
                    m.fields.push(field);
                }
                j = semi + 1;
            }
        }
    }
    out.push(m);
    end
}

fn rpcs(t: &[String], start: usize, service: &str, file: &str) -> Result<(Vec<Rpc>, usize)> {
    let end = skip_block(t, start);
    let at = |i: usize| t.get(i).map(String::as_str).unwrap_or("");
    let mut out = Vec::new();
    let mut i = start + 1;
    while i < end.saturating_sub(1) {
        if at(i) != "rpc" {
            i = if at(i) == "{" { skip_block(t, i) } else { i + 1 };
            continue;
        }
        let name = at(i + 1).to_string();
        let mut j = i + 2;
        let side = |j: &mut usize| -> Option<(bool, String)> {
            if at(*j) != "(" {
                return None;
            }
            *j += 1;
            let streams = at(*j) == "stream" && at(*j + 1) != ")";
            if streams {
                *j += 1;
            }
            let ty = at(*j).trim_start_matches('.').to_string();
            *j += 1;
            if at(*j) != ")" {
                return None;
            }
            *j += 1;
            Some((streams, ty))
        };
        let Some((streams_in, request)) = side(&mut j) else {
            bail!("{file}: rpc {name} in service {service} isn't written as `rpc {name} (Request) returns (Reply);`.");
        };
        if at(j) != "returns" {
            bail!("{file}: rpc {name} in service {service} has no `returns (Reply)`.");
        }
        j += 1;
        let Some((streams_out, response)) = side(&mut j) else {
            bail!("{file}: rpc {name} in service {service} isn't written as `rpc {name} (Request) returns (Reply);`.");
        };
        out.push(Rpc { name, request, response, streams_in, streams_out });
        i = if at(j) == "{" { skip_block(t, j) } else { j + 1 };
    }
    Ok((out, end))
}

#[cfg(test)]
mod tests {
    use super::*;

    const BILLING: &str = r#"
syntax = "proto3";

// Charges and refunds.
package acme.billing.v1;

import "google/protobuf/empty.proto";

option java_package = "com.acme.billing.v1";
option java_multiple_files = true;

/* The billing service. { not a block } */
service Billing {
  rpc Charge (ChargeRequest) returns (ChargeReply);
  rpc WatchCharges (google.protobuf.Empty) returns (stream ChargeReply) {
    option deprecated = true;
  }
  rpc upload_receipts (stream Receipt) returns (ChargeReply);
}

message ChargeRequest {
  string customer_id = 1;
  map<string, string> tags = 2;
  message Line { int64 cents = 1; }
  repeated Line lines = 3;
}

message ChargeReply { string id = 1; }
message Receipt { bytes pdf = 1; }
enum Currency { CURRENCY_UNSPECIFIED = 0; }
"#;

    #[test]
    fn reads_the_package_options_types_and_rpcs() {
        let p = parse(BILLING, "billing.proto").unwrap();
        assert_eq!(p.package.as_deref(), Some("acme.billing.v1"));
        assert_eq!(p.java_package(), "com.acme.billing.v1");
        assert!(p.java_multiple_files);
        assert_eq!(p.imports, vec!["google/protobuf/empty.proto"]);
        assert_eq!(p.types, vec!["ChargeRequest", "ChargeReply", "Receipt", "Currency"]);
        assert_eq!(p.services.len(), 1);
        let rpcs = &p.services[0].rpcs;
        assert_eq!(rpcs.iter().map(|r| r.name.as_str()).collect::<Vec<_>>(), vec!["Charge", "WatchCharges", "upload_receipts"]);
        assert_eq!(rpcs[1].request, "google.protobuf.Empty");
        assert!(!rpcs[0].streams_in && !rpcs[0].streams_out);
        assert!(rpcs[1].streams_out && !rpcs[1].streams_in);
        assert!(rpcs[2].streams_in);
        assert_eq!(rpcs[2].java_name(), "uploadReceipts");
        assert_eq!(p.message_class("ChargeRequest", "billing.proto").as_deref(), Some("ChargeRequest"));
        assert_eq!(p.message_class("acme.billing.v1.ChargeReply", "billing.proto").as_deref(), Some("ChargeReply"));
        assert_eq!(p.message_class("google.protobuf.Empty", "billing.proto"), None);
    }

    #[test]
    fn messages_nest_in_the_outer_class_without_multiple_files() {
        let p = parse("syntax = \"proto3\";\npackage shop;\nservice Stock { rpc Get (Item) returns (Item); }\nmessage Item {}\n", "stock_service.proto").unwrap();
        assert_eq!(p.java_package(), "shop");
        assert_eq!(p.message_class("Item", "protos/stock_service.proto").as_deref(), Some("StockService.Item"));
        let clash = parse("service Stock { rpc Get (Stock) returns (Stock); }\nmessage Stock {}\n", "stock.proto").unwrap();
        assert_eq!(clash.outer_class("stock.proto"), "StockOuterClass");
        let named = parse("option java_outer_classname = \"StockApi\";\nmessage Item {}\n", "stock.proto").unwrap();
        assert_eq!(named.message_class("Item", "stock.proto").as_deref(), Some("StockApi.Item"));
    }

    #[test]
    fn reads_fields_and_reserved_numbers() {
        let p = parse(BILLING, "billing.proto").unwrap();
        let names: Vec<&str> = p.messages.iter().map(|m| m.name.as_str()).collect();
        assert_eq!(names, vec!["ChargeRequest.Line", "ChargeRequest", "ChargeReply", "Receipt"]);
        let request = &p.messages[1];
        let fields: Vec<(&str, u32, &str)> = request.fields.iter().map(|f| (f.name.as_str(), f.number, f.ty.as_str())).collect();
        assert_eq!(fields, vec![("customer_id", 1, "string"), ("tags", 2, "map<string, string>"), ("lines", 3, "repeated Line")]);
        assert_eq!(p.messages[0].fields[0].ty, "int64");

        let p = parse("message Order {\n  reserved 2, 9 to 11, 40 to max;\n  reserved \"note\";\n  optional string id = 1 [deprecated = true];\n  \
                       oneof pay { string card = 3; string iban = 4; }\n  option (x) = 1;\n}\n", "o.proto").unwrap();
        let order = &p.messages[0];
        assert_eq!(order.fields.iter().map(|f| (f.number, f.ty.as_str())).collect::<Vec<_>>(), vec![(1, "string"), (3, "string"), (4, "string")]);
        assert!(order.reserves(2, "x") && order.reserves(10, "x") && order.reserves(1_000, "x") && order.reserves(5, "note"));
        assert!(!order.reserves(5, "x") && !order.reserves(12, "x"));
    }

    #[test]
    fn a_malformed_rpc_names_itself() {
        let err = parse("service Stock { rpc Get Item returns (Item); }", "stock.proto").unwrap_err().to_string();
        assert!(err.contains("stock.proto: rpc Get in service Stock"), "{err}");
    }
}
