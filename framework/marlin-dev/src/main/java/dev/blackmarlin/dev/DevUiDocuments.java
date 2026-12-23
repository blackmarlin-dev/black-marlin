package dev.blackmarlin.dev;

/**
 * The Dev UI's Documents section (ADR 0047 M3): the {@code @Document} records and MongoDB
 * repositories from {@code /_marlin/api/mongo}, which marlin-mongo serves, and its read-only document
 * browser. Without marlin-mongo the route answers 404 and the section stays hidden. It reuses the
 * Data section's tabs, list and grid styles.
 */
final class DevUiDocuments {

    private DevUiDocuments() {
    }

    static final String STYLE = """
                #documents-status:empty { display: none; }
                #browse-about { margin: 0 0 12px; }
                .browse-form { display: grid; grid-template-columns: minmax(10rem, 16rem) minmax(0, 1fr); gap: 10px 16px; align-items: start; }
                .browse-form label.field { display: grid; gap: 4px; font-size: 13px; font-weight: 600; color: var(--muted); }
                .browse-form select, .browse-form input { font: 13px ui-monospace, monospace; color: var(--ink); background: var(--panel, #fff); min-height: 36px; padding: 0 10px; border: 1px solid var(--line); border-radius: 8px; width: 100%; box-sizing: border-box; }
                .browse-form textarea { font: 13px/1.5 ui-monospace, monospace; color: var(--ink); background: var(--panel, #fff); border: 1px solid var(--line); border-radius: 8px; padding: 8px 10px; min-height: 5.5rem; resize: vertical; width: 100%; box-sizing: border-box; }
                .browse-form .wide { grid-column: 1 / -1; }
                .browse-form select:hover, .browse-form input:hover, .browse-form textarea:hover { border-color: var(--muted); }
                .browse-pages { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin: 12px 0 8px; }
                .browse-pages[hidden] { display: none; }
                .browse-pages .hint { margin: 0 8px 0 0; }
                .doc-list { list-style: none; margin: 0; padding: 0; }
                .doc-list > li { border-top: 1px solid var(--line); }
                .doc-list > li:first-child { border-top: 0; }
                .doc-list pre { margin: 8px 0; padding: 8px 10px; background: var(--ground); border: 1px solid var(--line); border-radius: 6px; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; max-height: 420px; overflow: auto; }
                .doc-list summary { cursor: pointer; min-height: 36px; display: flex; gap: 12px; align-items: center; font: 13px ui-monospace, monospace; overflow: hidden; }
                .doc-list summary .doc-id { font-weight: 600; white-space: nowrap; }
                .doc-list summary .doc-preview { color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; min-width: 0; }
                .live-missing { color: var(--amber); font-weight: 600; }
                .pipeline { margin: 6px 0 0; padding-left: 20px; font-size: 12px; }
                .pipeline li { margin: 4px 0; }
                .pipeline code { overflow-wrap: anywhere; }
                @media (max-width: 720px) { .browse-form { grid-template-columns: minmax(0, 1fr); } }
            """;

