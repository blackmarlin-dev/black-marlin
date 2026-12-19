//! `marlin secrets`: values encrypted with age in `src/main/resources/secrets-<profile>.yml`
//! (ADR 0024, C3). Key names stay readable so diffs show what changed; values need the
//! profile's private key, which the app reads from `MARLIN_SECRETS_KEY` or, locally,
//! `.marlin/keys/<profile>.key`.
//!
//! Keys are classic X25519 age keys, the kind jagged (the Java side) reads; age 0.13 marks them
//! legacy in favour of post-quantum keys, which marlin-secrets can't decrypt yet.
#![allow(deprecated)]

use std::collections::BTreeMap;
use std::io::{BufRead, IsTerminal, Read, Write};
use std::path::{Path, PathBuf};
use std::str::FromStr;

use age::secrecy::ExposeSecret;
use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::output::Output;
use crate::project::Project;

const ARMOR: &str = "-----BEGIN AGE ENCRYPTED FILE-----";

/// A secrets file: public keys, and each key's armored value, sorted so diffs stay small.
#[derive(Debug, Default, PartialEq)]
struct SecretsFile {
    recipients: Vec<String>,
    secrets: BTreeMap<String, String>,
}

impl SecretsFile {
    /// Reads the format `render` writes (and hand edits that keep it).
    fn parse(text: &str, name: &str) -> Result<SecretsFile> {
        let wrong = |line: &str| {
            anyhow::anyhow!(
                "{name} isn't in the format marlin secrets writes (at `{}`). Restore it from git, or move it away and run \
                 `marlin secrets init` again.",
                line.trim()
            )
        };
        let mut file = SecretsFile::default();
        let mut section = "";
        let mut current: Option<(String, String)> = None;
        for line in text.lines() {
            if let Some((key, value)) = current.as_mut() {
                if line.starts_with("    ") {
                    value.push_str(line.trim());
                    value.push('\n');
                    continue;
                }
                file.secrets.insert(std::mem::take(key), std::mem::take(value));
                current = None;
            }
            let trimmed = line.trim();
            if trimmed.is_empty() || trimmed.starts_with('#') {
                continue;
            }
            if !line.starts_with(' ') {
                section = match trimmed {
                    "recipients:" | "recipients: []" => "recipients",
                    "secrets:" | "secrets: {}" => "secrets",
                    _ => return Err(wrong(line)),
                };
                continue;
            }
            match section {
                "recipients" => match trimmed.strip_prefix("- ") {
                    Some(r) => file.recipients.push(r.trim().to_string()),
                    None => return Err(wrong(line)),
                },
                "secrets" => match trimmed.strip_suffix(": |").or_else(|| trimmed.strip_suffix(": |-")) {
                    Some(key) if line.starts_with("  ") && !line.starts_with("   ") => {
                        current = Some((key.trim().to_string(), String::new()))
                    }
                    _ => return Err(wrong(line)),
                },
                _ => return Err(wrong(line)),
            }
        }
        if let Some((key, value)) = current {
            file.secrets.insert(key, value);
        }
        for (key, value) in &file.secrets {
            if !value.starts_with(ARMOR) {
                bail!("{name}: {key} isn't encrypted. Remove it from the file, then add it with `marlin secrets set {key}`.");
            }
        }
        Ok(file)
    }

    fn render(&self, profile: &str) -> String {
        let mut out = format!(
            "# Secrets for the {profile} profile, encrypted with age (https://age-encryption.org).\n\
             # Reading them needs the {profile} private key: MARLIN_SECRETS_KEY where the app runs,\n\
             # .marlin/keys/{profile}.key on your machine. Change one with:\n\
             #   marlin secrets set <key> --profile {profile}\n\
             recipients:\n"
        );
        for r in &self.recipients {
            out.push_str(&format!("  - {r}\n"));
        }
        if self.secrets.is_empty() {
            out.push_str("secrets: {}\n");
            return out;
        }
        out.push_str("secrets:\n");
        for (key, value) in &self.secrets {
            out.push_str(&format!("  {key}: |\n"));
            for line in value.lines() {
                out.push_str(&format!("    {line}\n"));
            }
        }
        out
    }
}

fn check_profile(profile: &str) -> Result<()> {
    if profile.is_empty() || !profile.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-') {
        bail!("'{profile}' isn't a profile name. Use lowercase letters, digits and dashes, such as prod.");
    }
    Ok(())
}

