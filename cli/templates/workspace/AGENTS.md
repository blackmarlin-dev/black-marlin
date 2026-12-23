# AGENTS.md

This is a Black Marlin workspace: apps in `apps/`, libraries in `libs/`, one Gradle build.

- Each app and library has its own `marlin.yml`, and each app its own AGENTS.md; read the one for
  the app you change. Run marlin commands in that project's folder, or here with
  `--project apps/<name>`.
- Add projects with `marlin g app <name>` and `marlin g library <name> [--into apps/<app>]`, not by
  hand, so settings, build files and imports stay consistent.
- Shared code goes in a library: a `@Module` that exports what apps may inject. Apps import the
  module (`@Module(imports = AuthModule.class)`) and depend on the library with
  `implementation(project(":libs:<name>"))`. Libraries never depend on apps.
- Versions live in `gradle/libs.versions.toml`; shared build settings in `build-logic/`.
- `marlin build` (or `./gradlew build`) here builds and tests every project; `marlin dev` here runs
  every app.
