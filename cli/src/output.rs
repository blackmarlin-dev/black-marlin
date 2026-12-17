//! Command results: every inspection command produces JSON for agents and text for people.

use serde_json::Value;

pub struct Output {
    pub json: Value,
    pub text: String,
}

impl Output {
    pub fn new(json: Value, text: impl Into<String>) -> Self {
        Self { json, text: text.into() }
    }

    pub fn print(&self, as_json: bool) {
        if as_json {
            println!("{}", serde_json::to_string_pretty(&self.json).unwrap_or_default());
        } else if !self.text.is_empty() {
            println!("{}", self.text.trim_end());
        }
    }
}
