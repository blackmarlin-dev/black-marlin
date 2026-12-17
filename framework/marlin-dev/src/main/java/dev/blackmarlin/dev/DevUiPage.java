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
            :root { --ink: #0A0F1A; --blue: #1D4ED8; --ground: #F5F7FA; --line: #DDE3EC; --muted: #4A5568; }
            body { margin: 0; font-family: system-ui, sans-serif; background: var(--ground); color: var(--ink); }
            header { background: var(--ink); color: #fff; padding: 20px 32px; display: flex; gap: 16px; align-items: baseline; flex-wrap: wrap; }
            header h1 { margin: 0; font-size: 22px; }
            header span { color: #C7D2FE; font-size: 14px; }
            main { max-width: 1100px; margin: 0 auto; padding: 24px 32px; display: grid; gap: 24px; }
            section { background: #fff; border: 1px solid var(--line); border-radius: 12px; padding: 20px; overflow-x: auto; }
            h2 { margin: 0 0 12px; font-size: 18px; }
            table { border-collapse: collapse; width: 100%; font-size: 14px; }
            th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--line); vertical-align: top; }
            th { color: var(--muted); font-weight: 600; }
            code { font-family: ui-monospace, monospace; font-size: 13px; }
            .method { font-weight: 700; color: var(--blue); }
            a { color: var(--blue); }
          </style>
        </head>
        <body>
          <header><h1>Black Marlin Dev UI</h1><span id="info">Loading…</span></header>
          <main>
            <section><h2>Routes</h2><table><thead><tr><th>Method</th><th>Path</th><th>Handler</th></tr></thead><tbody id="routes"></tbody></table></section>
            <section><h2>Configuration</h2><table><thead><tr><th>Key</th><th>Value</th><th>Source</th></tr></thead><tbody id="config"></tbody></table></section>
            <section><h2>Links</h2><p><a href="/docs">API docs (Swagger UI)</a> · <a href="/openapi.json">OpenAPI spec</a> · <a href="/health">Health</a></p></section>
          </main>
          <script>
            const cell = (text, cls) => { const td = document.createElement("td"); const c = document.createElement("code"); c.textContent = text; if (cls) c.className = cls; td.append(c); return td; };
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
