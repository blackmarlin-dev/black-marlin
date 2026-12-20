package dev.blackmarlin.dev;

/**
 * The Dev UI's Data section (ADR 0042): the {@code @Table} records and repositories from
 * {@code /_marlin/api/data}, which marlin-data serves. Without marlin-data the route answers 404
 * and the section stays hidden.
 */
final class DevUiData {

    private DevUiData() {
    }

    static final String STYLE = """
                #data-status:empty, #data-schema:empty { display: none; }
                #data-schema { margin: 0 0 12px; }
                .tabs { display: flex; gap: 4px; border-bottom: 1px solid var(--line); margin: 12px 0 0; overflow-x: auto; scrollbar-width: thin; }
                .tabs [role="tab"] { white-space: nowrap; flex: none; border: 0; border-radius: 6px 6px 0 0; background: none; min-height: 44px; padding: 0 14px; color: var(--muted); font-weight: 600; }
                .tabs [role="tab"]:hover { color: var(--ink); background: var(--ground); }
                .tabs [role="tab"][aria-selected="true"] { color: var(--blue); box-shadow: inset 0 -3px 0 var(--blue); }
                .tabs .count { font-weight: 400; font-variant-numeric: tabular-nums; }
                .split { display: grid; grid-template-columns: minmax(180px, 240px) minmax(0, 1fr); gap: 24px; padding-top: 12px; }
                .split[hidden] { display: none; }
                .picks { list-style: none; margin: 0; padding: 0 12px 0 0; border-right: 1px solid var(--line); max-height: 720px; overflow-y: auto; }
                .picks a { display: block; padding: 8px 10px; border-radius: 6px; color: var(--ink); text-decoration: none; }
                .picks a:hover { background: var(--ground); }
                .picks a[aria-current="true"] { background: var(--ground); box-shadow: inset 3px 0 0 var(--blue); }
                .picks .pick-name { display: block; font-weight: 600; overflow-wrap: anywhere; }
                .picks .pick-sub { display: block; color: var(--muted); font-size: 13px; overflow-wrap: anywhere; }
                .pick-detail { min-width: 0; }
                .pick-detail h3.title { margin: 0; font-size: 18px; overflow-wrap: anywhere; }
                .pick-detail .type { display: block; margin: 2px 0 12px; color: var(--muted); font-size: 13px; overflow-wrap: anywhere; }
                .pick-detail h4 { margin: 20px 0 6px; font-size: 14px; }
                .pick-detail .title-row { display: flex; gap: 12px; align-items: flex-start; justify-content: space-between; }
                .open-console { margin-top: 4px; font-size: 12px; }
                .marks { display: flex; flex-wrap: wrap; gap: 4px; }
                .mark { padding: 1px 6px; border: 1px solid var(--line); border-radius: 4px; font-size: 12px; white-space: nowrap; }
                .links-list { margin: 0; padding-left: 20px; font-size: 14px; }
                .links-list li { margin: 4px 0; overflow-wrap: anywhere; }
                .undeclared { color: var(--amber); font-weight: 600; }
                .pick-detail .note { margin-top: 8px; }
                .method-list { list-style: none; margin: 0; padding: 0; }
                .method-list > li { border-top: 1px solid var(--line); padding: 12px 0; }
                .method-list > li:first-child { border-top: 0; }
                .signature { font-weight: 600; overflow-wrap: anywhere; }
                .kind { color: var(--muted); font-size: 13px; margin: 2px 0 8px; }
                .sql-block { margin: 6px 0 0; padding: 8px 10px; background: var(--ground); border: 1px solid var(--line); border-radius: 6px; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; }
                .sql-name { display: block; margin-top: 8px; color: var(--muted); font-size: 12px; }
                .built-in { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 8px; }
                .built-in summary { cursor: pointer; color: var(--blue); min-height: 32px; line-height: 32px; width: max-content; }
                .console { padding-top: 12px; }
                #console-about { margin: 0 0 12px; }
                #console-status { margin: 10px 0 0; }
                #console-status:empty { display: none; }
                .console .tenant { margin: 0 0 12px; }
                .console .tenant .hint { font-weight: 400; font-size: 13px; }
                .console .tenant[hidden] { display: none; }
                .console .tenant input { font: 13px ui-monospace, monospace; min-height: 36px; padding: 0 10px; border: 1px solid var(--line); border-radius: 8px; width: 18rem; max-width: 100%; box-sizing: border-box; }
                .pending { margin-top: 12px; padding: 12px 14px; border: 1px solid #F59E0B; border-left-width: 4px; border-radius: 6px; background: #FFFBEB; }
                .pending[hidden] { display: none; }
                .pending p { margin: 0; font-size: 14px; }
                .pending .actions { margin-top: 10px; }
                .console[hidden] { display: none; }
                .console label.field { display: grid; gap: 4px; font-size: 13px; font-weight: 600; color: var(--muted); }
                .console textarea { font: 13px/1.5 ui-monospace, monospace; color: var(--ink); background: #fff; border: 1px solid var(--line); border-radius: 8px; padding: 10px 12px; min-height: 9rem; resize: vertical; width: 100%; box-sizing: border-box; }
                .console textarea:hover, .console .params input:hover { border-color: var(--muted); }
                .console .params { display: flex; flex-wrap: wrap; gap: 10px 16px; margin-top: 10px; }
                .console .params[hidden] { display: none; }
                .console .params input { font: 13px ui-monospace, monospace; min-height: 36px; padding: 0 10px; border: 1px solid var(--line); border-radius: 8px; width: 14rem; }
                .console .actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 10px; }
                .console .actions .hint { margin-left: 4px; }
                button.primary { background: var(--blue); border-color: var(--blue); color: #fff; font-weight: 600; }
                button.primary:hover { background: #1E40AF; color: #fff; }
                .console-result { margin-top: 16px; }
                .console-result .result + .result { margin-top: 16px; }
                .grid { border-collapse: collapse; font-size: 13px; }
                .grid th, .grid td { padding: 6px 10px; border: 1px solid var(--line); white-space: pre; max-width: 32rem; overflow: hidden; text-overflow: ellipsis; }
                .grid th { position: sticky; top: 0; background: var(--ground); text-align: left; }
                .grid th small { display: block; color: var(--muted); font-weight: 400; }
                .grid td.null { color: var(--muted); font-style: italic; }
                .grid td.number { text-align: right; font-variant-numeric: tabular-nums; }
                .result-scroll { overflow: auto; max-height: 560px; border-radius: 6px; }
                .plan { margin: 0; white-space: pre; overflow-x: auto; font-size: 12px; background: var(--ground); border: 1px solid var(--line); border-radius: 6px; padding: 10px 12px; }
                .console-error { color: var(--red); white-space: pre-wrap; }
                .history { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 8px; }
                .history summary { cursor: pointer; color: var(--blue); min-height: 32px; line-height: 32px; width: max-content; }
                .history ol { margin: 4px 0 0; padding-left: 20px; font-size: 13px; }
                .history li { margin: 4px 0; }
                .history button.link { font-family: ui-monospace, monospace; font-size: 12px; text-align: left; overflow-wrap: anywhere; }
                @media (max-width: 720px) {
                  .console .params input { width: 100%; }
                  .split { grid-template-columns: minmax(0, 1fr); gap: 12px; }
                  .picks { border-right: 0; padding-right: 0; max-height: 240px; border-bottom: 1px solid var(--line); padding-bottom: 8px; }
                }
            """;

