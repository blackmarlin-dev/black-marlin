//! Field lists for the generators that write records (ADR 0070): `amount:decimal!`, `note:text?`,
//! `reference:string(40):unique`, `timeout:duration=10s`, or a record header such as
//! `'Transaction(BigDecimal amount, Instant createdAt)'`.
//!
//! A field is parsed into a [`Spec`], then resolved into a [`Field`] for what the record is: a
//! table row, a Mongo document, a request, an event or a config record. The renderers here write
//! components, enums and migration columns from fields; `generate.rs` puts them in files.

use std::collections::{BTreeSet, HashMap};

use anyhow::{bail, Result};
use serde_json::Value;

use crate::names;

/// A field as typed, before its type is resolved.
#[derive(Clone, Debug, PartialEq, Default)]
pub struct Spec {
    pub name: String,
    pub ty: String,
    pub optional: bool,
    pub required: bool,
    pub unique: bool,
    pub index: bool,
    pub default: Option<String>,
    /// An optimistic-lock counter read from a table (`--from-table`): `@Version` on an int too.
    pub version: bool,
}

/// What the record is for. It decides the Java types (a `url` is a `String` in a table) and which
/// types fail because the store can't hold them.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Target {
    /// A record with no database: `marlin g entity` in an app without one, or hexagonal's domain.
    Plain,
    Sql,
    Mongo,
    /// A request body: `marlin g dto`, or a resource's create and update requests.
    Request,
    Event,
    Config,
}

/// The kind of value a field holds, whatever its Java spelling.
#[derive(Clone, Debug, PartialEq)]
pub enum Base {
    Uuid,
    /// A `String` column of a given size (`string`, `string(80)`, `String`).
    Str,
    Text,
    Email,
    Url,
    Int,
    Long,
    Short,
    Float,
    Double,
    Decimal,
    /// marlin-money's `Money`: `money(NGN)` is in one currency (`@InCurrency`), `money` in any.
    Money(Option<String>),
    /// marlin-money's `Currency`, stored as its code.
    Currency,
    BigInteger,
    Bool,
    Instant,
    Date,
    Time,
    DateTime,
    OffsetDateTime,
    Duration,
    Json,
    Bytes,
    List(Box<Base>),
    Set,
    Map,
    Optional,
    /// An enum: one `marlin g` writes (with its constants) or one the app has.
    Enum,
    /// A record the app has, such as an embedded `Address`.
    Record,
    /// `ref(Customer)`: another entity's id.
    Ref,
    /// Any other type: a JDK class without a column, or one the app doesn't have yet.
    Other,
}

/// A field with its Java type.
#[derive(Clone, Debug)]
pub struct Field {
    /// camelCase.
    pub name: String,
    /// The type as the record declares it, boxed when the field is optional: `int`, `Integer`,
    /// `List<String>`, `TransactionType`.
    pub java: String,
    /// The boxed type, for requests where every field may be missing.
    pub boxed: String,
    pub primitive: bool,
    pub imports: BTreeSet<String>,
    pub base: Base,
    pub size: Option<u32>,
    pub optional: bool,
    pub required: bool,
    pub unique: bool,
    pub index: bool,
    pub default: Option<String>,
    /// The enum this command writes for the field, with its constants.
    pub new_enum: Option<NewEnum>,
    /// The `@Id`: a field named id, or a table's primary key.
    pub id: bool,
    /// The column, when it isn't the name in snake_case: `@Column("...")`.
    pub column: Option<String>,
    /// `ref(Customer)`: the entity this field points at.
    pub reference: Option<Reference>,
    /// `@Version` whatever its width: a table's `version` counter that starts at 0.
    pub version: bool,
}

/// The entity a `ref(...)` field points at.
#[derive(Clone, Debug, PartialEq)]
pub struct Reference {
    pub entity: String,
    /// Its table or collection.
    pub table: String,
}

#[derive(Clone, Debug, PartialEq)]
pub struct NewEnum {
    pub name: String,
    pub constants: Vec<String>,
}

/// The app's own types by simple name: their package, and whether each is an enum or a record.
#[derive(Default, Clone)]
pub struct AppTypes(pub HashMap<String, Vec<AppType>>);

#[derive(Clone, Debug)]
pub struct AppType {
    pub package: String,
    pub is_enum: bool,
    pub is_record: bool,
    /// For a `@Table` or `@Document` record: its table or collection, and its id's type.
    pub stored: Option<(String, String)>,
}

impl AppTypes {
    /// The types declared in `files`: `record Name(`, `enum Name {`, `class Name`, `interface Name`.
    pub fn scan(files: &[std::path::PathBuf]) -> AppTypes {
        let mut types: HashMap<String, Vec<AppType>> = HashMap::new();
        for file in files {
            let Ok(text) = std::fs::read_to_string(file) else { continue };
            let Some(package) = text.lines().find_map(|l| l.trim().strip_prefix("package ").map(|p| p.trim_end_matches(';').trim().to_string())) else {
                continue;
            };
            for line in text.lines() {
                let words: Vec<&str> = line.split(|c: char| c.is_whitespace() || c == '(' || c == '{' || c == '<').filter(|w| !w.is_empty()).collect();
                for pair in words.windows(2) {
                    let kind = pair[0];
                    if !matches!(kind, "record" | "enum" | "class" | "interface") || line.trim_start().starts_with("//") || line.trim_start().starts_with('*') {
                        continue;
                    }
                    let name = pair[1];
                    if !name.starts_with(|c: char| c.is_ascii_uppercase()) || !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
                        continue;
                    }
                    let entry = types.entry(name.to_string()).or_default();
                    if !entry.iter().any(|t| t.package == package) {
                        let stored = (kind == "record").then(|| stored_as(&text, name)).flatten();
                        entry.push(AppType { package: package.clone(), is_enum: kind == "enum", is_record: kind == "record", stored });
                    }
                }
            }
        }
        AppTypes(types)
    }

    fn get(&self, name: &str) -> Option<&AppType> {
        self.0.get(name).and_then(|list| list.first())
    }
}

/// The table or collection of the `@Table` or `@Document` record `name` in `text`, and its id's type.
fn stored_as(text: &str, name: &str) -> Option<(String, String)> {
    let at = text.find(&format!("record {name}("))?;
    let before = &text[..at];
    let marker = ["@Table(\"", "@Document(\""].into_iter().filter_map(|m| before.rfind(m).map(|i| i + m.len())).max()?;
    // The annotation must belong to this record, not one before it in the file.
    if before[marker..].contains("record ") {
        return None;
    }
    let table = before[marker..].split('"').next()?.to_string();
    let header = &text[at..];
    let id = header.split("@Id").nth(1)
        .and_then(|rest| rest.split_whitespace().next())
        .map(|t| t.rsplit('.').next().unwrap_or(t).to_string())
        .unwrap_or_else(|| "UUID".to_string());
    Some((table, id))
}

/// What a field list is resolved against.
pub struct Resolve<'a> {
    /// The record's name without Create/Update and Request: enums are named after it plus the field.
    pub owner: &'a str,
    pub target: Target,
    pub app: &'a AppTypes,
    pub allow_missing: bool,
    /// Enums go inside the record (`Transaction.Type`) instead of a file of their own.
    pub nested: bool,
    /// The package new enums are written to, for imports.
    pub enum_package: &'a str,
}

// ---------------------------------------------------------------- parsing

