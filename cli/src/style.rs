//! Colour for people at a terminal, in the docs' code themes: Dracula on dark terminals, GitHub
//! on light ones. Commands keep writing plain text; this paints it as it's printed, so piped,
//! redirected and `--json` output stays exactly as it was.
//!
//! - **Whether:** `--color always|never`, else `NO_COLOR` turns it off, `CLICOLOR_FORCE` on, and
//!   otherwise only an interactive terminal (not `TERM=dumb`) gets colour.
//! - **Which theme:** `MARLIN_THEME`, then `marlin defaults set theme`, then `COLORFGBG`, then the
//!   terminal's answer when asked for its background colour, then dark.
//! - **How many colours:** 24-bit where the terminal says so, else the nearest of 256, else the
//!   terminal's own 16.
//!
//! Colour never carries meaning alone: status lines get a symbol (✓ ! ✗) and labels keep their
//! words.

use std::io::Write as _;
use std::io::IsTerminal;
use std::sync::OnceLock;

/// What `--color` asked for.
#[derive(Clone, Copy, Debug, PartialEq, Eq, clap::ValueEnum)]
pub enum When {
    Auto,
    Always,
    Never,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Theme {
    Dark,
    Light,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Depth {
    True,
    Ansi256,
    Ansi16,
}

/// What a piece of text is. Each theme gives every role a colour; sentences keep the terminal's.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Role {
    /// Labels such as Next and Fix, and keywords in code: purple, italic.
    Label,
    /// File names, values and strings: pink.
    Value,
    /// Commands to copy, and method names in code: green.
    Command,
    Ok,
    Warn,
    Error,
    /// Secondary words.
    Dim,
}

/// How to paint: a theme at a colour depth.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Painter {
    pub theme: Theme,
    pub depth: Depth,
}

static WHEN: OnceLock<When> = OnceLock::new();
static PAINTER: OnceLock<Painter> = OnceLock::new();

/// Records `--color`; call once, before printing.
pub fn init(when: When) {
    let _ = WHEN.set(when);
    let choice = |enabled: bool| if enabled { anstream::ColorChoice::Always } else { anstream::ColorChoice::Never };
    // anstream only translates for old Windows consoles; whether to colour is decided here.
    anstream::ColorChoice::write_global(choice(enabled(std::io::stdout().is_terminal())));
}

/// Whether a stream that is (or isn't) a terminal gets colour.
pub fn enabled(is_terminal: bool) -> bool {
    decide(*WHEN.get().unwrap_or(&When::Auto), is_terminal, &|name| std::env::var(name).ok())
}

fn decide(when: When, is_terminal: bool, env: &dyn Fn(&str) -> Option<String>) -> bool {
    let set = |name: &str| env(name).is_some_and(|v| !v.is_empty());
    match when {
        When::Always => true,
        When::Never => false,
        When::Auto if set("NO_COLOR") => false,
        When::Auto if env("CLICOLOR_FORCE").is_some_and(|v| !v.is_empty() && v != "0") => true,
        When::Auto => is_terminal && env("TERM").as_deref() != Some("dumb"),
    }
}

/// Prints a command's text on stdout, painted when stdout gets colour.
pub fn print_out(text: &str) {
    if enabled(std::io::stdout().is_terminal()) {
        anstream::println!("{}", paint(text, &painter()));
    } else {
        // A reader that stops early, such as `marlin routes | head -1` or `grep -q`, closes the pipe:
        // that ends the output, not the command.
        let _ = writeln!(std::io::stdout().lock(), "{text}");
    }
}

