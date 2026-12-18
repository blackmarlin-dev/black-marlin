# 0022. Templates: `View` in core, jte by default, Handlebars as the alternative

**Status:** accepted; built · **Date:** 2026-12-18

## Context
The user asked for server-rendered templates like Spring's Thymeleaf or Flask's Jinja2. The same
templates should also render emails for marlin-mail, which comes next. Marlin checks what it can
at build time, and core stays small.

## Decision
- **Core gets the contract, not an engine.**
  - `View` is a template name plus a model (`View.of("orders/list").with(...)`, `.status(422)`).
  - A route that returns one generates `ctx.render(result)`. OpenAPI documents it as `text/html`.
  - `ViewRenderer` renders views. The app finds it among its providers and fails at startup when
    there are two.
  - `ViewGlobals` adds values to every view. A view's own values win.
  - Without a renderer, rendering fails with "Run `marlin add template`".
  - Rendering is buffered, so a template that fails mid-page answers a clean 500, not half a page.
- **marlin-template provides `Templates`,** a `ViewRenderer` that's also usable outside requests.
  `Templates.fromConfig` picks the engine from `marlin.template.engine`. Both engines are
  `compileOnly`, and the app depends on the one it uses.
  - **jte is the default.** Templates declare typed `@param`s. The jte Gradle plugin turns them
    into Java during the build, so template mistakes fail the build like Marlin's other checks.
    Escaping depends on where a value appears. It has no runtime reflection.
  - **Handlebars (Handlebars.java)** is the alternative, for logic-less `.hbs` templates.
    - Values are read from maps, record components, getters and fields. That's reflection at
      render time, not in wiring.
    - The comparison helpers are registered, and apps can register their own.
  - **Reload in the dev profile.** jte compiles changed templates from `src/main/jte`, and
    Handlebars reads `src/main/resources/templates` on each render. `marlin dev` doesn't restart
    for edits in those folders. Built apps use the precompiled or classpath copies.
- **CSRF for HTML forms.** `Sessions` implements `ViewGlobals`, so views get `csrfToken`. It
  accepts the token from a `_csrf` field of url-encoded forms as well as from `X-CSRF-Token`.
  Url-encoded bodies are cached, so the route can still read the form. Multipart forms still
  need the header: checking them would mean parsing the files before access is decided.
- **CLI.** `marlin add template` (jte) and `marlin add handlebars` write `TemplateModule`, a
  layout and a sample page. jte also gets its Gradle plugin. An app takes one engine; adding the
  second is refused.

## Consequences
- Thymeleaf isn't offered. Its natural templates are pleasant, but it's runtime-checked, slower,
  and a third option to maintain. It can come later as another `ViewRenderer`.
- jte's reload compiles in-process with the JDK compiler. That needs a JDK, which dev has.
- Template names are paths without `..`, checked in `View.of` and `Templates.render`.
- marlin-mail renders its HTML bodies with `Templates` ([0023](0023-mail-rendered-now-sent-by-smtp-or-the-queue.md)); the text bodies are made from the HTML.
