package dev.blackmarlin.ops;

/**
 * The ops view page. Plain HTML, CSS and script with no third-party code; it reads
 * {@code /_marlin/ops/api/snapshot} every 5 seconds. The page itself holds no data, so it's
 * served to anyone; the snapshot needs the token or the {@code ops:view} permission.
 */
final class OpsPage {

    private OpsPage() {
    }

    /** Nothing loads from elsewhere, and the page only talks to its own origin. */
    static final String CONTENT_SECURITY_POLICY = "default-src 'none'; connect-src 'self'; script-src 'unsafe-inline';"
        + " style-src 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";

    static final String HTML = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <meta name="referrer" content="no-referrer">
          <title>Ops · Black Marlin</title>
          <style>
            :root {
              --ink: #0A0F1A; --blue: #1D4ED8; --ground: #F5F7FA; --surface: #fff; --line: #DDE3EC; --text: #0A0F1A;
              --muted: #4A5568; --red: #B91C1C; --amber: #92400E; --green: #166534; --grid: #EDF1F6; --head-text: #fff; --head-muted: #C7D2FE;
              color-scheme: light;
            }
            @media (prefers-color-scheme: dark) {
              :root {
                --ground: #0B1220; --surface: #111A2B; --line: #26324A; --text: #E6EAF2; --muted: #A3AEC2; --blue: #8AB4FF;
                --red: #FCA5A5; --amber: #FCD34D; --green: #86EFAC; --grid: #1B2538; --ink: #05080F;
                color-scheme: dark;
              }
            }
            * { box-sizing: border-box; }
            body { margin: 0; font-family: system-ui, sans-serif; background: var(--ground); color: var(--text); font-size: 15px; line-height: 1.45; }
            header { background: var(--ink); color: var(--head-text); padding: 16px 32px; display: flex; gap: 12px 24px; align-items: center; flex-wrap: wrap; }
            header h1 { margin: 0; font-size: 20px; }
            #instance { color: var(--head-muted); font-size: 14px; margin: 0; flex: 1 1 320px; }
            .controls { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
            #status { font-size: 14px; color: var(--head-muted); margin: 0; font-variant-numeric: tabular-nums; }
            #status.stale { color: #FCD34D; }
            header button { color: #fff; background: transparent; border-color: #3B4A66; }
            header button:hover { border-color: #C7D2FE; color: #fff; }
            main { max-width: 1240px; margin: 0 auto; padding: 24px 32px 48px; display: grid; gap: 24px; }
            section { background: var(--surface); border: 1px solid var(--line); border-radius: 10px; padding: 20px; min-width: 0; }
            h2 { margin: 0 0 4px; font-size: 17px; }
            h3 { margin: 0 0 8px; font-size: 15px; }
            .hint { margin: 0 0 12px; color: var(--muted); font-size: 14px; }
            a { color: var(--blue); }
            :focus-visible { outline: 2px solid var(--blue); outline-offset: 2px; }
            button { font: inherit; font-size: 14px; color: var(--text); background: var(--surface); border: 1px solid var(--line); border-radius: 8px; padding: 0 14px; min-height: 40px; cursor: pointer; }
            button:hover { border-color: var(--blue); color: var(--blue); }
            .num { font-variant-numeric: tabular-nums; text-align: right; white-space: nowrap; }
            .muted { color: var(--muted); }

            /* The figures across the top: one panel, divided, not a row of cards. */
            section.now { padding: 0; overflow: hidden; }
            .figures { display: grid; grid-template-columns: repeat(auto-fit, minmax(170px, 1fr)); margin: 0; }
            .figure { padding: 16px 20px; border-left: 1px solid var(--line); margin-left: -1px; border-top: 1px solid var(--line); margin-top: -1px; min-width: 0; }
            .figure dt { font-size: 13px; color: var(--muted); font-weight: 600; }
            .figure dd { margin: 4px 0 0; }
            .figure .value { font-size: 26px; font-weight: 650; font-variant-numeric: tabular-nums; letter-spacing: -0.01em; }
            .figure .sub { font-size: 13px; color: var(--muted); font-variant-numeric: tabular-nums; }
            .figure svg { display: block; width: 100%; height: 32px; margin-top: 8px; }
            .bad { color: var(--red); }
            .warn { color: var(--amber); }

            .charts { display: grid; grid-template-columns: repeat(auto-fit, minmax(420px, 1fr)); gap: 28px 32px; }
            .plot { display: grid; grid-template-columns: auto minmax(0, 1fr); grid-template-rows: 150px auto; column-gap: 8px; }
            .yaxis { display: flex; flex-direction: column; justify-content: space-between; text-align: right; font-size: 12px; color: var(--muted); font-variant-numeric: tabular-nums; line-height: 1; padding: 0 0 0; }
            .area { position: relative; border-bottom: 1px solid var(--line); background-image: linear-gradient(var(--grid) 1px, transparent 1px); background-size: 100% 50%; }
            .area svg { position: absolute; inset: 0; width: 100%; height: 100%; overflow: visible; }
            .xaxis { grid-column: 2; display: flex; justify-content: space-between; font-size: 12px; color: var(--muted); padding-top: 4px; }
            .legend { display: flex; gap: 16px; flex-wrap: wrap; margin: 8px 0 0; padding: 0; list-style: none; font-size: 13px; color: var(--muted); }
            .legend li { display: flex; gap: 6px; align-items: center; }
            .legend svg { width: 24px; height: 8px; }

            .scroll { overflow-x: auto; }
            table { border-collapse: collapse; width: 100%; font-size: 14px; }
            caption { text-align: left; }
            th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--line); vertical-align: baseline; }
            th { color: var(--muted); font-weight: 600; white-space: nowrap; }
            th.num { text-align: right; }
            th button { all: unset; cursor: pointer; border-radius: 4px; }
            th button:focus-visible { outline: 2px solid var(--blue); outline-offset: 2px; }
            th button:hover { color: var(--blue); }
            th[aria-sort] button::after { content: " ↓"; }
            th[aria-sort="ascending"] button::after { content: " ↑"; }
            td.route { overflow-wrap: anywhere; font-family: ui-monospace, monospace; font-size: 13px; min-width: 12rem; }
            #routes { min-width: 680px; }
            .scroll table { min-width: 360px; }
            .share { display: inline-block; height: 8px; background: var(--blue); border-radius: 2px; vertical-align: middle; margin-right: 8px; opacity: .8; }
            .empty { color: var(--muted); font-size: 14px; margin: 4px 0 0; }
            .grid2 { display: grid; grid-template-columns: repeat(auto-fit, minmax(420px, 1fr)); gap: 24px; }
            .grid2 > div { min-width: 0; }
            .check { display: flex; gap: 10px; align-items: baseline; padding: 8px 0; border-bottom: 1px solid var(--line); font-size: 14px; }
            .check:last-child { border-bottom: 0; }
            .check .state { font-weight: 700; min-width: 4.5rem; }
            .up { color: var(--green); }
            .down { color: var(--red); }

            #signin { max-width: 560px; }
            #signin label { display: block; font-weight: 600; margin: 12px 0 6px; }
            #signin input { font: inherit; width: 100%; min-height: 44px; padding: 0 12px; border: 1px solid var(--line); border-radius: 8px; background: var(--surface); color: var(--text); }
            #signin .row { display: flex; gap: 12px; margin-top: 12px; align-items: center; flex-wrap: wrap; }
            #signin-error { color: var(--red); margin: 8px 0 0; font-size: 14px; }
            [hidden] { display: none !important; }
            .sr { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; }
            @media (max-width: 640px) {
              header, main { padding-left: 16px; padding-right: 16px; }
              .grid2, .charts { grid-template-columns: minmax(0, 1fr); }
            }
          </style>
        </head>
        <body>
          <header>
            <h1>Ops</h1>
            <p id="instance">Loading…</p>
            <div class="controls">
              <p id="status" role="status" aria-live="polite"></p>
              <button type="button" id="pause" aria-pressed="false" hidden>Pause</button>
              <button type="button" id="forget" hidden>Forget token</button>
            </div>
          </header>
          <main>
            <section id="signin" hidden aria-labelledby="signin-title">
              <h2 id="signin-title">Sign in to the ops view</h2>
              <p class="hint" id="signin-why">Sign in to the app as a user with the ops:view permission, or paste the ops token (marlin.ops.token).
                The token stays in this browser tab and is sent only to this app.</p>
              <form id="token-form">
                <label for="token">Ops token</label>
                <input id="token" name="token" type="password" autocomplete="off" spellcheck="false" required minlength="24" aria-describedby="signin-error">
                <div class="row"><button type="submit">Use token</button></div>
                <p id="signin-error" role="alert"></p>
              </form>
            </section>

            <section id="view" hidden aria-labelledby="now-title" class="now">
              <h2 id="now-title" class="sr">Now</h2>
              <dl id="figures" class="figures"></dl>
            </section>

            <section id="charts-section" hidden aria-labelledby="charts-title">
              <h2 id="charts-title">The last 15 minutes</h2>
              <p class="hint">One point every 5 seconds. Requests to /health and this page aren't counted.</p>
              <div class="charts" id="charts"></div>
            </section>

            <section id="routes-section" hidden aria-labelledby="routes-title">
              <h2 id="routes-title">Routes</h2>
              <p class="hint" id="routes-hint"></p>
              <div class="scroll"><table id="routes"></table></div>
              <p class="empty" id="routes-empty" hidden>No requests in this window.</p>
            </section>

            <section id="waits-section" hidden aria-labelledby="waits-title">
              <h2 id="waits-title">What it waits on</h2>
              <p class="hint" id="waits-hint"></p>
              <div class="grid2" id="waits"></div>
            </section>

            <section id="health-section" hidden aria-labelledby="health-title">
              <div class="grid2">
                <div>
                  <h2 id="health-title">Health</h2>
                  <p class="hint">As /health/ready reports it, checked at most every 15 seconds.</p>
                  <div id="health"></div>
                </div>
                <div>
                  <h2 id="jobs-title">Scheduled jobs</h2>
                  <p class="hint">Runs since this instance started.</p>
                  <div id="jobs"></div>
                </div>
              </div>
            </section>
          </main>
          <script>
            "use strict";
            const KEY = "marlin.ops.token";
            const KEEP = 180;
            let history = [];
            let last = null;
            let paused = false;
            let timer = null;
            let lastOk = null;
            let sort = { key: "totalSeconds", dir: "descending" };
            const $ = id => document.getElementById(id);

            // ------------------------------------------------------------ formatting
            const ms = v => v == null ? "–" : v < 1 ? v.toFixed(1) + " ms" : v < 1000 ? Math.round(v) + " ms" : (v / 1000).toFixed(v < 10000 ? 2 : 1) + " s";
            const rate = v => v == null ? "–" : v === 0 ? "0" : v < 10 ? v.toFixed(2) : v < 100 ? v.toFixed(1) : Math.round(v).toLocaleString();
            const pct = v => v == null ? "–" : (v * 100 < 1 && v > 0 ? (v * 100).toFixed(2) : (v * 100).toFixed(1)) + "%";
            const bytes = v => { if (v == null || v < 0) return "–"; const u = ["B", "KB", "MB", "GB", "TB"]; let i = 0; while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; } return (v < 10 && i > 0 ? v.toFixed(1) : Math.round(v)) + " " + u[i]; };
            const count = v => v == null ? "–" : Math.round(v).toLocaleString();
            const duration = s => { const d = Math.floor(s / 86400), h = Math.floor(s % 86400 / 3600), m = Math.floor(s % 3600 / 60); return d ? d + "d " + h + "h" : h ? h + "h " + m + "m" : m + "m " + (s % 60) + "s"; };
            const minutes = s => { const m = Math.max(1, Math.round(s / 60)); return m === 1 ? "minute" : m + " minutes"; };
            const time = t => new Date(t).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });

            function el(tag, attrs, ...kids) {
              const e = document.createElement(tag);
              for (const [k, v] of Object.entries(attrs || {})) {
                if (v == null || v === false) continue;
                if (k === "class") e.className = v; else if (k === "text") e.textContent = v; else e.setAttribute(k, v);
              }
              for (const k of kids) if (k != null) e.append(k);
              return e;
            }
            const NS = "http://www.w3.org/2000/svg";
            function svg(tag, attrs) { const e = document.createElementNS(NS, tag); for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v); return e; }

            // ------------------------------------------------------------ fetching
            function headers() { const t = sessionStorage.getItem(KEY); return t ? { Authorization: "Bearer " + t } : {}; }

            async function load(withHistory) {
              let res;
              try {
                res = await fetch("/_marlin/ops/api/snapshot" + (withHistory ? "?history=true" : ""), { headers: headers(), credentials: "same-origin", cache: "no-store" });
              } catch (e) {
                return stale("Can't reach the app");
              }
              if (res.status === 401 || res.status === 403) return signIn(res.status);
              if (!res.ok) return stale("The app answered " + res.status);
              const data = await res.json();
              $("signin").hidden = true;
              $("pause").hidden = false;
              $("forget").hidden = !sessionStorage.getItem(KEY);
              if (data.history) history = data.history;
              else if (data.latest && (!history.length || data.latest.t > history[history.length - 1].t)) history.push(data.latest);
              if (history.length > KEEP) history = history.slice(history.length - KEEP);
              last = data;
              lastOk = Date.now();
              render(data);
              $("status").className = "";
              $("status").textContent = "Updated " + time(lastOk);
            }

            function stale(why) {
              $("status").className = "stale";
              $("status").textContent = why + (lastOk ? "; showing data from " + time(lastOk) : "") + ". Retrying every 5 s.";
            }

            function signIn(status) {
              stopPolling();
              for (const id of ["view", "charts-section", "routes-section", "waits-section", "health-section"]) $(id).hidden = true;
              $("signin").hidden = false;
              $("pause").hidden = true;
              $("instance").textContent = "Not signed in";
              $("status").textContent = "";
              const hadToken = !!sessionStorage.getItem(KEY);
              $("signin-error").textContent = status === 403
                ? "You're signed in, but without the ops:view permission. Ask for it, or use the ops token."
                : hadToken ? "That token wasn't accepted. Check marlin.ops.token for this environment." : "";
              if (hadToken) sessionStorage.removeItem(KEY);
              $("forget").hidden = true;
              $("token").focus();
            }

            function startPolling() { stopPolling(); if (!paused) timer = setInterval(() => load(false), 5000); }
            function stopPolling() { if (timer) clearInterval(timer); timer = null; }

            // ------------------------------------------------------------ rendering
            function render(d) {
              for (const id of ["view", "charts-section", "routes-section", "waits-section", "health-section"]) $(id).hidden = false;
              const i = d.instance;
              $("instance").textContent = [i.host, "pid " + i.pid, "Black Marlin " + i.marlin, "Java " + i.java.split("+")[0],
                "up " + duration(i.uptimeSeconds), i.profiles.length ? "profiles " + i.profiles.join(", ") : null,
                i.configVersion ? "config v" + i.configVersion : null].filter(Boolean).join(" · ");
              figures(d.latest);
              charts();
              routes(d);
              waits(d);
              health(d.health);
              jobs(d.jobs);
            }

            function series(key) { return history.map(p => p[key]); }

            function figures(p) {
              const f = $("figures");
              f.replaceChildren();
              if (!p) { f.append(el("div", { class: "figure" }, el("dt", { text: "Collecting" }), el("dd", { class: "sub", text: "The first numbers appear 5 seconds after the app starts." }))); return; }
              const heapShare = p.heapMax > 0 ? p.heapAfterGc / p.heapMax : null;
              const items = [
                ["Requests", rate(p.rps) + "/s", p.inFlight + " in flight now", series("rps"), null],
                ["Errors (5xx)", pct(p.errorRate), "of requests in the last 5 s", series("errorRate"), p.errorRate >= 0.05 ? "bad" : p.errorRate > 0 ? "warn" : null],
                ["Latency p95", ms(p.p95), "p50 " + ms(p.p50) + " · p99 " + ms(p.p99), series("p95"), null],
                ["Heap after GC", bytes(p.heapAfterGc), p.heapMax > 0 ? pct(heapShare) + " of " + bytes(p.heapMax) : "no maximum set", series("heapAfterGc"), heapShare >= 0.85 ? "bad" : heapShare >= 0.7 ? "warn" : null],
                ["CPU", pct(p.cpu), "GC " + p.gcPercent.toFixed(1) + "% of the time · " + count(p.threads) + " threads", series("cpu"), p.cpu >= 0.9 ? "bad" : p.cpu >= 0.75 ? "warn" : null],
              ];
              const pools = (last && last.pools) || [];
              if (pools.length) {
                const size = pools.reduce((a, x) => a + (x.size || 0), 0);
                items.push(["Database connections", count(p.dbActive) + " / " + count(size), p.dbPending > 0 ? count(p.dbPending) + " waiting for one" : "none waiting", series("dbActive"), p.dbPending > 0 ? "bad" : null]);
              }
              for (const [label, value, sub, points, tone] of items) {
                const mark = tone === "bad" ? "▲ " : tone === "warn" ? "△ " : "";
                const valueEl = el("div", { class: "value" + (tone ? " " + tone : "") }, mark ? el("span", { "aria-hidden": "true", text: mark }) : null, value,
                  tone ? el("span", { class: "sr", text: tone === "bad" ? " (high)" : " (rising)" }) : null);
                const dd = el("dd", {}, valueEl, el("div", { class: "sub", text: sub }));
                dd.append(spark(points, label));
                f.append(el("div", { class: "figure" }, el("dt", { text: label }), dd));
              }
            }

            function spark(points, label) {
              const s = svg("svg", { viewBox: "0 0 100 32", preserveAspectRatio: "none", role: "img" });
              const clean = points.map(v => v == null || !isFinite(v) ? 0 : v);
              const max = Math.max(...clean, 0);
              s.setAttribute("aria-label", label + " over the last " + Math.round(clean.length * 5 / 60) + " minutes: " + (clean.length ? "from " + fmtShort(clean[0]) + " to " + fmtShort(clean[clean.length - 1]) + ", highest " + fmtShort(max) : "no data yet"));
              if (clean.length < 2) return s;
              const d = clean.map((v, i) => (i ? "L" : "M") + (i / (KEEP - 1) * 100 + (KEEP - clean.length) / (KEEP - 1) * 100).toFixed(2) + " " + (31 - (max ? v / max : 0) * 29).toFixed(2)).join(" ");
              s.append(svg("path", { d, fill: "none", stroke: "var(--blue)", "stroke-width": "1.5", "vector-effect": "non-scaling-stroke" }));
              return s;
            }
            const fmtShort = v => Math.abs(v) >= 1e6 ? bytes(v) : v < 1 && v > 0 ? v.toFixed(3) : (Math.round(v * 10) / 10).toString();

            function charts() {
              const c = $("charts");
              c.replaceChildren(
                chart("Latency", ms, [["p50", series("p50"), ""], ["p95", series("p95"), "6 3"], ["p99", series("p99"), "2 3"]]),
                chart("Requests per second", rate, [["requests/s", series("rps"), ""]]),
                chart("Heap", bytes, [["in use", series("heapUsed"), ""], ["after GC", series("heapAfterGc"), "6 3"], ["maximum", series("heapMax"), "2 3"]]),
                chart("CPU and GC", v => Math.round(v) + "%", [["CPU", series("cpu").map(v => v * 100), ""], ["GC time", series("gcPercent"), "6 3"]]),
              );
            }

            function chart(title, fmt, lines) {
              const all = lines.flatMap(l => l[1]).filter(v => v != null && isFinite(v) && v >= 0);
              const max = Math.max(...all, 0) || 1;
              const box = el("div", { class: "chart" }, el("h3", { text: title }));
              const s = svg("svg", { viewBox: "0 0 100 100", preserveAspectRatio: "none", role: "img" });
              const latest = lines.map(l => l[0] + " " + fmt(l[1].length ? l[1][l[1].length - 1] : null)).join(", ");
              s.setAttribute("aria-label", title + " over the last " + Math.max(1, Math.round(history.length * 5 / 60)) + " minutes. Now: " + latest + ". Highest: " + fmt(max) + ".");
              const legend = el("ul", { class: "legend" });
              for (const [name, pts, dash] of lines) {
                if (pts.length > 1) {
                  const off = KEEP - pts.length;
                  const d = pts.map((v, i) => (i ? "L" : "M") + ((i + off) / (KEEP - 1) * 100).toFixed(2) + " " + (100 - ((v == null || !isFinite(v) ? 0 : v) / max) * 96).toFixed(2)).join(" ");
                  s.append(svg("path", { d, fill: "none", stroke: "var(--blue)", "stroke-width": "2", "stroke-dasharray": dash, "vector-effect": "non-scaling-stroke" }));
                }
                const key = svg("svg", { viewBox: "0 0 24 8", "aria-hidden": "true" });
                key.append(svg("line", { x1: 0, x2: 24, y1: 4, y2: 4, stroke: "var(--blue)", "stroke-width": "2", "stroke-dasharray": dash }));
                legend.append(el("li", {}, key, el("span", { text: name + " " + fmt(pts.length ? pts[pts.length - 1] : null) })));
              }
              const yaxis = el("div", { class: "yaxis", "aria-hidden": "true" }, el("span", { text: fmt(max) }), el("span", { text: fmt(max / 2) }), el("span", { text: fmt(0) }));
              const minutes = Math.max(1, Math.round(KEEP * 5 / 60));
              const xaxis = el("div", { class: "xaxis", "aria-hidden": "true" }, el("span", { text: minutes + " min ago" }), el("span", { text: "now" }));
              box.append(el("div", { class: "plot" }, yaxis, el("div", { class: "area" }, s), xaxis), legend);
              if (history.length < 2) box.append(el("p", { class: "empty", text: "Collecting: the line appears after two samples." }));
              return box;
            }

            const COLUMNS = [
              ["name", "Route", false, r => el("td", { class: "route", text: r.name.replace(/ unmatched$/, " (no matching route)") })],
              ["rate", "Per second", true, r => el("td", { class: "num", text: rate(r.rate) })],
              ["errors", "5xx", true, r => el("td", { class: "num" + (r.errors ? " bad" : ""), text: count(r.errors) })],
              ["p50", "p50", true, r => el("td", { class: "num", text: ms(r.p50) })],
              ["p95", "p95", true, r => el("td", { class: "num", text: ms(r.p95) })],
              ["p99", "p99", true, r => el("td", { class: "num", text: ms(r.p99) })],
              ["totalSeconds", "Share of time", true, null],
            ];

            function routes(d) {
              const rows = (d.routes || []).slice();
              $("routes-hint").textContent = "The last " + minutes(d.windowSeconds) + ", by route template. Share of time is the route's total time against all routes'.";
              $("routes-empty").hidden = rows.length > 0;
              $("routes").hidden = rows.length === 0;
              const total = rows.reduce((a, r) => a + r.totalSeconds, 0) || 1;
              const k = sort.key, dir = sort.dir === "ascending" ? 1 : -1;
              rows.sort((a, b) => (typeof a[k] === "string" ? a[k].localeCompare(b[k]) : (a[k] ?? -1) - (b[k] ?? -1)) * dir);
              const head = el("tr");
              for (const [key, label, numeric] of COLUMNS) {
                const th = el("th", { scope: "col", class: numeric ? "num" : null, "aria-sort": sort.key === key ? sort.dir : null });
                const b = el("button", { type: "button", text: label });
                b.addEventListener("click", () => {
                  const flip = d => d === "descending" ? "ascending" : "descending";
                  sort = { key, dir: sort.key === key ? flip(sort.dir) : key === "name" ? "ascending" : "descending" };
                  routes(last);
                  document.querySelector('#routes th[aria-sort] button').focus();
                });
                th.append(b);
                head.append(th);
              }
              const body = el("tbody");
              for (const r of rows) {
                const tr = el("tr");
                for (const [key, , , cell] of COLUMNS) {
                  if (cell) { tr.append(cell(r)); continue; }
                  const share = r.totalSeconds / total;
                  tr.append(el("td", { class: "num" }, el("span", { class: "share", style: "width:" + Math.max(2, share * 80).toFixed(0) + "px", "aria-hidden": "true" }), pct(share)));
                }
                body.append(tr);
              }
              $("routes").replaceChildren(el("caption", { class: "sr", text: "Routes, sorted by " + COLUMNS.find(c => c[0] === sort.key)[1] + ", " + sort.dir }), el("thead", {}, head), body);
            }

            function table(title, empty, cols, rows) {
              const box = el("div", {}, el("h3", { text: title }));
              if (!rows.length) { box.append(el("p", { class: "empty", text: empty })); return box; }
              const head = el("tr");
              for (const [label, numeric] of cols) head.append(el("th", { scope: "col", class: numeric ? "num" : null, text: label }));
              const body = el("tbody");
              for (const r of rows) {
                const tr = el("tr");
                cols.forEach(([, numeric, cell]) => { const v = cell(r); tr.append(v instanceof Node ? v : el("td", { class: numeric ? "num" : null, text: v })); });
                body.append(tr);
              }
              box.append(el("div", { class: "scroll" }, el("table", {}, el("thead", {}, head), body)));
              return box;
            }

            function waits(d) {
              $("waits-hint").textContent = "Rates and percentiles cover the last " + minutes(d.windowSeconds) + "; counts are as they are now.";
              const pending = r => el("td", { class: "num" + (r.pending > 0 ? " bad" : ""), text: count(r.pending) });
              $("waits").replaceChildren(
                table("Database pools", "This app has no database pool.", [
                  ["Pool", false, r => r.name], ["In use", true, r => count(r.active) + " / " + count(r.size)], ["Idle", true, r => count(r.idle)],
                  ["Waiting", true, pending], ["Wait p95", true, r => ms(r.waitP95)]], d.pools),
                table("Calls to other services", "No calls to other services in this window.", [
                  ["Client", false, r => r.name], ["Per second", true, r => rate(r.rate)],
                  ["Failed", true, r => el("td", { class: "num" + (r.errors ? " bad" : ""), text: count(r.errors) })], ["p95", true, r => ms(r.p95)]], d.calls),
                table("Queues", "This app has no queues.", [
                  ["Queue", false, r => r.name], ["Waiting", true, r => count(r.waiting)], ["Active", true, r => count(r.active)],
                  ["Failed", true, r => el("td", { class: "num" + (r.failed ? " bad" : ""), text: count(r.failed) })], ["Done in window", true, r => count(r.ranCompleted)]], d.queues),
                table("Caches", "This app has no caches.", [
                  ["Cache", false, r => r.name], ["Hit ratio", true, r => r.hitRatio == null ? "–" : pct(r.hitRatio)],
                  ["Hits", true, r => count(r.hits)], ["Misses", true, r => count(r.misses)]], d.caches),
              );
            }

            function health(h) {
              const box = $("health");
              box.replaceChildren();
              const overall = h && h.status;
              box.append(el("div", { class: "check" }, el("span", { class: "state " + (overall === "UP" ? "up" : "down"), text: (overall === "UP" ? "● Up" : "▲ " + (overall || "Unknown")) }), el("span", { text: "Ready" + (h && h.reason ? " (" + h.reason + ")" : "") })));
              for (const [name, r] of Object.entries((h && h.checks) || {})) {
                const up = r.status === "UP";
                const extra = Object.entries(r).filter(([k]) => k !== "status").map(([k, v]) => k + ": " + (typeof v === "object" ? JSON.stringify(v) : v)).join(" · ");
                box.append(el("div", { class: "check" }, el("span", { class: "state " + (up ? "up" : "down"), text: up ? "● Up" : "▲ Down" }), el("span", { text: name }), extra ? el("span", { class: "muted", text: extra }) : null));
              }
            }

            function jobs(list) {
              const box = $("jobs");
              box.replaceChildren(list && list.length
                ? table("", "", [["Job", false, r => r.name], ["Runs", true, r => count(r.runs)],
                    ["Failed", true, r => el("td", { class: "num" + (r.failures ? " bad" : ""), text: count(r.failures) })],
                    ["Skipped", true, r => count(r.skipped)], ["Elsewhere", true, r => count(r.elsewhere)]], list)
                : el("p", { class: "empty", text: "This app has no scheduled jobs." }));
            }

            // ------------------------------------------------------------ controls
            $("pause").addEventListener("click", () => {
              paused = !paused;
              $("pause").setAttribute("aria-pressed", String(paused));
              $("pause").textContent = paused ? "Resume" : "Pause";
              if (paused) { stopPolling(); $("status").textContent = "Paused at " + time(Date.now()); } else { load(false); startPolling(); }
            });
            $("forget").addEventListener("click", () => { sessionStorage.removeItem(KEY); location.reload(); });
            $("token-form").addEventListener("submit", e => {
              e.preventDefault();
              const t = $("token").value.trim();
              if (t.length < 24) { $("signin-error").textContent = "The ops token is at least 24 characters."; return; }
              sessionStorage.setItem(KEY, t);
              $("token").value = "";
              $("signin-error").textContent = "";
              load(true).then(() => { if ($("signin").hidden) startPolling(); });
            });

            load(true).then(() => { if ($("signin").hidden) startPolling(); });
          </script>
        </body>
        </html>
        """;
}