/// Prints an error on stderr: `error: ...`, painted when stderr gets colour.
pub fn print_error(message: &str) {
    if enabled(std::io::stderr().is_terminal()) {
        let p = painter();
        let mut lines = message.lines();
        let first = lines.next().unwrap_or_default();
        let mut out = format!("{} {} {}", p.wrap(Role::Error, "✗", true, false), p.wrap(Role::Error, "error:", true, false), p.inline(first));
        for line in lines {
            out.push('\n');
            out.push_str(&p.inline(line));
        }
        // stderr isn't routed through anstream's global choice, so translate for old Windows consoles here.
        let mut stream = anstream::AutoStream::new(std::io::stderr(), anstream::ColorChoice::Always);
        let _ = std::io::Write::write_all(&mut stream, format!("{out}\n").as_bytes());
    } else {
        eprintln!("error: {message}");
    }
}

/// The help's colours: the terminal's own 16, so they follow its theme without asking it.
pub fn help_styles() -> clap::builder::Styles {
    use anstyle::{AnsiColor, Style};
    clap::builder::Styles::styled()
        .header(Style::new().bold().fg_color(Some(AnsiColor::Magenta.into())))
        .usage(Style::new().bold().fg_color(Some(AnsiColor::Magenta.into())))
        .literal(Style::new().fg_color(Some(AnsiColor::Green.into())))
        .placeholder(Style::new().fg_color(Some(AnsiColor::Cyan.into())))
        .error(Style::new().bold().fg_color(Some(AnsiColor::Red.into())))
        .valid(Style::new().fg_color(Some(AnsiColor::Green.into())))
        .invalid(Style::new().fg_color(Some(AnsiColor::Yellow.into())))
}

fn painter() -> Painter {
    *PAINTER.get_or_init(|| Painter { theme: theme(), depth: depth(&|name| std::env::var(name).ok()) })
}

// ---------------------------------------------------------------- theme and depth

fn theme() -> Theme {
    let named = |value: &str| match value.trim().to_ascii_lowercase().as_str() {
        "light" => Some(Theme::Light),
        "dark" => Some(Theme::Dark),
        _ => None,
    };
    if let Some((value, _)) = crate::defaults::get("theme") {
        if let Some(theme) = named(&value) {
            return theme; // MARLIN_THEME wins over the saved default inside get().
        }
    }
    if let Some(theme) = std::env::var("COLORFGBG").ok().and_then(|v| from_colorfgbg(&v)) {
        return theme;
    }
    if let Some(rgb) = ask_background() {
        return from_rgb(rgb);
    }
    Theme::Dark
}

/// `COLORFGBG` is `fg;bg` (sometimes `fg;default;bg`) in the 16-colour numbering: 7 and 15 are white.
fn from_colorfgbg(value: &str) -> Option<Theme> {
    let bg: u8 = value.rsplit(';').next()?.trim().parse().ok()?;
    Some(if bg == 7 || bg == 15 { Theme::Light } else { Theme::Dark })
}

fn from_rgb((r, g, b): (u8, u8, u8)) -> Theme {
    let luminance = 0.2126 * f64::from(r) + 0.7152 * f64::from(g) + 0.0722 * f64::from(b);
    if luminance > 127.0 { Theme::Light } else { Theme::Dark }
}

fn depth(env: &dyn Fn(&str) -> Option<String>) -> Depth {
    let has = |name: &str, values: &[&str]| env(name).is_some_and(|v| values.iter().any(|x| v.eq_ignore_ascii_case(x)));
    if has("COLORTERM", &["truecolor", "24bit"])
        || has("TERM_PROGRAM", &["iTerm.app", "vscode", "WezTerm", "ghostty", "Hyper", "Tabby"])
        || env("WT_SESSION").is_some()
    {
        Depth::True
    } else if env("TERM").is_some_and(|t| t.contains("256color")) {
        Depth::Ansi256
    } else {
        Depth::Ansi16
    }
}