fn check_key(key: &str) -> Result<()> {
    let ok = key.contains('.')
        && key.split('.').all(|part| {
            !part.is_empty() && part.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-')
        });
    if !ok {
        bail!("'{key}' isn't a config key. Write it as the YAML key would be, lowercase with dots, such as payments.api-key.");
    }
    Ok(())
}

fn file_path(project: &Project, profile: &str) -> PathBuf {
    project.resources().join(format!("secrets-{profile}.yml"))
}

fn key_path(project: &Project, profile: &str) -> PathBuf {
    project.root.join(".marlin").join("keys").join(format!("{profile}.key"))
}

fn read_file(project: &Project, profile: &str) -> Result<Option<SecretsFile>> {
    let path = file_path(project, profile);
    if !path.exists() {
        return Ok(None);
    }
    let text = std::fs::read_to_string(&path).with_context(|| format!("reading {}", path.display()))?;
    SecretsFile::parse(&text, &project.relative(&path)).map(Some)
}

fn require_file(project: &Project, profile: &str) -> Result<SecretsFile> {
    match read_file(project, profile)? {
        Some(file) if !file.recipients.is_empty() => Ok(file),
        Some(_) => bail!(
            "{} has no recipients, so nothing could decrypt a value. Run `marlin secrets init --profile {profile}`.",
            project.relative(&file_path(project, profile))
        ),
        None => bail!(
            "There's no {} yet. Run `marlin secrets init --profile {profile}` first.",
            project.relative(&file_path(project, profile))
        ),
    }
}

fn write_file(project: &Project, profile: &str, file: &SecretsFile) -> Result<()> {
    let path = file_path(project, profile);
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    std::fs::write(&path, file.render(profile)).with_context(|| format!("writing {}", path.display()))
}

fn recipients(file: &SecretsFile, name: &str) -> Result<Vec<age::x25519::Recipient>> {
    file.recipients
        .iter()
        .map(|r| {
            age::x25519::Recipient::from_str(r)
                .map_err(|e| anyhow::anyhow!("{name} lists '{r}', which isn't an age public key ({e}). Fix or remove it."))
        })
        .collect()
}

fn encrypt(value: &str, recipients: &[age::x25519::Recipient]) -> Result<String> {
    let encryptor = age::Encryptor::with_recipients(recipients.iter().map(|r| r as &dyn age::Recipient))
        .context("encrypting the value")?;
    let mut out = Vec::new();
    let armored = age::armor::ArmoredWriter::wrap_output(&mut out, age::armor::Format::AsciiArmor)?;
    let mut writer = encryptor.wrap_output(armored)?;
    writer.write_all(value.as_bytes())?;
    writer.finish()?.finish()?;
    // The armor writer uses the platform's line ending; files are LF everywhere, so they diff alike.
    Ok(String::from_utf8(out).expect("armored output is ASCII").replace("\r\n", "\n"))
}

fn decrypt(armored: &str, identities: &[age::x25519::Identity]) -> Result<String> {
    let decryptor = age::Decryptor::new_buffered(age::armor::ArmoredReader::new(armored.as_bytes()))?;
    let mut reader = decryptor.decrypt(identities.iter().map(|i| i as &dyn age::Identity))?;
    let mut out = String::new();
    reader.read_to_string(&mut out)?;
    Ok(out)
}

/// The private keys this machine has for a profile: MARLIN_SECRETS_KEY, then the local key file.
fn identities(project: &Project, profile: &str) -> Result<Vec<age::x25519::Identity>> {
    let mut texts = Vec::new();
    if let Ok(text) = std::env::var("MARLIN_SECRETS_KEY") {
        texts.push(text);
    }
    if let Ok(text) = std::fs::read_to_string(key_path(project, profile)) {
        texts.push(text);
    }
    let found: Vec<_> = texts
        .iter()
        .flat_map(|t| t.lines())
        .map(str::trim)
        .filter(|l| l.starts_with("AGE-SECRET-KEY-1"))
        .filter_map(|l| age::x25519::Identity::from_str(l).ok())
        .collect();
    if found.is_empty() {
        bail!(
            "This needs the {profile} private key, to read the values already in the file. Set MARLIN_SECRETS_KEY, or put the \
             key in .marlin/keys/{profile}.key."
        );
    }
    Ok(found)
}