/// `amount:decimal!`, `note:text?`, `reference:string(40):unique`, `timeout:duration=10s`.
pub fn parse_pair(text: &str) -> Result<Spec> {
    let text = text.trim();
    let Some((name, rest)) = text.split_once(':') else {
        bail!(
            "`{text}` has no type: write it as {text}:string, or another type from `marlin g entity --types` \
             (for an enum's constants, use `marlin g enum Name A B`)"
        );
    };
    let name = name.trim();
    if name.is_empty() {
        bail!("`{text}` has no name before the ':': write it as name:{rest}");
    }
    let bytes = rest.as_bytes();
    let mut depth = 0i32;
    let mut end = bytes.len();
    for (i, &b) in bytes.iter().enumerate() {
        match b {
            b'<' | b'(' | b'[' => depth += 1,
            b'>' | b')' | b']' => depth -= 1,
            b':' | b'?' | b'!' | b'=' if depth == 0 => {
                end = i;
                break;
            }
            _ => {}
        }
    }
    let ty = rest[..end].trim().to_string();
    if ty.is_empty() {
        bail!("`{text}` has no type after `{name}:`: write it as {name}:string, or see `marlin g entity --types`");
    }
    let mut spec = Spec { name: name.to_string(), ty, ..Spec::default() };
    let mut i = end;
    while i < rest.len() {
        let c = bytes[i];
        match c {
            b'?' => {
                spec.optional = true;
                i += 1;
            }
            b'!' => {
                spec.required = true;
                i += 1;
            }
            b'=' => {
                let value = rest[i + 1..].to_string();
                if value.is_empty() {
                    bail!("`{text}` has '=' but no default after it: write {name}:{}=value", spec.ty);
                }
                spec.default = Some(value);
                break;
            }
            b':' => {
                let word: String = rest[i + 1..].chars().take_while(|c| c.is_ascii_alphanumeric()).collect();
                match word.to_lowercase().as_str() {
                    "unique" => spec.unique = true,
                    "index" => spec.index = true,
                    // The same as ? and !, without quotes in zsh, where `note:text?` is a pattern.
                    "optional" => spec.optional = true,
                    "required" => spec.required = true,
                    _ => bail!(
                        "`:{word}` on {name} isn't a modifier: use :unique, :index, :optional (or ?), :required (or !) or =value (a default)"
                    ),
                }
                i += 1 + word.len();
            }
            c if c.is_ascii_whitespace() => i += 1,
            _ => bail!(
                "`{}` after {name}'s type isn't a modifier: use ? (optional), ! (required), :unique, :index or =value",
                &rest[i..]
            ),
        }
    }
    if spec.optional && spec.required {
        bail!("{name} is marked both optional (?) and required (!): keep one");
    }
    Ok(spec)
}

/// `Transaction(BigDecimal amount, Instant createdAt)`: the record's name and its fields.
pub fn parse_header(text: &str) -> Result<(String, Vec<Spec>)> {
    let text = text.trim();
    let open = text.find('(').unwrap_or(text.len());
    let name = text[..open].trim();
    if !text.ends_with(')') {
        bail!("`{text}` has no closing ')': write the record as 'Transaction(BigDecimal amount, Instant createdAt)', in quotes");
    }
    if name.is_empty() || !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
        bail!("`{name}` isn't a record name: write it as 'Transaction(BigDecimal amount)'");
    }
    let mut specs = Vec::new();
    for part in split_top_level(&text[open + 1..text.len() - 1]) {
        if part.starts_with('@') {
            bail!("`{part}`: annotations aren't read from the header. Use name:type modifiers, such as email:email!:unique");
        }
        let Some(at) = part.rfind(|c: char| c.is_whitespace()) else {
            bail!("`{part}` needs a type and a name, such as `BigDecimal amount`");
        };
        let (ty, field) = (part[..at].trim(), part[at..].trim());
        specs.push(Spec { name: field.to_string(), ty: ty.to_string(), ..Spec::default() });
    }
    Ok((name.to_string(), specs))
}

/// The MCP tool's `fields`: `[{name, type, modifiers}]`, as `name:type` pairs. Modifiers are
/// `?` or `optional`, `!` or `required`, `unique`, `index`, and `=value` or `default=value`.
pub fn from_json(fields: &Value) -> Result<Vec<String>> {
    let Some(list) = fields.as_array() else {
        bail!("fields is a list of {{name, type, modifiers}}, such as [{{\"name\": \"amount\", \"type\": \"decimal\", \"modifiers\": [\"required\"]}}]");
    };
    let mut pairs = Vec::new();
    for f in list {
        if let Some(text) = f.as_str() {
            pairs.push(text.to_string());
            continue;
        }
        let (Some(name), Some(ty)) = (f["name"].as_str(), f["type"].as_str()) else {
            bail!("each field needs a name and a type, such as {{\"name\": \"amount\", \"type\": \"decimal\"}}");
        };
        let mut pair = format!("{name}:{ty}");
        let mut default = f["default"].as_str().map(str::to_string);
        for m in f["modifiers"].as_array().into_iter().flatten() {
            let m = m.as_str().unwrap_or_default();
            match m {
                "?" | "optional" => pair.push('?'),
                "!" | "required" => pair.push('!'),
                "unique" | ":unique" => pair.push_str(":unique"),
                "index" | ":index" => pair.push_str(":index"),
                _ if m.starts_with('=') => default = Some(m[1..].to_string()),
                _ if m.starts_with("default=") => default = Some(m["default=".len()..].to_string()),
                _ => bail!("modifier `{m}` on {name}: use optional, required, unique, index or default=value"),
            }
        }
        if let Some(d) = default {
            pair.push('=');
            pair.push_str(&d);
        }
        pairs.push(pair);
    }
    Ok(pairs)
}

fn split_top_level(list: &str) -> Vec<String> {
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

// ---------------------------------------------------------------- types

struct TypeExpr {
    name: String,
    args: Vec<TypeExpr>,
    paren: Option<String>,
    arrays: usize,
}

fn parse_type(text: &str) -> Result<TypeExpr> {
    let text = text.trim();
    let name_end = text.find(['<', '(', '[']).unwrap_or(text.len());
    let name = text[..name_end].trim().to_string();
    if name.is_empty() || !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '.') {
        bail!("`{text}` isn't a type: use a short name such as string or decimal (`marlin g entity --types`), or a Java type such as BigDecimal");
    }
    let mut rest = &text[name_end..];
    let mut paren = None;
    let mut args = Vec::new();
    if let Some(r) = rest.strip_prefix('(') {
        let Some(close) = r.find(')') else { bail!("`{text}` has no closing ')'") };
        paren = Some(r[..close].trim().to_string());
        rest = &r[close + 1..];
    }
    if let Some(r) = rest.strip_prefix('<') {
        let Some(close) = r.rfind('>') else { bail!("`{text}` has no closing '>'") };
        for part in split_top_level(&r[..close]) {
            args.push(parse_type(&part)?);
        }
        rest = &r[close + 1..];
    }
    let mut arrays = 0;
    let mut r = rest.trim();
    while let Some(after) = r.strip_prefix("[]") {
        arrays += 1;
        r = after.trim();
    }
    if !r.is_empty() {
        bail!("`{text}` isn't a type: `{r}` is left over");
    }
    Ok(TypeExpr { name, args, paren, arrays })
}

/// A resolved type: its Java spelling, the imports it needs and what it holds.
struct Ty {
    java: String,
    primitive: bool,
    imports: BTreeSet<String>,
    base: Base,
    size: Option<u32>,
    /// `enum` or `enum(A,B)`: the constants of an enum to write.
    new_enum: Option<Vec<String>>,
    reference: Option<Reference>,
}

fn ty(java: &str, base: Base) -> Ty {
    Ty { java: java.to_string(), primitive: false, imports: BTreeSet::new(), base, size: None, new_enum: None, reference: None }
}

fn imported(java: &str, import: &str, base: Base) -> Ty {
    let mut t = ty(java, base);
    t.imports.insert(import.to_string());
    t
}

fn primitive(java: &str, base: Base) -> Ty {
    Ty { primitive: true, ..ty(java, base) }
}

/// The Java types written as they are, by simple name: their package (empty for java.lang and
/// primitives) and what they hold.
fn java_type(name: &str) -> Option<(&'static str, Base)> {
    Some(match name {
        "String" => ("", Base::Str),
        "Integer" | "int" => ("", Base::Int),
        "Long" | "long" => ("", Base::Long),
        "Short" | "short" => ("", Base::Short),
        "Double" | "double" => ("", Base::Double),
        "Float" | "float" => ("", Base::Float),
        "Boolean" | "boolean" => ("", Base::Bool),
        "Byte" | "byte" | "Character" | "char" | "Object" | "Number" => ("", Base::Other),
        "UUID" => ("java.util", Base::Uuid),
        "List" => ("java.util", Base::List(Box::new(Base::Other))),
        "Set" => ("java.util", Base::Set),
        "Map" => ("java.util", Base::Map),
        "Optional" => ("java.util", Base::Optional),
        "Locale" | "Currency" => ("java.util", Base::Other),
        "BigDecimal" => ("java.math", Base::Decimal),
        "BigInteger" => ("java.math", Base::BigInteger),
        "Instant" => ("java.time", Base::Instant),
        "LocalDate" => ("java.time", Base::Date),
        "LocalTime" => ("java.time", Base::Time),
        "LocalDateTime" => ("java.time", Base::DateTime),
        "OffsetDateTime" => ("java.time", Base::OffsetDateTime),
        "Duration" => ("java.time", Base::Duration),
        "ZonedDateTime" | "Period" | "ZoneId" | "YearMonth" | "Year" | "DayOfWeek" | "Month" => ("java.time", Base::Other),
        "URI" | "URL" => ("java.net", Base::Url),
        _ => return None,
    })
}