/// Asks the terminal for its background colour (OSC 11), waiting at most 0.2 s for the answer.
/// Only when stdin and stdout are the terminal and marlin is its foreground job: a background job
/// that changes terminal settings is stopped by the shell, and nothing piped is read or written.
#[cfg(unix)]
fn ask_background() -> Option<(u8, u8, u8)> {
    use std::io::{Read, Write};
    use std::os::fd::AsRawFd;
    if !std::io::stdin().is_terminal() || !std::io::stdout().is_terminal() {
        return None;
    }
    let mut tty = std::fs::OpenOptions::new().read(true).write(true).open("/dev/tty").ok()?;
    let fd = tty.as_raw_fd();
    // SAFETY: plain termios calls on a descriptor this function owns; the saved settings are
    // restored before it returns.
    unsafe {
        if libc::tcgetpgrp(fd) != libc::getpgrp() {
            return None;
        }
        let mut saved: libc::termios = std::mem::zeroed();
        if libc::tcgetattr(fd, &mut saved) != 0 {
            return None;
        }
        let mut raw = saved;
        libc::cfmakeraw(&mut raw);
        raw.c_cc[libc::VMIN] = 0;
        raw.c_cc[libc::VTIME] = 1; // tenths of a second per read
        if libc::tcsetattr(fd, libc::TCSANOW, &raw) != 0 {
            return None;
        }
        let mut answer = Vec::new();
        if tty.write_all(b"\x1b]11;?\x07").and_then(|_| tty.flush()).is_ok() {
            let mut buf = [0u8; 64];
            // VTIME restarts with every byte, so a terminal that chatters still stops at 0.2 s.
            let deadline = std::time::Instant::now() + std::time::Duration::from_millis(200);
            while answer.len() < 128 && std::time::Instant::now() < deadline {
                match tty.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => {
                        answer.extend_from_slice(&buf[..n]);
                        if answer.contains(&0x07) || answer.windows(2).any(|w| w == b"\x1b\\") {
                            break;
                        }
                    }
                }
            }
        }
        // Drop anything a slow terminal sends after we stopped waiting, then restore.
        libc::tcsetattr(fd, libc::TCSAFLUSH, &saved);
        parse_osc11(&String::from_utf8_lossy(&answer))
    }
}

#[cfg(not(unix))]
fn ask_background() -> Option<(u8, u8, u8)> {
    None
}

/// `ESC ] 11 ; rgb:RRRR/GGGG/BBBB BEL`, with one to four hex digits per channel.
fn parse_osc11(answer: &str) -> Option<(u8, u8, u8)> {
    let rgb = answer.split("rgb:").nth(1)?;
    let mut channels = rgb.split('/').map(|c| {
        let hex: String = c.chars().take_while(char::is_ascii_hexdigit).collect();
        let max = 16u32.pow(hex.len() as u32) - 1;
        u32::from_str_radix(&hex, 16).ok().filter(|_| !hex.is_empty()).map(|v| (v * 255 / max) as u8)
    });
    Some((channels.next()??, channels.next()??, channels.next()??))
}

// ---------------------------------------------------------------- colours

impl Painter {
    fn rgb(&self, role: Role) -> (u8, u8, u8) {
        // Checked against WCAG AA (4.5:1) on Dracula's background, black and VS Code's dark grey,
        // and on white and GitHub's light grey. Dracula's own comment colour (#6272A4) is 3.0:1,
        // so secondary text is lighter; GitHub's green (#22863A) falls short on light grey.
        match (self.theme, role) {
            (Theme::Dark, Role::Label) => (0xBD, 0x93, 0xF9),
            (Theme::Dark, Role::Value) => (0xFF, 0x79, 0xC6),
            (Theme::Dark, Role::Command) | (Theme::Dark, Role::Ok) => (0x50, 0xFA, 0x7B),
            (Theme::Dark, Role::Warn) => (0xF1, 0xFA, 0x8C),
            (Theme::Dark, Role::Error) => (0xFF, 0x55, 0x55),
            (Theme::Dark, Role::Dim) => (0x85, 0x92, 0xC7),
            (Theme::Light, Role::Label) => (0x00, 0x00, 0x9F),
            (Theme::Light, Role::Value) => (0xC5, 0x11, 0x62),
            (Theme::Light, Role::Command) => (0x6F, 0x42, 0xC1),
            (Theme::Light, Role::Ok) => (0x1A, 0x7F, 0x37),
            (Theme::Light, Role::Warn) => (0x9A, 0x67, 0x00),
            (Theme::Light, Role::Error) => (0xCF, 0x22, 0x2E),
            (Theme::Light, Role::Dim) => (0x6A, 0x73, 0x7D),
        }
    }

