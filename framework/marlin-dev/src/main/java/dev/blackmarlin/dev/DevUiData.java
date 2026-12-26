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
                .picks a:hover { background: var(--hover); }
                .picks a[aria-current="true"] { background: var(--tint); box-shadow: inset 3px 0 0 var(--blue); }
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
                .data-tenant { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 10px; margin: 0 0 12px; font-size: 13px; font-weight: 600; color: var(--muted); }
                .data-tenant[hidden] { display: none; }
                .data-tenant input { font: 13px var(--mono); color: var(--ink); background: var(--surface); min-height: 36px; padding: 0 10px; border: 1px solid var(--control); border-radius: 8px; width: 18rem; max-width: 100%; box-sizing: border-box; }
                .data-tenant .hint { font-weight: 400; font-size: 13px; }
                @media (max-width: 720px) {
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
                  <label class="data-tenant" for="console-tenant" hidden>Tenant
                    <input id="console-tenant" type="text" spellcheck="false" autocomplete="off" aria-describedby="console-tenant-hint">
                    <span class="hint" id="console-tenant-hint">Browse rows and Open in SQL use it for the tenant column, as the repositories do.</span></label>
                  <div class="tabs" role="tablist" aria-label="Data views" id="data-tabs">
                    <button type="button" role="tab" id="data-tab-entities" aria-controls="data-entities" aria-selected="true" data-view="entities">Entities <span class="count" id="data-entity-count"></span></button>
                    <button type="button" role="tab" id="data-tab-repositories" aria-controls="data-repositories" aria-selected="false" tabindex="-1" data-view="repositories">Repositories <span class="count" id="data-repository-count"></span></button>
                  </div>
                  <div class="split" id="data-entities" role="tabpanel" aria-labelledby="data-tab-entities">
                    <ul class="picks" id="entity-list" aria-label="Entities"></ul>
                    <div class="pick-detail" id="entity-detail"></div>
                  </div>
                  <div class="split" id="data-repositories" role="tabpanel" aria-labelledby="data-tab-repositories" hidden>
                    <ul class="picks" id="repository-list" aria-label="Repositories"></ul>
                    <div class="pick-detail" id="repository-detail"></div>
                  </div>
                </section>
            """;

    static final String SCRIPT = """
                const dataSection = document.getElementById("data");
                const dataStatus = document.getElementById("data-status");
                let catalog = null;
                let moduleOf = new Map();
                const shortName = type => type.slice(type.lastIndexOf(".") + 1);
                const dataLink = (view, name, ...content) => el("a", { href: "#data/" + view + "/" + encodeURIComponent(name) }, ...(content.length ? content : [name]));
                // The address says which view and item show: #data/entities/Order, #data/repositories/Orders.
                function dataPath() {
                  const parts = location.hash.split("/");
                  if (parts[0] !== "#data") return null;
                  return { view: parts[1] === "repositories" ? "repositories" : "entities", name: parts[2] ? decodeURIComponent(parts[2]) : null };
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
                    // In the SQL workspace, as a table tab; a tenant-scoped table opens filtered to the tenant.
                    const tenant = tenantColumn ? tenantBox.value.trim() : "";
                    const dot = e.table.indexOf(".");
                    const conn = sqlWorkspace.schemaOf();
                    const schemaName = dot > 0 ? e.table.slice(0, dot) : conn ? conn.connection.schema : "public";
                    sqlWorkspace.openTable(schemaName, dot > 0 ? e.table.slice(dot + 1) : e.table, tenant ? { [tenantColumn.column]: "=" + tenant } : null);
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
                  const open = catalog.console ? el("button", { type: "button", className: "link open-console", textContent: "Open in SQL" }) : null;
                  if (open) open.addEventListener("click", () => {
                    // A tenant-scoped repository's filtered statements take the tenant last, as the generated code passes it.
                    const entity = catalog.entities.find(e => e.type === repo.entity);
                    const scoped = !across && entity && entity.columns.some(c => c.markers.includes("@TenantId"));
                    const values = Array(sqlWorkspace.placeholders(repo.statements[name])).fill("");
                    if (scoped && values.length && tenantBox.value.trim()) values[values.length - 1] = tenantBox.value.trim();
                    sqlWorkspace.openQuery(repo.statements[name], values, false);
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
                  const entities = catalog.entities, repos = catalog.repositories;
                  const entity = entities.find(e => e.name === path.name) || entities[0];
                  const repo = repos.find(r => r.name === path.name) || repos[0];
                  picks(document.getElementById("entity-list"), entities, "entities", entity, e => e.table);
                  picks(document.getElementById("repository-list"), repos, "repositories", repo, r => shortName(r.entity) + " · " + (r.methods.length === 1 ? "1 method" : r.methods.length + " methods"));
                  document.getElementById("entity-detail").replaceChildren(...(entity ? entityDetail(entity) : []));
                  document.getElementById("repository-detail").replaceChildren(...(repo ? repositoryDetail(repo) : []));
                }
                const tenantBox = document.getElementById("console-tenant");
                tenantBox.value = localStorage.getItem("marlin.console.tenant") || "";
                tenantBox.addEventListener("change", () => { try { localStorage.setItem("marlin.console.tenant", tenantBox.value.trim()); } catch { /* private mode */ } });
                window.addEventListener("hashchange", () => showData(false));
                Promise.all([getJson("/_marlin/api/data"), getJson("/_marlin/api/modules").catch(() => null)]).then(([c, modules]) => {
                  if (!c) return;
                  catalog = c;
                  (modules || []).forEach(m => (m.providers || []).forEach(p => moduleOf.set(p, m.name)));
                  dataSection.hidden = false;
                  if (c.console) {
                    // The console is on: the SQL workspace opens, and the query timeline gets an Open in SQL button on each statement.
                    sqlWorkspace.start(c.console);
                    document.querySelector(".data-tenant").hidden = !c.entities.some(e => e.columns.some(col => col.markers.includes("@TenantId")));
                    window.openInConsole = (sql, run) => sqlWorkspace.openQuery(sql, [], run);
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