const PRIMITIVES: [(&str, &str); 8] = [
    ("int", "Integer"), ("long", "Long"), ("double", "Double"), ("float", "Float"),
    ("short", "Short"), ("byte", "Byte"), ("boolean", "Boolean"), ("char", "Character"),
];

fn boxed(java: &str) -> String {
    PRIMITIVES.iter().find(|(p, _)| *p == java).map(|(_, b)| b.to_string()).unwrap_or_else(|| java.to_string())
}

/// The short names, for `--types` and error messages.
pub const SHORT_TYPES: [(&str, &str, &str); 20] = [
    ("uuid", "UUID", "uuid"),
    ("string, string(80)", "String (string(80) adds @Size(max = 80) to requests)", "varchar(255), varchar(80)"),
    ("text", "String", "text"),
    ("int, long, double", "int, long, double (Integer, Long, Double with ?)", "integer, bigint, double precision"),
    ("decimal", "BigDecimal", "numeric(19, 4)"),
    ("money(NGN), money", "Money: @InCurrency(\"NGN\") Money in one currency; money (any currency) in requests and documents", "numeric(19, 2), the currency's decimals"),
    ("currency", "Currency (marlin-money)", "varchar(12)"),
    ("bool", "boolean (Boolean with ?)", "boolean"),
    ("instant", "Instant", "timestamp with time zone"),
    ("date, time", "LocalDate, LocalTime", "date, time"),
    ("duration", "Duration (not in tables or documents)", "-"),
    ("email", "String (@Email in requests)", "varchar(320)"),
    ("url", "URI (String in tables and documents)", "text"),
    ("json", "Map<String, Object> (@Json in tables)", "jsonb"),
    ("bytes", "byte[]", "bytea"),
    ("list<T>", "List<T>", "text[], uuid[], integer[], bigint[], else @Json jsonb"),
    ("set<T>, map<K,V>", "Set<T>, Map<K, V> (@Json in tables)", "jsonb"),
    ("enum, enum(A,B)", "an enum named after the record and field (type gives TransactionType)", "varchar(32)"),
    ("ref(Customer)", "customer:ref(Customer) is UUID customerId (@Ref(Customer.class) Customer customer in MongoDB)", "customer_id uuid references customers (id)"),
    ("Java types", "as written: BigDecimal, List<String>, an app's own OrderStatus", "from the type"),
];

pub const MODIFIERS: [(&str, &str); 5] = [
    ("? or :optional", "optional: a nullable column, a boxed primitive, Optional<T> in a @Config record"),
    ("! or :required", "required in requests: @NotBlank for strings, @NotNull otherwise"),
    (":unique", "@Unique (a unique index)"),
    (":index", "@Index"),
    ("=value", "a default: @Default in @Config records, a column default in migrations"),
];

const SHORT_NAMES: [&str; 24] = [
    "uuid", "string", "text", "int", "long", "double", "decimal", "money", "currency", "bool", "instant", "date", "time",
    "duration", "email", "url", "json", "bytes", "list", "set", "map", "enum", "ref", "boolean",
];

fn resolve_type(expr: &TypeExpr, top: bool, field: &str, r: &Resolve) -> Result<Ty> {
    let mut t = resolve_named(expr, top, field, r)?;
    for _ in 0..expr.arrays {
        t.java.push_str("[]");
        t.base = if t.java == "byte[]" { Base::Bytes } else { Base::Other };
        t.primitive = false;
    }
    Ok(t)
}

fn resolve_named(expr: &TypeExpr, top: bool, field: &str, r: &Resolve) -> Result<Ty> {
    let name = expr.name.as_str();
    let simple = name.rsplit('.').next().unwrap_or(name);
    let qualified = name.contains('.');
    let generic = |t: &str, base: Base, import: &str, want: usize| -> Result<Ty> {
        if expr.args.len() != want {
            bail!("{field}: {t} takes {want} type{} in <>, such as {}", if want == 1 { "" } else { "s" },
                if want == 1 { format!("{}<string>", t.to_lowercase()) } else { "map<string,int>".to_string() });
        }
        let mut out = imported("", import, base);
        let mut inner = Vec::new();
        for a in &expr.args {
            let mut at = resolve_type(a, false, field, r)?;
            at.java = boxed(&at.java);
            out.imports.append(&mut at.imports);
            if let Base::List(_) = out.base {
                out.base = Base::List(Box::new(at.base.clone()));
            }
            inner.push(at.java);
        }
        out.java = format!("{t}<{}>", inner.join(", "));
        Ok(out)
    };
    // The app's own types come first: its Currency enum, not java.util.Currency. Only java.lang
    // names and primitives can't be shadowed.
    let app_type = r.app.get(simple).filter(|_| !qualified && java_type(simple).is_none_or(|(p, _)| !p.is_empty()));
    // Java types as written, case-sensitive, so `Long` stays boxed while `long` is primitive.
    if let (Some((package, base)), None) = (java_type(simple), app_type) {
        if qualified && !name.starts_with(&format!("{package}.")) {
            // Someone else's class with a JDK name: an app type.
        } else {
            return Ok(match simple {
                "List" => generic("List", base, "java.util.List", 1)?,
                "Set" => generic("Set", base, "java.util.Set", 1)?,
                "Map" => generic("Map", base, "java.util.Map", 2)?,
                "Optional" => generic("Optional", base, "java.util.Optional", 1)?,
                _ if PRIMITIVES.iter().any(|(p, _)| *p == simple) => primitive(simple, base),
                _ if package.is_empty() => ty(simple, base),
                _ => imported(simple, &format!("{package}.{simple}"), base),
            });
        }
    }
    let lower = name.to_lowercase();
    let short = match lower.as_str() {
        "uuid" => Some(imported("UUID", "java.util.UUID", Base::Uuid)),
        "string" => {
            let mut t = ty("String", Base::Str);
            if let Some(p) = &expr.paren {
                let Ok(n) = p.parse::<u32>() else { bail!("{field}: string({p}) needs a length, such as string(80)") };
                if n == 0 || n > 10485760 {
                    bail!("{field}: string({n}) needs a length from 1 to 10485760; use text for longer values");
                }
                t.size = Some(n);
            }
            Some(t)
        }
        "text" => Some(ty("String", Base::Text)),
        "int" => Some(primitive("int", Base::Int)),
        "long" => Some(primitive("long", Base::Long)),
        "double" => Some(primitive("double", Base::Double)),
        "decimal" => Some(imported("BigDecimal", "java.math.BigDecimal", Base::Decimal)),
        "money" => {
            let code = match &expr.paren {
                Some(p) => {
                    let code = p.trim().to_uppercase();
                    if !code.chars().next().is_some_and(|c| c.is_ascii_uppercase()) || code.len() < 2 || code.len() > 12
                        || !code.chars().all(|c| c.is_ascii_uppercase() || c.is_ascii_digit()) {
                        bail!("{field}: money({p}) needs a currency code, such as money(NGN)");
                    }
                    Some(code)
                }
                None => None,
            };
            Some(imported("Money", "dev.blackmarlin.money.Money", Base::Money(code)))
        }
        "currency" => Some(imported("Currency", "dev.blackmarlin.money.Currency", Base::Currency)),
        "bool" | "boolean" => Some(primitive("boolean", Base::Bool)),
        "instant" => Some(imported("Instant", "java.time.Instant", Base::Instant)),
        "date" => Some(imported("LocalDate", "java.time.LocalDate", Base::Date)),
        "time" => Some(imported("LocalTime", "java.time.LocalTime", Base::Time)),
        "duration" => Some(imported("Duration", "java.time.Duration", Base::Duration)),
        "email" => Some(ty("String", Base::Email)),
        "url" => Some(imported("URI", "java.net.URI", Base::Url)),
        "json" => {
            let mut t = generic("Map", Base::Json, "java.util.Map", 0)?;
            t.java = "Map<String, Object>".into();
            Some(t)
        }
        "bytes" => Some(ty("byte[]", Base::Bytes)),
        "list" => Some(generic("List", Base::List(Box::new(Base::Other)), "java.util.List", 1)?),
        "set" => Some(generic("Set", Base::Set, "java.util.Set", 1)?),
        "map" => Some(generic("Map", Base::Map, "java.util.Map", 2)?),
        "ref" => {
            let Some(entity) = expr.paren.as_deref().filter(|e| is_identifier(e)) else {
                bail!("{field}: ref names the entity it points at, such as {field}:ref(Customer)");
            };
            if !top {
                bail!("{field}: ref(...) can't go inside <>; a list of related rows is a result shape with @Via (see the relations guide)");
            }
            let found = r.app.get(entity).filter(|t| t.is_record);
            let (table, id) = match found.and_then(|t| t.stored.clone()) {
                Some(stored) => stored,
                None if r.allow_missing || found.is_some() => (names::snake(&names::plural(entity)), "UUID".to_string()),
                None => bail!(
                    "{field}: ref({entity}) points at an entity this app doesn't have. Write it first (`marlin g entity {entity} ...`), \
                     or pass --allow-missing for one you're about to write"
                ),
            };
            let mut t = if r.target == Target::Mongo {
                let mut t = ty(entity, Base::Ref);
                if let Some(app) = found {
                    t.imports.insert(format!("{}.{entity}", app.package));
                }
                t
            } else {
                match id.as_str() {
                    "UUID" => imported("UUID", "java.util.UUID", Base::Ref),
                    "long" | "Long" => ty("Long", Base::Ref),
                    "int" | "Integer" => ty("Integer", Base::Ref),
                    "String" => ty("String", Base::Ref),
                    other => bail!("{field}: {entity}'s id is a {other}; ref(...) points at UUID, Long, Integer and String ids"),
                }
            };
            t.reference = Some(Reference { entity: entity.to_string(), table });
            Some(t)
        }
        "enum" => {
            if !top {
                bail!("{field}: an enum inside <> needs its name, such as list<OrderStatus>; write the enum with `marlin g enum OrderStatus A B`");
            }
            let mut constants = Vec::new();
            if let Some(p) = &expr.paren {
                constants = constants_of(&p.split(',').map(str::trim).filter(|c| !c.is_empty()).collect::<Vec<_>>())
                    .map_err(|e| anyhow::anyhow!("{field}: {e}"))?;
            }
            let mut t = ty("", Base::Enum);
            t.new_enum = Some(constants);
            Some(t)
        }
        _ => None,
    };
    if let Some(t) = short {
        if expr.paren.is_some() && !matches!(lower.as_str(), "string" | "enum" | "ref" | "money") {
            bail!("{field}: only string(n), money(NGN), enum(A,B) and ref(Entity) take values in (), not {name}");
        }
        if !expr.args.is_empty() && !matches!(lower.as_str(), "list" | "set" | "map") {
            bail!("{field}: {name} takes no <>");
        }
        return Ok(t);
    }
    if let Some(app) = app_type.or_else(|| r.app.get(simple).filter(|_| !qualified && java_type(simple).is_none())) {
        let base = if app.is_enum { Base::Enum } else if app.is_record { Base::Record } else { Base::Other };
        return Ok(imported(simple, &format!("{}.{simple}", app.package), base));
    }
    if qualified && simple.starts_with(|c: char| c.is_ascii_uppercase()) {
        return Ok(imported(simple, name, Base::Other));
    }
    if r.allow_missing && simple.starts_with(|c: char| c.is_ascii_uppercase()) && is_identifier(simple) {
        return Ok(ty(simple, Base::Other));
    }
    let hint = closest(&lower, &SHORT_NAMES).map(|s| format!("Did you mean {s}? ")).unwrap_or_default();
    bail!(
        "{field}: `{name}` isn't a short type, a Java type or a class in this app. {hint}Short types: {}. \
         `marlin g entity --types` lists them; --allow-missing writes a class the app doesn't have yet.",
        SHORT_NAMES[..SHORT_NAMES.len() - 1].join(", ")
    )
}