    /// The SGR parameters that set `role`'s colour at this depth.
    fn color(&self, role: Role) -> String {
        match self.depth {
            Depth::True => {
                let (r, g, b) = self.rgb(role);
                format!("38;2;{r};{g};{b}")
            }
            Depth::Ansi256 => format!("38;5;{}", nearest_256(self.rgb(role))),
            // The terminal's own 16 follow its theme, so one mapping serves both.
            Depth::Ansi16 => match role {
                Role::Label => "35",
                Role::Value => "36",
                Role::Command | Role::Ok => "32",
                Role::Warn => "33",
                Role::Error => "31",
                Role::Dim => "90",
            }
            .to_string(),
        }
    }

    fn wrap(&self, role: Role, text: &str, bold: bool, italic: bool) -> String {
        if text.is_empty() {
            return String::new();
        }
        let mut sgr = Vec::new();
        if bold {
            sgr.push("1".to_string());
        }
        if italic {
            sgr.push("3".to_string());
        }
        sgr.push(self.color(role));
        format!("\x1b[{}m{text}\x1b[0m", sgr.join(";"))
    }

    fn role(&self, role: Role, text: &str) -> String {
        self.wrap(role, text, false, role == Role::Label)
    }
}

/// The xterm-256 colour nearest to `rgb`: the 6×6×6 cube or the grey ramp.
fn nearest_256((r, g, b): (u8, u8, u8)) -> u8 {
    const LEVELS: [u8; 6] = [0, 95, 135, 175, 215, 255];
    let level = |c: u8| (0..6).min_by_key(|&i| (i32::from(LEVELS[i]) - i32::from(c)).abs()).unwrap_or(0);
    let (ri, gi, bi) = (level(r), level(g), level(b));
    let cube = (LEVELS[ri], LEVELS[gi], LEVELS[bi]);
    let grey_index = ((i32::from(r) + i32::from(g) + i32::from(b)) / 3 - 8).clamp(0, 230) / 10;
    let grey = (8 + grey_index * 10) as u8;
    let dist = |(x, y, z): (u8, u8, u8)| {
        let d = |a: u8, b: u8| (i32::from(a) - i32::from(b)).pow(2);
        d(x, r) + d(y, g) + d(z, b)
    };
    if dist((grey, grey, grey)) < dist(cube) { 232 + grey_index as u8 } else { 16 + 36 * ri as u8 + 6 * gi as u8 + bi as u8 }
}

// ---------------------------------------------------------------- painting text

/// Paints a command's plain text, line by line.
pub fn paint(text: &str, p: &Painter) -> String {
    text.lines().map(|line| p.line(line)).collect::<Vec<_>>().join("\n")
}

/// Words that start a line saying what was done.
const DONE: [&str; 9] = ["Created", "Updated", "Registered", "Deleted", "Removed", "Wrote", "Saved", "Added", "Renamed"];
/// Commands that indented lines often start with, as in `marlin new`'s Next steps.
const SHELL: [&str; 14] =
    ["marlin", "cd", "cp", "git", "./gradlew", "gradle", "npm", "npx", "docker", "curl", "open", "sh", "export", "kubectl"];

