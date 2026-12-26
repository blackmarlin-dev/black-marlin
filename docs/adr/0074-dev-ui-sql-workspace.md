# 0074. The Dev UI's SQL workspace, and a retouch of the Dev UI

**Status:** accepted, W1 and W2 built · **Date:** 2026-12-26 · **Amends:** [0042](0042-dev-ui-data-section.md) · **Builds on:** [0071](0071-the-docs-site.md)

## Context
ADR 0042 gave the Dev UI a SQL console with careful limits. It uses a connection of its own,
outside the pool, and runs in a read-only transaction unless writes are on. Changes wait for
Commit or Roll back. Each query has a timeout and a row cap, and the console answers only loopback
requests in the dev profile. Underneath, it's solid.

Its screen is a form, though: a plain text box, Run and Explain buttons, and a table of results
below. Developers who use psql, pgAdmin, DataGrip or TablePlus every day expect more:
- a list of every table they can open;
- an editor that highlights SQL and runs the statement under the cursor;
- a results grid they can sort, copy from and look inside;
- a plan they can read;
- rows they can change in place.

The rest of the Dev UI predates the docs site's design (ADR 0071). It's light only, and its type,
spacing and tables differ from the docs.

## Decision
The Console tab becomes a workspace in the shape of a desktop SQL client. The safety model of
ADR 0042 doesn't change: everything below runs on the console's own connection, under the same
switches, timeout, row cap, loopback check and commit step. Everything is plain HTML, CSS and
JavaScript served from the jar. The Dev UI still loads nothing from other sites and adds no
dependency.

### 1. Layout
Three panes, the way desktop clients lay them out:
- **Schema** on the left;
- **the editor** at the top right;
- **results** below it.

The divider between the editor and the results can be dragged, and the tab fills the window's
height. A bar above the editor shows the connection and its state:
- the database, user, host and server version (`shop · postgres@localhost:5432 · PostgreSQL 17.2`);
- **read only** or **writes on**;
- an open transaction, with its Commit and Roll back buttons.

### 2. Every table, and what you can do with it
The schema pane lists every schema the connection can see. Under each are its tables, views and
materialized views, with a filter box at the top. Tables an entity maps carry the entity's name, linked to
the Entities view, so tables the app doesn't map (a legacy table, Flyway's history) show too.