/// Enum constants in UPPER_SNAKE_CASE: `deposit` and `Deposit` give `DEPOSIT`.
pub fn constants_of(list: &[&str]) -> Result<Vec<String>> {
    let mut constants: Vec<String> = Vec::new();
    for c in list {
        let constant = names::snake(c).to_uppercase();
        if !is_identifier(&constant) || is_keyword(&constant.to_lowercase()) || !c.chars().all(|ch| ch.is_ascii_alphanumeric() || ch == '_' || ch == '-') {
            bail!("`{c}` can't be an enum constant: use letters, digits and _, starting with a letter");
        }
        if constants.contains(&constant) {
            bail!("the constant {constant} is listed twice");
        }
        constants.push(constant);
    }
    Ok(constants)
}

fn closest<'a>(word: &str, options: &[&'a str]) -> Option<&'a str> {
    options.iter().map(|o| (distance(word, o), *o)).filter(|(d, o)| *d <= 2 && *d < o.len()).min_by_key(|(d, _)| *d).map(|(_, o)| o)
}

fn distance(a: &str, b: &str) -> usize {
    let b: Vec<char> = b.chars().collect();
    let mut row: Vec<usize> = (0..=b.len()).collect();
    for (i, ca) in a.chars().enumerate() {
        let mut prev = row[0];
        row[0] = i + 1;
        for (j, cb) in b.iter().enumerate() {
            let cur = row[j + 1];
            row[j + 1] = (prev + usize::from(ca != *cb)).min(row[j] + 1).min(cur + 1);
            prev = cur;
        }
    }
    row[b.len()]
}

fn is_identifier(s: &str) -> bool {
    s.starts_with(|c: char| c.is_ascii_alphabetic() || c == '_') && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
}

const KEYWORDS: [&str; 53] = [
    "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
    "default", "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if",
    "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "package", "private",
    "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
    "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null",
];

fn is_keyword(s: &str) -> bool {
    KEYWORDS.contains(&s) || s == "_"
}

/// A name to use instead of a Java keyword.
fn instead_of(keyword: &str) -> String {
    match keyword {
        "class" | "enum" | "interface" => "kind".into(),
        "default" => "defaultValue".into(),
        "new" => "isNew".into(),
        "public" | "private" | "static" | "final" | "abstract" | "native" | "transient" | "volatile" | "synchronized" => {
            format!("is{}", names::pascal(keyword))
        }
        "package" | "import" | "case" | "switch" => format!("{keyword}Name"),
        "return" => "returned".into(),
        _ => format!("{keyword}Value"),
    }
}

/// `created_at` and `CreatedAt` give `createdAt`.
pub fn camel(name: &str) -> String {
    let pascal = names::pascal(name);
    let mut chars = pascal.chars();
    match chars.next() {
        Some(f) => f.to_lowercase().collect::<String>() + chars.as_str(),
        None => String::new(),
    }
}

/// The record's name without Create/Update and Request, for naming its enums: `CreateTransaction`
/// and `CreateTransactionRequest` give `Transaction`.
pub fn owner(record: &str) -> String {
    let mut s = record;
    for prefix in ["Create", "Update", "Patch"] {
        if s.len() > prefix.len() && s.starts_with(prefix) && s[prefix.len()..].starts_with(|c: char| c.is_ascii_uppercase()) {
            s = &s[prefix.len()..];
        }
    }
    for suffix in ["Request", "Response", "Dto", "Config"] {
        if s.len() > suffix.len() && s.ends_with(suffix) {
            s = &s[..s.len() - suffix.len()];
        }
    }
    s.to_string()
}

// ---------------------------------------------------------------- resolving