impl Painter {
    fn line(&self, line: &str) -> String {
        let indent_len = line.len() - line.trim_start().len();
        let (indent, rest) = line.split_at(indent_len);
        let lower = rest.to_ascii_lowercase();
        if lower.starts_with("error:") {
            return format!("{indent}{} {} {}", self.wrap(Role::Error, "✗", true, false), self.wrap(Role::Error, &rest[..6], true, false), self.inline(rest[6..].trim_start()));
        }
        if lower.starts_with("warning:") {
            return format!("{indent}{} {} {}", self.wrap(Role::Warn, "!", true, false), self.wrap(Role::Warn, &rest[..8], true, false), self.inline(rest[8..].trim_start()));
        }
        if let Some(at) = tree_branch(rest) {
            return format!("{indent}{}", self.tree(&rest[..at], &rest[at..]));
        }
        let first = rest.split_whitespace().next().unwrap_or_default();
        if DONE.contains(&first) {
            return format!("{indent}{} {first}{}", self.role(Role::Ok, "✓"), self.inline(&rest[first.len()..]));
        }
        if first == "Kept" {
            return format!("{indent}{} {}{}", self.role(Role::Dim, "·"), self.role(Role::Dim, first), self.inline(&rest[first.len()..]));
        }
        if first == "Would" {
            return format!("{indent}{} {}", self.role(Role::Dim, "→"), self.inline(rest));
        }
        if let Some((label, after)) = label(rest) {
            return format!("{indent}{}{}", self.wrap(Role::Label, &format!("{label}:"), true, true), self.inline(after));
        }
        if indent_len >= 2 && SHELL.contains(&first) {
            let (command, comment) = match rest.find("  #") {
                Some(at) => rest.split_at(at),
                None => (rest, ""),
            };
            return format!("{indent}{}{}", self.command(command), self.role(Role::Dim, comment));
        }
        format!("{indent}{}", self.inline(rest))
    }

    /// A line of a tree, such as `marlin graph`'s: the branches dim, a module's name bold green
    /// with its notes dim, and a row's label purple before its plain items.
    fn tree(&self, branches: &str, item: &str) -> String {
        let branches = self.role(Role::Dim, branches);
        if let Some((label, items)) = item.split_once("  ").filter(|(label, _)| label.chars().all(|c| c.is_ascii_lowercase())) {
            let pad = items.len() - items.trim_start().len();
            return format!("{branches}{}  {}{}", self.role(Role::Label, label), " ".repeat(pad), self.inline(items.trim_start()));
        }
        let (name, note) = match item.find(" (") {
            Some(at) => item.split_at(at),
            None => (item, ""),
        };
        if name.starts_with(|c: char| c.is_ascii_uppercase()) && !name.contains(' ') {
            format!("{branches}{}{}", self.wrap(Role::Command, name, true, false), self.role(Role::Dim, note))
        } else {
            format!("{branches}{}", self.inline(item))
        }
    }

    /// Backticked code, links and file names inside a sentence.
    fn inline(&self, text: &str) -> String {
        let mut out = String::new();
        let mut parts = text.split('`');
        let mut in_code = false;
        let mut first = true;
        while let Some(part) = parts.next() {
            if !first {
                in_code = !in_code;
            }
            first = false;
            if in_code {
                out.push_str(&self.code(part));
            } else {
                out.push_str(&self.words(part));
            }
        }
        out
    }

    /// Plain words, with links and file names picked out.
    fn words(&self, text: &str) -> String {
        let mut out = String::new();
        for (i, token) in text.split(' ').enumerate() {
            if i > 0 {
                out.push(' ');
            }
            let core = token.trim_end_matches([',', '.', ';', ':', ')']).trim_start_matches('(');
            let start = token.find(core).unwrap_or(0);
            let (before, after) = (&token[..start], &token[start + core.len()..]);
            if core.starts_with("http://") || core.starts_with("https://") {
                out.push_str(&format!("{before}\x1b[4m{}{after}", self.role(Role::Value, core)));
            } else if is_path(core) {
                out.push_str(&format!("{before}{}{after}", self.role(Role::Value, core)));
            } else {
                out.push_str(token);
            }
        }
        out
    }

    /// One backticked span: a shell command, Java, or a name or value.
    fn code(&self, code: &str) -> String {
        let first = code.split_whitespace().next().unwrap_or_default();
        if SHELL.contains(&first) {
            self.command(code)
        } else if looks_like_java(code) {
            self.java(code)
        } else {
            self.role(Role::Value, code)
        }
    }

