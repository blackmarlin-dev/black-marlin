package dev.blackmarlin.admin;

/**
 * The admin page: plain HTML and one script, which asks {@code /admin/api} for the screens the
 * caller may open and draws them. Nothing from the API is parsed as HTML: every value goes in as
 * text. Colours are the Dev UI's and the docs' (ADR 0074), light or dark as the system is.
 */
final class AdminPage {

    private AdminPage() {
    }

    /**
     * The page.
     *
     * @param title  the app's name
     * @param signIn the path that starts a session cookie
     */
    static String html(String title, String signIn) {
        return HTML.replace("{{title}}", escape(title)).replace("{{signIn}}", escape(signIn));
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
            .replace("'", "&#39;");
    }

    private static final String HTML = String.join("", Parts.HEAD, Parts.BODY, Parts.SCRIPT);

    private static final class Parts {

        private Parts() {
        }

        static final String HEAD = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <meta name="robots" content="noindex">
              <title>Admin · {{title}}</title>
              <script>try { const t = localStorage.getItem("marlin.admin.theme"); if (t === "light" || t === "dark") document.documentElement.dataset.theme = t; } catch (e) { /* the system's theme */ }</script>
              <style>
                :root { color-scheme: light dark;
                  --ink: light-dark(#0A0F1A, #E6EBF2); --muted: light-dark(#4B5565, #9AA5B5); --ground: light-dark(#F5F7FA, #0A0F1A);
                  --surface: light-dark(#FFFFFF, #111A2B); --line: light-dark(#E3E7EE, #1F2A3D); --control: light-dark(#8A94A6, #5D6B82);
                  --hover: light-dark(#F3F5F9, #162033); --tint: light-dark(#EEF3FF, #16223D);
                  --blue: light-dark(#1D4ED8, #6E9BFF); --on-blue: light-dark(#FFFFFF, #0A0F1A);
                  --red: light-dark(#B91C1C, #FCA5A5); --red-bg: light-dark(#FEF2F2, #2A1215); --amber: light-dark(#92400E, #FCD34D);
                  --green: light-dark(#166534, #86EFAC); --green-bg: light-dark(#F0FDF4, #0F2418);
                  --side: light-dark(#0A0F1A, #060A12); --side-text: #C7D2FE; --side-hover: #172036; --side-current: #1E2A4A; --side-line: #222B3D;
                  --mono: ui-monospace, "SF Mono", SFMono-Regular, Menlo, Consolas, monospace; }
                :root[data-theme="light"] { color-scheme: light; }
                :root[data-theme="dark"] { color-scheme: dark; }
                * { box-sizing: border-box; }
                body { margin: 0; font: 14px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; background: var(--ground); color: var(--ink);
                       -webkit-font-smoothing: antialiased; }
                a { color: var(--blue); }
                :focus-visible { outline: 2px solid var(--blue); outline-offset: 2px; }
                .skip { position: absolute; left: 12px; top: -48px; z-index: 10; padding: 8px 12px; border-radius: 6px; background: var(--surface); }
                .skip:focus { top: 12px; }
                .sr { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; }
                .shell { display: grid; grid-template-columns: 240px minmax(0, 1fr); min-height: 100vh; }
                .side { position: sticky; top: 0; height: 100vh; overflow-y: auto; display: flex; flex-direction: column; gap: 20px;
                        padding: 20px 12px; background: var(--side); color: #fff; border-right: 1px solid var(--side-line); }
                .side h1 { margin: 0 10px; font-size: 16px; line-height: 1.3; font-weight: 650; }
                .side h1 span { display: block; color: var(--side-text); font-size: 12px; font-weight: 400; letter-spacing: .02em; }
                .side nav { display: flex; flex-direction: column; gap: 2px; flex: 1; }
                .side nav a { display: flex; align-items: center; min-height: 36px; padding: 0 10px; border-radius: 6px; color: var(--side-text);
                              text-decoration: none; }
                .side nav a:hover { background: var(--side-hover); color: #fff; }
                .side nav a[aria-current="page"] { background: var(--side-current); color: #fff; font-weight: 600; box-shadow: inset 3px 0 0 #60A5FA; }
                .side .empty { margin: 0 10px; color: var(--side-text); font-size: 13px; }
                .who { display: flex; flex-direction: column; gap: 2px; padding-top: 12px; border-top: 1px solid var(--side-line); }
                .who p { margin: 0 10px 6px; color: var(--side-text); font-size: 12px; overflow-wrap: anywhere; }
                .side .link { display: flex; align-items: center; width: 100%; min-height: 32px; padding: 0 10px; border: 0; border-radius: 6px;
                              background: none; color: var(--side-text); font: inherit; font-size: 13px; text-align: left; cursor: pointer; }
                .side .link:hover { background: var(--side-hover); color: #fff; }
                main { min-width: 0; padding: 28px clamp(16px, 3vw, 40px) 48px; }
                .head { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 8px 16px; margin-bottom: 18px; }
                .head h2 { margin: 0; font-size: 22px; line-height: 1.25; letter-spacing: -.01em; }
                .crumbs { margin: 0 0 6px; font-size: 13px; color: var(--muted); }
                .crumbs a { color: var(--muted); }
                .tools { display: flex; flex-wrap: wrap; align-items: end; gap: 10px 12px; margin-bottom: 14px; }
                .field { display: flex; flex-direction: column; gap: 4px; }
                .field span { font-size: 12px; color: var(--muted); }
                input, select, button, textarea { font: inherit; color: var(--ink); }
                #main:focus { outline: none; }
                input[type="search"], input[type="email"], input[type="password"], input[type="text"], select {
                  min-height: 40px; padding: 0 12px; border: 1px solid var(--control); border-radius: 8px; background: var(--surface); }
                input[type="search"] { width: min(340px, 100%); }
                textarea { width: 100%; min-height: 88px; padding: 10px 12px; border: 1px solid var(--control); border-radius: 8px;
                           background: var(--surface); resize: vertical; }
                button { min-height: 40px; padding: 0 14px; border: 1px solid var(--control); border-radius: 8px; background: var(--surface); cursor: pointer; }
                button:hover:not(:disabled) { border-color: var(--blue); color: var(--blue); }
                button:disabled { color: var(--muted); cursor: default; }
                button.primary { border-color: var(--blue); background: var(--blue); color: var(--on-blue); font-weight: 600; }
                button.primary:hover:not(:disabled) { color: var(--on-blue); filter: brightness(1.08); }
                button.danger { border-color: var(--red); color: var(--red); }
                button.danger:hover:not(:disabled) { border-color: var(--red); background: var(--red-bg); color: var(--red); }
                button.danger.primary { background: var(--red); color: light-dark(#FFFFFF, #0A0F1A); }
                button.danger.primary:hover:not(:disabled) { background: var(--red); color: light-dark(#FFFFFF, #0A0F1A); filter: brightness(1.08); }
                .card { border: 1px solid var(--line); border-radius: 10px; background: var(--surface); }
                .table { overflow-x: auto; }
                table { width: 100%; border-collapse: collapse; font-variant-numeric: tabular-nums; }
                th, td { padding: 10px 14px; border-bottom: 1px solid var(--line); text-align: left; vertical-align: top; }
                th { position: sticky; top: 0; background: var(--surface); font-size: 12px; font-weight: 600; color: var(--muted); white-space: nowrap; }
                th button { min-height: 0; padding: 0; border: 0; background: none; color: inherit; font-weight: 600; font-size: 12px; }
                th button:hover:not(:disabled) { color: var(--blue); }
                th button .arrow { display: inline-block; width: 1em; color: var(--blue); }
                tbody tr { cursor: pointer; }
                tbody tr:hover { background: var(--hover); }
                tbody tr:last-child td { border-bottom: 0; }
                td { max-width: 28ch; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                td a { color: var(--ink); font-weight: 500; text-decoration: none; }
                td a:hover { color: var(--blue); text-decoration: underline; }
                td.kind-number, td.kind-id, dd.kind-id { font-family: var(--mono); font-size: 13px; }
                td.kind-number, th.kind-number { text-align: right; }
                td.kind-datetime, td.kind-date, td.kind-time { color: var(--muted); }
                .none { color: var(--muted); }
                .tag { display: inline-block; padding: 1px 8px; border-radius: 999px; background: var(--tint); font-size: 12px; font-weight: 500; }
                .masked { color: var(--muted); letter-spacing: .08em; }
                .pager { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 12px 14px; border-top: 1px solid var(--line);
                         color: var(--muted); font-size: 13px; }
                .pager div { display: flex; gap: 8px; }
                .state { padding: 40px 20px; text-align: center; color: var(--muted); }
                .state strong { display: block; margin-bottom: 4px; color: var(--ink); font-size: 15px; }
                .state button { margin-top: 14px; }
                .error { margin-bottom: 14px; padding: 12px 14px; border: 1px solid var(--red); border-radius: 8px; background: var(--red-bg); color: var(--red); }
                .skeleton td span { display: block; height: 12px; border-radius: 4px; background: var(--line); animation: pulse 1.2s ease-in-out infinite; }
                @keyframes pulse { 50% { opacity: .45; } }
                .detail { max-width: 960px; }
                dl { display: grid; grid-template-columns: minmax(140px, 220px) minmax(0, 1fr); margin: 0; }
                dt, dd { margin: 0; padding: 12px 16px; border-bottom: 1px solid var(--line); }
                dt { color: var(--muted); font-size: 13px; }
                dd { overflow-wrap: anywhere; }
                dl > :nth-last-child(-n+2) { border-bottom: 0; }
                dd pre { margin: 0; font: 12px/1.6 var(--mono); white-space: pre-wrap; }
                dd.kind-text { white-space: pre-wrap; }
                .notice { max-width: 960px; margin-bottom: 14px; padding: 12px 14px; border: 1px solid var(--green); border-radius: 8px; background: var(--green-bg);
                          color: var(--green); }
                .actions { max-width: 960px; margin-top: 16px; padding: 16px; }
                .actions h3 { margin: 0 0 12px; font-size: 14px; }
                .actions .buttons { display: flex; flex-wrap: wrap; gap: 8px; }
                .actions form { display: flex; flex-direction: column; gap: 12px; margin-top: 4px; }
                .actions form p { margin: 0; color: var(--muted); }
                .actions .field span b { color: var(--ink); font-weight: 600; }
                .note { margin-left: 8px; color: var(--muted); font-size: 12px; letter-spacing: 0; }
                .signin { display: grid; place-items: center; min-height: 100vh; padding: 24px; }
                .signin .card { width: min(380px, 100%); padding: 28px; }
                .signin h1 { margin: 0 0 4px; font-size: 20px; }
                .signin p { margin: 0 0 20px; color: var(--muted); }
                .signin form { display: flex; flex-direction: column; gap: 14px; }
                .signin input { width: 100%; }
                @media (max-width: 760px) {
                  .shell { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto 1fr; }
                  .side { position: static; height: auto; }
                  .side nav { flex: none; flex-direction: row; flex-wrap: wrap; }
                  .who { flex-direction: row; flex-wrap: wrap; align-items: center; }
                  .who p { flex-basis: 100%; }
                  .side .link { width: auto; }
                  dl { grid-template-columns: minmax(0, 1fr); }
                  dt { padding-bottom: 0; border-bottom: 0; }
                }
                @media (prefers-reduced-motion: reduce) { .skeleton td span { animation: none; } }
              </style>
            </head>
            """;

        static final String BODY = """
            <body data-title="{{title}}" data-sign-in="{{signIn}}">
              <a class="skip" href="#main">Skip to content</a>
              <div id="app" aria-live="polite"></div>
              <p id="status" class="sr" role="status"></p>
            """;

        static final String SCRIPT = """
            <script>
            "use strict";
            const SIGN_IN = document.body.dataset.signIn;
            const TITLE = document.body.dataset.title;
            const API = location.pathname.replace(/\\/+$/, "") + "/api";
            const app = document.getElementById("app");
            let index = null;
            let cursors = [];

            function el(tag, props, ...children) {
              const node = document.createElement(tag);
              for (const [key, value] of Object.entries(props || {})) {
                if (value === null || value === undefined || value === false) continue;
                if (key === "class") node.className = value;
                else if (key.startsWith("on")) node.addEventListener(key.slice(2), value);
                else node.setAttribute(key, value === true ? "" : value);
              }
              for (const child of children.flat()) {
                if (child !== null && child !== undefined) node.append(child instanceof Node ? child : document.createTextNode(String(child)));
              }
              return node;
            }
            function say(text) { document.getElementById("status").textContent = text; }

            class Problem extends Error { constructor(status, message) { super(message); this.status = status; } }
            async function get(path) {
              const response = await fetch(path, { credentials: "same-origin", headers: { Accept: "application/json" } });
              if (response.ok) return response.json();
              let message = response.statusText;
              try { const body = await response.json(); message = body.detail || body.title || message; } catch (e) { /* not JSON */ }
              throw new Problem(response.status, message);
            }
            async function send(method, path, body, csrf) {
              const headers = { Accept: "application/json", "Content-Type": "application/json" };
              if (csrf) headers["X-CSRF-Token"] = csrf;
              const response = await fetch(path, { method, credentials: "same-origin", headers, body: body ? JSON.stringify(body) : undefined });
              let data = null;
              try { data = await response.json(); } catch (e) { /* no body */ }
              if (!response.ok) throw new Problem(response.status, (data && (data.detail || data.title)) || response.statusText);
              return data;
            }

            // ------------------------------------------------------------------ signing in
            function signIn(message) {
              document.title = "Sign in · Admin · " + TITLE;
              const error = el("p", { class: "error", role: "alert", hidden: !message }, message || "");
              const email = el("input", { id: "email", type: "email", name: "email", autocomplete: "username", required: true });
              const password = el("input", { id: "password", type: "password", name: "password", autocomplete: "current-password", required: true });
              const submit = el("button", { class: "primary", type: "submit" }, "Sign in");
              const form = el("form", { onsubmit: async (event) => {
                event.preventDefault();
                submit.disabled = true; submit.textContent = "Signing in…"; error.hidden = true;
                try {
                  const started = await send("POST", SIGN_IN, { email: email.value, password: password.value });
                  if (started && started.challenge) secondFactor(started); else start();
                } catch (e) {
                  error.textContent = e.status === 401 || e.status === 400 ? "That email and password don't match an account." : e.message;
                  error.hidden = false; submit.disabled = false; submit.textContent = "Sign in";
                }
              } },
                error,
                el("div", { class: "field" }, el("label", { for: "email" }, el("span", {}, "Email")), email),
                el("div", { class: "field" }, el("label", { for: "password" }, el("span", {}, "Password")), password),
                submit);
              app.replaceChildren(el("main", { id: "main", class: "signin" }, el("div", { class: "card" },
                el("h1", {}, TITLE + " admin"), el("p", {}, "Sign in with your staff account."), form)));
              email.focus();
            }

            function secondFactor(started) {
              const methods = started.methods || [];
              const error = el("p", { class: "error", role: "alert", hidden: true });
              const method = el("select", { id: "method" }, methods.map((m) => el("option", { value: m }, m === "totp" ? "Authenticator app" : m === "recovery" ? "Recovery code" : m)));
              const code = el("input", { id: "code", type: "text", inputmode: "numeric", autocomplete: "one-time-code", required: true });
              const submit = el("button", { class: "primary", type: "submit" }, "Confirm");
              const form = el("form", { onsubmit: async (event) => {
                event.preventDefault();
                submit.disabled = true; error.hidden = true;
                try {
                  await send("POST", SIGN_IN + "/second-factor", { challenge: started.challenge, method: method.value, code: code.value.trim() });
                  start();
                } catch (e) { error.textContent = e.message; error.hidden = false; submit.disabled = false; }
              } },
                error,
                el("div", { class: "field" }, el("label", { for: "method" }, el("span", {}, "Method")), method),
                el("div", { class: "field" }, el("label", { for: "code" }, el("span", {}, "Code")), code),
                submit);
              app.replaceChildren(el("main", { id: "main", class: "signin" }, el("div", { class: "card" },
                el("h1", {}, "Confirm it's you"), el("p", {}, "Enter a code from your second factor."), form)));
              code.focus();
            }

            async function signOut() {
              try {
                const session = await get(SIGN_IN);
                await send("DELETE", SIGN_IN, null, session.csrfToken);
              } catch (e) { /* signed out already */ }
              index = null;
              signIn();
            }

            // ------------------------------------------------------------------ the shell
            function shell(current, content) {
              const theme = document.documentElement.dataset.theme
                || (matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light");
              const nav = index.screens.length
                ? el("nav", { "aria-label": "Screens" }, index.screens.map((s) =>
                    el("a", { href: "#/" + s.name, "aria-current": s.name === current ? "page" : null }, s.label)))
                : el("p", { class: "empty" }, "No screens for your roles yet.");
              app.replaceChildren(el("div", { class: "shell" },
                el("aside", { class: "side" },
                  el("h1", {}, TITLE, el("span", {}, "Admin")),
                  nav,
                  el("div", { class: "who" },
                    index.user ? el("p", {}, "Signed in as " + index.user) : null,
                    el("button", { class: "link", type: "button", onclick: () => {
                      const next = theme === "dark" ? "light" : "dark";
                      document.documentElement.dataset.theme = next;
                      try { localStorage.setItem("marlin.admin.theme", next); } catch (e) { /* not kept */ }
                      route();
                    } }, theme === "dark" ? "Light theme" : "Dark theme"),
                    el("button", { class: "link", type: "button", onclick: signOut }, "Sign out"))),
                el("main", { id: "main", tabindex: "-1" }, content)));
            }

            function failure(e) {
              if (e.status === 401) { index = null; signIn(); return null; }
              if (e.status === 403) return el("div", { class: "card state" }, el("strong", {}, "You can't open this screen"), e.message);
              return el("p", { class: "error", role: "alert" }, e.message);
            }

            // Dates in the reader's own format and time zone; the stored value stays in the tooltip.
            const DATES = {
              datetime: new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" }),
              date: new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeZone: "UTC" }),
            };
            function readable(text, kind) {
              if (!DATES[kind]) return text;
              const when = new Date(kind === "date" ? text + "T00:00:00Z" : text);
              return isNaN(when) ? text : DATES[kind].format(when);
            }
            function value(text, kind) {
              if (text === null || text === undefined) return el("span", { class: "none" }, "—");
              if (kind === "boolean") return text === "true" ? "Yes" : "No";
              if (DATES[kind]) return el("time", { datetime: text }, readable(text, kind));
              if (kind === "enum") return el("span", { class: "tag" }, text);
              return text;
            }

            // ------------------------------------------------------------------ a list
            async function list(name, query) {
              const params = new URLSearchParams(query);
              const skeleton = el("tbody", { class: "skeleton" }, [1, 2, 3, 4, 5].map(() =>
                el("tr", {}, [1, 2, 3, 4].map(() => el("td", {}, el("span", {}))))));
              shell(name, [el("div", { class: "head" }, el("h2", {}, labelOf(name))),
                el("div", { class: "card table", "aria-busy": "true" }, el("table", {}, el("caption", { class: "sr" }, "Loading"), skeleton))]);
              let page;
              try {
                page = await get(API + "/" + encodeURIComponent(name) + (params.toString() ? "?" + params : ""));
              } catch (e) {
                const shown = failure(e);
                if (shown) shell(name, [el("div", { class: "head" }, el("h2", {}, labelOf(name))), shown]);
                return;
              }
              document.title = page.label + " · Admin · " + TITLE;
              const go = (changes, keepCursor) => {
                const next = new URLSearchParams(params);
                for (const [k, v] of Object.entries(changes)) { if (v) next.set(k, v); else next.delete(k); }
                if (!keepCursor) { next.delete("after"); cursors = []; }
                location.hash = "#/" + name + (next.toString() ? "?" + next : "");
              };
              const tools = [];
              if (page.searchable) {
                const search = el("input", { type: "search", id: "q", value: params.get("q") || "", placeholder: "Search " + page.label.toLowerCase() });
                tools.push(el("form", { role: "search", onsubmit: (event) => { event.preventDefault(); go({ q: search.value.trim() }); } },
                  el("label", { class: "field", for: "q" }, el("span", {}, "Search"), search)));
              }
              for (const filter of page.filters) {
                const chosen = params.get(filter.name) || filter.preset;
                const select = el("select", { id: "f-" + filter.name, onchange: (event) => go({ [filter.name]: event.target.value }) },
                  filter.preset ? null : el("option", { value: "" }, "Any"),
                  filter.options.map((o) => el("option", { value: o, selected: chosen === o },
                    filter.options.length === 2 && o === "true" ? "Yes" : filter.options.length === 2 && o === "false" ? "No" : o)));
                tools.push(el("label", { class: "field", for: "f-" + filter.name }, el("span", {}, filter.label), select));
              }
              const filtered = params.get("q") || page.filters.some((f) => params.get(f.name) && params.get(f.name) !== f.preset);
              const narrowed = page.filters.find((f) => f.preset && !params.get(f.name));
              const head = el("tr", {}, page.columns.map((c) => {
                const sorted = page.sort === c.name;
                const sortState = sorted ? (page.dir === "desc" ? "descending" : "ascending") : null;
                return el("th", { scope: "col", "aria-sort": sortState, class: "kind-" + c.kind },
                  c.sortable ? el("button", { type: "button", onclick: () => go({ sort: c.name, dir: sorted && page.dir === "asc" ? "desc" : "asc" }) },
                    c.label, el("span", { class: "arrow", "aria-hidden": "true" }, sorted ? (page.dir === "desc" ? "↓" : "↑") : ""))
                    : c.label);
              }));
              let body;
              if (!page.rows.length) {
                body = el("div", { class: "state" },
                  el("strong", {}, filtered ? "Nothing matches" : narrowed ? "Nothing " + narrowed.preset : "No " + page.label.toLowerCase() + " yet"),
                  filtered ? "Try another search, or clear the filters." : narrowed ? "Choose another " + narrowed.label.toLowerCase() + " to see the rest."
                    : "Rows appear here as the app creates them.",
                  filtered ? el("div", {}, el("button", { type: "button", onclick: () => { location.hash = "#/" + name; } }, "Clear filters")) : null);
              } else {
                body = el("div", { class: "table" }, el("table", {},
                  el("caption", { class: "sr" }, page.label),
                  el("thead", {}, head),
                  el("tbody", {}, page.rows.map((row) => el("tr", { onclick: (event) => {
                    if (event.target.closest("a")) return;
                    location.hash = "#/" + name + "/" + encodeURIComponent(row.id);
                  } }, row.cells.map((cell, i) => {
                    const kind = page.columns[i].kind;
                    const shown = value(cell, kind);
                    return el("td", { class: "kind-" + kind, title: cell === null ? null : cell },
                      i === 0 ? el("a", { href: "#/" + name + "/" + encodeURIComponent(row.id) }, shown) : shown);
                  }))))));
              }
              const pager = page.rows.length ? el("div", { class: "pager" },
                el("span", {}, page.rows.length + (page.rows.length === 1 ? " row" : " rows") + (cursors.length ? " · page " + (cursors.length + 1) : "")),
                el("div", {},
                  el("button", { type: "button", disabled: !cursors.length, onclick: () => {
                    const previous = cursors.pop();
                    go({ after: previous || null }, true);
                  } }, "Previous"),
                  el("button", { type: "button", disabled: !page.next, onclick: () => {
                    cursors.push(params.get("after") || "");
                    go({ after: page.next }, true);
                  } }, "Next"))) : null;
              shell(name, [el("div", { class: "head" }, el("h2", {}, page.label)),
                tools.length ? el("div", { class: "tools" }, tools) : null,
                el("div", { class: "card" }, body, pager)]);
              say(page.label + ": " + page.rows.length + " rows");
            }

            // ------------------------------------------------------------------ one row
            async function detail(name, id, done) {
              shell(name, [el("p", { class: "crumbs" }, el("a", { href: "#/" + name }, labelOf(name))),
                el("div", { class: "card state", "aria-busy": "true" }, "Loading…")]);
              let row;
              try {
                row = await get(API + "/" + encodeURIComponent(name) + "/" + encodeURIComponent(id));
              } catch (e) {
                const shown = failure(e);
                if (shown) shell(name, [el("p", { class: "crumbs" }, el("a", { href: "#/" + name }, labelOf(name))), shown]);
                return;
              }
              document.title = row.title + " · " + row.label + " · Admin · " + TITLE;
              shell(name, [
                el("p", { class: "crumbs" }, el("a", { href: "#/" + name }, row.label), " / ", row.title),
                el("div", { class: "head" }, el("h2", {}, row.title)),
                done ? el("p", { class: "notice", role: "status" }, done) : null,
                el("div", { class: "card detail" }, el("dl", {}, row.values.flatMap((v) => [
                  el("dt", {}, v.label),
                  el("dd", { class: "kind-" + v.kind },
                    v.value === null ? value(null) : v.kind === "json" ? el("pre", {}, v.value)
                      : v.masked ? el("span", { class: "masked" }, v.value, el("span", { class: "note" }, "masked")) : value(v.value, v.kind))
                ]))),
                row.actions && row.actions.length ? actions(name, row) : null]);
              say(done || row.label + ": " + row.title);
            }

            // What staff can do to the row now: a button each, then a short form to confirm it.
            function actions(name, row) {
              const panel = el("section", { class: "card actions", "aria-labelledby": "actions-title" });
              const buttons = () => {
                panel.replaceChildren(el("h3", { id: "actions-title" }, "Actions"), el("div", { class: "buttons" },
                  row.actions.map((a) => el("button", { type: "button", class: a.destructive ? "danger" : null, onclick: () => confirm(a) }, a.label))));
              };
              const confirm = (action) => {
                const error = el("p", { class: "error", role: "alert", hidden: true });
                const reason = el("textarea", { id: "reason", name: "reason", maxlength: "500", required: action.reason,
                  "aria-describedby": "reason-hint" });
                const submit = el("button", { type: "submit", class: action.destructive ? "danger primary" : "primary" }, action.label);
                const form = el("form", { onsubmit: async (event) => {
                  event.preventDefault();
                  if (action.reason && !reason.value.trim()) { error.textContent = "Say why, so the next person can see it."; error.hidden = false; reason.focus(); return; }
                  submit.disabled = true; submit.textContent = "Working…"; error.hidden = true;
                  try {
                    const session = await get(SIGN_IN);
                    await send("POST", API + "/" + encodeURIComponent(name) + "/" + encodeURIComponent(row.id) + "/" + encodeURIComponent(action.name),
                      { reason: reason.value.trim() || null }, session.csrfToken);
                    await detail(name, row.id, "Done: " + action.label + ".");
                  } catch (e) {
                    if (e.status === 401) { index = null; signIn(); return; }
                    error.textContent = e.message; error.hidden = false; submit.disabled = false; submit.textContent = action.label;
                  }
                } },
                  error,
                  action.destructive ? el("p", {}, "This can't be undone.") : null,
                  el("label", { class: "field", for: "reason" }, el("span", {}, el("b", {}, "Reason"), action.reason ? " (required)" : " (optional)"), reason),
                  el("span", { id: "reason-hint", class: "sr" }, "Up to 500 characters."),
                  el("div", { class: "buttons" }, submit, el("button", { type: "button", onclick: () => { buttons(); panel.querySelector("button").focus(); } }, "Cancel")));
                panel.replaceChildren(el("h3", { id: "actions-title" }, action.label), form);
                reason.focus();
              };
              buttons();
              return panel;
            }

            function labelOf(name) {
              const screen = index && index.screens.find((s) => s.name === name);
              return screen ? screen.label : name;
            }

            // ------------------------------------------------------------------ routes
            async function route() {
              if (!index) {
                try { index = await get(API); } catch (e) {
                  if (e.status === 401) { signIn(); return; }
                  app.replaceChildren(el("main", { id: "main", class: "signin" }, el("p", { class: "error", role: "alert" }, e.message)));
                  return;
                }
              }
              const [path, query] = location.hash.replace(/^#\\/?/, "").split("?");
              const [name, id] = path.split("/").map(decodeURIComponent);
              if (!name) {
                if (index.screens.length) { location.replace("#/" + index.screens[0].name); return; }
                shell(null, el("div", { class: "card state" }, el("strong", {}, "No screens for your roles"),
                  "Ask an admin for a role that an @Admin class allows."));
                return;
              }
              if (id) await detail(name, id); else await list(name, query || "");
              const main = document.getElementById("main");
              if (main && document.activeElement === document.body) main.focus({ preventScroll: true });
            }
            addEventListener("hashchange", route);
            function start() { index = null; cursors = []; route(); }
            start();
            </script>
            </body>
            </html>
            """;
    }
}