/// The fields, with names checked and types resolved for `r.target`.
pub fn resolve(specs: &[Spec], r: &Resolve) -> Result<Vec<Field>> {
    let mut fields: Vec<Field> = Vec::new();
    for spec in specs {
        let name = camel(&spec.name);
        if !is_identifier(&name) || !spec.name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-') {
            bail!("`{}` can't be a field name: use letters and digits, such as amount or createdAt", spec.name);
        }
        if is_keyword(&name) {
            bail!("`{name}` is a Java keyword, so it can't be a field name: use {} instead", instead_of(&name));
        }
        if let Some(other) = fields.iter().find(|f| f.name == name) {
            let _ = other;
            bail!("{name} is listed twice: keep one, or give the second another name, such as {name}2");
        }
        let expr = parse_type(&spec.ty).map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
        let t = resolve_type(&expr, true, &name, r)?;
        let mut field = Field {
            name: name.clone(),
            java: t.java.clone(),
            boxed: boxed(&t.java),
            primitive: t.primitive,
            imports: t.imports,
            base: t.base,
            size: t.size,
            optional: spec.optional,
            required: spec.required,
            unique: spec.unique,
            index: spec.index,
            default: spec.default.clone(),
            new_enum: None,
            id: name == "id",
            column: None,
            reference: t.reference,
            version: spec.version,
        };
        if field.reference.is_some() && r.target != Target::Mongo && !field.name.ends_with("Id") {
            // The row holds the key: customer becomes customerId, the customer_id column.
            field.name = format!("{}Id", field.name);
            if fields.iter().any(|f| f.name == field.name) {
                bail!("{} is listed twice: {name}:ref(...) is the {} component", field.name, field.name);
            }
        }
        if let Some(constants) = t.new_enum {
            let enum_name = if r.nested { names::pascal(&name) } else { format!("{}{}", r.owner, names::pascal(&name)) };
            match r.app.get(&enum_name) {
                Some(existing) if !constants.is_empty() || !existing.is_enum => bail!(
                    "{name}: this app already has a {} named {enum_name}, in {}. Use {name}:{enum_name}, or give the field another name",
                    if existing.is_enum { "enum" } else { "class" }, existing.package
                ),
                Some(existing) => {
                    field.imports.insert(format!("{}.{enum_name}", existing.package));
                }
                None => {
                    if !r.nested {
                        field.imports.insert(format!("{}.{enum_name}", r.enum_package));
                    }
                    field.new_enum = Some(NewEnum { name: enum_name.clone(), constants });
                }
            }
            field.java = enum_name.clone();
            field.boxed = enum_name;
        }
        check_store(&field, r.target, r.owner)?;
        if r.target == Target::Sql || r.target == Target::Mongo {
            // Stores hold URLs as text.
            if field.base == Base::Url {
                field.imports.retain(|i| i != "java.net.URI" && i != "java.net.URL");
                field.java = "String".into();
                field.boxed = "String".into();
            }
        }
        if field.optional && field.primitive {
            field.java = field.boxed.clone();
            field.primitive = false;
        }
        if r.target == Target::Config && field.optional && !matches!(field.base, Base::List(_) | Base::Set | Base::Map | Base::Json | Base::Optional) {
            field.java = format!("Optional<{}>", field.boxed);
            field.imports.insert("java.util.Optional".into());
            field.primitive = false;
        }
        if let Some(value) = &field.default {
            check_default(&field, value)?;
        }
        fields.push(field);
    }
    Ok(fields)
}

/// Postgres's reserved words: a column can't be named one without quotes.
const SQL_RESERVED: [&str; 92] = [
    "all", "analyse", "analyze", "and", "any", "array", "as", "asc", "asymmetric", "authorization", "binary", "both",
    "case", "cast", "check", "collate", "collation", "column", "concurrently", "constraint", "create", "cross",
    "current_catalog", "current_date", "current_role", "current_schema", "current_time", "current_timestamp",
    "current_user", "default", "deferrable", "desc", "distinct", "do", "else", "end", "except", "false", "fetch", "for",
    "foreign", "freeze", "from", "full", "grant", "group", "having", "ilike", "in", "initially", "inner", "intersect",
    "into", "is", "isnull", "join", "lateral", "leading", "left", "like", "limit", "localtime", "localtimestamp",
    "natural", "not", "notnull", "null", "offset", "on", "only", "or", "order", "outer", "overlaps", "placing",
    "primary", "references", "returning", "right", "select", "session_user", "similar", "some", "symmetric", "table",
    "tablesample", "then", "to", "trailing", "true", "union", "unique",
];
const SQL_RESERVED_MORE: [&str; 9] = ["user", "using", "variadic", "verbose", "when", "where", "window", "with", "system_user"];

/// Fails for types the store can't hold, naming what to use instead.
fn check_store(f: &Field, target: Target, owner: &str) -> Result<()> {
    let name = &f.name;
    match target {
        Target::Sql => {
            let column = column_name(f);
            if SQL_RESERVED.contains(&column.as_str()) || SQL_RESERVED_MORE.contains(&column.as_str()) {
                bail!(
                    "{name}: `{column}` is a reserved word in SQL, so it can't be a column. Name the field {}{} instead",
                    camel(owner), names::pascal(name)
                );
            }
            let fix = match &f.base {
                Base::Duration => Some(format!("store a number, such as {name}Seconds:long, or text it parses")),
                Base::BigInteger => Some(format!("use {name}:decimal (numeric) or {name}:long")),
                Base::Money(None) => Some(format!(
                    "give it a currency, {name}:money(NGN), for one numeric column; for several currencies use {name}Amount:decimal \
                     {name}Currency:currency"
                )),
                Base::Optional => Some(format!("mark the field optional instead: {name}:string?")),
                Base::Other if f.java.ends_with("[]") => Some(format!("use {name}:list<string> or {name}:json")),
                Base::Other if f.imports.iter().any(|i| i.starts_with("java.")) => {
                    Some("use a short type from `marlin g entity --types`".to_string())
                }
                _ => None,
            };
            if let Some(fix) = fix {
                bail!("{name}: marlin-data has no column for {}. {}{}", f.java, fix[..1].to_uppercase(), &fix[1..]);
            }
        }
        Target::Mongo => {
            let fix = match &f.base {
                Base::Duration => Some(format!("store a number, such as {name}Seconds:long")),
                Base::Time | Base::DateTime | Base::OffsetDateTime => Some(format!("use {name}:instant or {name}:date")),
                Base::Set => Some(format!("use {name}:list<...>")),
                Base::Map | Base::Json => Some(format!("use a nested record the app has, such as {name}:Address")),
                Base::Optional => Some(format!("mark the field optional instead: {name}:string?")),
                Base::BigInteger => Some(format!("use {name}:decimal or {name}:long")),
                Base::List(item) if matches!(**item, Base::Duration | Base::Time | Base::Set | Base::Map) => {
                    Some("use a list of strings, numbers, instants or records".to_string())
                }
                Base::Other if f.java.ends_with("[]") => Some(format!("use {name}:list<...>")),
                Base::Other if f.imports.iter().any(|i| i.starts_with("java.")) => {
                    Some("use a short type from `marlin g entity --types`".to_string())
                }
                _ => None,
            };
            if let Some(fix) = fix {
                bail!("{name}: marlin-mongo can't store {}. {}{}", f.java, fix[..1].to_uppercase(), &fix[1..]);
            }
        }
        _ => {}
    }
    Ok(())
}

fn check_default(f: &Field, value: &str) -> Result<()> {
    let name = &f.name;
    match f.base {
        Base::Int | Base::Long | Base::Short if value.parse::<i64>().is_err() => bail!("{name}'s default `{value}` isn't a whole number"),
        Base::Double | Base::Float | Base::Decimal if value.parse::<f64>().is_err() => bail!("{name}'s default `{value}` isn't a number"),
        Base::Bool if value != "true" && value != "false" => bail!("{name}'s default is true or false, not `{value}`"),
        Base::Enum => {
            if let Some(e) = &f.new_enum {
                if !e.constants.is_empty() && !e.constants.iter().any(|c| c == value) {
                    bail!("{name}'s default `{value}` isn't one of its constants: {}", e.constants.join(", "));
                }
            }
        }
        _ => {}
    }
    Ok(())
}

// ---------------------------------------------------------------- conventions

/// The marlin-data or marlin-mongo annotation a field gets from its name (ADR 0070): createdAt
/// and updatedAt instants, a long version (or a table's int counter), an optional deletedAt
/// instant, and tenantId.
pub fn convention(f: &Field, tenants: bool) -> Option<&'static str> {
    match f.name.as_str() {
        "createdAt" if f.base == Base::Instant => Some("CreatedAt"),
        "updatedAt" if f.base == Base::Instant => Some("UpdatedAt"),
        "version" if f.base == Base::Long || f.version => Some("Version"),
        "deletedAt" if f.base == Base::Instant && f.optional => Some("DeletedAt"),
        "tenantId" if tenants => Some("TenantId"),
        _ => None,
    }
}

// ---------------------------------------------------------------- rendering

/// One component of a record: its annotations, type and name, and the imports they need.
pub struct Component {
    pub text: String,
    pub imports: BTreeSet<String>,
}

