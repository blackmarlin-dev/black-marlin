# 0073. Installing Java: `marlin java`

**Status:** In progress: phase 2 of 3 built · **Date:** 2026-12-26 · **Builds on:** [0071](0071-the-docs-site.md)

## Context
Many of the developers Black Marlin is for come from NestJS and Node. There, `nvm install 22` gets
the runtime and `npm` does the rest. On the Java side, the first step is choosing between vendors
(Temurin, Corretto, GraalVM, Zulu...), installers (SDKMAN, Homebrew, winget, a .pkg, a zip), and
setting `JAVA_HOME`. It's the first thing they meet, before any Marlin code.

What a new project already does:
- `build.gradle.kts` pins a Java 25 toolchain, and the foojay plugin in `settings.gradle.kts`
  downloads a JDK 25 for compiling and running when none is installed.
- The Gradle wrapper downloads Gradle, so nobody installs Gradle or Maven.

The gap is that Gradle itself needs a JVM to start (Gradle 9 needs Java 17 or newer), and so do
IDEs. With no Java at all, `./gradlew` fails before the toolchain can help. `marlin doctor`
spots it, but its fix is "Install JDK 25 and set JAVA_HOME", which leaves a newcomer where they
started.

Good Java version managers already exist. SDKMAN is the most used on macOS and Linux, and mise,
Homebrew and winget cover the rest. Marlin shouldn't become one more: downloading, verifying,
updating and removing JDKs from several vendors is a project of its own.

## Decision
`marlin java` drives the installer the developer already has, or the best one for their system.
It shows each command before running it. The commands follow nvm, which Node developers know:

| Command | Does |
| --- | --- |
| `marlin java` | Shows the Java marlin and Gradle will use: version, vendor, path, and where it came from (`JAVA_HOME`, `PATH`, SDKMAN, mise). Says whether it's new enough, and the fix when it isn't |
| `marlin java install [25]` | Installs a JDK, Java 25 by default, through the installer below |
| `marlin java use 25` | Uses it for this project: writes `.sdkmanrc` (or `.mise.toml` with mise), so `sdk env` and editors pick it up |
| `marlin java use 25 --global` | Makes it the default everywhere: `sdk default java ...` or `mise use -g ...`; with Homebrew or winget, prints the `JAVA_HOME` line for the shell profile rather than editing it |
| `marlin java list` | The JDKs installed through the installer marlin found |

### 1. Choosing the installer
In this order, using the first one present:
1. **SDKMAN** (`~/.sdkman` or `SDKMAN_DIR`): `sdk install java <25 Temurin>`. The identifier, such
   as `25.0.5.1+2-tem`, comes from `sdk list java`, so marlin installs the newest 25 even after
   SDKMAN's own default moves on to a later version.
2. **mise:** `mise use -g java@temurin-25`.
3. **Homebrew** on macOS: `brew install --cask temurin@25` (the unversioned `temurin` cask is
   already Java 26).
4. **winget** on Windows: `winget install EclipseAdoptium.Temurin.25.JDK`.
5. **None of them** on macOS or Linux: offer to install SDKMAN first (its official script, shown
   in full before it runs), then continue with 1. On Windows without winget, print the Adoptium
   download link.

`--with sdkman|mise|brew|winget` picks one explicitly, and `--yes` skips the confirmation for
scripts and CI.

### 2. The JDK
Eclipse Temurin by default: free, TCK-certified, built for every OS marlin supports, and the
default in most Docker images. `--vendor graalvm` installs GraalVM CE instead, which native images
need ([native images](../../docs-site/docs/deployment/native-and-aot.md)). The other vendors are
available through `--vendor` with SDKMAN or mise, which list them. When the installer can't, the
error names one that can.

### 3. Where marlin points to it
- `marlin new` checks Java before creating anything. With none, or one older than 17 (Gradle's
  minimum), it stops and offers `marlin java install`.
- `marlin doctor`'s Java check names `marlin java install` as the fix.
- Marlin's own commands (`marlin run`, `marlin build`, `marlin test`) keep using whatever Java the
  shell gives Gradle. Marlin doesn't set `JAVA_HOME` behind the developer's back, so the terminal,
  the IDE and marlin always agree.

### 4. Docs
Getting started gets an **Install Java** section before the CLI. It has tabs for SDKMAN (the
recommended one on macOS, Linux and WSL), Homebrew, Windows and `marlin java install`. A short
note for Node developers maps the names: SDKMAN is nvm, Gradle is npm, the Gradle wrapper pins
Gradle's version as `packageManager` pins npm's, and Maven Central is the npm registry. It also
says that Gradle and Maven don't need installing.

## Phases
1. The Install Java section in Getting started, and `marlin doctor`'s fix text. Before launch.
2. `marlin java`, `java install` and `java use` with SDKMAN, Homebrew and winget; the check in
   `marlin new`. Before launch if time allows, otherwise 0.1.x.
3. mise, `--vendor`, `java list`. After launch.

## Phases 1 and 2 as built (2026-12-26)

- **Getting started** has an Install Java section after the CLI. It has tabs for `marlin java
  install`, SDKMAN, Homebrew and Windows, and a "Coming from Node" table. The CLI page lists
  `marlin java`.
- **`marlin java`** reads `java -XshowSettings:properties -version` from `$JAVA_HOME/bin/java`, or
  `java` on PATH, as Gradle does. It names the source by the folder (SDKMAN, mise), since SDKMAN
  sets `JAVA_HOME` too. Java 25 is fine; Java 17 to 24 is a warning (Gradle starts and the
  toolchain downloads 25, but `java` and the IDE use the old one); anything older, or none, exits
  with status 1.
- **`marlin java install`** stops early when SDKMAN already has any build of the version, such as
  Corretto 25, instead of adding Temurin beside it. Otherwise it reads the newest `-tem` build
  from `sdk list java` (tested against a saved copy of its output). Without a terminal, it refuses
  unless `--yes` is given, and names the command it would have run.
- **`marlin java use`** prefers Temurin among installed builds, then the newest by number.
  Without SDKMAN, the project form explains that the toolchain already pins the build's Java.
- **`marlin doctor`** uses the same detection and the same fixes.
- **Changed from the plan:** `marlin new` doesn't stop when Java is missing. It creates the
  project and ends with a note naming `marlin java install`, because nothing needs Java until the
  first build, and stopping would get in the way of scripts and of developers who install Java
  afterwards.
- `--with` takes sdkman, brew and winget; mise and `--vendor` stay in phase 3. Winget's package
  id follows Adoptium's pattern (`EclipseAdoptium.Temurin.25.JDK`) and hasn't been tried on
  Windows here.

## Not doing
- Downloading JDKs into a folder of marlin's own. SDKMAN, mise and the OS package managers do it
  better and already handle updates and removal.
- Editing shell profiles. `--global` prints the line to add when the installer can't set a
  default itself.
- Installing Gradle or Maven. The wrapper already does.

## Consequences
- A newcomer goes from no Java to a running app with commands marlin prints, without having to
  choose a vendor or set `JAVA_HOME` by hand.
- Marlin depends on the installers' command lines (`sdk`, `mise`, `brew`, `winget`). Their output
  formats change rarely, but `sdk list java` parsing needs a test against a saved output.
- Every command shows what it will run before running it, because installing software is outside
  the project.