    static final String MARKUP = """
                <section id="data" aria-labelledby="data-title" hidden>
                  <div class="head">
                    <div><h2 id="data-title">Data</h2><p class="hint">The <code>@Table</code> records and repositories, as the processor read them when the app was built. Rebuild to see changes.</p></div>
                  </div>
                  <p id="data-schema" class="hint"></p>
                  <p id="data-status" class="hint" role="status">Loading entities…</p>
                  <div class="tabs" role="tablist" aria-label="Data views" id="data-tabs">
                    <button type="button" role="tab" id="data-tab-entities" aria-controls="data-entities" aria-selected="true" data-view="entities">Entities <span class="count" id="data-entity-count"></span></button>
                    <button type="button" role="tab" id="data-tab-repositories" aria-controls="data-repositories" aria-selected="false" tabindex="-1" data-view="repositories">Repositories <span class="count" id="data-repository-count"></span></button>
                    <button type="button" role="tab" id="data-tab-console" aria-controls="data-console" aria-selected="false" tabindex="-1" data-view="console" hidden>Console</button>
                  </div>
                  <div class="split" id="data-entities" role="tabpanel" aria-labelledby="data-tab-entities">
                    <ul class="picks" id="entity-list" aria-label="Entities"></ul>
                    <div class="pick-detail" id="entity-detail"></div>
                  </div>
                  <div class="split" id="data-repositories" role="tabpanel" aria-labelledby="data-tab-repositories" hidden>
                    <ul class="picks" id="repository-list" aria-label="Repositories"></ul>
                    <div class="pick-detail" id="repository-detail"></div>
                  </div>
                  <div class="console" id="data-console" role="tabpanel" aria-labelledby="data-tab-console" hidden>
                    <p class="hint" id="console-about"></p>
                    <label class="field tenant" for="console-tenant" hidden>Tenant
                      <input id="console-tenant" type="text" spellcheck="false" autocomplete="off" aria-describedby="console-tenant-hint">
                      <span class="hint" id="console-tenant-hint">Browse rows and repository statements use it for the tenant column, as the repositories do.</span></label>
                    <label class="field" for="console-sql">SQL
                      <textarea id="console-sql" spellcheck="false" autocomplete="off" autocapitalize="off" aria-describedby="console-keys"></textarea></label>
                    <div class="params" id="console-params" role="group" aria-label="Parameters" hidden></div>
                    <div class="actions">
                      <button type="button" class="primary" id="console-run">Run</button>
                      <button type="button" id="console-explain">Explain</button>
                      <button type="button" id="console-cancel" hidden>Cancel</button>
                      <span class="hint" id="console-keys">Ctrl+Enter runs it (⌘+Enter on a Mac); add Shift to explain it.</span>
                    </div>
                    <p id="console-status" class="hint" role="status"></p>
                    <div class="pending" id="console-pending" role="region" aria-labelledby="console-pending-title" hidden>
                      <p><strong id="console-pending-title">Not saved yet.</strong> <span id="console-pending-text"></span></p>
                      <div class="actions"><button type="button" class="primary" id="console-commit">Commit</button><button type="button" id="console-rollback">Roll back</button></div>
                    </div>
                    <div class="console-result" id="console-result"></div>
                    <details class="history" id="console-history" hidden><summary>Recent queries</summary><ol id="console-history-list"></ol></details>
                  </div>
                </section>
            """;