    /// A shell command: the command and its subcommands green, flags purple, arguments pink.
    fn command(&self, command: &str) -> String {
        let mut out = String::new();
        let mut arguments = false;
        for (i, token) in command.split(' ').enumerate() {
            if i > 0 {
                out.push(' ');
            }
            if token.is_empty() {
                continue;
            }
            let word = token.chars().all(|c| c.is_ascii_lowercase()) || (i == 0 && !token.is_empty());
            if token.starts_with('-') {
                arguments = true;
                out.push_str(&self.role(Role::Label, token));
            } else if !arguments && word && i < 3 {
                out.push_str(&self.role(Role::Command, token));
            } else {
                arguments = true;
                out.push_str(&self.role(Role::Value, token));
            }
        }
        out
    }

    /// Java as the docs highlight it: keywords purple italic, strings pink, method calls green.
    fn java(&self, code: &str) -> String {
        let chars: Vec<char> = code.chars().collect();
        let mut out = String::new();
        let mut i = 0;
        while i < chars.len() {
            let c = chars[i];
            if c == '"' {
                let start = i;
                i += 1;
                while i < chars.len() && chars[i] != '"' {
                    if chars[i] == '\\' {
                        i += 1;
                    }
                    i += 1;
                }
                i = (i + 1).min(chars.len());
                out.push_str(&self.role(Role::Value, &chars[start..i].iter().collect::<String>()));
            } else if c.is_alphabetic() || c == '_' {
                let start = i;
                while i < chars.len() && (chars[i].is_alphanumeric() || chars[i] == '_') {
                    i += 1;
                }
                let word: String = chars[start..i].iter().collect();
                let preceded_by_at = start > 0 && chars[start - 1] == '@';
                let calls = chars[i..].iter().find(|c| !c.is_whitespace()) == Some(&'(');
                if JAVA_KEYWORDS.contains(&word.as_str()) {
                    out.push_str(&self.role(Role::Label, &word));
                } else if calls && !preceded_by_at && word.starts_with(|c: char| c.is_lowercase()) {
                    out.push_str(&self.role(Role::Command, &word));
                } else {
                    out.push_str(&word);
                }
            } else {
                out.push(c);
                i += 1;
            }
        }
        out
    }
}

const JAVA_KEYWORDS: [&str; 24] = [
    "new", "public", "private", "protected", "final", "static", "class", "record", "interface", "enum", "void", "return",
    "import", "package", "implements", "extends", "this", "null", "true", "false", "var", "throw", "throws", "if",
];

/// Where a tree line's item starts, after branches such as `│  ├─ `; None for other lines.
fn tree_branch(text: &str) -> Option<usize> {
    let end = text.find(|c: char| !matches!(c, '│' | '├' | '└' | '─' | ' ')).unwrap_or(text.len());
    let branches = &text[..end];
    (branches.contains('├') || branches.contains('└')).then_some(end).filter(|&e| e < text.len())
}

/// `Next:`, `Package:`, `New dependencies:`: a short capitalised label and a colon at the start.
fn label(text: &str) -> Option<(&str, &str)> {
    let colon = text.find(':')?;
    let (label, after) = (&text[..colon], &text[colon + 1..]);
    let short = label.len() <= 24 && label.split(' ').count() <= 3;
    let shaped = label.starts_with(|c: char| c.is_ascii_uppercase()) && label.chars().all(|c| c.is_ascii_alphabetic() || c == ' ');
    (short && shaped && (after.is_empty() || after.starts_with(' '))).then_some((label, after))
}

