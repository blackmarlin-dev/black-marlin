//! `marlin ops profile`: records a profile on a running app through its ops routes, downloads the
//! `.jfr` file and prints the hottest methods.
//!
//! The requests go through `curl`, so the CLI needs no TLS library. The token is passed to curl on
//! stdin (`--config -`), never on its command line, where other users of the machine could see it.

use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use anyhow::{anyhow, bail, Context, Result};
use serde_json::{json, Value};

use crate::output::Output;
use crate::project::Project;

/// The most the app records at once (OpsProfiler.MAX_SECONDS).
const MAX_SECONDS: u32 = 120;

pub struct ProfileArgs<'a> {
    pub url: &'a str,
    pub seconds: u32,
    pub out: Option<&'a Path>,
    pub profile: &'a str,
}

/// `marlin ops profile --url <app> --seconds 30 [--out file] [--profile prod]`.
pub fn profile(project: Option<&Project>, args: &ProfileArgs) -> Result<Output> {
    if !(1..=MAX_SECONDS).contains(&args.seconds) {
        bail!("--seconds is {}; use 1 to {MAX_SECONDS}.", args.seconds);
    }
    let base = base_url(args.url)?;
    let token = token(project, args.profile)?;

    eprintln!("Recording {} s on {base} ...", args.seconds);
    let (status, body) = curl(&token, "POST", &format!("{base}/_marlin/ops/api/profile?seconds={}", args.seconds), None)?;
    let started = expect_json(status, &body, 202, &base)?;
    let id = started["id"].as_str().ok_or_else(|| anyhow!("the app answered without a profile id: {body}"))?.to_string();

    let deadline = Instant::now() + Duration::from_secs(u64::from(args.seconds) + 120);
    let finished = loop {
        std::thread::sleep(Duration::from_secs(2));
        let (status, body) = curl(&token, "GET", &format!("{base}/_marlin/ops/api/profiles"), None)?;
        let list = expect_json(status, &body, 200, &base)?;
        let this = list["profiles"].as_array().and_then(|ps| ps.iter().find(|p| p["id"] == id.as_str())).cloned();
        match this {
            Some(p) if p["state"] == "done" => break p,
            Some(p) if p["state"] == "failed" => {
                bail!("The profile failed on the app: {}", p["error"].as_str().unwrap_or("no reason given"))
            }
            Some(_) => {}
            None => bail!("Profile {id} is gone from the app. It keeps the last 3, until it restarts; run this again."),
        }
        if Instant::now() > deadline {
            bail!("Profile {id} hasn't finished after {} s. Check the app's log, or open /_marlin/ops#diagnose.", args.seconds + 120);
        }
    };

    let out: PathBuf = match args.out {
        Some(p) => p.to_path_buf(),
        None => PathBuf::from(format!("profile-{id}.jfr")),
    };
    let (status, body) = curl(&token, "GET", &format!("{base}/_marlin/ops/api/profile/file?id={id}"), Some(&out))?;
    if status != 200 {
        let _ = std::fs::remove_file(&out);
        bail!("Downloading profile {id} answered {status}: {}", body.trim());
    }

    let mut text = format!("Saved {} ({} samples). Open it in JDK Mission Control or IntelliJ.\n", out.display(),
        finished["samples"].as_u64().unwrap_or(0));
    let hottest = finished["hottest"].as_array().cloned().unwrap_or_default();
    if hottest.is_empty() {
        text.push_str("No CPU samples: the app was idle while recording. Profile while it's under load.\n");
    } else {
        text.push_str("\nHottest methods (own time):\n");
        for row in hottest.iter().take(10) {
            text.push_str(&format!("  {:>5.1}%  {}\n", row["selfShare"].as_f64().unwrap_or(0.0) * 100.0,
                row["method"].as_str().unwrap_or("?")));
        }
    }
    Ok(Output::new(json!({ "id": id, "file": out.display().to_string(), "profile": finished }), text))
}

/// `http://host:port` with no trailing slash; a bare host gets `http://`.
fn base_url(url: &str) -> Result<String> {
    let url = url.trim().trim_end_matches('/');
    let url = if url.contains("://") { url.to_string() } else { format!("http://{url}") };
    if !(url.starts_with("http://") || url.starts_with("https://")) {
        bail!("--url {url} isn't http:// or https://. Pass the app's address, such as https://orders.example.com.");
    }
    if url.chars().any(|c| c.is_whitespace() || c == '"') {
        bail!("--url has spaces or quotes. Pass the app's address, such as http://localhost:8080.");
    }
    Ok(url)
}

/// The ops token: MARLIN_OPS_TOKEN, then the project's .env, then the profile's encrypted secrets.
fn token(project: Option<&Project>, profile: &str) -> Result<String> {
    let found = std::env::var("MARLIN_OPS_TOKEN").ok().filter(|t| !t.trim().is_empty());
    let found = match (found, project) {
        (Some(t), _) => Some(t),
        (None, Some(p)) => match dotenv(&p.root.join(".env"), "MARLIN_OPS_TOKEN") {
            Some(t) => Some(t),
            None => crate::secrets::value(p, "marlin.ops.token", profile)?,
        },
        (None, None) => None,
    };
    let Some(token) = found.map(|t| t.trim().to_string()) else {
        bail!(
            "No ops token. Set MARLIN_OPS_TOKEN to the app's marlin.ops.token, or run this in the project after \
             `marlin secrets set marlin.ops.token --generate --profile {profile}`."
        );
    };
    if token.contains(['\n', '\r']) {
        bail!("The ops token has a line break. Set MARLIN_OPS_TOKEN to the token alone.");
    }
    Ok(token)
}