    static final String MARKUP = """
                <section id="documents" aria-labelledby="documents-title" hidden>
                  <div class="head">
                    <div><h2 id="documents-title">Documents</h2><p class="hint">The MongoDB <code>@Document</code> records and repositories, as the processor read them when the app was built. Rebuild to see changes.</p></div>
                  </div>
                  <p id="documents-status" class="hint" role="status">Loading documents…</p>
                  <div class="tabs" role="tablist" aria-label="Document views" id="documents-tabs">
                    <button type="button" role="tab" id="documents-tab-records" aria-controls="documents-records" aria-selected="true" data-view="records">Documents <span class="count" id="documents-record-count"></span></button>
                    <button type="button" role="tab" id="documents-tab-repositories" aria-controls="documents-repositories" aria-selected="false" tabindex="-1" data-view="repositories">Repositories <span class="count" id="documents-repository-count"></span></button>
                    <button type="button" role="tab" id="documents-tab-browse" aria-controls="documents-browse" aria-selected="false" tabindex="-1" data-view="browse" hidden>Browse</button>
                  </div>
                  <div class="split" id="documents-records" role="tabpanel" aria-labelledby="documents-tab-records">
                    <ul class="picks" id="document-list" aria-label="Documents"></ul>
                    <div class="pick-detail" id="document-detail"></div>
                  </div>
                  <div class="split" id="documents-repositories" role="tabpanel" aria-labelledby="documents-tab-repositories" hidden>
                    <ul class="picks" id="mongo-repository-list" aria-label="Repositories"></ul>
                    <div class="pick-detail" id="mongo-repository-detail"></div>
                  </div>
                  <div class="console" id="documents-browse" role="tabpanel" aria-labelledby="documents-tab-browse" hidden>
                    <p class="hint" id="browse-about"></p>
                    <div class="browse-form">
                      <label class="field" for="browse-collection">Collection<select id="browse-collection"></select></label>
                      <label class="field" for="browse-sort">Sort<input id="browse-sort" type="text" spellcheck="false" autocomplete="off" placeholder="Empty: the order MongoDB returns them in"></label>
                      <label class="field wide" for="browse-filter">Filter
                        <textarea id="browse-filter" spellcheck="false" autocomplete="off" autocapitalize="off" placeholder="Empty: every document" aria-describedby="browse-keys"></textarea></label>
                    </div>
                    <div class="actions">
                      <button type="button" class="primary" id="browse-run">Find</button>
                      <span class="hint" id="browse-keys">MongoDB Extended JSON, such as <code>{"_id": {"$oid": "…"}}</code>. Ctrl+Enter finds (⌘+Enter on a Mac).</span>
                    </div>
                    <p id="browse-status" class="hint" role="status"></p>
                    <div class="browse-pages" id="browse-pages" hidden>
                      <p class="hint" id="browse-range"></p>
                      <button type="button" id="browse-previous">Previous</button>
                      <button type="button" id="browse-next">Next</button>
                    </div>
                    <ol class="doc-list" id="browse-result" aria-label="Documents found"></ol>
                  </div>
                </section>
            """;