/// Adds `/.marlin/keys/` to .gitignore when it's missing.
fn ignore_keys(project: &Project) -> Result<bool> {
    let path = project.root.join(".gitignore");
    let text = std::fs::read_to_string(&path).unwrap_or_default();
    if text.lines().any(|l| matches!(l.trim(), "/.marlin/keys/" | ".marlin/keys/" | "/.marlin/" | ".marlin/")) {
        return Ok(false);
    }
    let before = if text.trim().is_empty() { String::new() } else { format!("{}\n\n", text.trim_end()) };
    std::fs::write(&path, format!("{before}# Private keys for secrets-<profile>.yml (marlin secrets init)\n/.marlin/keys/\n"))?;
    Ok(true)
}

fn write_key(path: &Path, identity: &age::x25519::Identity, profile: &str) -> Result<()> {
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir)?;
    }
    let text = format!(
        "# The {profile} key for secrets-{profile}.yml. Keep it out of git; give it to deployments as MARLIN_SECRETS_KEY.\n\
         # public key: {}\n{}\n",
        identity.to_public(),
        identity.to_string().expose_secret()
    );
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(path).with_context(|| format!("creating {}", path.display()))?;
    file.write_all(text.as_bytes())?;
    Ok(())
}

/// `marlin secrets init --profile p`: this machine's key for the profile, and the file if it's new.
pub fn init(project: &Project, profile: &str) -> Result<Output> {
    check_profile(profile)?;
    let key = key_path(project, profile);
    let name = project.relative(&file_path(project, profile));
    let mut written = Vec::new();
    let identity = if key.exists() {
        identities(project, profile)?.remove(0)
    } else {
        let identity = age::x25519::Identity::generate();
        write_key(&key, &identity, profile)?;
        written.push(project.relative(&key));
        identity
    };
    if ignore_keys(project)? {
        written.push(".gitignore".into());
    }
    let public = identity.to_public().to_string();
    let mut file = read_file(project, profile)?.unwrap_or_default();
    let created = !file_path(project, profile).exists();
    let mut text = String::new();
    if created || file.recipients.is_empty() {
        file.recipients.push(public.clone());
        write_file(project, profile, &file)?;
        written.push(name.clone());
        text.push_str(&format!(
            "Created {name} for the {profile} profile, encrypted for {public}.\n\
             The private key is in .marlin/keys/{profile}.key, which git ignores. Keep a copy in your password manager,\n\
             and give it to the {profile} deployment as the MARLIN_SECRETS_KEY secret.\n\
             Add a value with: marlin secrets set <key> --profile {profile}\n"
        ));
    } else if file.recipients.contains(&public) {
        text.push_str(&format!("{name} is already encrypted for this machine's {profile} key ({public}).\n"));
    } else {
        text.push_str(&format!(
            "Made a {profile} key for this machine: {public}\n\
             {name} already exists for other keys. Ask someone who can read it to run:\n  \
             marlin secrets add-recipient {public} --profile {profile}\n"
        ));
    }
    if !project.resources().join(format!("application-{profile}.yml")).exists() {
        text.push_str(&format!(
            "Note: there's no application-{profile}.yml; the app only starts with --profile={profile} once it exists.\n"
        ));
    }
    Ok(Output::new(json!({ "profile": profile, "file": name, "publicKey": public, "written": written }), text))
}

/// Reads the value: a hidden prompt on a terminal, otherwise stdin; never the command line,
/// which shell history keeps.
fn read_value(key: &str, profile: &str, from_file: Option<&Path>) -> Result<String> {
    let mut value = match from_file {
        Some(path) => std::fs::read_to_string(path).with_context(|| format!("reading {}", path.display()))?,
        None if std::io::stdin().is_terminal() => {
            eprint!("Value for {key} ({profile}, not shown): ");
            std::io::stderr().flush()?;
            let echo_off = std::process::Command::new("stty").arg("-echo").status().map(|s| s.success()).unwrap_or(false);
            let mut line = String::new();
            let read = std::io::stdin().lock().read_line(&mut line);
            if echo_off {
                let _ = std::process::Command::new("stty").arg("echo").status();
            }
            eprintln!();
            read?;
            line
        }
        None => {
            let mut text = String::new();
            std::io::stdin().read_to_string(&mut text)?;
            text
        }
    };
    if value.ends_with('\n') {
        value.pop();
        if value.ends_with('\r') {
            value.pop();
        }
    }
    if value.is_empty() {
        bail!("The value for {key} is empty. Type it at the prompt, pipe it in, or pass --from-file.");
    }
    Ok(value)
}

