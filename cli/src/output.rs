//! Command results: every inspection command produces JSON for agents and text for people.
//! The text is painted (see `style`) only when it goes to a terminal that takes colour.

use serde_json::Value;

pub struct Output {
    pub json: Value,
    pub text: String,
    /// Printed like any result, but the command exits with status 1 (a check that found problems).
    pub failed: bool,
}

impl Output {
    pub fn new(json: Value, text: impl Into<String>) -> Self {
        Self { json, text: text.into(), failed: false }
    }

    pub fn failing(mut self) -> Self {
        self.failed = true;
        self
    }

    pub fn print(&self, as_json: bool) {
        if as_json {
            println!("{}", serde_json::to_string_pretty(&self.json).unwrap_or_default());
        } else if !self.text.is_empty() {
            crate::style::print_out(self.text.trim_end());
        }
    }
}
