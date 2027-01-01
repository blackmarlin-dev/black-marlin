//! Single-key commands while `marlin dev` runs: r restarts, o opens the Dev UI, and so on.
//!
//! On macOS and Linux the terminal goes into cbreak mode through `stty`: keys arrive one at a
//! time and aren't echoed, but output processing stays on, so the app's logs print as usual. Signal
//! keys are off too, so Ctrl+C arrives as a key and marlin stops the app gracefully and puts the
//! terminal back. Elsewhere, type the key and press Enter.

use std::io::{IsTerminal, Read};
use std::process::{Command, Stdio};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError};
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Key {
    Restart,
    OpenDevUi,
    OpenDocs,
    Clear,
    Help,
    Quit,
}

/// What a byte typed at the terminal asks for, if anything.
pub fn key(byte: u8) -> Option<Key> {
    match byte {
        b'r' | b'R' => Some(Key::Restart),
        b'o' | b'O' => Some(Key::OpenDevUi),
        b'd' | b'D' => Some(Key::OpenDocs),
        b'c' | b'C' => Some(Key::Clear),
        b'h' | b'H' | b'?' => Some(Key::Help),
        // q, Ctrl+C, Ctrl+D
        b'q' | b'Q' | 0x03 | 0x04 => Some(Key::Quit),
        _ => None,
    }
}

/// Which keys are worth listing: `o` and `d` only when the app serves those pages.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Shown {
    pub dev_ui: bool,
    pub docs: bool,
    /// Keys need Enter after them (no cbreak mode on this platform).
    pub line_mode: bool,
    /// Several services run together: r restarts them all and o lists their Dev UIs.
    pub workspace: bool,
}

impl Shown {
    fn rows(&self) -> Vec<(&'static str, &'static str, &'static str)> {
        let mut rows = Vec::new();
        if self.workspace {
            rows.push(("r", "rebuild and restart every service", "restart"));
            rows.push(("o", "list each service's Dev UI", "Dev UIs"));
        } else {
            rows.push(("r", "rebuild and restart", "restart"));
            if self.dev_ui {
                rows.push(("o", "open the Dev UI", "Dev UI"));
            }
            if self.docs {
                rows.push(("d", "open the API docs (Swagger UI)", "docs"));
            }
        }
        rows.push(("c", "clear the screen", "clear"));
        rows.push(("h", "show these keys", "keys"));
        rows.push(("q", "stop and quit (Ctrl+C does the same)", "quit"));
        rows
    }
}

fn bold(text: &str, color: bool) -> String {
    if color { format!("\x1b[1m{text}\x1b[0m") } else { text.to_string() }
}

fn dim(text: &str, color: bool) -> String {
    if color { format!("\x1b[2m{text}\x1b[0m") } else { text.to_string() }
}

/// The key commands, one to a line, under the app's banner and when h is pressed.
pub fn block(shown: &Shown, color: bool) -> String {
    let heading = if shown.line_mode { "Type a key and press Enter" } else { "Press a key" };
    let mut out = format!("  {}\n", dim(heading, color));
    for (key, what, _) in shown.rows() {
        out.push_str(&format!("    {}  {what}\n", bold(key, color)));
    }
    out
}

/// The keys on one line, under the banner after a restart.
pub fn summary(shown: &Shown, color: bool) -> String {
    let dot = dim(" · ", color);
    let keys: Vec<String> =
        shown.rows().into_iter().map(|(key, _, short)| format!("{} {}", bold(key, color), dim(short, color))).collect();
    format!("  {}\n", keys.join(&dot))
}

/// Keys typed at the terminal, while it's in the mode that delivers them; dropping this puts the
/// terminal back.
pub struct Keys {
    rx: Receiver<Key>,
    restore: Option<String>,
    /// Whether keys need Enter after them (no cbreak mode on this platform).
    pub line_mode: bool,
}