/// `marlin secrets set <key> --profile p`: encrypts a value into the file with the public keys only.
pub fn set(project: &Project, key: &str, profile: &str, from_file: Option<&Path>, generate: bool) -> Result<Output> {
    check_profile(profile)?;
    check_key(key)?;
    let mut file = require_file(project, profile)?;
    let name = project.relative(&file_path(project, profile));
    let recipients = recipients(&file, &name)?;
    let value = if generate { random_key()? } else { read_value(key, profile, from_file)? };
    let replaced = file.secrets.insert(key.to_string(), encrypt(&value, &recipients)?).is_some();
    write_file(project, profile, &file)?;
    let mut text = format!(
        "{} {key}{} in {name}, encrypted for {} key{}.\n",
        if replaced { "Changed" } else { "Added" },
        if generate { " (a new random key, not shown)" } else { "" },
        recipients.len(),
        if recipients.len() == 1 { "" } else { "s" }
    );
    if let Some(note) = unread(project, key) {
        text.push_str(&note);
    }
    Ok(Output::new(json!({ "profile": profile, "file": name, "key": key, "replaced": replaced }), text))
}

/// 32 random bytes from the operating system, in base64: an AES-256 or HMAC key.
fn random_key() -> Result<String> {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes).map_err(|e| anyhow::anyhow!("the operating system gave no random bytes: {e}"))?;
    Ok(base64(&bytes))
}