Opening a table gives its columns, with each one's type, nullability, default, primary and foreign
keys. It also gives its indexes and an estimated row count (`pg_class.reltuples`, so opening a
large table doesn't count it).

Each table opens in a **table tab**: its rows a page at a time, sorted by the primary key.
- A filter row adds conditions per column (equals, contains, is null, greater than...). Clicking a
  header sorts by that column. Both are sent as SQL with parameters, never as text pasted into
  the query.
- **With writes on**, the grid edits in place:
  - edit a cell;
  - add a row, with defaults left to the database;
  - delete selected rows;
  - duplicate a row.

  Each change becomes a parameterised `update`, `insert` or `delete` that targets the row by its
  primary key. It's shown in a **Pending changes** list with its SQL, and runs inside the
  console's open transaction. Nothing is saved until Commit, and Roll back undoes the lot, as
  ADR 0042 Q2 built.
- A table without a primary key opens read-only, and the grid says why: without a key the
  console can't tell which row an edit means.
- With writes off, the grid is read-only and says how to turn writes on.
- Truncating and dropping tables, and changing columns, stay in the editor as SQL. A form for
  them would make the most destructive actions the easiest.

### 3. The editor
- Line numbers and SQL highlighting for keywords, strings, numbers, comments, identifiers and
  Postgres's dollar quotes.
- **⌘/Ctrl+Enter** runs the selection, or else the statement under the cursor. It splits
  statements on `;` outside strings, comments and dollar quotes. **⇧⌘/Ctrl+Enter** explains it.
  **Run all** runs the whole script.
- Completion for keywords, schemas, tables and columns. Columns come from the tables named in
  `from` and `join`, aliases included.
- Indent and outdent, comment toggling (⌘/), and closing pairs for brackets and quotes.
- **Query tabs**, kept in the browser like the history, so a reload keeps them.
- An error with a position underlines the place in the editor and shows Postgres's detail and
  hint beside its SQLSTATE.

### 4. Results
- A grid with sticky headers. Each header shows the column's name and type, numbers are
  right-aligned, `NULL` is styled apart from the text "NULL", and rows are numbered.
- Clicking a header sorts the rows already fetched; the table tab sorts in the database instead.
- Columns can be resized.
- Selecting a cell and pressing ⌘/Ctrl+C copies it. **Copy as** CSV, TSV, JSON or `insert`
  statements copies the rows to the clipboard.
- A cell inspector opens a long text, JSON (formatted) or bytea value in full.
- A script that returns several results gets a tab per result, plus a **Messages** tab with each
  statement, the rows it changed, the time it took and Postgres's notices.
- When the row cap cut the result, it says so: "500 of 12,345 rows; add a limit or raise
  marlin.dev.console.max-rows".

### 5. Plans
Explain runs `explain (analyze, buffers, format json)` and shows the plan as a tree. Each node has
its type, relation, estimated against actual rows, time and buffers. The node that took the most
time is marked, and so are estimates off by ten times or more. A toggle shows the plan as text.

### 6. A retouch of the whole Dev UI
- It takes the docs site's design: the ink and blue, the type scale, hairline tables and focus
  outlines. It also gets a **dark theme** that follows the system, with a switch that's
  remembered.
- The fonts stay the system's, so the jar doesn't carry font files. Every page meets WCAG AA in
  both themes, and is checked in a browser at desktop and laptop widths.
- No section changes what it shows. The retouch is visual, except for the Console.

### 7. Endpoints
New routes under the existing ones, with the same loopback check and `X-Marlin-Dev` header. They
exist only when the console is on:
- `GET /_marlin/api/data/schema`: schemas, tables, views, columns, keys, indexes and estimates,
  from `pg_catalog`, on the console's connection;
- `POST /_marlin/api/data/rows`: a table's page, filtered and sorted. It's built from the schema's
  table and column names, quoted as identifiers, and never from text the page sends as SQL;
- `POST /_marlin/api/data/edit`: one change (update, insert or delete by primary key), run in the
  open transaction. It refuses when writes are off, or when the table has no primary key.

Query results gain each column's type (already read), the error position, detail and hint, and
notices.

## Changes to ADR 0042
- **Editing rows in a form** was out of scope there ("schema editing in a form"). This ADR adds
  editing *rows*. Editing the *schema* in a form stays out.
- **Copying results** to the clipboard is added. Exporting to files and importing stay out.
- **More than the app's own database** stays out: one connection, the app's.

## Phases
- **W1:**
  - the layout and connection bar;
  - the schema pane and its endpoint;
  - table tabs, read-only, with filters and sorting;
  - the editor without completion;
  - the results grid and errors;
  - the Dev UI retouch and dark theme.

  Before launch.
- **W2:**
  - editing rows, with Pending changes;
  - completion;
  - the plan tree;
  - result tabs and Messages.

  Before launch if time allows, otherwise 0.1.x.
- **Later:** MySQL and Oracle, when ADR 0048 adds them. The schema queries and the
  editor's dialect are the parts that change.

## W1 as built
- **Its own section.** The workspace is the Dev UI's **SQL** section, edge to edge and full height,
  not a tab inside Data. The Data section's Console tab is gone: **Browse rows** opens the entity's
  table in a table tab (filtered to the Tenant field's value for a `@TenantId` table), and **Open in
  console** became **Open in SQL**, which opens a new query tab, from the Data section and from the
  query timeline.
- **Result tabs and Messages came early.** The console already returned one result per statement,
  so W1 shows a tab for each and notices (`raise notice`) under Messages. W2 keeps editing rows,
  completion and the plan tree.
- **Endpoints.** `GET /_marlin/api/data/schema` and `POST /_marlin/api/data/rows` (in
  `ConsoleSchema`); `edit` comes with W2. The table and every sort or filter column are checked
  against `pg_catalog` first, then quoted; values go as untyped parameters, so Postgres reads each
  as its column's type. A page is ordered by the primary key last (or `ctid` without one), so pages
  don't overlap. Matching rows are counted up to 10,000.
- **Filters** in the row under the headers: text matches anywhere (`ilike`, with `%` and `_`
  escaped), `=`, `<>`, `>`, `<`, `>=`, `<=`, `^` for the start, `null` and `!null`. Number and
  boolean columns compare with `=` by default.
- **Reads while changes wait.** With writes on and a transaction waiting for Commit, the schema and
  table pages read inside it, so they show the change, behind a savepoint, so a failed page (a bad
  filter value) doesn't throw the change away.
- **Errors.** Query results gain `position` (1-based, in what was sent, without the console's
  `explain` prefix), `detail`, `hint` and `where`, read from the driver's message text rather than
  pgjdbc's classes, and `notices`.
- **The editor** is a textarea over its highlighted copy. Typing goes through `insertText`, so
  Undo works after indenting, commenting (Ctrl+/) and closing pairs. Tab indents; Esc, then Tab,
  leaves it, so it's no keyboard trap. Statements split at semicolons outside strings, comments and
  dollar quotes. Query tabs, table tabs and the divider positions are kept in `localStorage`;
  history keeps ADR 0042's key, so earlier queries carry over.
- **Colours** are CSS variables set with `light-dark()`, which needs a 2024 browser (Chrome 123,
  Safari 17.5, Firefox 120). The editor uses the docs' code colours (GitHub light, Dracula dark).
  Every text pair was measured at 4.5:1 or more; input borders at 3:1.
- **Checked** in Chrome at 1440, 1280, 900 and 500 pixels wide in both themes: running, errors,
  table tabs, structure, the inspector, writes with Commit, and keyboard use of the tree, the grid,
  the tabs and the Copy as menu.

## W2 as built
- **One change per request.** `POST /_marlin/api/data/edit` takes `{schema, table, op, key,
  values}` and runs one `update ... returning *`, `insert ... returning *` or `delete`, built from
  `pg_catalog`'s names, quoted, with values as untyped parameters (JSON and lists written as JSON
  text). It refuses, with the fix in the message:
  - writes off (409);
  - views (409);
  - tables without a primary key (409);
  - a key that isn't the whole primary key (400);
  - columns Postgres computes, generated or `generated always` identity (400).

  A change that matches no row (changed or deleted since the page loaded) is undone and answered
  with 409 and "Reload the rows."
- **A failed change undoes only itself.** Each change runs behind a savepoint, `marlin_edit`, in
  the open transaction. That differs from statements typed in a query tab, where a failure rolls
  back everything, as in psql. Clicking a cell to fix a typo shouldn't throw away the other edits.
  The error stays above the rows, with Postgres' detail and hint, until it's dismissed or the next
  change.
- **The list of changes** is the **Uncommitted changes** button in the top bar. It shows each
  statement with its values inlined for reading, table edits and writes typed in query tabs alike,
  and empties on Commit, on Roll back and when the server reports the transaction gone.
- **Editing** starts with a double-click, Enter, F2 or a printable key; Enter saves, Esc cancels,
  Tab saves and moves right. Long values, `json`, `jsonb` and `xml` open the inspector as an
  editor with a NULL checkbox. Cut values (`… (n characters)`) and `bytea` can't be edited in the
  grid; the status line says to use a query tab. Delete removes one row, the selected one, not a
  selection of several.
- **Add row and Duplicate** share a form: for each column, a value, the column's default or NULL,
  with the default shown as the field's placeholder. Duplicate leaves out a primary key with a
  default or identity.
- **Completion** reads the schema the page already has; it adds no endpoint. It finds the
  statement's tables and aliases (`from`, `join`, `update`, `into`, comma lists) and offers, at
  most 60:
  - after `alias.`, that table's columns;
  - after `from`, `join`, `update`, `into`, `table` or `truncate`, tables and views only;
  - elsewhere, the statement's columns, then tables, schemas and keywords.

  The list is an ARIA listbox tied to the editor with `aria-activedescendant`, so focus stays in
  the editor. It stays shut inside strings, comments and quoted names.
- **Plans.** `query` takes `plan: "json"` and then explains with `format json`. The tree shows each
  step's own time (its total times loops, less its children's), a bar for its share of the
  execution time, and actual against estimated rows. A step under a `Limit` that returned fewer
  rows than planned isn't flagged, since the Limit stopped it early. Estimated-only plans (writes
  off and a statement that changes data) say so and show costs. **Text** prints the same JSON as
  psql would; **Copy plan** copies that.
- **Checked** in Chrome at 1440, 1280, 1000, 900 and 500 pixels wide, in both themes: editing a
  cell, a failed edit keeping the others, a foreign-key error on delete, Add row, Duplicate, the
  jsonb editor, Commit, a view opening read-only, completion after aliases and `join`, and plans
  with a real 40× misestimate.

## Not doing
- Schema editing in a form, import and export, saved queries shared with a team, ER diagrams, or
  connections to other databases (as ADR 0042).
- Anything outside the dev profile. In production, use the tools built for production data.
- An editor library. A code editor library would be the Dev UI's first dependency and its
  largest file. The editor here is a textarea with a highlighted layer under it, which covers
  what a console needs.

## Consequences
- Most daily database work during development stays in the browser tab the app already opened:
  looking at tables, fixing a row, reading a plan.
- Editing rows makes writes easier to use, so the defaults matter more. Writes stay off by
  default, edits are always shown as SQL, and nothing is saved before Commit.
- The Dev UI's page grows. It's served only in dev, and the console's code loads only when the
  Console tab opens.
- marlin-data's console code becomes the place dialect differences live, ready for ADR 0048.