fn is_path(token: &str) -> bool {
    const EXTENSIONS: [&str; 17] = [
        ".java", ".kts", ".yml", ".yaml", ".json", ".sql", ".md", ".ts", ".js", ".proto", ".env", ".example", ".jte",
        ".html", ".toml", ".xml", ".gradle",
    ];
    if token.len() < 3 || token.contains("://") || token.chars().any(|c| c == '`' || c.is_whitespace()) {
        return false;
    }
    let rooted = ["/", "./", "../", "~/"].iter().any(|p| token.starts_with(p)) && token[1..].chars().any(char::is_alphanumeric);
    rooted
        || EXTENSIONS.iter().any(|e| token.ends_with(e))
        || (token.contains('/') && token.contains('.'))
        || (token.ends_with('/') && token.len() > 2)
}

fn looks_like_java(code: &str) -> bool {
    code.contains('(') || code.ends_with(';') || code.starts_with('@') || code.starts_with("new ")
}

#[cfg(test)]
mod tests {
    use super::*;

    const DARK: Painter = Painter { theme: Theme::Dark, depth: Depth::True };

    fn strip(text: &str) -> String {
        let mut out = String::new();
        let mut chars = text.chars().peekable();
        while let Some(c) = chars.next() {
            if c == '\x1b' {
                for d in chars.by_ref() {
                    if d == 'm' {
                        break;
                    }
                }
            } else {
                out.push(c);
            }
        }
        out
    }

    #[test]
    fn a_tree_paints_its_branches_modules_and_labels() {
        let module = DARK.line("│  ├─ ProductsModule (see above)");
        assert_eq!(strip(&module), "│  ├─ ProductsModule (see above)", "the words are kept");
        assert!(module.contains("\x1b[1;38;2;80;250;123mProductsModule\x1b[0m"), "{module:?}");
        let row = DARK.line("│  └─ providers    Db, Redis");
        assert_eq!(strip(&row), "│  └─ providers    Db, Redis");
        assert!(row.contains("\x1b[3;") && row.contains("providers\x1b[0m"), "the label is purple and italic: {row:?}");
        assert_eq!(DARK.line("plain words"), "plain words");
    }

    #[test]
    fn colour_follows_the_flag_then_the_environment_then_the_terminal() {
        let none = |_: &str| None;
        assert!(decide(When::Auto, true, &none));
        assert!(!decide(When::Auto, false, &none), "pipes and files stay plain");
        assert!(decide(When::Always, false, &none));
        assert!(!decide(When::Never, true, &none));
        let no_color = |n: &str| (n == "NO_COLOR").then(|| "1".to_string());
        assert!(!decide(When::Auto, true, &no_color));
        assert!(decide(When::Always, true, &no_color), "--color always wins over NO_COLOR");
        let forced = |n: &str| (n == "CLICOLOR_FORCE").then(|| "1".to_string());
        assert!(decide(When::Auto, false, &forced));
        let dumb = |n: &str| (n == "TERM").then(|| "dumb".to_string());
        assert!(!decide(When::Auto, true, &dumb));
    }

    #[test]
    fn painting_only_adds_colour_and_status_symbols() {
        let text = "Updated build.gradle.kts\nKept testImplementation(\"x\") (already in build.gradle.kts)\nNext: Write an event with `marlin g event order-placed`.\nRun `marlin add docker` to add kafka.";
        let painted = paint(text, &DARK);
        assert_eq!(
            strip(&painted),
            "✓ Updated build.gradle.kts\n· Kept testImplementation(\"x\") (already in build.gradle.kts)\nNext: Write an event with marlin g event order-placed.\nRun marlin add docker to add kafka."
        );
        assert!(painted.contains("\x1b[38;2;80;250;123m✓"), "{painted:?}");
        assert!(painted.contains("\x1b[38;2;255;121;198mbuild.gradle.kts"), "file names in pink: {painted:?}");
        assert!(painted.contains("\x1b[1;3;38;2;189;147;249mNext:"), "labels in bold purple italic: {painted:?}");
        assert!(painted.contains("\x1b[38;2;80;250;123mmarlin\x1b[0m \x1b[38;2;80;250;123mg\x1b[0m"), "{painted:?}");
        assert!(painted.contains("\x1b[38;2;255;121;198morder-placed"), "arguments in pink: {painted:?}");
    }

