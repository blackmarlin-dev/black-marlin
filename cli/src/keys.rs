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

pub const HELP: &str = "  r  rebuild and restart now
  o  open the Dev UI
  d  open the API docs (Swagger UI)
  c  clear the screen
  h  show these keys
  q  stop the app and quit (Ctrl+C does the same)";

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
}
