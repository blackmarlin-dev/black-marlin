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
            button:disabled, button[aria-disabled="true"] { color: var(--muted); border-color: var(--line); cursor: default; }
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
            #jobs-status:empty, #jobs-note:empty { display: none; }
            #jobs-status.error { color: var(--red); }
            #jobs-note { margin: 4px 0 0; }
            .jobs { margin-top: 12px; }
            .jobs td { padding: 12px 10px; }
            .job-name { font-weight: 600; overflow-wrap: anywhere; }
            .source { color: var(--muted); font-size: 12px; overflow-wrap: anywhere; }
            .jobs .schedule div + div { margin-top: 4px; }
            .jobs .schedule code { white-space: nowrap; }
            .jobs .facts { color: var(--muted); font-size: 13px; margin: 2px 0 0; }
            .jobs .facts.warn { color: var(--amber); }
            .jobs .error-text { display: block; margin-top: 4px; color: var(--red); white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; }
            .jobs .action, .jobs .next { text-align: right; white-space: nowrap; }
            .jobs .next { text-align: left; }
            .running { color: var(--blue); font-weight: 600; }
            #queues-status:empty, #queues-note:empty, #queue-jobs-status:empty { display: none; }
            #queues-status.error, #queue-jobs-status.error { color: var(--red); }
            #queues-note { margin: 4px 0 0; }
            .queues { margin-top: 12px; }
            .queues td, .queues th { white-space: nowrap; }
            .queues td:first-child { white-space: normal; }
            .queues tr.selected td { background: var(--ground); }
            button.link { border: 0; background: none; padding: 0; min-height: 0; color: var(--blue); font: inherit; text-decoration: underline; text-underline-offset: 2px; }
            button.link:hover { color: var(--ink); }
            button.count { min-height: 32px; padding: 0 10px; font-variant-numeric: tabular-nums; }
            .queues .plain { display: inline-block; line-height: 32px; padding: 0 11px; font-variant-numeric: tabular-nums; }
            .count-failed { color: var(--red); font-weight: 700; }
            .states { display: flex; flex-wrap: wrap; gap: 8px; margin: 8px 0 12px; }
            .states button[aria-pressed="true"] { border-color: var(--blue); color: var(--blue); font-weight: 600; }
            #queue-jobs { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 4px; }
            .qjobs { list-style: none; margin: 0; padding: 0; }
            .qjob { border-top: 1px solid var(--line); padding: 12px 0; display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 4px 16px; }
            .qjob:first-child { border-top: 0; }
            .qjob .id { overflow-wrap: anywhere; font-weight: 600; }
            .qjob .facts { color: var(--muted); font-size: 13px; }
            .qjob .payload { grid-column: 1 / -1; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; background: var(--ground); border: 1px solid var(--line); border-radius: 6px; padding: 6px 8px; }
            .qjob .error-text { grid-column: 1 / -1; margin: 0; color: var(--red); white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; font-family: ui-monospace, monospace; }
            .qjob .actions { grid-column: 2; grid-row: 1 / span 2; display: flex; gap: 8px; align-items: flex-start; }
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
              .jobs thead { display: none; }
              .jobs tr { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px 12px; padding: 14px 0; border-bottom: 1px solid var(--line); }
              .jobs td { padding: 0; border-bottom: 0; }
              .jobs td.wide { grid-column: 1 / -1; }
              .jobs td.wide::before { content: attr(data-label); display: block; color: var(--muted); font-size: 12px; font-weight: 600; margin-bottom: 2px; }
              .jobs .action { grid-column: 2; grid-row: 1; }
              .queues thead { display: none; }
              .queues tr { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px 12px; padding: 12px 8px; border-bottom: 1px solid var(--line); }
              .queues td { padding: 0; border-bottom: 0; text-align: left; }
              .queues td:first-child { grid-column: 1 / -1; }
              .queues td.num::before { content: attr(data-label); display: block; color: var(--muted); font-size: 12px; font-weight: 600; }
              .queues .plain { padding-left: 0; }
              .qjob { grid-template-columns: minmax(0, 1fr); }
              .qjob .actions { grid-column: 1; grid-row: auto; order: 5; }
              .jobs td.num { text-align: left; }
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
            <section id="jobs-section" aria-labelledby="jobs-title" hidden>
              <div class="head">
                <div><h2 id="jobs-title">Jobs</h2><p class="hint">The app's @Cron and @Every jobs. Run now starts a run on this instance straight away, without the lock.</p>
                  <p id="jobs-note" class="hint"></p></div>
                <button type="button" id="jobs-refresh">Refresh</button>
              </div>
              <p id="jobs-status" class="hint" role="status">Loading jobs…</p>
              <div class="scroll"><table class="jobs" hidden><thead><tr><th>Job</th><th>Schedule</th><th class="next">Next run</th><th>Last run</th><th class="num">Runs</th><th><span class="sr">Actions</span></th></tr></thead><tbody id="jobs"></tbody></table></div>
            </section>
            <section id="queues-section" aria-labelledby="queues-title" hidden>
              <div class="head">
                <div><h2 id="queues-title">Queues</h2><p class="hint">Background jobs by queue. Pick a count to see those jobs; failed jobs can be retried or removed.</p>
                  <p id="queues-note" class="hint"></p></div>
                <button type="button" id="queues-refresh">Refresh</button>
              </div>
              <p id="queues-status" class="hint" role="status">Loading queues…</p>
              <div class="scroll"><table class="queues" hidden><thead><tr><th>Queue</th><th class="num">Waiting</th><th class="num">Delayed</th><th class="num">Active</th><th class="num">Completed</th><th class="num">Failed</th><th class="num">At once</th></tr></thead><tbody id="queues"></tbody></table></div>
              <div id="queue-jobs" hidden>
                <h3 class="sub" id="queue-jobs-title"></h3>
                <div class="states" role="group" aria-labelledby="queue-jobs-title"></div>
                <p id="queue-jobs-status" class="hint" role="status" tabindex="-1"></p>
                <ul class="qjobs" id="queue-job-list"></ul>
              </div>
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
            const jobsSection = document.getElementById("jobs-section");
            const jobsRefresh = document.getElementById("jobs-refresh");
            const jobsStatus = document.getElementById("jobs-status");
            const jobsTable = jobsSection.querySelector("table");
            let jobsPoll = null;
            let jobsMessage = null;
            const span = seconds => { const a = Math.abs(seconds); return a < 60 ? Math.max(1, Math.round(a)) + " s" : a < 3600 ? Math.round(a / 60) + " min" : a < 86400 ? Math.round(a / 3600) + " h" : Math.round(a / 86400) + " d"; };
            const relative = iso => { const d = (Date.parse(iso) - Date.now()) / 1000; return d >= 0 ? "in " + span(d) : span(d) + " ago"; };
            const stamp = iso => el("time", { dateTime: iso, title: new Date(iso).toLocaleString() }, relative(iso));
            function lastRun(j) {
              const out = [];
              if (j.running) out.push(el("div", { className: "running" }, "Running now"));
              if (!j.last) {
                if (!j.running) out.push(el("span", { className: "hint" }, "Not run yet"));
              } else {
                const l = j.last;
                out.push(el("div", {}, el("span", { className: l.ok ? "status-ok" : "failed-text" }, l.ok ? "OK" : "Failed"), " · ", stamp(l.startedAt), l.manual ? " · by hand" : ""));
                out.push(el("div", { className: "facts" }, ms(l.ms) + " · " + l.statements + (l.statements === 1 ? " statement" : " statements")));
                if (l.error) out.push(el("code", { className: "error-text" }, l.error));
              }
              if (j.skipped) out.push(el("div", { className: "facts warn" }, j.skipped + " skipped: the run before was still going"));
              if (j.elsewhere) out.push(el("div", { className: "facts" }, j.elsewhere + " ran on another instance"));
              return out;
            }
            function job(j) {
              const run = el("button", { type: "button", textContent: j.running ? "Running…" : "Run now" });
              run.dataset.job = j.name;
              run.setAttribute("aria-disabled", String(j.running));
              run.setAttribute("aria-label", j.running ? j.name + " is running" : "Run " + j.name + " now");
              run.addEventListener("click", () => { if (run.getAttribute("aria-disabled") !== "true") runJob(j.name, run); });
              const td = (label, cls, ...children) => { const c = el("td", { className: cls }, ...children); c.dataset.label = label; return c; };
              return el("tr", {},
                td("Job", "", el("div", { className: "job-name" }, j.name), el("code", { className: "source" }, j.source)),
                td("Schedule", "wide schedule", ...(j.schedules.length ? j.schedules.map(s => el("div", {}, el("code", {}, s))) : [el("span", { className: "hint" }, "Off: its schedule is set to -")])),
                td("Next run", "wide next", j.next ? stamp(j.next) : el("span", { className: "hint" }, j.schedules.length ? "Not planned here" : "Never")),
                td("Last run", "wide", ...lastRun(j)),
                td("Runs", "wide num", String(j.runs), j.failures ? el("div", { className: "failed-text" }, j.failures + " failed") : null),
                td("", "action", run));
            }
            function runJob(name, button) {
              button.setAttribute("aria-disabled", "true");
              button.textContent = "Starting…";
              fetch("/_marlin/api/jobs/run?name=" + encodeURIComponent(name), { method: "POST", headers: { "X-Marlin-Dev": "1" } })
                .then(r => r.ok ? null : r.json().then(p => { throw new Error(p.detail || "HTTP " + r.status); }, () => { throw new Error("HTTP " + r.status); }))
                .then(() => { jobsMessage = { text: "Started " + name + ".", error: false }; })
                .catch(e => { jobsMessage = { text: "Couldn't start " + name + ": " + e.message, error: true }; })
                .finally(loadJobs);
            }
            function loadJobs() {
              clearTimeout(jobsPoll);
              jobsRefresh.disabled = true;
              fetch("/_marlin/api/jobs").then(r => {
                if (r.status === 404) return null;
                if (!r.ok) throw new Error("HTTP " + r.status);
                return r.json();
              }).then(data => {
                if (!data) { jobsSection.hidden = true; return; }
                jobsSection.hidden = false;
                const note = document.getElementById("jobs-note");
                note.textContent = (data.enabled ? "" : "Jobs don't run on their schedule here: set marlin.scheduler.enabled: true to turn them on. ")
                  + (data.lock ? "Lock: " + data.lock + ", so each scheduled run happens once across instances." : "No lock: if you run several instances, each one runs every job.");
                const m = jobsMessage || { text: data.jobs.length ? "" : "No jobs yet. Add @Cron or @Every to a method of a provider.", error: false };
                jobsStatus.className = m.error ? "hint error" : "hint";
                jobsStatus.textContent = m.text;
                jobsTable.hidden = !data.jobs.length;
                const focused = document.activeElement && document.activeElement.dataset ? document.activeElement.dataset.job : undefined;
                document.getElementById("jobs").replaceChildren(...data.jobs.map(job));
                if (focused !== undefined) [...document.querySelectorAll("#jobs button")].find(b => b.dataset.job === focused)?.focus();
                if (data.jobs.some(j => j.running)) jobsPoll = setTimeout(loadJobs, 1000);
              }).catch(e => {
                jobsSection.hidden = false;
                jobsStatus.className = "hint error";
                jobsStatus.textContent = "Couldn't load the jobs (" + e.message + "). Is the app still running?";
              }).finally(() => { jobsRefresh.disabled = false; });
            }
            jobsRefresh.addEventListener("click", () => { jobsMessage = null; loadJobs(); });
            document.addEventListener("visibilitychange", () => { if (!document.hidden) loadJobs(); });
            loadJobs();
            const queuesSection = document.getElementById("queues-section");
            const queuesRefresh = document.getElementById("queues-refresh");
            const queuesStatus = document.getElementById("queues-status");
            const queuesTable = queuesSection.querySelector("table");
            const queueJobs = document.getElementById("queue-jobs");
            const queueJobsStatus = document.getElementById("queue-jobs-status");
            const STATES = ["failed", "waiting", "delayed", "active", "completed"];
            let selected = null;
            let queuesPoll = null;
            let queueMessage = null;
            const say = (node, text, error) => { node.className = error ? "hint error" : "hint"; node.textContent = text; };
            function devPost(url) {
              return fetch(url, { method: "POST", headers: { "X-Marlin-Dev": "1" } })
                .then(r => r.ok ? null : r.json().then(p => { throw new Error(p.detail || "HTTP " + r.status); }, () => { throw new Error("HTTP " + r.status); }));
            }
            function pick(queue, state) {
              selected = { queue, state };
              queueMessage = null;
              loadQueues();
            }
            function queueRow(q) {
              const name = el("button", { type: "button", className: "link", textContent: q.name });
              name.addEventListener("click", () => pick(q.name, selected && selected.queue === q.name ? selected.state : "failed"));
              const tr = el("tr", { className: selected && selected.queue === q.name ? "selected" : "" },
                el("td", {}, el("div", { className: "job-name" }, name),
                  el("code", { className: "source" }, q.worker || "No worker in this app")));
              const cell = (label, content) => { const td = el("td", { className: "num" }, content); td.dataset.label = label; return td; };
              STATES.slice(1).concat(["failed"]).forEach(state => {
                const n = q.counts[state] || 0;
                let content = el("span", { className: "plain" }, String(n));
                if (n > 0) {
                  content = el("button", { type: "button", className: "count" + (state === "failed" ? " count-failed" : ""), textContent: String(n) });
                  content.setAttribute("aria-label", n + " " + state + " in " + q.name + ": show them");
                  content.addEventListener("click", () => pick(q.name, state));
                }
                tr.append(cell(state[0].toUpperCase() + state.slice(1), content));
              });
              tr.append(cell("At once", el("span", { className: "plain" }, q.worker ? String(q.concurrency) : "–")));
              return tr;
            }
            function queueJob(j, queue, state) {
              const actions = el("div", { className: "actions" });
              if (state === "failed") {
                const retry = el("button", { type: "button", textContent: "Retry" });
                retry.setAttribute("aria-label", "Retry job " + j.id);
                retry.addEventListener("click", () => act(retry, "/_marlin/api/queues/retry", queue, j.id, "Retrying", "Job " + j.id + " is waiting again."));
                actions.append(retry);
              }
              if (state !== "active") {
                const remove = el("button", { type: "button", textContent: "Remove" });
                remove.setAttribute("aria-label", "Remove job " + j.id);
                remove.addEventListener("click", () => {
                  if (confirm("Remove job " + j.id + " from " + queue + "? It won't run.")) act(remove, "/_marlin/api/queues/remove", queue, j.id, "Removing", "Removed job " + j.id + ".");
                });
                actions.append(remove);
              }
              const when = state === "completed" || state === "failed" ? ["finished ", j.finishedAt] : state === "delayed" ? ["runs ", j.runAt] : ["added ", j.addedAt];
              const facts = ["attempt " + j.attempts + " of " + j.maxAttempts];
              if (j.priority) facts.push("priority " + j.priority);
              return el("li", { className: "qjob" },
                el("div", {}, el("code", { className: "id" }, j.id)),
                actions,
                el("div", { className: "facts" }, facts.join(" · ") + " · " + when[0], when[1] ? stamp(when[1]) : "–"),
                el("code", { className: "payload" }, j.payload),
                j.error && state !== "completed" ? el("pre", { className: "error-text" }, j.error) : null);
            }
            function act(button, url, queue, id, doing, done) {
              button.disabled = true;
              button.textContent = doing + "…";
              devPost(url + "?queue=" + encodeURIComponent(queue) + "&id=" + encodeURIComponent(id))
                .then(() => { queueMessage = { text: done, error: false }; })
                .catch(e => { queueMessage = { text: "Couldn't change job " + id + ": " + e.message, error: true }; })
                .finally(() => { refocus = true; loadQueues(); });
            }
            let refocus = false;
            function loadQueueJobs(queues) {
              if (!selected || !queues.some(q => q.name === selected.queue)) { queueJobs.hidden = true; return; }
              queueJobs.hidden = false;
              const { queue, state } = selected;
              document.getElementById("queue-jobs-title").textContent = "Jobs in " + queue;
              const group = queueJobs.querySelector(".states");
              group.replaceChildren(...STATES.map(s => {
                const b = el("button", { type: "button", textContent: s[0].toUpperCase() + s.slice(1) });
                b.setAttribute("aria-pressed", String(s === state));
                b.addEventListener("click", () => pick(queue, s));
                return b;
              }));
              fetch("/_marlin/api/queues/jobs?queue=" + encodeURIComponent(queue) + "&state=" + state + "&limit=50")
                .then(r => { if (!r.ok) throw new Error("HTTP " + r.status); return r.json(); })
                .then(data => {
                  const m = queueMessage || { text: data.jobs.length ? (data.jobs.length === 50 ? "Showing the first 50." : "") : "No " + state + " jobs in " + queue + ".", error: false };
                  say(queueJobsStatus, m.text, m.error);
                  if (refocus) { refocus = false; queueJobsStatus.focus(); }
                  document.getElementById("queue-job-list").replaceChildren(...data.jobs.map(j => queueJob(j, queue, state)));
                })
                .catch(e => say(queueJobsStatus, "Couldn't load the jobs (" + e.message + ").", true));
            }
            function loadQueues() {
              clearTimeout(queuesPoll);
              queuesRefresh.disabled = true;
              fetch("/_marlin/api/queues").then(r => {
                if (r.status === 404) return null;
                if (!r.ok) throw new Error("HTTP " + r.status);
                return r.json();
              }).then(data => {
                if (!data) { queuesSection.hidden = true; return; }
                queuesSection.hidden = false;
                document.getElementById("queues-note").textContent = data.store === "InMemoryQueueStore"
                  ? "Jobs are kept in memory: they're gone when the app stops. Production apps keep them in Redis or Postgres."
                  : "Store: " + data.store + ".";
                say(queuesStatus, data.queues.length ? "" : "No queues yet. Add a @Worker method, or a job with queues.of(...).add(...).", false);
                queuesTable.hidden = !data.queues.length;
                document.getElementById("queues").replaceChildren(...data.queues.map(queueRow));
                loadQueueJobs(data.queues);
                if (data.queues.some(q => q.counts.active || q.counts.waiting)) queuesPoll = setTimeout(loadQueues, 1500);
              }).catch(e => {
                queuesSection.hidden = false;
                say(queuesStatus, "Couldn't load the queues (" + e.message + "). Is the app still running?", true);
              }).finally(() => { queuesRefresh.disabled = false; });
            }
            queuesRefresh.addEventListener("click", () => { queueMessage = null; loadQueues(); });
            document.addEventListener("visibilitychange", () => { if (!document.hidden) loadQueues(); });
            loadQueues();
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