/// How a component is written.
#[derive(Clone, Copy, PartialEq)]
pub enum Role {
    /// A table row or document: `@Id`, the conventions, `@Unique`, `@Index`, `@Json`.
    Stored { sql: bool, plain: bool, tenants: bool },
    /// A record with no store.
    Plain,
    /// A create request or `marlin g dto`: validation from `!`, `string(n)` and `email`.
    Create,
    /// An update request: every field may be missing, so primitives are boxed and nothing is required.
    Update,
    Event,
    Config,
}

pub fn component(f: &Field, role: Role) -> Component {
    let mut annotations: Vec<String> = Vec::new();
    let mut imports = f.imports.clone();
    let mut java = f.java.clone();
    // `annotation` may carry its values, such as `Size(max = 80)`; the import is its name.
    let mut add = |imports: &mut BTreeSet<String>, annotation: &str, package: &str| {
        annotations.push(format!("@{annotation}"));
        imports.insert(format!("{package}.{}", annotation.split('(').next().unwrap_or(annotation)));
    };
    match role {
        Role::Stored { sql, plain, tenants } => {
            let package = if sql { "dev.blackmarlin.data" } else { "dev.blackmarlin.mongo" };
            if f.id {
                add(&mut imports, "Id", package);
                if sql && matches!(f.base, Base::Int | Base::Long) {
                    // A null id is left to the identity column.
                    java = f.boxed.clone();
                }
            }
            if !plain {
                if let Some(a) = convention(f, tenants) {
                    add(&mut imports, a, package);
                }
            }
            if f.unique {
                add(&mut imports, "Unique", package);
            }
            if f.index {
                add(&mut imports, "Index", package);
            }
            if sql && json_column(f) {
                add(&mut imports, "Json", "dev.blackmarlin.data");
            }
            if let (true, Some(column)) = (sql, &f.column) {
                add(&mut imports, &format!("Column(\"{column}\")"), "dev.blackmarlin.data");
            }
            if let (false, Some(reference)) = (sql, &f.reference) {
                add(&mut imports, &format!("Ref({}.class)", reference.entity), "dev.blackmarlin.mongo");
            }
        }
        Role::Create => {
            if f.required {
                let string = f.java == "String";
                add(&mut imports, if string { "NotBlank" } else { "NotNull" }, "dev.blackmarlin.validation");
                java = f.boxed.clone();
            }
            validation(f, &mut imports, &mut add);
        }
        Role::Update => {
            java = f.boxed.clone();
            validation(f, &mut imports, &mut add);
        }
        Role::Config => {
            if let Some(d) = &f.default {
                add(&mut imports, &format!("Default(\"{}\")", d.replace('\\', "\\\\").replace('"', "\\\"")), "dev.blackmarlin.annotations");
            }
        }
        Role::Plain | Role::Event => {}
    }
    if let Base::Money(Some(code)) = &f.base {
        add(&mut imports, &format!("InCurrency(\"{code}\")"), "dev.blackmarlin.money");
    }
    let mut text = annotations.join(" ");
    if !text.is_empty() {
        text.push(' ');
    }
    text.push_str(&format!("{java} {}", f.name));
    Component { text, imports }
}

fn validation(f: &Field, imports: &mut BTreeSet<String>, add: &mut impl FnMut(&mut BTreeSet<String>, &str, &str)) {
    if f.base == Base::Email {
        add(imports, "Email", "dev.blackmarlin.validation");
    }
    if let Some(n) = f.size {
        add(imports, &format!("Size(max = {n})"), "dev.blackmarlin.validation");
    }
}

/// Whether a table stores the field as `jsonb` with `@Json`.
fn json_column(f: &Field) -> bool {
    match &f.base {
        Base::Json | Base::Set | Base::Map | Base::Record => true,
        Base::List(item) => !matches!(**item, Base::Str | Base::Text | Base::Email | Base::Uuid | Base::Int | Base::Long),
        _ => false,
    }
}

/// The decimals of an ISO 4217 currency: 2 for most, 0 or 3 for these. None for a code that isn't
/// ISO's, such as a declared points currency, whose column is a plain numeric.
fn iso_scale(code: &str) -> Option<u32> {
    const NONE: [&str; 16] = ["BIF", "CLP", "DJF", "GNF", "ISK", "JPY", "KMF", "KRW", "PYG", "RWF", "UGX", "VND", "VUV", "XAF", "XOF", "XPF"];
    const THREE: [&str; 7] = ["BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND"];
    if NONE.contains(&code) {
        Some(0)
    } else if THREE.contains(&code) {
        Some(3)
    } else if code.len() == 3 && code.chars().all(|c| c.is_ascii_uppercase()) {
        Some(2)
    } else {
        None
    }
}

/// Money and Currency fields need marlin-money in the build (`build` is build.gradle.kts).
pub fn require_money(list: &[Field], build: &str) -> Result<()> {
    if let Some(f) = list.iter().find(|f| matches!(f.base, Base::Money(_) | Base::Currency)) {
        if !build.contains("marlin-money") {
            bail!("{} is {}, from marlin-money, which this app doesn't have yet. Run `marlin add money` first", f.name, f.java);
        }
    }
    Ok(())
}

/// The Postgres column type.
pub fn column_type(f: &Field) -> String {
    if json_column(f) {
        return "jsonb".into();
    }
    match &f.base {
        Base::Uuid => "uuid".into(),
        Base::Ref => match f.java.as_str() {
            "Long" => "bigint".into(),
            "Integer" => "integer".into(),
            "String" => "text".into(),
            _ => "uuid".into(),
        },
        Base::Str => format!("varchar({})", f.size.unwrap_or(255)),
        Base::Text | Base::Url => "text".into(),
        Base::Email => "varchar(320)".into(),
        Base::Int => "integer".into(),
        Base::Long => "bigint".into(),
        Base::Short => "smallint".into(),
        Base::Float => "real".into(),
        Base::Double => "double precision".into(),
        Base::Decimal => "numeric(19, 4)".into(),
        Base::Money(Some(code)) => match iso_scale(code) {
            Some(scale) => format!("numeric(19, {scale})"),
            None => "numeric".into(),
        },
        Base::Money(None) => "jsonb".into(),
        Base::Currency => "varchar(12)".into(),
        Base::Bool => "boolean".into(),
        Base::Instant | Base::OffsetDateTime => "timestamp with time zone".into(),
        Base::Date => "date".into(),
        Base::Time => "time".into(),
        Base::DateTime => "timestamp".into(),
        Base::Bytes => "bytea".into(),
        Base::Duration => "interval".into(),
        Base::List(item) => match **item {
            Base::Uuid => "uuid[]".into(),
            Base::Int => "integer[]".into(),
            Base::Long => "bigint[]".into(),
            _ => "text[]".into(),
        },
        Base::Enum => {
            let longest = f.new_enum.as_ref().map(|e| e.constants.iter().map(String::len).max().unwrap_or(0)).unwrap_or(0);
            format!("varchar({})", longest.max(32))
        }
        _ => "text".into(),
    }
}

/// One column of a `create table`, without the trailing comma: `amount numeric(19, 4) not null`.
pub fn column(f: &Field, plain: bool, tenants: bool, width: usize) -> String {
    let name = column_name(f);
    let mut sql = format!("{name:<width$}{}", column_type(f));
    if f.id {
        sql.push_str(match f.base {
            Base::Int | Base::Long => " generated by default as identity primary key",
            _ => " primary key",
        });
        return sql;
    }
    let convention = if plain { None } else { convention(f, tenants) };
    if !f.optional {
        sql.push_str(" not null");
    }
    match (convention, &f.default) {
        (Some("CreatedAt" | "UpdatedAt"), None) => sql.push_str(" default now()"),
        (Some("Version"), None) => sql.push_str(" default 0"),
        (_, Some(value)) => sql.push_str(&format!(" default {}", sql_literal(f, value))),
        _ => {}
    }
    if f.unique {
        sql.push_str(" unique");
    }
    if let Some(r) = &f.reference {
        sql.push_str(&format!(" references {} (id)", r.table));
    }
    sql
}

/// The field's column: its `@Column`, or its name in snake_case.
pub fn column_name(f: &Field) -> String {
    f.column.clone().unwrap_or_else(|| names::snake(&f.name))
}

fn sql_literal(f: &Field, value: &str) -> String {
    match f.base {
        Base::Int | Base::Long | Base::Short | Base::Double | Base::Float | Base::Decimal | Base::Bool => value.to_string(),
        Base::Instant | Base::OffsetDateTime | Base::DateTime if value == "now" => "now()".into(),
        Base::Date if value == "today" || value == "now" => "current_date".into(),
        _ => format!("'{}'", value.replace('\'', "''")),
    }
}