/// One value from a KEY=value file, as the app reads .env.
fn dotenv(path: &Path, key: &str) -> Option<String> {
    let text = std::fs::read_to_string(path).ok()?;
    text.lines().rev().find_map(|line| {
        let line = line.trim();
        let line = line.strip_prefix("export ").unwrap_or(line);
        let (k, v) = line.split_once('=')?;
        if k.trim() != key {
            return None;
        }
        let v = v.trim();
        let v = v.strip_prefix('"').and_then(|x| x.strip_suffix('"'))
            .or_else(|| v.strip_prefix('\'').and_then(|x| x.strip_suffix('\'')))
            .unwrap_or(v);
        (!v.is_empty()).then(|| v.to_string())
    })
}

/// Runs curl with the token in a config on stdin. Returns the status and the body (empty when it
/// went to `out`).
fn curl(token: &str, method: &str, url: &str, out: Option<&Path>) -> Result<(u16, String)> {
    let mut cmd = Command::new("curl");
    cmd.args(["--silent", "--show-error", "--config", "-", "--request", method, "--max-time", "60", "--write-out", "\n%{http_code}"]);
    if let Some(out) = out {
        cmd.arg("--output").arg(out);
    }
    cmd.arg("--url").arg(url);
    cmd.stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped());
    let mut child = cmd.spawn().map_err(|e| {
        if e.kind() == std::io::ErrorKind::NotFound {
            anyhow!("marlin ops uses curl, which isn't on PATH. Install curl and run this again.")
        } else {
            anyhow!("couldn't run curl: {e}")
        }
    })?;
    let escaped = token.replace('\\', "\\\\").replace('"', "\\\"");
    child
        .stdin
        .take()
        .context("curl's stdin")?
        .write_all(format!("header = \"Authorization: Bearer {escaped}\"\n").as_bytes())?;
    let done = child.wait_with_output()?;
    let stdout = String::from_utf8_lossy(&done.stdout).to_string();
    if !done.status.success() {
        bail!("Couldn't reach {url}: {}. Check --url and that the app is running.", String::from_utf8_lossy(&done.stderr).trim());
    }
    let (body, code) = stdout.rsplit_once('\n').unwrap_or(("", stdout.as_str()));
    let status: u16 = code.trim().parse().map_err(|_| anyhow!("curl gave no status for {url}"))?;
    Ok((status, body.to_string()))
}

/// The body as JSON when the status is the expected one; otherwise the error, with its fix.
fn expect_json(status: u16, body: &str, expected: u16, base: &str) -> Result<Value> {
    let parsed: Option<Value> = serde_json::from_str(body).ok();
    let message = parsed.as_ref().and_then(|v| v["message"].as_str().or(v["detail"].as_str()).map(str::to_string))
        .unwrap_or_else(|| body.trim().chars().take(300).collect());
    match status {
        s if s == expected => parsed.ok_or_else(|| anyhow!("{base} answered {s} but not with JSON: {message}")),
        401 => bail!("{base} refused the token (401). Use the app's marlin.ops.token: MARLIN_OPS_TOKEN, .env or --profile."),
        403 => bail!("{base} answered 403: {message}"),
        404 => bail!("{base} has no ops routes (404). Add marlin-ops (`marlin add ops`) and set marlin.ops.enabled: true."),
        409 => bail!("{base} is already recording a profile. Wait for it to finish, then run this again."),
        501 => bail!("{base} can't record profiles: {message}"),
        s => bail!("{base} answered {s}: {message}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn urls_get_a_scheme_and_lose_the_trailing_slash() {
        assert_eq!(base_url("localhost:8080/").unwrap(), "http://localhost:8080");
        assert_eq!(base_url("https://orders.example.com").unwrap(), "https://orders.example.com");
        assert!(base_url("ftp://x").is_err());
        assert!(base_url("http://a b").is_err());
    }

    #[test]
    fn dotenv_reads_the_last_value_without_quotes() {
        let dir = std::env::temp_dir().join(format!("marlin-ops-env-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let file = dir.join(".env");
        std::fs::write(&file, "# ops\nMARLIN_OPS_TOKEN=first\nexport MARLIN_OPS_TOKEN=\"second-token\"\nOTHER=x\n").unwrap();
        assert_eq!(dotenv(&file, "MARLIN_OPS_TOKEN").as_deref(), Some("second-token"));
        std::fs::write(&file, "MARLIN_OPS_TOKEN=\n").unwrap();
        assert_eq!(dotenv(&file, "MARLIN_OPS_TOKEN"), None);
        std::fs::remove_dir_all(&dir).unwrap();
    }

    #[test]
    fn errors_name_the_fix() {
        let e = expect_json(404, "", 200, "http://app").unwrap_err().to_string();
        assert!(e.contains("marlin add ops"), "{e}");
        let e = expect_json(401, "{\"message\":\"no\"}", 200, "http://app").unwrap_err().to_string();
        assert!(e.contains("MARLIN_OPS_TOKEN"), "{e}");
        assert_eq!(expect_json(202, "{\"id\":\"a\"}", 202, "http://app").unwrap()["id"], "a");
    }
}