    #[test]
    fn errors_warnings_and_next_steps_get_their_symbols() {
        let painted = paint("  error: PaymentsClient.list calls GET /items.\nwarning: slow\n  cd marlin-demo\n  marlin dev   # then open /docs", &DARK);
        let plain = strip(&painted);
        assert!(plain.starts_with("  ✗ error: PaymentsClient.list"), "{plain}");
        assert!(plain.contains("\n! warning: slow"), "{plain}");
        assert!(plain.contains("\n  cd marlin-demo\n  marlin dev   # then open /docs"), "{plain}");
        assert!(painted.contains("\x1b[38;2;80;250;123mcd"), "{painted:?}");
    }

    #[test]
    fn java_in_backticks_is_highlighted_like_the_docs() {
        let painted = DARK.inline("Publish with `events.publish(new OrderPlaced(\"id\"));`");
        assert_eq!(strip(&painted), "Publish with events.publish(new OrderPlaced(\"id\"));");
        assert!(painted.contains("\x1b[38;2;80;250;123mpublish"), "methods green: {painted:?}");
        assert!(painted.contains("\x1b[3;38;2;189;147;249mnew"), "keywords purple italic: {painted:?}");
        assert!(painted.contains("\x1b[38;2;255;121;198m\"id\""), "strings pink: {painted:?}");
        assert!(!painted.contains("mOrderPlaced") && painted.contains(" OrderPlaced("), "types stay plain: {painted:?}");
    }

    #[test]
    fn labels_and_paths_are_recognised_narrowly() {
        assert_eq!(label("Next: do it"), Some(("Next", " do it")));
        assert_eq!(label("  Package:   com.acme".trim_start()), Some(("Package", "   com.acme")));
        assert_eq!(label("Code that still uses mongo, which won't compile until you change it:"), None);
        assert_eq!(label("http://localhost:8080"), None);
        assert!(is_path("src/main/resources/application.yml") && is_path("AGENTS.md") && is_path("kafka/"));
        assert!(is_path("/private/tmp/shop") && is_path("~/shop") && is_path("/docs") && !is_path("/"));
        assert!(!is_path("and/or") && !is_path("https://x.dev/a.md") && !is_path("e.g"));
    }

    #[test]
    fn themes_come_from_colorfgbg_or_the_terminals_answer() {
        assert_eq!(from_colorfgbg("0;15"), Some(Theme::Light));
        assert_eq!(from_colorfgbg("15;default;0"), Some(Theme::Dark));
        assert_eq!(parse_osc11("\x1b]11;rgb:ffff/ffff/ffff\x07"), Some((255, 255, 255)));
        assert_eq!(parse_osc11("\x1b]11;rgb:28/2a/36\x1b\\"), Some((0x28, 0x2a, 0x36)));
        assert_eq!(from_rgb((0x28, 0x2a, 0x36)), Theme::Dark);
        assert_eq!(from_rgb((0xf6, 0xf8, 0xfa)), Theme::Light);
        assert_eq!(parse_osc11("nothing"), None);
    }

    #[test]
    fn depth_falls_back_to_256_and_16_colours() {
        let env = |pairs: &'static [(&'static str, &'static str)]| move |n: &str| pairs.iter().find(|(k, _)| *k == n).map(|(_, v)| v.to_string());
        assert_eq!(depth(&env(&[("COLORTERM", "truecolor")])), Depth::True);
        assert_eq!(depth(&env(&[("TERM", "xterm-256color")])), Depth::Ansi256);
        assert_eq!(depth(&env(&[("TERM", "xterm")])), Depth::Ansi16);
        assert_eq!(nearest_256((0x50, 0xFA, 0x7B)), 84);
        assert_eq!(nearest_256((0, 0, 0)), 16);
        let sixteen = Painter { theme: Theme::Light, depth: Depth::Ansi16 };
        assert!(paint("Updated a.java", &sixteen).contains("\x1b[32m✓"));
    }
}