/// The `create table` for a record's fields, with an index for each `:index`.
pub fn create_table(table: &str, comment: &str, fields: &[&Field], plain: bool, tenants: bool) -> String {
    let width = fields.iter().map(|f| column_name(f).len()).max().unwrap_or(0).max(10) + 2;
    let columns: Vec<String> = fields.iter().map(|f| format!("    {}", column(f, plain, tenants, width))).collect();
    let mut sql = format!("-- {comment}\ncreate table {table} (\n{}\n);\n", columns.join(",\n"));
    for f in fields.iter().filter(|f| f.index && !f.id) {
        let col = column_name(f);
        sql.push_str(&format!("create index {table}_{col}_idx on {table} ({col});\n"));
    }
    sql
}

/// A Java file holding one record.
pub struct RecordFile<'a> {
    pub package: &'a str,
    pub imports: BTreeSet<String>,
    pub doc: Option<String>,
    pub annotations: Vec<String>,
    pub name: &'a str,
    pub components: Vec<String>,
    pub implements: Option<String>,
    pub body: Vec<String>,
}

pub fn render_record(r: &RecordFile) -> String {
    let mut out = format!("package {};\n\n", r.package);
    let imports = java_imports(&r.imports, r.package);
    if !imports.is_empty() {
        out.push_str(&imports);
        out.push('\n');
    }
    if let Some(doc) = &r.doc {
        out.push_str(&javadoc(doc, ""));
    }
    for a in &r.annotations {
        out.push_str(a);
        out.push('\n');
    }
    let implements = r.implements.as_ref().map(|i| format!(" implements {i}")).unwrap_or_default();
    let one_line = format!("public record {}({}){implements} {{", r.name, r.components.join(", "));
    if r.components.len() <= 4 && one_line.len() <= 100 {
        out.push_str(&one_line);
    } else {
        out.push_str(&format!("public record {}(\n", r.name));
        out.push_str(&r.components.iter().map(|c| format!("    {c}")).collect::<Vec<_>>().join(",\n"));
        out.push_str(&format!("){implements} {{"));
    }
    out.push('\n');
    for line in &r.body {
        out.push_str(line);
        out.push('\n');
    }
    out.push_str("}\n");
    out
}

/// The import lines for `imports`, leaving out java.lang and the file's own package.
pub fn java_imports(imports: &BTreeSet<String>, package: &str) -> String {
    imports
        .iter()
        .filter(|i| i.rsplit_once('.').is_some_and(|(p, _)| p != package && p != "java.lang"))
        .map(|i| format!("import {i};\n"))
        .collect()
}

/// A Javadoc comment wrapped at 100 columns.
pub fn javadoc(text: &str, indent: &str) -> String {
    let one = format!("{indent}/** {text} */");
    if one.len() <= 100 {
        return one + "\n";
    }
    let mut out = format!("{indent}/**\n");
    let mut line = format!("{indent} *");
    // `{@code ...}` stays on one line.
    let mut words: Vec<String> = Vec::new();
    let mut depth = 0i32;
    for word in text.split_whitespace() {
        match words.last_mut() {
            Some(last) if depth > 0 => {
                last.push(' ');
                last.push_str(word);
            }
            _ if word.contains("{@code") || depth > 0 => words.push(word.to_string()),
            _ => {
                words.push(word.to_string());
                continue;
            }
        }
        depth += word.matches('{').count() as i32 - word.matches('}').count() as i32;
    }
    for word in &words {
        if line.len() + 1 + word.len() > 100 {
            out.push_str(&line);
            out.push('\n');
            line = format!("{indent} *");
        }
        line.push(' ');
        line.push_str(word);
    }
    out.push_str(&line);
    out.push('\n');
    out.push_str(&format!("{indent} */\n"));
    out
}

/// An enum's source: its own file, or its lines inside a record with `indent`.
pub fn render_enum(e: &NewEnum, owner: &str, field: &str, stored: bool, indent: &str) -> String {
    let what = names::words(field).join(" ");
    let article = if owner.starts_with(['A', 'E', 'I', 'O', 'U']) { "an" } else { "a" };
    let stored = if stored { ", stored by the constant's name" } else { "" };
    let doc = javadoc(&format!("The {what} of {article} {owner}{stored}."), indent);
    let constants = if e.constants.is_empty() {
        format!("{indent}    // Add the constants, such as OPEN, PAID.\n")
    } else {
        format!("{}\n", e.constants.iter().map(|c| format!("{indent}    {c}")).collect::<Vec<_>>().join(",\n"))
    };
    format!("{doc}{indent}public enum {} {{\n{constants}{indent}}}\n", e.name)
}

