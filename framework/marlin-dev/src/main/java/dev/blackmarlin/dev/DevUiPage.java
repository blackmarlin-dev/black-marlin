package dev.blackmarlin.dev;

/** The Dev UI page. Plain HTML and a little script; it calls the /_marlin/api endpoints. */
final class DevUiPage {

    private DevUiPage() {
    }

    static final String HTML = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <title>Dev UI · Black Marlin</title>
          <style>
            :root { --ink: #0A0F1A; --blue: #1D4ED8; --ground: #F5F7FA; --line: #DDE3EC; --muted: #4A5568; --red: #B91C1C; --amber: #92400E; }
            body { margin: 0; font-family: system-ui, sans-serif; background: var(--ground); color: var(--ink); }
            header { background: var(--ink); color: #fff; padding: 20px 32px; display: flex; gap: 16px; align-items: baseline; flex-wrap: wrap; }
            header h1 { margin: 0; font-size: 22px; }
            header span { color: #C7D2FE; font-size: 14px; }
            main { max-width: 1100px; margin: 0 auto; padding: 24px 32px; display: grid; grid-template-columns: minmax(0, 1fr); gap: 24px; }
            section { background: #fff; border: 1px solid var(--line); border-radius: 12px; padding: 20px; overflow-x: auto; }
            h2 { margin: 0 0 12px; font-size: 18px; }
            table { border-collapse: collapse; width: 100%; font-size: 14px; }
            th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--line); vertical-align: top; }
            th { color: var(--muted); font-weight: 600; }
            code { font-family: ui-monospace, monospace; font-size: 13px; }
            .method { font-weight: 700; color: var(--blue); }
            a { color: var(--blue); }
            :focus-visible { outline: 2px solid var(--blue); outline-offset: 2px; }
            .head { display: flex; gap: 16px; align-items: flex-start; justify-content: space-between; margin-bottom: 8px; }
            .head h2 { margin-bottom: 4px; }
            .hint { margin: 0; color: var(--muted); font-size: 14px; }
            button { font: inherit; font-size: 14px; color: var(--ink); background: #fff; border: 1px solid var(--line); border-radius: 8px; padding: 0 14px; min-height: 40px; cursor: pointer; }
            button:hover { border-color: var(--blue); color: var(--blue); }
            button:disabled { color: var(--muted); border-color: var(--line); cursor: default; }
            #queries-status:empty { display: none; }
            #queries-status { margin: 12px 0 0; }
            #queries-status.error { color: var(--red); }
            .request { border-top: 1px solid var(--line); }
            .request:first-child { border-top: 0; }
            #requests { margin-top: 12px; }
            .request summary { display: grid; grid-template-columns: 16px 4.5rem 4rem minmax(0, 1fr) 3rem 5.5rem 11.5rem; gap: 10px; align-items: baseline; padding: 10px 4px; cursor: pointer; list-style: none; font-size: 14px; border-radius: 6px; }
            .request summary::-webkit-details-marker { display: none; }
            .request summary:hover { background: var(--ground); }
            .request summary::before { content: ""; width: 0; height: 0; border-style: solid; border-width: 5px 0 5px 7px; border-color: transparent transparent transparent var(--muted); align-self: center; }
            .request[open] summary::before { transform: rotate(90deg); }
            .path { min-width: 0; overflow-wrap: anywhere; }
            .loop { color: var(--amber); font-weight: 600; white-space: nowrap; }
            .num { font-variant-numeric: tabular-nums; text-align: right; white-space: nowrap; }
            .when { color: var(--muted); font-variant-numeric: tabular-nums; }
            .status-ok { color: #166534; }
            .status-client { color: var(--amber); }
            .status-error { color: var(--red); font-weight: 700; }
            .detail { padding: 4px 4px 16px 30px; }
            .detail p { margin: 0 0 10px; font-size: 14px; }
            .warn { color: var(--amber); }
            div.warn { margin-bottom: 10px; font-size: 14px; }
            .warn ul { margin: 6px 0 0; padding-left: 20px; }
            .warn code { color: var(--ink); }
            .scroll { overflow-x: auto; }
            .statements td { padding: 6px 10px; }
            .statements .sql { white-space: pre-wrap; overflow-wrap: anywhere; min-width: 18rem; }
            .track { position: relative; width: 160px; height: 10px; margin-top: 4px; background: var(--ground); border: 1px solid var(--line); border-radius: 2px; }
            .bar { position: absolute; top: 0; bottom: 0; min-width: 2px; background: var(--blue); }
            .bar.repeated { background: var(--amber); }
            .bar.call { background: #0F766E; }
            h3.sub { margin: 18px 0 6px; font-size: 14px; font-weight: 600; }
            .bar.failed { background: var(--red); }
            .again { color: var(--amber); font-weight: 600; margin-right: 6px; }
            .failed-text { color: var(--red); font-weight: 600; }
            .sr { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; }
            @media (max-width: 720px) {
              main { padding: 16px; }
              header { padding: 16px; }
              .request summary { display: flex; flex-wrap: wrap; gap: 4px 12px; }
              .request summary .path { order: 1; flex-basis: 100%; padding-left: 28px; }
              .request summary .num { text-align: left; }
              .detail { padding-left: 4px; }
              .statements tr { display: grid; grid-template-columns: 2rem minmax(96px, 1fr) auto auto; column-gap: 8px; border-bottom: 1px solid var(--line); }
              .statements th, .statements td { border-bottom: 0; }
              .statements th:last-child { display: none; }
              .statements .sql { grid-column: 2 / -1; min-width: 0; padding-top: 0; }
              .track { width: auto; }
            }
          </style>
        </head>
        <body>
          <header><h1>Black Marlin Dev UI</h1><span id="info">Loading…</span></header>
          <main>
            <section aria-labelledby="queries-title">
              <div class="head">
                <div><h2 id="queries-title">Queries</h2><p class="hint">The SQL each request ran and the calls it made to other services, newest first. The last 50 requests are kept.</p></div>
                <button type="button" id="refresh">Refresh</button>
              </div>
              <p id="queries-status" class="hint" role="status">Loading requests…</p>
              <div id="requests"></div>
            </section>
            <section><h2>Routes</h2><table><thead><tr><th>Method</th><th>Path</th><th>Handler</th></tr></thead><tbody id="routes"></tbody></table></section>
            <section><h2>Configuration</h2><table><thead><tr><th>Key</th><th>Value</th><th>Source</th></tr></thead><tbody id="config"></tbody></table></section>
            <section><h2>Links</h2><p><a href="/docs">API docs (Swagger UI)</a> · <a href="/openapi.json">OpenAPI spec</a> · <a href="/health">Health</a></p></section>
          </main>
          <script>
            const cell = (text, cls) => { const td = document.createElement("td"); const c = document.createElement("code"); c.textContent = text; if (cls) c.className = cls; td.append(c); return td; };
            const el = (tag, props, ...children) => { const e = document.createElement(tag); Object.assign(e, props || {}); e.append(...children.filter(c => c !== null && c !== undefined)); return e; };
            const ms = v => (v < 1 ? v.toFixed(2) : v < 100 ? v.toFixed(1) : Math.round(v).toString()) + " ms";
            const open = new Set();
            const statusClass = s => s >= 500 ? "status-error" : s >= 400 ? "status-client" : "status-ok";
            function request(r) {
              const loops = r.repeated.filter(x => x.loop);
              const loop = loops[0];
              const when = new Date(r.at).toLocaleTimeString([], { hour12: false });
              const summary = el("summary", {},
                el("span", { className: "when" }, when),
                el("code", { className: "method" }, r.method),
                el("span", { className: "path" }, el("code", {}, r.path), loop ? el("span", { className: "loop" }, " · likely a loop") : null),
                el("span", { className: "num " + statusClass(r.status) }, String(r.status)),
                el("span", { className: "num" }, ms(r.ms)),
                el("span", { className: "num" }, (r.count === 1 ? "1 statement" : r.count + " statements") + (r.callCount ? (r.callCount === 1 ? ", 1 call" : ", " + r.callCount + " calls") : "")));
              const detail = el("div", { className: "detail" });
              if (r.route && r.route !== r.path) detail.append(el("p", { className: "hint" }, "Route ", el("code", {}, r.route)));
              const advice = ["A query per row is usually a loop: load the rows together, with a result shape or ", el("code", {}, "= any(?)"), "."];
              if (loops.length === 1) detail.append(el("p", { className: "warn" }, "This statement ran " + loop.times + " times: ", el("code", {}, loop.sql), ". ", ...advice));
              if (loops.length > 1) detail.append(el("div", { className: "warn" }, el("p", {}, "These statements ran again and again. ", ...advice),
                el("ul", {}, ...loops.map(x => el("li", {}, x.times + " times: ", el("code", {}, x.sql))))));
              if (r.count === 0) {
                detail.append(el("p", { className: "hint" }, "This request ran no SQL."));
              } else {
                detail.append(el("p", { className: "hint" }, r.count + (r.count === 1 ? " statement" : " statements") + ", " + ms(r.sqlMs) + " in the database out of " + ms(r.ms) + "."));
                if (r.count > r.statements.length) detail.append(el("p", { className: "hint" }, "Showing the first " + r.statements.length + " of " + r.count + "."));
                detail.append(statements(r));
              }
              if (r.callCount) {
                const callMs = r.calls.reduce((sum, c) => sum + c.ms, 0);
                detail.append(el("h3", { className: "sub" }, "Calls to other services"));
                detail.append(el("p", { className: "hint" }, (r.callCount === 1 ? "1 call, " : r.callCount + " calls, together ") + ms(callMs) + "; the request took " + ms(r.ms) + "."));
                if (r.callCount > r.calls.length) detail.append(el("p", { className: "hint" }, "Showing the first " + r.calls.length + " of " + r.callCount + "."));
                detail.append(calls(r));
              }
              const d = el("details", { className: "request", open: open.has(r.id) }, summary, detail);
              d.addEventListener("toggle", () => d.open ? open.add(r.id) : open.delete(r.id));
              return d;
            }
            function statements(r) {
              const times = new Map(r.repeated.map(x => [x.sql, x]));
              const span = Math.max(r.ms, ...r.statements.map(s => s.startMs + s.ms), 0.01);
              const body = el("tbody");
              r.statements.forEach((s, i) => {
                const again = times.get(s.sql);
                const bar = el("span", { className: "bar" + (s.failed ? " failed" : again && again.loop ? " repeated" : "") });
                bar.style.left = Math.min(100, s.startMs / span * 100) + "%";
                bar.style.width = Math.min(100, s.ms / span * 100) + "%";
                const track = el("div", { className: "track", role: "img", ariaLabel: "Starts at " + ms(s.startMs) + ", takes " + ms(s.ms) }, bar);
                body.append(el("tr", { role: "row" },
                  el("td", { className: "num", role: "cell" }, String(i + 1)),
                  el("td", { role: "cell" }, track),
                  el("td", { className: "num", role: "cell" }, ms(s.ms)),
                  el("td", { className: "num", role: "cell" }, s.failed ? el("span", { className: "failed-text" }, "failed") : String(s.rows)),
                  el("td", { className: "sql", role: "cell" }, again ? el("span", { className: "again", title: "The same SQL ran " + again.times + " times in this request" }, again.times + "×", el("span", { className: "sr" }, " same SQL in this request")) : null, el("code", {}, s.sql))));
              });
              const th = (text, cls) => el("th", { className: cls || "", role: "columnheader", scope: "col" }, text);
              return el("div", { className: "scroll" }, el("table", { className: "statements", role: "table" },
                el("thead", {}, el("tr", { role: "row" }, th("#", "num"), th("Timeline"), th("Time", "num"), th("Rows", "num"), th("SQL"))), body));
            }
            function calls(r) {
              const span = Math.max(r.ms, ...r.calls.map(c => c.startMs + c.ms), 0.01);
              const body = el("tbody");
              r.calls.forEach((c, i) => {
                const bar = el("span", { className: "bar call" + (c.failed ? " failed" : "") });
                bar.style.left = Math.min(100, c.startMs / span * 100) + "%";
                bar.style.width = Math.min(100, c.ms / span * 100) + "%";
                const track = el("div", { className: "track", role: "img", ariaLabel: "Starts at " + ms(c.startMs) + ", takes " + ms(c.ms) }, bar);
                const answer = c.status === null ? el("span", { className: "failed-text" }, "no answer")
                  : el("span", { className: statusClass(c.status) }, String(c.status));
                body.append(el("tr", { role: "row" },
                  el("td", { className: "num", role: "cell" }, String(i + 1)),
                  el("td", { role: "cell" }, track),
                  el("td", { className: "num", role: "cell" }, ms(c.ms)),
                  el("td", { className: "num", role: "cell" }, answer),
                  el("td", { className: "sql", role: "cell" }, el("code", {}, c.method + " " + c.target))));
              });
              const th = (text, cls) => el("th", { className: cls || "", role: "columnheader", scope: "col" }, text);
              return el("div", { className: "scroll" }, el("table", { className: "statements", role: "table", ariaLabel: "Calls to other services" },
                el("thead", {}, el("tr", { role: "row" }, th("#", "num"), th("Timeline"), th("Time", "num"), th("Status", "num"), th("Call"))), body));
            }
            const refresh = document.getElementById("refresh");
            const status = document.getElementById("queries-status");
            function loadQueries() {
              refresh.disabled = true;
              refresh.textContent = "Refreshing…";
              fetch("/_marlin/api/queries").then(r => { if (!r.ok) throw new Error("HTTP " + r.status); return r.json(); }).then(q => {
                status.className = "hint";
                status.textContent = q.requests.length ? "" : "No requests yet. Call one of your routes, then refresh: the SQL it ran and the calls it made show here.";
                document.getElementById("requests").replaceChildren(...q.requests.map(request));
              }).catch(e => {
                status.className = "hint error";
                status.textContent = "Couldn't load the queries (" + e.message + "). Is the app still running?";
              }).finally(() => { refresh.disabled = false; refresh.textContent = "Refresh"; });
            }
            refresh.addEventListener("click", loadQueries);
            document.addEventListener("visibilitychange", () => { if (!document.hidden) loadQueries(); });
            loadQueries();
            fetch("/_marlin/api/info").then(r => r.json()).then(i => {
              document.getElementById("info").textContent = `v${i.version} · profiles: ${i.profiles.join(", ") || "none"} · Java ${i.java} · up ${i.uptimeSeconds}s`;
            });
            fetch("/_marlin/api/routes").then(r => r.json()).then(routes => {
              const body = document.getElementById("routes");
              routes.filter(r => !r.internal).forEach(r => { const tr = document.createElement("tr"); tr.append(cell(r.method, "method"), cell(r.path), cell(r.source)); body.append(tr); });
            });
            fetch("/_marlin/api/config").then(r => r.json()).then(config => {
              const body = document.getElementById("config");
              Object.entries(config).forEach(([k, v]) => { const tr = document.createElement("tr"); tr.append(cell(k), cell(v.value), cell(v.source)); body.append(tr); });
            });
          </script>
        </body>
        </html>
        """;
}
