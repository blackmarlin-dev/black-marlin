//! `marlin seed` (ADR 0060): builds the app, then starts it with `--marlin.run=seed`. The app runs
//! its migrations, its `Seeder`s, then fills the tables of its `@Table` records with made-up rows,
//! and exits. The work is in marlin-data (`Seed`), so the rows follow what the build knows about
//! the records and what the database says about its tables.

use anyhow::{bail, Context, Result};
use clap::Args;
use serde_json::json;
use std::process::Stdio;

use crate::output::Output;
use crate::project::Project;

#[derive(Args, Debug, Default)]
pub struct SeedArgs {
    /// Rows per table.
    #[arg(long, default_value_t = 10)]
    pub count: u32,
    /// The same number gives the same rows again. Default: a new one, printed.
    #[arg(long)]
    pub seed: Option<u64>,
    /// Fill only these tables, such as `--only orders,order_lines`. Their parents need rows already.
    #[arg(long, value_delimiter = ',', value_name = "TABLES")]
    pub only: Vec<String>,
    /// Leave these tables out, such as ones a seeder fills.
    #[arg(long, value_delimiter = ',', value_name = "TABLES")]
    pub skip: Vec<String>,
    /// The tenant id written to @TenantId columns.
    #[arg(long, default_value = "default")]
    pub tenant: String,
    /// Run the seeders only, without made-up rows.
    #[arg(long)]
    pub no_rows: bool,
    /// The profiles to start with; prod is refused.
    #[arg(long, default_value = "dev")]
    pub profile: String,
    /// More settings for the app, after `--`, such as `-- --db.url=jdbc:postgresql://localhost:5433/shop`.
    #[arg(last = true, value_name = "APP ARGS")]
    pub app: Vec<String>,
}

/// The arguments the app gets, after `--profile`.
pub fn app_args(args: &SeedArgs) -> Vec<String> {
    let mut out = vec!["--marlin.run=seed".to_string(), format!("--marlin.seed.count={}", args.count)];
    if let Some(seed) = args.seed {
        out.push(format!("--marlin.seed.seed={seed}"));
    }
    if !args.only.is_empty() {
        out.push(format!("--marlin.seed.only={}", args.only.join(",")));
    }
    if !args.skip.is_empty() {
        out.push(format!("--marlin.seed.skip={}", args.skip.join(",")));
    }
    out.push(format!("--marlin.seed.tenant={}", args.tenant));
    if args.no_rows {
        out.push("--marlin.seed.rows=false".to_string());
    }
    out.extend(args.app.iter().cloned());
    out
}

pub fn check(project: &Project, args: &SeedArgs) -> Result<()> {
    let profile_arg = args.app.iter().find_map(|a| a.strip_prefix("--profile=").or_else(|| a.strip_prefix("--marlin.profile=")));
    if args.profile.split(',').chain(profile_arg.into_iter().flat_map(|p| p.split(','))).any(|p| p.trim() == "prod") {
        bail!("marlin seed refuses the prod profile: it writes made-up rows. Seed a dev or staging database (`--profile dev`).");
    }
    if project.library {
        bail!("{} is a library, and a library has no database of its own. Seed an app: `marlin seed --project <app>`.", project.name);
    }
    let build = std::fs::read_to_string(project.root.join("build.gradle.kts")).unwrap_or_default();
    if !build.contains("dev.blackmarlin:marlin-data") {
        bail!("marlin seed fills a Postgres database, and this app has none. Run `marlin add postgres` first.");
    }
    Ok(())
}

pub fn run(project: &Project, args: &SeedArgs) -> Result<Output> {
    check(project, args)?;
    let status = crate::run::gradle_command(project)
        .args(["-q", "installDist"])
        .stdin(Stdio::null())
        // Build output goes to stderr, so --json output stays parseable.
        .stdout(std::io::stderr())
        .status()
        .context("cannot run Gradle. Is the gradlew script present and executable?")?;
    if !status.success() {
        bail!("the app doesn't build, so it can't seed. Fix the build (`marlin build`), then run marlin seed again.");
    }
    crate::metadata::mark_built(project);
    let launcher = crate::run::launcher_path(project);
    let out = std::process::Command::new(&launcher)
        .current_dir(&project.root)
        .stdin(Stdio::null())
        .env("MARLIN_PROFILE", &args.profile)
        .arg(format!("--profile={}", args.profile))
        .args(app_args(args))
        .output()
        .with_context(|| format!("cannot start {}", launcher.display()))?;
    let stdout = String::from_utf8_lossy(&out.stdout).trim_end().to_string();
    let stderr = String::from_utf8_lossy(&out.stderr);
    match out.status.code() {
        Some(0) => {
            let seed = stdout.lines().find_map(|l| l.strip_prefix("Seed ")?.split_whitespace().next()?.parse::<u64>().ok());
            Ok(Output::new(json!({ "seed": seed, "report": stdout }), format!("{stdout}\n")))
        }
        Some(2) if stderr.contains("No command 'seed'") => bail!(
            "this app's Black Marlin has no seed command. Update the marlin version in build.gradle.kts to {} or later.",
            crate::templates::MARLIN_VERSION
        ),
        code => {
            let tail: Vec<&str> = stderr.lines().rev().take(20).collect::<Vec<_>>().into_iter().rev().collect();
            let printed = if stdout.is_empty() { String::new() } else { format!("{stdout}\n") };
            bail!("{printed}marlin seed stopped (exit {}):\n{}", code.unwrap_or(-1), tail.join("\n"))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_app_is_told_what_to_seed() {
        let args = SeedArgs {
            count: 3,
            seed: Some(42),
            only: vec!["orders".into(), "order_lines".into()],
            tenant: "acme".into(),
            profile: "dev".into(),
            ..Default::default()
        };
        assert_eq!(app_args(&args), vec![
            "--marlin.run=seed", "--marlin.seed.count=3", "--marlin.seed.seed=42", "--marlin.seed.only=orders,order_lines",
            "--marlin.seed.tenant=acme",
        ]);
        let rows_off = SeedArgs { no_rows: true, tenant: "default".into(), app: vec!["--db.url=x".into()], ..Default::default() };
        assert!(app_args(&rows_off).ends_with(&["--marlin.seed.rows=false".to_string(), "--db.url=x".to_string()]));
    }

    #[test]
    fn prod_is_refused_however_it_is_named() {
        let dir = std::env::temp_dir().join(format!("marlin-seed-prod-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("marlin.yml"), "name: shop\nbase-package: com.acme.shop\n").unwrap();
        std::fs::write(dir.join("build.gradle.kts"), "implementation(\"dev.blackmarlin:marlin-data:0.1.0\")\n").unwrap();
        let project = Project::load(&dir).unwrap();
        for args in [
            SeedArgs { profile: "prod".into(), ..Default::default() },
            SeedArgs { profile: "dev,prod".into(), ..Default::default() },
            SeedArgs { profile: "dev".into(), app: vec!["--profile=prod".into()], ..Default::default() },
        ] {
            let error = check(&project, &args).unwrap_err().to_string();
            assert!(error.contains("refuses the prod profile"), "{error}");
        }
        assert!(check(&project, &SeedArgs { profile: "dev".into(), ..Default::default() }).is_ok());
        std::fs::write(dir.join("build.gradle.kts"), "").unwrap();
        let error = check(&project, &SeedArgs { profile: "dev".into(), ..Default::default() }).unwrap_err().to_string();
        assert!(error.contains("Run `marlin add postgres` first"), "{error}");
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