/// A JSON value for a field in a generated test, as Java: `"First"`, `19.99`, `"2027-01-01"`.
/// None for a type the test can't make up, such as an app's record.
pub fn sample(f: &Field, second: bool) -> Option<String> {
    let s = |a: &str, b: &str| Some(if second { b } else { a }.to_string());
    match &f.base {
        Base::Uuid => s("\"0190e4a2-7c3b-7d4e-8f00-000000000001\"", "\"0190e4a2-7c3b-7d4e-8f00-000000000002\""),
        Base::Str | Base::Text => {
            let (a, b) = ("First", "Renamed");
            let n = f.size.unwrap_or(255) as usize;
            s(&format!("\"{}\"", &a[..a.len().min(n)]), &format!("\"{}\"", &b[..b.len().min(n)]))
        }
        Base::Email => s("\"ada@example.com\"", "\"grace@example.com\""),
        Base::Url => s("\"https://example.com/a\"", "\"https://example.com/b\""),
        Base::Int | Base::Long | Base::Short => s("3", "4"),
        Base::Double | Base::Float => s("2.5", "3.5"),
        Base::Decimal => s("19.99", "24.5"),
        Base::Money(code) => {
            let (code, scale) = match code {
                Some(c) => (c.as_str(), iso_scale(c).unwrap_or(2)),
                None => ("USD", 2),
            };
            let amount = |whole: &str| match scale {
                0 => whole.to_string(),
                n => format!("{whole}.5{}", "0".repeat(n as usize - 1)),
            };
            s(&format!("Map.of(\"amount\", \"{}\", \"currency\", \"{code}\")", amount("19")),
              &format!("Map.of(\"amount\", \"{}\", \"currency\", \"{code}\")", amount("24")))
        }
        Base::Currency => s("\"NGN\"", "\"USD\""),
        Base::Bool => s("true", "false"),
        Base::Instant | Base::OffsetDateTime => s("\"2027-01-01T09:00:00Z\"", "\"2027-01-02T09:00:00Z\""),
        Base::DateTime => s("\"2027-01-01T09:00:00\"", "\"2027-01-02T09:00:00\""),
        Base::Date => s("\"2027-01-01\"", "\"2027-01-02\""),
        Base::Time => s("\"09:30:00\"", "\"10:30:00\""),
        Base::Duration => s("\"PT10M\"", "\"PT20M\""),
        Base::Json => s("Map.of(\"key\", \"value\")", "Map.of(\"key\", \"other\")"),
        Base::Bytes => s("\"AQID\"", "\"BAUG\""),
        Base::List(item) => match **item {
            Base::Str | Base::Text => s("List.of(\"a\")", "List.of(\"b\")"),
            Base::Int | Base::Long => s("List.of(1)", "List.of(2)"),
            _ => None,
        },
        Base::Enum => {
            let constants = &f.new_enum.as_ref()?.constants;
            let pick = if second && constants.len() > 1 { &constants[1] } else { constants.first()? };
            Some(format!("\"{pick}\""))
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn resolve_one(pair: &str, target: Target) -> Result<Field> {
        let app = AppTypes::default();
        let r = Resolve { owner: "Transaction", target, app: &app, allow_missing: false, nested: false, enum_package: "com.acme" };
        Ok(resolve(&[parse_pair(pair)?], &r)?.remove(0))
    }

    #[test]
    fn money_has_a_currency_in_tables_and_any_in_requests() {
        let stored = Role::Stored { sql: true, plain: false, tenants: false };
        let price = resolve_one("price:money(ngn)", Target::Sql).unwrap();
        assert_eq!(component(&price, stored).text, "@InCurrency(\"NGN\") Money price");
        assert!(component(&price, stored).imports.contains("dev.blackmarlin.money.InCurrency"));
        assert_eq!(column_type(&price), "numeric(19, 2)");
        assert_eq!(column_type(&resolve_one("fare:money(JPY)", Target::Sql).unwrap()), "numeric(19, 0)");
        assert_eq!(column_type(&resolve_one("fee:money(KWD)", Target::Sql).unwrap()), "numeric(19, 3)");
        assert_eq!(column_type(&resolve_one("points:money(POINTS)", Target::Sql).unwrap()), "numeric");
        assert_eq!(sample(&resolve_one("fee:money(KWD)", Target::Sql).unwrap(), false).unwrap(),
            "Map.of(\"amount\", \"19.500\", \"currency\", \"KWD\")");
        let err = resolve_one("price:money", Target::Sql).unwrap_err().to_string();
        assert!(err.contains("Give it a currency, price:money(NGN), for one numeric column; for several currencies use \
                              priceAmount:decimal priceCurrency:currency"), "{err}");
        assert_eq!(component(&resolve_one("price:money", Target::Request).unwrap(), Role::Create).text, "Money price");
        assert!(resolve_one("price:money", Target::Mongo).is_ok(), "a document holds {{amount, currency}}");
        assert!(resolve_one("price:money(naira!)", Target::Sql).unwrap_err().to_string().contains("needs a currency code"));
        let currency = resolve_one("currency:currency", Target::Sql).unwrap();
        assert_eq!(column_type(&currency), "varchar(12)");
        assert_eq!(currency.java, "Currency");
        let err = require_money(&[currency], "dependencies {}").unwrap_err().to_string();
        assert!(err.contains("currency is Currency, from marlin-money, which this app doesn't have yet. Run `marlin add money` first"),
            "{err}");
        assert!(require_money(&[price], "implementation(\"dev.blackmarlin:marlin-money\")").is_ok());
    }

    #[test]
    fn parses_names_types_and_modifiers() {
        let s = parse_pair("reference:string(40):unique!").unwrap();
        assert_eq!((s.name.as_str(), s.ty.as_str(), s.unique, s.required), ("reference", "string(40)", true, true));
        let s = parse_pair("timeout:duration=10s").unwrap();
        assert_eq!((s.ty.as_str(), s.default.as_deref()), ("duration", Some("10s")));
        let s = parse_pair("prices:map<string,decimal>?").unwrap();
        assert_eq!((s.ty.as_str(), s.optional), ("map<string,decimal>", true));
        let s = parse_pair("type:enum(OPEN,PAID)").unwrap();
        assert_eq!(s.ty, "enum(OPEN,PAID)");
        assert!(parse_pair("amount").unwrap_err().to_string().contains("amount:string"));
        assert!(parse_pair("amount:decimal:uniq").unwrap_err().to_string().contains("use :unique, :index, :optional"));
        assert!(parse_pair("a:int?!").unwrap_err().to_string().contains("both optional"));
        let s = parse_pair("note:text:optional").unwrap();
        assert!(s.optional && !s.required);
        assert!(parse_pair("name:string:required:unique").unwrap().required);
    }

    #[test]
    fn a_header_reads_as_pairs() {
        let (name, specs) = parse_header("Transaction(BigDecimal amount, Map<String, Integer> counts, Instant createdAt)").unwrap();
        assert_eq!(name, "Transaction");
        assert_eq!(specs.iter().map(|s| (s.ty.as_str(), s.name.as_str())).collect::<Vec<_>>(),
            [("BigDecimal", "amount"), ("Map<String, Integer>", "counts"), ("Instant", "createdAt")]);
        assert!(parse_header("Transaction(@Unique String email)").unwrap_err().to_string().contains("email:email!:unique"));
    }

    #[test]
    fn short_and_java_types_resolve() {
        let f = resolve_one("amount:decimal", Target::Sql).unwrap();
        assert_eq!((f.java.as_str(), column_type(&f).as_str()), ("BigDecimal", "numeric(19, 4)"));
        assert!(f.imports.contains("java.math.BigDecimal"));
        assert_eq!(resolve_one("count:int?", Target::Sql).unwrap().java, "Integer");
        assert_eq!(resolve_one("count:Long", Target::Sql).unwrap().java, "Long");
        assert_eq!(resolve_one("count:long", Target::Sql).unwrap().java, "long");
        let tags = resolve_one("tags:list<string>", Target::Sql).unwrap();
        assert_eq!((tags.java.as_str(), column_type(&tags).as_str()), ("List<String>", "text[]"));
        let counts = resolve_one("counts:map<string,int>", Target::Sql).unwrap();
        assert_eq!(counts.java, "Map<String, Integer>");
        assert!(component(&counts, Role::Stored { sql: true, plain: false, tenants: false }).text.starts_with("@Json "));
        assert_eq!(resolve_one("site:url", Target::Sql).unwrap().java, "String");
        assert_eq!(resolve_one("site:url", Target::Request).unwrap().java, "URI");
        assert_eq!(resolve_one("CREATED_AT:INSTANT", Target::Sql).unwrap().name, "createdAt");
    }

    #[test]
    fn mistakes_name_the_fix() {
        let e = |pair: &str, t: Target| resolve_one(pair, t).unwrap_err().to_string();
        assert!(e("amount:decmal", Target::Sql).contains("Did you mean decimal?"), "{}", e("amount:decmal", Target::Sql));
        assert!(e("class:string", Target::Sql).contains("use kind instead"));
        assert!(e("limit:decimal", Target::Sql).contains("reserved word in SQL") && e("limit:decimal", Target::Sql).contains("transactionLimit"));
        assert!(resolve_one("limit:decimal", Target::Request).is_ok());
        assert!(e("timeout:duration", Target::Sql).contains("timeoutSeconds:long"));
        assert!(e("meta:json", Target::Mongo).contains("nested record"));
        assert!(e("count:int=many", Target::Sql).contains("isn't a whole number"));
        assert!(e("type:enum(A,B)=C", Target::Sql).contains("isn't one of its constants: A, B"));
        let app = AppTypes::default();
        let r = Resolve { owner: "T", target: Target::Sql, app: &app, allow_missing: false, nested: false, enum_package: "x" };
        let twice = resolve(&[parse_pair("a:int").unwrap(), parse_pair("A:int").unwrap()], &r).unwrap_err().to_string();
        assert!(twice.contains("a is listed twice"), "{twice}");
    }

    #[test]
    fn enums_are_named_after_the_record_and_field() {
        let f = resolve_one("type:enum(deposit,withdrawal)", Target::Sql).unwrap();
        assert_eq!(f.java, "TransactionType");
        assert_eq!(f.new_enum.as_ref().unwrap().constants, ["DEPOSIT", "WITHDRAWAL"]);
        assert!(f.imports.contains("com.acme.TransactionType"));
        assert_eq!(column_type(&f), "varchar(32)");
        assert_eq!(owner("CreateTransactionRequest"), "Transaction");
        assert_eq!(owner("PaymentsConfig"), "Payments");
    }

    #[test]
    fn requests_validate_and_columns_follow_modifiers() {
        let name = resolve_one("name:string(80)!", Target::Request).unwrap();
        assert_eq!(component(&name, Role::Create).text, "@NotBlank @Size(max = 80) String name");
        assert_eq!(component(&name, Role::Update).text, "@Size(max = 80) String name");
        let qty = resolve_one("quantity:int!", Target::Request).unwrap();
        assert_eq!(component(&qty, Role::Create).text, "@NotNull Integer quantity");
        let email = resolve_one("email:email!:unique", Target::Sql).unwrap();
        assert_eq!(component(&email, Role::Stored { sql: true, plain: false, tenants: false }).text, "@Unique String email");
        assert_eq!(column(&email, false, false, 7), "email  varchar(320) not null unique");
        let created = resolve_one("createdAt:instant", Target::Sql).unwrap();
        assert_eq!(component(&created, Role::Stored { sql: true, plain: false, tenants: false }).text, "@CreatedAt Instant createdAt");
        assert_eq!(component(&created, Role::Stored { sql: true, plain: true, tenants: false }).text, "Instant createdAt");
        assert_eq!(column(&created, false, false, 11), "created_at timestamp with time zone not null default now()");
        let retries = resolve_one("retries:int=3", Target::Config).unwrap();
        assert_eq!(component(&retries, Role::Config).text, "@Default(\"3\") int retries");
        assert_eq!(resolve_one("region:string?", Target::Config).unwrap().java, "Optional<String>");
    }
}