    static final String SCRIPT = """
                const dataSection = document.getElementById("data");
                const consoleTab = document.getElementById("data-tab-console");
                const dataStatus = document.getElementById("data-status");
                let catalog = null;
                let moduleOf = new Map();
                const shortName = type => type.slice(type.lastIndexOf(".") + 1);
                const dataLink = (view, name, ...content) => el("a", { href: "#data/" + view + "/" + encodeURIComponent(name) }, ...(content.length ? content : [name]));
                // The address says which view and item show: #data/entities/Order, #data/repositories/Orders.
                function dataPath() {
                  const parts = location.hash.split("/");
                  if (parts[0] !== "#data") return null;
                  const view = ["repositories", "console"].includes(parts[1]) ? parts[1] : "entities";
                  return { view: view === "console" && consoleTab.hidden ? "entities" : view, name: parts[2] ? decodeURIComponent(parts[2]) : null };
                }
                function showView(view, focus) {
                  document.querySelectorAll("#data-tabs [role=tab]").forEach(tab => {
                    const on = tab.dataset.view === view;
                    tab.setAttribute("aria-selected", String(on));
                    tab.tabIndex = on ? 0 : -1;
                    if (on && focus) tab.focus();
                    document.getElementById(tab.getAttribute("aria-controls")).hidden = !on;
                  });
                }
                const tabs = [...document.querySelectorAll("#data-tabs [role=tab]")];
                tabs.forEach(tab => {
                  tab.addEventListener("click", () => { location.hash = "data/" + tab.dataset.view; });
                  tab.addEventListener("keydown", e => {
                    const shown = tabs.filter(t => !t.hidden);
                    const at = shown.indexOf(tab);
                    const next = { ArrowRight: at + 1, ArrowLeft: at - 1, Home: 0, End: shown.length - 1 }[e.key];
                    if (next === undefined) return;
                    e.preventDefault();
                    const target = shown[(next + shown.length) % shown.length];
                    history.replaceState(null, "", "#data/" + target.dataset.view);
                    showData(true);
                  });
                });
                function picks(list, items, view, selected, sub) {
                  list.replaceChildren(...items.map(item => {
                    const a = dataLink(view, item.name, el("span", { className: "pick-name" }, item.name), el("span", { className: "pick-sub" }, sub(item)));
                    if (item === selected) a.setAttribute("aria-current", "true");
                    return el("li", {}, a);
                  }));
                }
                function facts(rows) {
                  const dl = el("dl", { className: "facts-list" });
                  rows.filter(r => r).forEach(([label, value]) => dl.append(el("dt", {}, label), el("dd", {}, value)));
                  return dl;
                }
                const codes = list => list.length ? el("span", { className: "marks" }, ...list.map(m => el("code", { className: "mark" }, m))) : el("span", { className: "none" }, "–");
                const tableName = t => catalog.entities.find(e => e.table === t);
                function tableRef(table, column) {
                  const entity = tableName(table);
                  return el("span", {}, el("code", {}, table + "." + column), entity ? el("span", {}, " (", dataLink("entities", entity.name), ")") : null);
                }
                function entityDetail(e) {
                  const repos = catalog.repositories.filter(r => r.entity === e.type);
                  const module = repos.map(r => moduleOf.get(r.type)).find(m => m);
                  const key = e.snapshot && e.snapshot.primaryKey.length ? e.snapshot.primaryKey : e.columns.filter(c => c.markers.includes("@Id")).map(c => c.column);
                  const browse = catalog.console ? el("button", { type: "button", textContent: "Browse rows" }) : null;
                  const tenantColumn = e.columns.find(c => c.markers.includes("@TenantId"));
                  if (browse) browse.addEventListener("click", () => {
                    const tenant = tenantColumn ? tenantBox.value.trim() : "";
                    openInConsole("select * from " + e.table + (tenant ? " where " + tenantColumn.column + " = ?" : "") + (key.length ? " order by " + key.join(", ") : "") + " limit 50", true, tenant ? [tenant] : []);
                  });
                  const out = [el("div", { className: "title-row" }, el("div", {}, el("h3", { className: "title" }, e.name), el("code", { className: "type" }, e.type)), browse),
                    facts([["Table", el("code", {}, e.table)],
                      ["Repository", repos.length ? el("span", { className: "names" }, ...repos.map(r => dataLink("repositories", r.name))) : el("span", { className: "none" }, "None: a result shape reads it")],
                      module ? ["Module", el("code", {}, module)] : null])];
                  const s = e.snapshot;
                  const th = text => el("th", { scope: "col" }, text);
                  out.push(el("h4", {}, "Columns"));
                  out.push(el("div", { className: "scroll" }, el("table", { className: "data" },
                    el("thead", {}, el("tr", {}, th("Component"), th("Column"), th("Java type"), th("SQL type"), th("Null"), th("Default"), th("Markers"))),
                    el("tbody", {}, ...e.columns.map(c => el("tr", {},
                      el("td", {}, el("code", {}, c.component)), el("td", {}, el("code", {}, c.column)), el("td", {}, el("code", {}, c.javaType)),
                      el("td", {}, c.sqlType ? el("code", {}, c.sqlType) : el("span", { className: "none" }, "–")),
                      el("td", {}, c.nullable === null ? el("span", { className: "none" }, "–") : c.nullable ? "yes" : "no"),
                      el("td", {}, c.default ? el("code", {}, c.default) : el("span", { className: "none" }, "–")),
                      el("td", {}, codes(c.markers))))))));
                  out.push(el("h4", {}, "Relations"));
                  if (!s) {
                    out.push(el("p", { className: "hint" }, "Foreign keys come from ", el("code", {}, "db/schema.json"), ", which this build didn't have."));
                  } else if (!s.references.length && !s.referencedBy.length) {
                    out.push(el("p", { className: "hint" }, "No foreign keys to or from " + e.table + "."));
                  } else {
                    out.push(el("ul", { className: "links-list" },
                      ...s.references.map(l => el("li", {}, el("code", {}, l.column), " references ", tableRef(l.target, l.references))),
                      ...s.referencedBy.map(l => el("li", {}, tableRef(l.table, l.column), " references ", el("code", {}, e.table + "." + l.references)))));
                  }
                  out.push(el("h4", {}, "Indexes"));
                  const declared = new Map(e.declaredIndexes.map(d => [d.name, d]));
                  const rows = (s && s.indexes ? s.indexes : e.declaredIndexes).map(i => ({ ...i, declared: declared.get(i.name) }));
                  if (s && !s.indexes) out.push(el("p", { className: "hint" }, "db/schema.json was written before indexes were recorded. Run ", el("code", {}, "marlin db sync"), " to add them."));
                  if (!rows.length) {
                    out.push(el("p", { className: "hint" }, "No indexes besides the primary key" + (s ? "" : " are declared") + "."));
                  } else {
                    out.push(el("div", { className: "scroll" }, el("table", { className: "data" },
                      el("thead", {}, el("tr", {}, th("Name"), th("Definition"), th("Unique"), th("Declared"))),
                      el("tbody", {}, ...rows.map(i => el("tr", {},
                        el("td", {}, el("code", {}, i.name)), el("td", {}, el("code", {}, i.definition)), el("td", {}, i.unique ? "yes" : "no"),
                        el("td", {}, i.declared ? el("code", {}, i.declared.unique ? "@Unique" : "@Index") : el("span", { className: "undeclared" }, "Not declared"))))))));
                    if (rows.some(i => !i.declared)) out.push(el("p", { className: "hint note" }, "Not declared: the index exists in the database but not on the record. Declare it with ", el("code", {}, "@Index"), " or ", el("code", {}, "@Unique"), " so the build checks it; ", el("code", {}, "marlin g migration --list-undeclared"), " lists every one."));
                  }
                  return out;
                }
                const KINDS = { query: "@Query", derived: "Written from the method's name", loads: "Loads a result shape for rows it's given" };
                function statement(repo, name) {
                  const across = name.endsWith("_ACROSS_TENANTS");
                  const open = catalog.console ? el("button", { type: "button", className: "link open-console", textContent: "Open in console" }) : null;
                  if (open) open.addEventListener("click", () => {
                    // A tenant-scoped repository's filtered statements take the tenant last, as the generated code passes it.
                    const entity = catalog.entities.find(e => e.type === repo.entity);
                    const scoped = !across && entity && entity.columns.some(c => c.markers.includes("@TenantId"));
                    const values = Array(placeholders(repo.statements[name])).fill("");
                    if (scoped && values.length && tenantBox.value.trim()) values[values.length - 1] = tenantBox.value.trim();
                    openInConsole(repo.statements[name], false, values);
                  });
                  return [el("span", { className: "sql-name" }, name + (across ? " · inside tenants.acrossTenants" : "")), el("pre", { className: "sql-block" }, el("code", {}, repo.statements[name])), open];
                }
                function repositoryDetail(r) {
                  const entity = catalog.entities.find(e => e.type === r.entity);
                  const module = moduleOf.get(r.type);
                  const out = [el("h3", { className: "title" }, r.name), el("code", { className: "type" }, r.type),
                    facts([["Entity", entity ? dataLink("entities", entity.name) : el("code", {}, shortName(r.entity))],
                      module ? ["Module", el("code", {}, module)] : null,
                      r.softDelete ? ["Deletes", "Soft: reads skip deleted rows, and restoreById and purgeById exist"] : null])];
                  out.push(el("h4", {}, r.methods.length === 1 ? "1 method" : r.methods.length + " methods"));
                  if (!r.methods.length) out.push(el("p", { className: "hint" }, "Only CrudRepository's methods, below."));
                  out.push(el("ul", { className: "method-list" }, ...r.methods.map(m => el("li", {},
                    el("code", { className: "signature" }, m.signature), el("p", { className: "kind" }, KINDS[m.kind] || m.kind),
                    ...(m.statements.length ? m.statements.flatMap(n => statement(r, n)) : [el("p", { className: "hint" }, "Runs no SQL of its own.")])))));
                  out.push(el("details", { className: "built-in" }, el("summary", {}, "CrudRepository's statements (" + r.builtIn.length + ")"),
                    ...r.builtIn.flatMap(n => statement(r, n))));
                  return out;
                }
                function showData(focusTab) {
                  if (!catalog) return;
                  const path = dataPath() || { view: "entities", name: null };
                  showView(path.view, focusTab);
                  if (path.view === "console") return;
                  const entities = catalog.entities, repos = catalog.repositories;
                  const entity = entities.find(e => e.name === path.name) || entities[0];
                  const repo = repos.find(r => r.name === path.name) || repos[0];
                  picks(document.getElementById("entity-list"), entities, "entities", entity, e => e.table);
                  picks(document.getElementById("repository-list"), repos, "repositories", repo, r => shortName(r.entity) + " · " + (r.methods.length === 1 ? "1 method" : r.methods.length + " methods"));
                  document.getElementById("entity-detail").replaceChildren(...(entity ? entityDetail(entity) : []));
                  document.getElementById("repository-detail").replaceChildren(...(repo ? repositoryDetail(repo) : []));
                }
                // ---- The console (ADR 0042): runs SQL on a connection of its own; read-only unless writes are on.
                const sqlBox = document.getElementById("console-sql");
                const paramsBox = document.getElementById("console-params");
                const runButton = document.getElementById("console-run");
                const explainButton = document.getElementById("console-explain");
                const cancelButton = document.getElementById("console-cancel");
                const consoleStatus = document.getElementById("console-status");
                const consoleResult = document.getElementById("console-result");
                const HISTORY = "marlin.console.history";
                let consoleRunning = false;
                // The ? placeholders outside quotes and comments: one field each. Empty means null.
                function placeholders(sql) {
                  let n = 0, quote = null;
                  for (let i = 0; i < sql.length; i++) {
                    const c = sql[i];
                    if (quote) { if (c === quote) quote = null; continue; }
                    if (c === "'" || c === '"') { quote = c; continue; }
                    if (c === "-" && sql[i + 1] === "-") { const end = sql.indexOf("\\n", i); if (end < 0) break; i = end; continue; }
                    if (c === "?") n++;
                  }
                  return n;
                }
                function renderParams(values) {
                  const n = placeholders(sqlBox.value);
                  const old = [...paramsBox.querySelectorAll("input")].map(i => i.value);
                  const kept = values || old;
                  paramsBox.hidden = n === 0;
                  if (paramsBox.querySelectorAll("input").length === n && !values) return;
                  paramsBox.replaceChildren(...Array.from({ length: n }, (_, i) => {
                    const input = el("input", { type: "text", id: "console-param-" + (i + 1), spellcheck: false, autocomplete: "off", value: kept[i] ?? "" });
                    input.setAttribute("aria-describedby", "console-param-hint");
                    return el("label", { className: "field", htmlFor: input.id }, "Parameter " + (i + 1), input);
                  }), el("span", { className: "sr", id: "console-param-hint" }, "Leave it empty for null."));
                }
                function setRunning(on) {
                  consoleRunning = on;
                  [runButton, explainButton].forEach(b => b.setAttribute("aria-disabled", String(on)));
                  cancelButton.hidden = !on;
                }
                function savedQueries() {
                  try { return JSON.parse(localStorage.getItem(HISTORY) || "[]"); } catch { return []; }
                }
                function remember(sql) {
                  const list = [sql, ...savedQueries().filter(s => s !== sql)].slice(0, 50);
                  try { localStorage.setItem(HISTORY, JSON.stringify(list)); } catch { /* private mode: no history */ }
                  showHistory();
                }
                function showHistory() {
                  const list = savedQueries();
                  document.getElementById("console-history").hidden = !list.length;
                  document.getElementById("console-history-list").replaceChildren(...list.map(sql => {
                    const b = el("button", { type: "button", className: "link", textContent: sql.length > 160 ? sql.slice(0, 160) + "…" : sql, title: sql });
                    b.addEventListener("click", () => { sqlBox.value = sql; renderParams(); sqlBox.focus(); });
                    return el("li", {}, b);
                  }));
                }
                function cellOf(v) {
                  if (v === null) return el("td", { className: "null" }, "null");
                  if (typeof v === "number") return el("td", { className: "number" }, String(v));
                  return el("td", { title: String(v).length > 60 ? String(v) : "" }, String(v));
                }
                function resultBlock(r) {
                  if (r.columns && r.columns.length === 1 && r.columns[0].name === "QUERY PLAN") {
                    return el("div", { className: "result" }, el("pre", { className: "plan" }, el("code", {}, r.rows.map(row => row[0]).join("\\n"))));
                  }
                  if (r.columns) {
                    const shown = r.rows.length;
                    const count = r.more ? shown + " of " + (r.moreCounted ? (shown + r.more).toLocaleString() : "more than " + (shown + r.more).toLocaleString()) + " rows" : shown === 1 ? "1 row" : shown + " rows";
                    const table = el("table", { className: "grid" },
                      el("thead", {}, el("tr", {}, ...r.columns.map(c => el("th", { scope: "col" }, c.name, el("small", {}, c.type))))),
                      el("tbody", {}, ...r.rows.map(row => el("tr", {}, ...row.map(cellOf)))));
                    return el("div", { className: "result" }, el("p", { className: "hint" }, count + (r.more ? ". Raise marlin.dev.console.max-rows, or add a limit or a where clause." : "")),
                      r.columns.length ? el("div", { className: "result-scroll", tabIndex: 0, role: "region", ariaLabel: "Result, " + count }, table) : null);
                  }
                  return el("div", { className: "result" }, el("p", {}, r.updated === 1 ? "1 row changed." : r.updated + " rows changed."));
                }
                function showPending(on) {
                  pendingBox.hidden = !on;
                  if (on) document.getElementById("console-pending-text").textContent = "This transaction changed data. Queries you run now see the change; nobody else does until you commit. Without a decision it's rolled back after " + catalog.console.pendingMinutes + " minutes.";
                }
                function showResult(r, explain) {
                  if (r.error) {
                    showPending(false);
                    say(consoleStatus, (explain ? "Couldn't explain it" : "Postgres refused it") + " (" + ms(r.ms) + ").", true);
                    consoleResult.replaceChildren(el("p", { className: "console-error", role: "alert" }, r.error), r.hint ? el("p", { className: "hint" }, r.hint) : null,
                      r.note ? el("p", { className: "hint" }, r.note) : null);
                    return;
                  }
                  showPending(r.pending);
                  say(consoleStatus, (explain ? "Explained in " : "Ran in ") + ms(r.ms) + (r.results.length === 1 ? "" : ", " + r.results.length + " results") + "." + (r.note ? " " + r.note : ""), false);
                  consoleResult.replaceChildren(...r.results.map(resultBlock));
                }
                function runConsole(explain) {
                  if (consoleRunning) return;
                  const sql = sqlBox.value.trim();
                  if (!sql) { say(consoleStatus, "Type a query first.", true); sqlBox.focus(); return; }
                  const params = [...paramsBox.querySelectorAll("input")].slice(0, placeholders(sql)).map(i => i.value === "" ? null : i.value);
                  setRunning(true);
                  say(consoleStatus, explain ? "Explaining…" : "Running…", false);
                  remember(sql);
                  fetch("/_marlin/api/data/query", { method: "POST", headers: { "X-Marlin-Dev": "1", "Content-Type": "application/json" }, body: JSON.stringify({ sql, params, explain }) })
                    .then(r => r.json().then(body => { if (!r.ok) throw new Error(body.detail || "HTTP " + r.status); return body; }, () => { throw new Error("HTTP " + r.status); }))
                    .then(body => showResult(body, explain))
                    .catch(e => { consoleResult.replaceChildren(); say(consoleStatus, "Couldn't run it: " + e.message, true); })
                    .finally(() => setRunning(false));
                }
                const pendingBox = document.getElementById("console-pending");
                const tenantBox = document.getElementById("console-tenant");
                tenantBox.value = localStorage.getItem("marlin.console.tenant") || "";
                tenantBox.addEventListener("change", () => { try { localStorage.setItem("marlin.console.tenant", tenantBox.value.trim()); } catch { /* private mode */ } });
                function decide(commit) {
                  const button = document.getElementById(commit ? "console-commit" : "console-rollback");
                  button.setAttribute("aria-disabled", "true");
                  fetch("/_marlin/api/data/" + (commit ? "commit" : "rollback"), { method: "POST", headers: { "X-Marlin-Dev": "1" } })
                    .then(r => r.ok ? null : r.json().then(p => { throw new Error(p.detail || "HTTP " + r.status); }, () => { throw new Error("HTTP " + r.status); }))
                    .then(() => { showPending(false); say(consoleStatus, commit ? "Committed: the changes are saved." : "Rolled back: nothing was saved.", false); })
                    .catch(e => { showPending(false); say(consoleStatus, e.message, true); })
                    .finally(() => button.removeAttribute("aria-disabled"));
                }
                document.getElementById("console-commit").addEventListener("click", () => decide(true));
                document.getElementById("console-rollback").addEventListener("click", () => decide(false));
                runButton.addEventListener("click", () => runConsole(false));
                explainButton.addEventListener("click", () => runConsole(true));
                cancelButton.addEventListener("click", () => {
                  fetch("/_marlin/api/data/cancel", { method: "POST", headers: { "X-Marlin-Dev": "1" } }).catch(() => {});
                });
                sqlBox.addEventListener("input", () => renderParams());
                sqlBox.addEventListener("keydown", e => {
                  if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); runConsole(e.shiftKey); }
                  if (e.key === "Escape" && consoleRunning) cancelButton.click();
                });
                /** Opens SQL in the console, from Browse, a repository's statement or the query timeline. */
                function openInConsole(sql, run, values) {
                  sqlBox.value = sql;
                  renderParams(values || []);
                  location.hash = "data/console";
                  sqlBox.focus();
                  if (run) runConsole(false);
                }
                window.addEventListener("hashchange", () => showData(false));
                Promise.all([getJson("/_marlin/api/data"), getJson("/_marlin/api/modules").catch(() => null)]).then(([c, modules]) => {
                  if (!c) return;
                  catalog = c;
                  (modules || []).forEach(m => (m.providers || []).forEach(p => moduleOf.set(p, m.name)));
                  dataSection.hidden = false;
                  if (c.console) {
                    consoleTab.hidden = false;
                    document.getElementById("console-about").textContent = (c.console.writes
                      ? "Writes are on: a statement that changes data waits for you to commit or roll it back."
                      : "Read-only: each query runs in a transaction that's rolled back.")
                      + " On its own connection, up to " + c.console.maxRows.toLocaleString() + " rows and " + (c.console.timeoutMs / 1000) + " s per query.";
                    showHistory();
                    document.querySelector(".console .tenant").hidden = !c.entities.some(e => e.columns.some(col => col.markers.includes("@TenantId")));
                    // The query timeline gets an Open in console button on each statement.
                    window.openInConsole = openInConsole;
                    loadQueries();
                  }
                  document.getElementById("data-entity-count").textContent = "(" + c.entities.length + ")";
                  document.getElementById("data-repository-count").textContent = "(" + c.repositories.length + ")";
                  const schema = document.getElementById("data-schema");
                  if (c.schema) {
                    const m = c.schema.migrations;
                    schema.textContent = "Checked against db/schema.json when the app was built: Postgres " + (c.schema.postgres || "?") + ", "
                      + (m.length === 1 ? "1 migration" : m.length + " migrations") + (m.length ? ", the latest " + m[m.length - 1] : "") + ".";
                  } else {
                    schema.textContent = "This build had no db/schema.json, so SQL types, foreign keys and existing indexes aren't shown. Run marlin db sync, then rebuild.";
                  }
                  say(dataStatus, c.entities.length ? "" : "No @Table records yet. Add a record with @Table and a @Repository for it, then rebuild.", false);
                  showData(false);
                }).catch(e => {
                  dataSection.hidden = false;
                  say(dataStatus, "Couldn't load the entities (" + e.message + "). Is the app still running?", true);
                });
            """;
}