    static final String SCRIPT = """
                (() => {
                  const section = document.getElementById("documents");
                  const status = document.getElementById("documents-status");
                  const browseTab = document.getElementById("documents-tab-browse");
                  const tabs = [...document.querySelectorAll("#documents-tabs [role=tab]")];
                  let catalog = null;
                  let live = null;
                  const moduleOf = new Map();
                  const short = type => type.slice(type.lastIndexOf(".") + 1);
                  const link = (view, name, ...content) => el("a", { href: "#documents/" + view + "/" + encodeURIComponent(name) }, ...(content.length ? content : [name]));
                  const none = text => el("span", { className: "none" }, text);
                  const th = text => el("th", { scope: "col" }, text);
                  // The address says which view and item show: #documents/records/Order, #documents/repositories/Orders, #documents/browse.
                  function path() {
                    const parts = location.hash.split("/");
                    if (parts[0] !== "#documents") return null;
                    const view = ["repositories", "browse"].includes(parts[1]) ? parts[1] : "records";
                    return { view: view === "browse" && browseTab.hidden ? "records" : view, name: parts[2] ? decodeURIComponent(parts[2]) : null };
                  }
                  function showView(view, focus) {
                    tabs.forEach(tab => {
                      const on = tab.dataset.view === view;
                      tab.setAttribute("aria-selected", String(on));
                      tab.tabIndex = on ? 0 : -1;
                      if (on && focus) tab.focus();
                      document.getElementById(tab.getAttribute("aria-controls")).hidden = !on;
                    });
                  }
                  tabs.forEach(tab => {
                    tab.addEventListener("click", () => { location.hash = "documents/" + tab.dataset.view; });
                    tab.addEventListener("keydown", e => {
                      const shown = tabs.filter(t => !t.hidden);
                      const at = shown.indexOf(tab);
                      const next = { ArrowRight: at + 1, ArrowLeft: at - 1, Home: 0, End: shown.length - 1 }[e.key];
                      if (next === undefined) return;
                      e.preventDefault();
                      history.replaceState(null, "", "#documents/" + shown[(next + shown.length) % shown.length].dataset.view);
                      show(true);
                    });
                  });
                  function picks(list, items, view, selected, sub) {
                    list.replaceChildren(...items.map(item => {
                      const a = link(view, item.name, el("span", { className: "pick-name" }, item.name), el("span", { className: "pick-sub" }, sub(item)));
                      if (item === selected) a.setAttribute("aria-current", "true");
                      return el("li", {}, a);
                    }));
                  }
                  function facts(rows) {
                    const dl = el("dl", { className: "facts-list" });
                    rows.filter(r => r).forEach(([label, value]) => dl.append(el("dt", {}, label), el("dd", {}, value)));
                    return dl;
                  }
                  const marks = list => list.length ? el("span", { className: "marks" }, ...list.map(m => el("code", { className: "mark" }, m))) : none("–");
                  const MARKS = { id: "@Id", createdAt: "@CreatedAt", updatedAt: "@UpdatedAt", createdBy: "@CreatedBy", updatedBy: "@UpdatedBy",
                    deletedAt: "@DeletedAt", tenant: "@TenantId", version: "@Version", unique: "@Unique", indexed: "@Index", ref: "@Ref",
                    encrypted: "@Encrypt" };
                  const pretty = text => { try { return JSON.stringify(JSON.parse(text), null, 2); } catch { return text; } };
                  function options(i) {
                    const out = [];
                    if (i.partial) out.push("where " + i.partial);
                    if (i.expireAfter) out.push("expires after " + i.expireAfter);
                    if (i.expireAfterSeconds !== undefined && i.expireAfterSeconds !== null) out.push("expires after " + i.expireAfterSeconds + " s");
                    return out.length ? el("code", {}, out.join(", ")) : none("–");
                  }
                  function indexTable(d) {
                    const state = live && live.find(c => c.collection === d.collection);
                    const built = state ? new Map(state.indexes.map(i => [i.name, i])) : null;
                    const rows = d.indexes.map(i => ({ ...i, declared: true, built: built ? built.has(i.name) : null }));
                    if (built) state.indexes.filter(i => i.name !== "_id_" && !d.indexes.some(x => x.name === i.name))
                      .forEach(i => rows.push({ ...i, declared: false, built: true }));
                    if (!rows.length) return [el("p", { className: "hint" }, "No indexes besides _id.")];
                    const out = [el("div", { className: "scroll" }, el("table", { className: "data" },
                      el("thead", {}, el("tr", {}, th("Name"), th("Keys"), th("Unique"), th("Options"), th("In MongoDB"))),
                      el("tbody", {}, ...rows.map(i => el("tr", {},
                        el("td", {}, el("code", {}, i.name)), el("td", {}, el("code", {}, i.keys)), el("td", {}, i.unique ? "yes" : "no"), el("td", {}, options(i)),
                        el("td", {}, !i.declared ? el("span", { className: "undeclared" }, "Not declared")
                          : i.built === null ? none("–") : i.built ? "Built" : el("span", { className: "live-missing" }, "Not built")))))))];
                    if (rows.some(i => i.built === false)) out.push(el("p", { className: "hint note" }, "Not built: the app builds declared indexes at startup, after migrations. It didn't, so ",
                      el("code", {}, "mongo.collections.apply"), " is false, or the app hasn't started with this record yet."));
                    if (rows.some(i => !i.declared)) out.push(el("p", { className: "hint note" }, "Not declared: the index exists in MongoDB but not on the record. Declare it with ",
                      el("code", {}, "@Index"), " or ", el("code", {}, "@Unique"), ", or drop it in a numbered ", el("code", {}, "@Migration"), "."));
                    return out;
                  }
                  function documentDetail(d) {
                    const repos = catalog.repositories.filter(r => r.document === d.name);
                    const module = repos.map(r => moduleOf.get(r.type)).find(m => m);
                    const state = live && live.find(c => c.collection === d.collection);
                    const browse = catalog.browser ? el("button", { type: "button", textContent: "Browse documents" }) : null;
                    if (browse) browse.addEventListener("click", () => openInBrowser(d.collection, "", true));
                    const out = [el("div", { className: "title-row" }, el("div", {}, el("h3", { className: "title" }, d.name), el("code", { className: "type" }, d.type)), browse),
                      facts([["Collection", el("code", {}, d.collection)],
                        ["Repository", repos.length ? el("span", { className: "names" }, ...repos.map(r => link("repositories", r.name))) : none("None")],
                        module ? ["Module", el("code", {}, module)] : null,
                        state ? ["In MongoDB", state.exists ? "About " + state.estimatedCount.toLocaleString() + (state.estimatedCount === 1 ? " document" : " documents")
                          : el("span", { className: "live-missing" }, "No collection yet: MongoDB creates it on the first insert")] : null])];
                    out.push(el("h4", {}, "Fields"));
                    out.push(el("div", { className: "scroll" }, el("table", { className: "data" },
                      el("thead", {}, el("tr", {}, th("Component"), th("Stored as"), th("Java type"), th("Markers"))),
                      el("tbody", {}, ...d.fields.map(f => el("tr", {},
                        el("td", {}, el("code", {}, f.component)), el("td", {}, el("code", {}, f.field)), el("td", {}, el("code", {}, f.javaType)),
                        el("td", {}, marks(f.markers.map(m => m === "ref" && f.ref ? "@Ref(" + f.ref + ")"
                          : m === "searchable" ? "@Encrypt(searchable, hash in " + f.field + "_idx)" : MARKS[m] || m)))))))));
                    if (d.fields.some(f => f.markers.includes("encrypted") || f.markers.includes("searchable"))) {
                      out.push(el("p", { className: "hint" }, "Encrypted fields hold ciphertext in MongoDB, and the document browser shows them as stored. ",
                        "The app decrypts them with the keys in ", el("code", {}, "marlin.encryption"), "."));
                    }
                    out.push(el("h4", {}, "Indexes"));
                    out.push(...indexTable(d));
                    if (!live && !catalog.browser) out.push(el("p", { className: "hint" }, "Whether each index is built shows when the document browser is on: in the dev profile, from this machine."));
                    out.push(el("details", { className: "built-in" }, el("summary", {}, "Validator ($jsonSchema)"),
                      el("p", { className: "hint" }, "Applied to the collection at startup, with the indexes. MongoDB refuses a write that doesn't match it."),
                      el("pre", { className: "sql-block" }, el("code", {}, pretty(d.schema)))));
                    return out;
                  }
                  const KINDS = { derived: "Written from the method's name", query: "@Query", aggregate: "@Aggregate pipeline" };
                  function repositoryDetail(r) {
                    const doc = catalog.documents.find(d => d.name === r.document);
                    const module = moduleOf.get(r.type);
                    const out = [el("h3", { className: "title" }, r.name), el("code", { className: "type" }, r.type),
                      facts([["Document", doc ? link("records", doc.name) : el("code", {}, r.document)],
                        doc ? ["Collection", el("code", {}, doc.collection)] : null,
                        module ? ["Module", el("code", {}, module)] : null,
                        r.tenantScoped ? ["Tenants", "Every read and write adds the current tenant to the filter"] : null,
                        r.softDelete ? ["Deletes", "Soft: reads skip deleted documents, and restoreById and purgeById exist"] : null])];
                    out.push(el("h4", {}, r.methods.length === 1 ? "1 method" : r.methods.length + " methods"));
                    if (!r.methods.length) out.push(el("p", { className: "hint" }, "Only the built-in methods, below."));
                    out.push(el("ul", { className: "method-list" }, ...r.methods.map(m => {
                      const body = m.kind === "aggregate"
                        ? el("ol", { className: "pipeline", ariaLabel: "Stages" }, ...m.pipeline.map(s => el("li", {}, el("code", {}, s))))
                        : el("pre", { className: "sql-block" }, el("code", {}, m.filter));
                      let open = null;
                      if (catalog.browser && doc && m.kind !== "aggregate") {
                        open = el("button", { type: "button", className: "link open-console", textContent: "Open in browser" });
                        open.addEventListener("click", () => openInBrowser(doc.collection, m.filter, false));
                      }
                      const extra = (r.tenantScoped ? ["matches the current tenant"] : []).concat(r.softDelete ? ["skips deleted documents"] : []);
                      const scope = !extra.length ? null : m.kind === "aggregate"
                        ? "The repository puts a $match stage first that " + extra.join(" and ") + "."
                        : "The repository also " + extra.join(" and ") + ".";
                      return el("li", {}, el("code", { className: "signature" }, m.signature), el("p", { className: "kind" }, KINDS[m.kind] || m.kind), body,
                        scope ? el("p", { className: "hint" }, scope) : null, open);
                    })));
                    out.push(el("details", { className: "built-in" }, el("summary", {}, "Built-in methods (" + r.builtIn.length + ")"),
                      el("p", { className: "hint" }, r.builtIn.join(", "))));
                    return out;
                  }
                  function show(focus) {
                    if (!catalog) return;
                    const p = path() || { view: "records", name: null };
                    showView(p.view, focus);
                    if (p.view === "browse") return;
                    const docs = catalog.documents, repos = catalog.repositories;
                    const doc = docs.find(d => d.name === p.name) || docs[0];
                    const repo = repos.find(r => r.name === p.name) || repos[0];
                    picks(document.getElementById("document-list"), docs, "records", doc, d => d.collection);
                    picks(document.getElementById("mongo-repository-list"), repos, "repositories", repo, r => r.document + " · " + (r.methods.length === 1 ? "1 method" : r.methods.length + " methods"));
                    document.getElementById("document-detail").replaceChildren(...(doc ? documentDetail(doc) : []));
                    document.getElementById("mongo-repository-detail").replaceChildren(...(repo ? repositoryDetail(repo) : [el("p", { className: "hint" }, "No MongoDB repositories yet.")]));
                  }
                  // ---- The browser: one page of a declared collection, read-only, from this machine only.
                  const collectionBox = document.getElementById("browse-collection");
                  const filterBox = document.getElementById("browse-filter");
                  const sortBox = document.getElementById("browse-sort");
                  const runButton = document.getElementById("browse-run");
                  const browseStatus = document.getElementById("browse-status");
                  const result = document.getElementById("browse-result");
                  const pages = document.getElementById("browse-pages");
                  const previous = document.getElementById("browse-previous");
                  const next = document.getElementById("browse-next");
                  let skip = 0;
                  let running = false;
                  let last = null;
                  function preview(doc) {
                    const { _id, ...rest } = doc;
                    const text = JSON.stringify(rest);
                    return text.length > 160 ? text.slice(0, 160) + "…" : text;
                  }
                  const idText = id => id === undefined ? "(no _id)" : typeof id === "object" && id !== null && id.$oid ? id.$oid : JSON.stringify(id);
                  function showFound(r) {
                    last = r;
                    const docs = r.documents.map(text => JSON.parse(text));
                    const from = r.skip + 1, to = r.skip + docs.length;
                    const total = r.totalCapped ? "more than " + r.total.toLocaleString() : r.total.toLocaleString();
                    const paged = r.skip > 0 || r.more;
                    say(browseStatus, !docs.length ? (r.skip ? "No more documents." : "No documents match. Check the filter, or that the collection has data.")
                      : (paged ? "Found" : (docs.length === 1 ? "1 document" : docs.length + " documents") + ", found") + " in " + ms(r.tookMs) + ".", false);
                    // Only results longer than a page get Previous and Next.
                    pages.hidden = !paged;
                    document.getElementById("browse-range").textContent = docs.length ? from.toLocaleString() + "–" + to.toLocaleString() + " of " + total : "";
                    previous.setAttribute("aria-disabled", String(r.skip === 0));
                    next.setAttribute("aria-disabled", String(!r.more));
                    result.replaceChildren(...docs.map(d => el("li", {}, el("details", {},
                      el("summary", {}, el("span", { className: "doc-id" }, idText(d._id)), el("span", { className: "doc-preview" }, preview(d))),
                      el("pre", {}, el("code", {}, JSON.stringify(d, null, 2)))))));
                  }
                  function find(from) {
                    if (running) return;
                    running = true;
                    runButton.setAttribute("aria-disabled", "true");
                    say(browseStatus, "Finding…", false);
                    const body = { collection: collectionBox.value, filter: filterBox.value.trim(), sort: sortBox.value.trim(), skip: from };
                    fetch("/_marlin/api/mongo/find", { method: "POST", headers: { "X-Marlin-Dev": "1", "Content-Type": "application/json" }, body: JSON.stringify(body) })
                      .then(r => r.json().then(b => { if (!r.ok) throw new Error(b.detail || "HTTP " + r.status); return b; }, () => { throw new Error("HTTP " + r.status); }))
                      .then(r => { skip = from; showFound(r); })
                      .catch(e => { result.replaceChildren(); pages.hidden = true; say(browseStatus, e.message, true); })
                      .finally(() => { running = false; runButton.removeAttribute("aria-disabled"); });
                  }
                  function openInBrowser(collection, filter, run) {
                    collectionBox.value = collection;
                    filterBox.value = filter;
                    location.hash = "documents/browse";
                    filterBox.focus();
                    if (/\\?\\d/.test(filter)) say(browseStatus, "Replace each ?0, ?1 … with a value, then find.", false);
                    if (run) find(0);
                  }
                  runButton.addEventListener("click", () => find(0));
                  previous.addEventListener("click", () => { if (last && skip > 0) find(Math.max(0, skip - last.limit)); });
                  next.addEventListener("click", () => { if (last && last.more) find(skip + last.limit); });
                  [filterBox, sortBox].forEach(box => box.addEventListener("keydown", e => {
                    if (e.key === "Enter" && (e.ctrlKey || e.metaKey)) { e.preventDefault(); find(0); }
                  }));
                  window.addEventListener("hashchange", () => show(false));
                  Promise.all([getJson("/_marlin/api/mongo"), getJson("/_marlin/api/modules").catch(() => null)]).then(([c, modules]) => {
                    if (!c) return;
                    catalog = c;
                    (modules || []).forEach(m => (m.providers || []).forEach(p => moduleOf.set(p, m.name)));
                    section.hidden = false;
                    document.getElementById("documents-record-count").textContent = "(" + c.documents.length + ")";
                    document.getElementById("documents-repository-count").textContent = "(" + c.repositories.length + ")";
                    say(status, "", false);
                    if (c.browser) {
                      browseTab.hidden = false;
                      document.getElementById("browse-about").textContent = "Read-only. Up to " + c.browser.maxDocuments + " documents a page and "
                        + (c.browser.timeoutMs / 1000) + " s a read. It reads every tenant's documents, deleted ones included; the repositories filter those.";
                      collectionBox.replaceChildren(...c.documents.map(d => el("option", { value: d.collection, textContent: d.collection })));
                      getJson("/_marlin/api/mongo/collections").then(l => { live = l ? l.collections : null; show(false); })
                        .catch(e => say(status, "Couldn't read the collections from MongoDB (" + e.message + "). The catalog below is from the build.", true));
                    }
                    show(false);
                  }).catch(e => {
                    section.hidden = false;
                    say(status, "Couldn't load the documents (" + e.message + "). Is the app still running?", true);
                  });
                })();
            """;
}