fn base64(bytes: &[u8]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let n = (u32::from(chunk[0]) << 16) | (u32::from(*chunk.get(1).unwrap_or(&0)) << 8) | u32::from(*chunk.get(2).unwrap_or(&0));
        for i in 0..4 {
            if i <= chunk.len() {
                out.push(ALPHABET[((n >> (18 - 6 * i)) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

/// A note when no @Config record reads the key, which usually means a typo.
fn unread(project: &Project, key: &str) -> Option<String> {
    // Framework settings such as marlin.data.encryption.keys.k1 aren't read by app records.
    if key.starts_with("marlin.") {
        return None;
    }
    let metadata = crate::metadata::load(project).ok()?;
    let records = crate::metadata::config_records(&metadata.value);
    if records.is_empty() || records.iter().any(|r| r.keys.iter().any(|k| k.covers(key))) {
        return None;
    }
    Some(format!(
        "Note: no @Config record reads {key}. Check the spelling, or read it with config.lookup(\"{key}\").\n"
    ))
}

/// `marlin secrets list --profile p`: the keys and who can read them; never values.
pub fn list(project: &Project, profile: &str) -> Result<Output> {
    check_profile(profile)?;
    let name = project.relative(&file_path(project, profile));
    let file = read_file(project, profile)?.unwrap_or_default();
    let mut text = format!("{name}: {} secret{}\n", file.secrets.len(), if file.secrets.len() == 1 { "" } else { "s" });
    for key in file.secrets.keys() {
        text.push_str(&format!("  {key}\n"));
    }
    text.push_str("Encrypted for:\n");
    for r in &file.recipients {
        text.push_str(&format!("  {r}\n"));
    }
    Ok(Output::new(
        json!({ "profile": profile, "file": name, "keys": file.secrets.keys().collect::<Vec<_>>(), "recipients": file.recipients }),
        text,
    ))
}

/// `marlin secrets remove <key> --profile p`.
pub fn remove(project: &Project, key: &str, profile: &str) -> Result<Output> {
    check_profile(profile)?;
    let mut file = require_file(project, profile)?;
    let name = project.relative(&file_path(project, profile));
    if file.secrets.remove(key).is_none() {
        bail!("{name} has no {key}. `marlin secrets list --profile {profile}` shows the keys it has.");
    }
    write_file(project, profile, &file)?;
    Ok(Output::new(json!({ "profile": profile, "file": name, "removed": key }), format!("Removed {key} from {name}.\n")))
}

/// `marlin secrets add-recipient <age1...> --profile p`: lets another key read every value.
pub fn add_recipient(project: &Project, recipient: &str, profile: &str) -> Result<Output> {
    check_profile(profile)?;
    let recipient = recipient.trim();
    age::x25519::Recipient::from_str(recipient).map_err(|e| {
        anyhow::anyhow!("'{recipient}' isn't an age public key ({e}). It starts with age1, as `marlin secrets init` prints.")
    })?;
    let mut file = require_file(project, profile)?;
    let name = project.relative(&file_path(project, profile));
    if file.recipients.iter().any(|r| r == recipient) {
        return Ok(Output::new(json!({ "profile": profile, "file": name, "added": false }), format!("{name} is already encrypted for {recipient}.\n")));
    }
    let identities = if file.secrets.is_empty() { Vec::new() } else { identities(project, profile)? };
    file.recipients.push(recipient.to_string());
    let all = recipients(&file, &name)?;
    for (key, value) in file.secrets.iter_mut() {
        let plain = decrypt(value, &identities)
            .with_context(|| format!("decrypting {key} with this machine's {profile} key"))?;
        *value = encrypt(&plain, &all)?;
    }
    write_file(project, profile, &file)?;
    Ok(Output::new(
        json!({ "profile": profile, "file": name, "added": true, "secrets": file.secrets.len() }),
        format!(
            "{recipient} can now read {name}: {} value{} encrypted again for {} keys.\n",
            file.secrets.len(),
            if file.secrets.len() == 1 { "" } else { "s" },
            all.len()
        ),
    ))
}

/// A secret's value, decrypted with this machine's key for the profile; None when the file has no
/// such key. Fails when the key is there but this machine can't read it.
pub fn value(project: &Project, key: &str, profile: &str) -> Result<Option<String>> {
    let Some(file) = read_file(project, profile)? else { return Ok(None) };
    let Some(armored) = file.secrets.get(key) else { return Ok(None) };
    decrypt(armored, &identities(project, profile)?).map(Some)
}

/// Whether `marlin secrets set --profile <profile>` would work: the file exists and has recipients.
pub fn ready(project: &Project, profile: &str) -> bool {
    matches!(read_file(project, profile), Ok(Some(f)) if !f.recipients.is_empty())
}

/// Keys set in a profile's secrets file, for `marlin config` and `marlin config check --strict`.
pub fn keys(project: &Project, profile: &str) -> Vec<String> {
    read_file(project, profile).ok().flatten().map(|f| f.secrets.into_keys().collect()).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_file_round_trips_and_values_decrypt_with_any_recipient() {
        let ops = age::x25519::Identity::generate();
        let ci = age::x25519::Identity::generate();
        let recipients = vec![ops.to_public(), ci.to_public()];
        let mut file = SecretsFile { recipients: recipients.iter().map(|r| r.to_string()).collect(), ..Default::default() };
        file.secrets.insert("payments.api-key".into(), encrypt("sk_live_1", &recipients).unwrap());
        file.secrets.insert("db.password".into(), encrypt("p@ss: |x", &recipients).unwrap());
        let text = file.render("prod");
        assert!(text.contains("  db.password: |\n    -----BEGIN AGE ENCRYPTED FILE-----\n"), "{text}");
        assert!(text.find("db.password").unwrap() < text.find("payments.api-key").unwrap(), "sorted for small diffs");
        let parsed = SecretsFile::parse(&text, "secrets-prod.yml").unwrap();
        assert_eq!(parsed, file);
        assert_eq!(decrypt(&parsed.secrets["payments.api-key"], &[ci]).unwrap(), "sk_live_1");
        assert_eq!(decrypt(&parsed.secrets["db.password"], &[ops]).unwrap(), "p@ss: |x");
        assert!(decrypt(&parsed.secrets["db.password"], &[age::x25519::Identity::generate()]).is_err());
    }

    #[test]
    fn an_empty_file_and_hand_edits_are_read_or_explained() {
        let empty = SecretsFile::parse("# x\nrecipients: []\nsecrets: {}\n", "s.yml").unwrap();
        assert_eq!(empty, SecretsFile::default());
        let plain = SecretsFile::parse("recipients:\n  - age1x\nsecrets:\n  a.b: |\n    hunter2\n", "s.yml").unwrap_err();
        assert_eq!(plain.to_string(), "s.yml: a.b isn't encrypted. Remove it from the file, then add it with `marlin secrets set a.b`.");
        let other = SecretsFile::parse("shop:\n  name: x\n", "s.yml").unwrap_err();
        assert!(other.to_string().starts_with("s.yml isn't in the format marlin secrets writes (at `shop:`)"), "{other}");
    }

    #[test]
    fn keys_and_profiles_are_checked() {
        assert!(check_key("payments.api-key").is_ok());
        assert!(check_key("PAYMENTS_API_KEY").is_err());
        assert!(check_key("password").is_err());
        assert!(check_profile("prod").is_ok());
        assert!(check_profile("Prod").is_err());
    }

    #[test]
    fn generated_keys_are_32_bytes_of_base64() {
        assert_eq!(super::base64(b"Man"), "TWFu");
        assert_eq!(super::base64(b"Ma"), "TWE=");
        assert_eq!(super::base64(b"M"), "TQ==");
        let key = super::random_key().unwrap();
        assert_eq!(key.len(), 44);
        assert!(key.ends_with('='));
        assert_ne!(key, super::random_key().unwrap());
    }
}