impl Keys {
    /// Starts reading keys, or None when stdin isn't a terminal (CI, a pipe, an IDE task).
    pub fn listen() -> Option<Keys> {
        if !std::io::stdin().is_terminal() {
            return None;
        }
        let restore = cbreak();
        let line_mode = restore.is_none();
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            let mut stdin = std::io::stdin();
            let mut byte = [0u8; 1];
            while let Ok(1) = stdin.read(&mut byte) {
                if let Some(k) = key(byte[0]) {
                    if tx.send(k).is_err() {
                        return;
                    }
                }
            }
            // End of input: stdin closed, so there will be no more keys.
        });
        Some(Keys { rx, restore, line_mode })
    }

    /// The next key, or None after `timeout`. A closed stdin reads as no key.
    pub fn next(&self, timeout: Duration) -> Option<Key> {
        match self.rx.recv_timeout(timeout) {
            Ok(k) => Some(k),
            Err(RecvTimeoutError::Timeout) => None,
            Err(RecvTimeoutError::Disconnected) => {
                std::thread::sleep(timeout);
                None
            }
        }
    }

    /// A key typed without waiting, if any.
    pub fn poll(&self) -> Option<Key> {
        self.rx.try_recv().ok()
    }
}

impl Drop for Keys {
    fn drop(&mut self) {
        if let Some(saved) = &self.restore {
            let _ = Command::new("stty").arg(saved).stdin(Stdio::inherit()).status();
        }
    }
}

/// Puts the terminal in cbreak mode and returns its previous settings, or None when that isn't
/// possible here.
fn cbreak() -> Option<String> {
    if !cfg!(unix) {
        return None;
    }
    let saved = Command::new("stty").arg("-g").stdin(Stdio::inherit()).stderr(Stdio::null()).output().ok()?;
    if !saved.status.success() {
        return None;
    }
    let saved = String::from_utf8(saved.stdout).ok()?.trim().to_string();
    let set = Command::new("stty")
        .args(["-icanon", "-echo", "-isig", "min", "1", "time", "0"])
        .stdin(Stdio::inherit())
        .stderr(Stdio::null())
        .status()
        .ok()?;
    set.success().then_some(saved)
}

/// Opens `url` in the default browser; false when there's no way to here.
pub fn open(url: &str) -> bool {
    let mut cmd = if cfg!(target_os = "macos") {
        Command::new("open")
    } else if cfg!(windows) {
        let mut c = Command::new("cmd");
        c.args(["/C", "start", ""]);
        c
    } else {
        Command::new("xdg-open")
    };
    cmd.arg(url).stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
    cmd.status().is_ok_and(|s| s.success())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keys_map_to_commands_and_others_are_ignored() {
        assert_eq!(key(b'r'), Some(Key::Restart));
        assert_eq!(key(b'R'), Some(Key::Restart));
        assert_eq!(key(b'o'), Some(Key::OpenDevUi));
        assert_eq!(key(b'd'), Some(Key::OpenDocs));
        assert_eq!(key(b'c'), Some(Key::Clear));
        assert_eq!(key(b'?'), Some(Key::Help));
        assert_eq!(key(0x03), Some(Key::Quit), "Ctrl+C quits gracefully");
        assert_eq!(key(b'q'), Some(Key::Quit));
        assert_eq!(key(b'\n'), None);
        assert_eq!(key(b'x'), None);
    }

    #[test]
    fn the_key_block_lists_only_the_pages_the_app_serves() {
        let shown = Shown { dev_ui: true, docs: false, line_mode: false, workspace: false };
        assert_eq!(
            block(&shown, false),
            "  Press a key\n    r  rebuild and restart\n    o  open the Dev UI\n    c  clear the screen\n    h  show these keys\n    q  stop and quit (Ctrl+C does the same)\n"
        );
        assert_eq!(summary(&shown, false), "  r restart · o Dev UI · c clear · h keys · q quit\n");
        let typed = Shown { dev_ui: false, docs: true, line_mode: true, workspace: false };
        assert!(block(&typed, false).starts_with("  Type a key and press Enter\n    r  rebuild and restart\n    d  open the API docs"));
        let workspace = Shown { dev_ui: true, docs: true, line_mode: false, workspace: true };
        assert!(block(&workspace, false).contains("r  rebuild and restart every service\n    o  list each service's Dev UI\n    c"));
        assert!(block(&shown, true).contains("\x1b[1mr\x1b[0m  rebuild"), "keys are bold in colour");
    }
}
