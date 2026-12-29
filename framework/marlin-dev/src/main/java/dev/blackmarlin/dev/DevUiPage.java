package dev.blackmarlin.dev;

/** The Dev UI page. Plain HTML and a little script; it calls the /_marlin/api endpoints. */
final class DevUiPage {

    private DevUiPage() {
    }

    /**
     * The page. Java caps one string constant at 64 KB, so it's written in parts and joined
     * once, when the class loads.
     */
    static final String HTML = String.join("", Parts.HEAD, DevUiData.STYLE, DevUiSql.STYLE, DevUiDocuments.STYLE, DevUiLocks.STYLE, DevUiAppEvents.STYLE, DevUiSockets.STYLE, DevUiClients.STYLE,
        DevUiBatteries.STYLE, Parts.HEAD_END, Parts.PAGE, DevUiData.MARKUP, DevUiSql.MARKUP, DevUiDocuments.MARKUP, DevUiLocks.MARKUP, DevUiAppEvents.MARKUP, DevUiSockets.MARKUP, DevUiClients.MARKUP,
        DevUiBatteries.MARKUP, Parts.SCRIPTS, Parts.SECTIONS, DevUiData.SCRIPT, DevUiSql.SCRIPT, DevUiSql.SCRIPT_GRID,
        DevUiSql.SCRIPT_TABLES, DevUiDocuments.SCRIPT, DevUiLocks.SCRIPT, DevUiAppEvents.SCRIPT, DevUiSockets.SCRIPT, DevUiClients.SCRIPT,
        DevUiBatteries.SCRIPT, Parts.END);

    /**
     * The page for an app that serves {@code routes}, each {@code METHOD /_marlin/api/...}.
     *
     * @param routes the app's Dev UI API routes
     * @return the page
     */
    static String html(java.util.Collection<String> routes) {
        StringBuilder set = new StringBuilder("const MARLIN_ROUTES = new Set([");
        String separator = "";
        for (String route : routes) {
            set.append(separator).append('"').append(route.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            separator = ", ";
        }
        return HTML.replace("/*marlin:routes*/", set.append("]);").toString());
    }

    private static final class Parts {

        private Parts() {
        }

        /** The head: the styles. Java caps a constant string at 64 KB, so the page is in parts. */
        static final String HEAD = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Dev UI · Black Marlin</title>
              <script>try { const t = localStorage.getItem("marlin.theme"); if (t === "light" || t === "dark") document.documentElement.dataset.theme = t; } catch (e) { /* the system's theme */ }</script>
              <style>
                /* The docs' colours (ADR 0074): light or dark as the system is, unless the theme switch says otherwise. Every text pair meets WCAG AA. */
                :root { color-scheme: light dark;
                  --ink: light-dark(#0A0F1A, #E6EBF2); --muted: light-dark(#4B5565, #9AA5B5); --ground: light-dark(#F5F7FA, #0A0F1A);
                  --surface: light-dark(#FFFFFF, #111A2B); --raised: light-dark(#FFFFFF, #172236); --line: light-dark(#E3E7EE, #1F2A3D); --control: light-dark(#8A94A6, #5D6B82);
                  --hover: light-dark(#EEF1F6, #172236); --tint: light-dark(#EEF3FF, #16223D); --sel: light-dark(#C9D8FF, #2A3F6E);
                  --blue: light-dark(#1D4ED8, #6E9BFF); --blue-strong: light-dark(#1E40AF, #9CB9FF); --on-blue: light-dark(#FFFFFF, #0A0F1A);
                  --red: light-dark(#B91C1C, #FCA5A5); --amber: light-dark(#92400E, #FCD34D); --green: light-dark(#166534, #86EFAC); --teal: light-dark(#0F766E, #5EEAD4);
                  --warn-bg: light-dark(#FFFBEB, #2B2110); --warn-line: light-dark(#F59E0B, #B7791F);
                  --sx-kw: light-dark(#CF222E, #FF79C6); --sx-type: light-dark(#953800, #8BE9FD); --sx-fn: light-dark(#8250DF, #50FA7B); --sx-str: light-dark(#0A3069, #F1FA8C);
                  --sx-num: light-dark(#0550AE, #BD93F9); --sx-com: light-dark(#59636E, #8A95AB); --sx-param: light-dark(#953800, #FFB86C);
                  --side: light-dark(#0A0F1A, #060A12); --side-text: #C7D2FE; --side-hover: #172036; --side-current: #1E2A4A; --side-line: #222B3D;
                  --mono: ui-monospace, "SF Mono", SFMono-Regular, Menlo, Consolas, monospace; }
                :root[data-theme="light"] { color-scheme: light; }
                :root[data-theme="dark"] { color-scheme: dark; }
                body { margin: 0; font-family: system-ui, -apple-system, "Segoe UI", sans-serif; background: var(--ground); color: var(--ink); -webkit-font-smoothing: antialiased;
                       display: grid; grid-template-columns: 232px minmax(0, 1fr); min-height: 100vh; }
                /* The sidebar stays put while a section scrolls; one section shows at a time. */
                .side { position: sticky; top: 0; height: 100vh; box-sizing: border-box; overflow-y: auto; background: var(--side); color: #fff; border-right: 1px solid var(--side-line);
                        display: flex; flex-direction: column; gap: 20px; padding: 20px 12px; }
                .side h1 { margin: 0 10px; font-size: 17px; line-height: 1.3; }
                .side h1 span { color: var(--side-text); font-weight: 400; }
                #info { margin: 8px 10px 0; color: var(--side-text); font-size: 12px; line-height: 1.6; font-variant-numeric: tabular-nums; }
                #info span { display: block; }
                .navs { display: flex; flex-direction: column; gap: 16px; flex: 1; }
                .side nav { display: flex; flex-direction: column; gap: 2px; }
                .side nav a { display: flex; align-items: center; min-height: 36px; padding: 0 10px; border-radius: 6px; color: var(--side-text); font-size: 14px; text-decoration: none; white-space: nowrap; }
                .side nav a:hover { background: var(--side-hover); color: #fff; }
                .side nav a[aria-current="page"] { background: var(--side-current); color: #fff; font-weight: 600; box-shadow: inset 3px 0 0 #60A5FA; }
                .side nav.links { margin-top: auto; padding-top: 12px; border-top: 1px solid var(--side-line); }
                .side nav.links a, .side .theme { min-height: 32px; font-size: 13px; }
                .side .theme { display: flex; align-items: center; gap: 8px; width: 100%; padding: 0 10px; border: 0; border-radius: 6px; background: none; color: var(--side-text); text-align: left; }
                .side .theme:hover { background: var(--side-hover); color: #fff; }
                .side :focus-visible { outline-color: #fff; outline-offset: -2px; }
                main { width: 100%; max-width: 1200px; box-sizing: border-box; padding: 24px 32px; display: grid; grid-template-columns: minmax(0, 1fr); gap: 24px; align-content: start; }
                main > section.away { display: none; }
                section { background: var(--surface); border: 1px solid var(--line); border-radius: 12px; padding: 20px; overflow-x: auto; }
                h2 { margin: 0 0 12px; font-size: 18px; }
                table { border-collapse: collapse; width: 100%; font-size: 14px; }
                th, td { text-align: left; padding: 8px 10px; border-bottom: 1px solid var(--line); vertical-align: top; }
                th { color: var(--muted); font-weight: 600; }
                code { font-family: var(--mono); font-size: 13px; }
                .method { font-weight: 700; color: var(--blue); }
                a { color: var(--blue); }
                :focus-visible { outline: 2px solid var(--blue); outline-offset: 2px; }
                .head { display: flex; gap: 16px; align-items: flex-start; justify-content: space-between; margin-bottom: 8px; }
                .head h2 { margin-bottom: 4px; }
                .hint { margin: 0; color: var(--muted); font-size: 14px; }
                button { font: inherit; font-size: 14px; color: var(--ink); background: var(--surface); border: 1px solid var(--line); border-radius: 8px; padding: 0 14px; min-height: 40px; cursor: pointer; }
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
                .status-ok { color: var(--green); }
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
                .bar.call { background: var(--teal); }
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
                .job-name { font-weight: 600; overflow-wrap: break-word; }
                .source { color: var(--muted); font-size: 12px; overflow-wrap: break-word; }
                #typed-config .record th { color: var(--ink); background: var(--ground); font-size: 14px; }
                #typed-config .record .prefix { color: var(--muted); font-weight: 400; margin-left: 8px; }
                #typed-config .about { display: block; margin-top: 2px; color: var(--muted); font-size: 13px; }
                #typed-config .unset { color: var(--muted); font-style: italic; }
                #modules .global { margin-left: 6px; padding: 1px 6px; border: 1px solid var(--blue); border-radius: 4px; color: var(--blue); font-size: 12px; font-weight: 400; }
                #typed-config .live { margin-left: 6px; padding: 1px 6px; border: 1px solid var(--blue); border-radius: 4px; color: var(--blue); font-size: 12px; font-family: system-ui, sans-serif; }
                #config-restart { color: var(--amber); }
                #config-status.error { color: var(--red); white-space: pre-wrap; }
                .jobs .schedule div + div { margin-top: 4px; }
                .jobs td.schedule { min-width: 16rem; }
                .jobs .facts { color: var(--muted); font-size: 13px; margin: 2px 0 0; }
                .jobs .facts time { white-space: nowrap; }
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
                #events-status:empty, #events-note:empty, #parked-status:empty, #dead-letters-status:empty { display: none; }
                #events-note { margin: 4px 0 0; }
                #parked-status { margin: 10px 0 0; }
                .events td.name { min-width: 11rem; }
                .events .reader + .reader { margin-top: 8px; }
                .events .reader code { overflow-wrap: anywhere; }
                .events .facts { color: var(--muted); font-size: 13px; margin: 2px 0 0; }
                .events .lag-behind { color: var(--amber); font-weight: 600; }
                .events td.action { text-align: right; white-space: nowrap; }
                .events tr.selected { background: var(--ground); }
                .events button[aria-pressed="true"] { border-color: var(--blue); color: var(--blue); font-weight: 600; }
                .qjob.letter { grid-template-columns: minmax(0, 1fr); }
                .figures.three { grid-template-columns: repeat(3, minmax(0, 1fr)); }
                #events .payload { max-height: 7.5rem; overflow-y: auto; }
                #events-outbox, #dead-letters { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 4px; }
                #mail-status:empty, #mail-note:empty { display: none; }
                #mail-status.error { color: var(--red); }
                #mail-note { margin: 4px 0 0; }
                .mail-actions { display: flex; gap: 8px; }
                .mail { display: grid; grid-template-columns: minmax(220px, 300px) minmax(0, 1fr); gap: 20px; margin-top: 12px; }
                .mail[hidden] { display: none; }
                .mails { list-style: none; margin: 0; padding: 0; border-right: 1px solid var(--line); padding-right: 12px; max-height: 720px; overflow-y: auto; }
                .mails li + li { border-top: 1px solid var(--line); }
                .mails button { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 2px 8px; width: 100%; text-align: left; border: 0; border-radius: 6px; padding: 10px 10px; min-height: 56px; background: none; }
                .mails button:hover { background: var(--ground); color: var(--ink); }
                .mails button[aria-current="true"] { background: var(--tint); box-shadow: inset 3px 0 0 var(--blue); }
                .mails .subject { font-weight: 600; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                .mails .to, .mails .files { color: var(--muted); font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                .mails time { color: var(--muted); font-size: 13px; font-variant-numeric: tabular-nums; white-space: nowrap; }
                .mail-detail h3.title { margin: 0 0 10px; font-size: 16px; overflow-wrap: anywhere; }
                .facts-list { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 4px 16px; margin: 0 0 14px; font-size: 14px; }
                .facts-list dt { color: var(--muted); font-weight: 600; }
                .facts-list dd { margin: 0; overflow-wrap: anywhere; }
                .views { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; justify-content: space-between; margin-bottom: 10px; }
                .views div { display: flex; gap: 8px; }
                .views button[aria-pressed="true"] { border-color: var(--blue); color: var(--blue); font-weight: 600; }
                .preview { display: block; width: 100%; height: 560px; border: 1px solid var(--line); border-radius: 6px; background: #fff; resize: vertical; margin: 0 auto; }
                .preview.phone { width: 375px; max-width: 100%; }
                .mail-text { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; font-family: ui-monospace, monospace; font-size: 13px; background: var(--ground); border: 1px solid var(--line); border-radius: 6px; padding: 12px; max-height: 560px; overflow-y: auto; }
                .mail-files, .mail-links { margin: 6px 0 0; padding-left: 20px; font-size: 14px; }
                .mail-files li, .mail-links li { margin: 4px 0; overflow-wrap: anywhere; }
                .mail-files .facts { color: var(--muted); }
                .figures { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 1px; margin: 12px 0 0; background: var(--line); border: 1px solid var(--line); border-radius: 8px; overflow: hidden; }
                .figures div { background: var(--surface); padding: 12px 14px; }
                .figures dt { color: var(--muted); font-size: 13px; font-weight: 600; }
                .figures dd { margin: 4px 0 0; font-size: 22px; font-weight: 600; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
                .figures dd small { font-size: 13px; font-weight: 400; color: var(--muted); }
                .figures dd.failed-text small { color: var(--red); }
                .data { margin-top: 8px; }
                .data td, .data th { white-space: nowrap; }
                .data td.name { white-space: normal; overflow-wrap: anywhere; min-width: 12rem; }
                .data th.num { text-align: right; }
                .more { margin-top: 10px; }
                #overview-status:empty, #logs-status:empty, #caches-status:empty, #health-status:empty, #modules-status:empty { display: none; }
                .hint.error { color: var(--red); }
                .filters { display: flex; flex-wrap: wrap; gap: 12px 20px; align-items: flex-end; margin: 12px 0; }
                .filters label { display: grid; gap: 4px; font-size: 13px; font-weight: 600; color: var(--muted); }
                .filters select, .filters input { font: inherit; font-size: 14px; color: var(--ink); background: var(--surface); border: 1px solid var(--control); border-radius: 8px; min-height: 40px; padding: 0 10px; }
                .filters input { width: 14rem; font-family: ui-monospace, monospace; }
                .filters select:hover, .filters input:hover { border-color: var(--muted); }
                .logs { list-style: none; margin: 8px 0 0; padding: 0 4px 0 0; font-size: 13px; max-height: 640px; overflow-y: auto; border-top: 1px solid var(--line); border-bottom: 1px solid var(--line); }
                .logs:empty { display: none; }
                .log { display: grid; grid-template-columns: 6.5rem 3.6rem minmax(6rem, 11rem) minmax(0, 1fr); gap: 2px 12px; padding: 8px 4px; border-top: 1px solid var(--line); align-items: baseline; }
                .log:first-child { border-top: 0; }
                .log time { color: var(--muted); font-variant-numeric: tabular-nums; }
                .log .level { font-weight: 700; font-size: 12px; letter-spacing: 0.02em; }
                .log.level-ERROR .level { color: var(--red); }
                .log.level-WARN .level { color: var(--amber); }
                .log.level-DEBUG .level, .log.level-TRACE .level { color: var(--muted); font-weight: 600; }
                .log .logger { color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                .log .msg { overflow-wrap: anywhere; white-space: pre-wrap; }
                .log.level-ERROR .msg { color: var(--red); }
                .log .kv { color: var(--muted); font-family: ui-monospace, monospace; font-size: 12px; margin-left: 6px; }
                .log .meta { grid-column: 4; color: var(--muted); font-size: 12px; display: flex; flex-wrap: wrap; gap: 0 12px; align-items: baseline; }
                .log .meta button.link { font-family: ui-monospace, monospace; font-size: 12px; line-height: 24px; }
                .log details { grid-column: 4; }
                .log summary { cursor: pointer; color: var(--blue); font-size: 12px; line-height: 24px; width: max-content; }
                .log pre { margin: 4px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; background: var(--ground); border: 1px solid var(--line); border-radius: 6px; padding: 8px; max-height: 360px; overflow-y: auto; }
                body:not(.has-logs) .to-logs { display: none; }
                .health-state { font-size: 18px; font-weight: 700; margin: 8px 0 4px; }
                .health-state .hint { font-size: 14px; font-weight: 400; }
                .status-down { color: var(--red); font-weight: 700; }
                .details-list { margin: 0; padding: 0; list-style: none; font-size: 13px; }
                .details-list li { overflow-wrap: anywhere; }
                .details-list b { color: var(--muted); font-weight: 600; }
                .names { display: flex; flex-wrap: wrap; gap: 2px 10px; }
                .none { color: var(--muted); }
                /* Narrow screens: the sidebar becomes a bar on top, its links one scrolling row. */
                @media (max-width: 860px) {
                  body { display: block; }
                  .side { z-index: 10; height: auto; gap: 8px; padding: 12px 12px 8px; }
                  .side h1 { font-size: 16px; }
                  #info { margin-top: 2px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
                  #info span { display: inline; }
                  #info span + span::before { content: " · "; }
                  .navs { flex-direction: row; gap: 2px; overflow-x: auto; scrollbar-width: thin; }
                  .side nav { flex-direction: row; }
                  .side nav a { min-height: 40px; }
                  .side nav a[aria-current="page"] { box-shadow: inset 0 -3px 0 #60A5FA; }
                  .side nav.links { margin: 0; padding: 0 0 0 6px; border-top: 0; border-left: 1px solid var(--side-line); }
                  .side .theme { width: auto; white-space: nowrap; }
                }
                /* The events table stacks into cards before its buttons run out of room. */
                @media (max-width: 900px) {
                  .events thead { display: none; }
                  .events tr { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 6px 12px; padding: 12px 4px; border-bottom: 1px solid var(--line); }
                  .events td { padding: 0; border-bottom: 0; }
                  .events td.wide { grid-column: 1 / -1; }
                  .events td.action { grid-column: 2; grid-row: 1; }
                }
                @media (max-width: 720px) {
                  main { padding: 16px; }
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
                  .jobs td.schedule { min-width: 0; }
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
                  .mail { grid-template-columns: minmax(0, 1fr); }
                  #mail .head { flex-wrap: wrap; }
                  .views .widths { display: none; }
                  .mails { border-right: 0; padding-right: 0; max-height: 320px; border-bottom: 1px solid var(--line); padding-bottom: 8px; }
                  .figures { grid-template-columns: repeat(2, minmax(0, 1fr)); }
                  .figures dd { font-size: 18px; }
                  .log { display: flex; flex-wrap: wrap; gap: 2px 10px; }
                  .log .msg, .log .meta, .log details { flex-basis: 100%; }
                  .filters input { width: 100%; }
                  .filters label:last-child { flex: 1 1 12rem; }
                }
            """;

        static final String HEAD_END = """
              </style>
            </head>
            """;

        /** The sidebar and the sections' markup. */
        static final String PAGE = """
            <body>
              <aside class="side">
                <div>
                  <h1>Black Marlin <span>Dev UI</span></h1>
                  <p id="info">Loading…</p>
                </div>
                <div class="navs">
                  <nav id="sections" aria-label="Sections"></nav>
                  <nav class="links" aria-label="Elsewhere"><a href="/docs">API docs</a><a href="/openapi.json">OpenAPI spec</a><a href="/health">Health check</a><button type="button" class="theme" id="theme">Theme: System</button></nav>
                </div>
              </aside>
              <main>
                <section id="overview" aria-labelledby="overview-title" hidden>
                  <div class="head">
                    <div><h2 id="overview-title">Overview</h2><p class="hint" id="overview-hint">Totals since the app started, from its metrics.</p></div>
                    <button type="button" id="overview-refresh">Refresh</button>
                  </div>
                  <p id="overview-status" class="hint" role="status"></p>
                  <dl class="figures" id="figures"></dl>
                  <div id="overview-routes" hidden>
                    <h3 class="sub" id="overview-routes-title">Routes, busiest first</h3>
                    <div class="scroll"><table class="data" aria-labelledby="overview-routes-title"><thead><tr><th scope="col">Route</th><th scope="col" class="num">Requests</th><th scope="col" class="num">Server errors</th><th scope="col" class="num">Mean</th><th scope="col" class="num">95th percentile</th></tr></thead><tbody id="overview-route-rows"></tbody></table></div>
                    <button type="button" class="more" id="overview-more" hidden></button>
                  </div>
                  <div id="overview-pools" hidden>
                    <h3 class="sub" id="overview-pools-title">Database pools</h3>
                    <div class="scroll"><table class="data" aria-labelledby="overview-pools-title"><thead><tr><th scope="col">Pool</th><th scope="col" class="num">In use</th><th scope="col" class="num">Idle</th><th scope="col" class="num">Waiting now</th><th scope="col" class="num">Size</th><th scope="col" class="num">Waits</th><th scope="col" class="num">95th percentile wait</th></tr></thead><tbody id="overview-pool-rows"></tbody></table></div>
                  </div>
                  <div id="overview-calls" hidden>
                    <h3 class="sub" id="overview-calls-title">Calls to other services</h3>
                    <div class="scroll"><table class="data" aria-labelledby="overview-calls-title"><thead><tr><th scope="col">Client</th><th scope="col" class="num">Calls</th><th scope="col" class="num">Failed</th><th scope="col" class="num">Mean</th><th scope="col" class="num">95th percentile</th></tr></thead><tbody id="overview-call-rows"></tbody></table></div>
                  </div>
                </section>
                <section id="queries" aria-labelledby="queries-title">
                  <div class="head">
                    <div><h2 id="queries-title">Queries</h2><p class="hint">The SQL each request ran and the calls it made to other services, newest first. The last 50 requests are kept.</p></div>
                    <button type="button" id="refresh">Refresh</button>
                  </div>
                  <p id="queries-status" class="hint" role="status">Loading requests…</p>
                  <div id="requests"></div>
                </section>
                <section id="logs" aria-labelledby="logs-title" hidden>
                  <div class="head">
                    <div><h2 id="logs-title">Logs</h2><p class="hint">What the app logged, newest first. The last 500 events are kept.</p></div>
                    <div class="mail-actions"><button type="button" id="logs-clear">Clear</button><button type="button" id="logs-refresh">Refresh</button></div>
                  </div>
                  <div class="filters" role="group" aria-label="Filter the logs">
                    <label for="logs-level">Level
                      <select id="logs-level">
                        <option value="">All levels</option>
                        <option value="debug">Debug and above</option>
                        <option value="info">Info and above</option>
                        <option value="warn">Warnings and errors</option>
                        <option value="error">Errors only</option>
                      </select></label>
                    <label for="logs-request">Request id
                      <input id="logs-request" type="search" autocomplete="off" spellcheck="false" aria-describedby="logs-request-hint"></label>
                    <span id="logs-request-hint" class="sr">Shows only the events logged while that request ran. Pick a request id in a log line to fill it in.</span>
                  </div>
                  <p id="logs-status" class="hint" role="status" tabindex="-1">Loading logs…</p>
                  <ol class="logs" id="log-list" aria-label="Log events" tabindex="0"></ol>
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
                <section id="events" aria-labelledby="events-title" hidden>
                  <div class="head">
                    <div><h2 id="events-title">Events</h2><p class="hint">Kafka topics of this app's @Event records, and the @Consumer methods that read them. Lag is how many events a consumer's group hasn't handled yet.</p>
                      <p id="events-note" class="hint"></p></div>
                    <button type="button" id="events-refresh">Refresh</button>
                  </div>
                  <p id="events-status" class="hint" role="status" tabindex="-1">Loading events…</p>
                  <div class="scroll"><table class="data events" id="events-table" hidden><thead><tr><th scope="col">Topic</th><th scope="col">Event</th><th scope="col">Consumers</th><th scope="col"><span class="sr">Actions</span></th></tr></thead><tbody id="event-rows"></tbody></table></div>
                  <div id="events-outbox" hidden>
                    <h3 class="sub" id="outbox-title">Outbox</h3>
                    <p class="hint">Events published inside transactions wait here until the relay sends them. Parked events are ones Kafka won't take, such as ones too large: fix the cause, then retry them, or remove them. <span id="outbox-store"></span></p>
                    <dl class="figures three" id="outbox-figures" aria-labelledby="outbox-title"></dl>
                    <p id="parked-status" class="hint" role="status" tabindex="-1"></p>
                    <ul class="qjobs" id="parked-list" aria-label="Parked events"></ul>
                  </div>
                  <div id="dead-letters" hidden>
                    <h3 class="sub" id="dead-letters-title"></h3>
                    <p id="dead-letters-status" class="hint" role="status" tabindex="-1"></p>
                    <ul class="qjobs" id="dead-letter-list" aria-labelledby="dead-letters-title"></ul>
                  </div>
                </section>
                <section id="mail" aria-labelledby="mail-title" hidden>
                  <div class="head">
                    <div><h2 id="mail-title">Mail</h2><p class="hint">Emails the app sent, newest first.</p>
                      <p id="mail-note" class="hint"></p></div>
                    <div class="mail-actions"><button type="button" id="mail-clear" hidden>Clear</button><button type="button" id="mail-refresh">Refresh</button></div>
                  </div>
                  <p id="mail-status" class="hint" role="status" tabindex="-1">Loading emails…</p>
                  <div class="mail" hidden>
                    <ul class="mails" id="mail-list" aria-label="Emails"></ul>
                    <div class="mail-detail" id="mail-detail" aria-live="polite"></div>
                  </div>
                </section>
                <section id="caches" aria-labelledby="caches-title" hidden>
                  <div class="head">
                    <div><h2 id="caches-title">Caches</h2><p class="hint">Each @Cached method's results since the app started. Clear empties a cache on every instance.</p></div>
                    <button type="button" id="caches-refresh">Refresh</button>
                  </div>
                  <p id="caches-status" class="hint" role="status" tabindex="-1">Loading caches…</p>
                  <div class="scroll"><table class="data" id="caches-table" hidden><thead><tr><th scope="col">Cache</th><th scope="col">Store</th><th scope="col" class="num">Kept for</th><th scope="col" class="num">Hits</th><th scope="col" class="num">Misses</th><th scope="col" class="num">Hit rate</th><th scope="col" class="num"><abbr title="Calls inside a transaction, which skip the cache">Bypassed</abbr></th><th scope="col" class="num">Evicted</th><th scope="col"><span class="sr">Actions</span></th></tr></thead><tbody id="cache-rows"></tbody></table></div>
                </section>
                <section id="health" aria-labelledby="health-title" hidden>
                  <div class="head">
                    <div><h2 id="health-title">Health</h2><p class="hint">What <a href="/health/ready">/health/ready</a> answers now, check by check.</p></div>
                    <button type="button" id="health-refresh">Check again</button>
                  </div>
                  <p id="health-status" class="hint" role="status"></p>
                  <p class="health-state" id="health-state"></p>
                  <div class="scroll"><table class="data" id="health-table" hidden><thead><tr><th scope="col">Check</th><th scope="col">Status</th><th scope="col" class="num">Time</th><th scope="col">Details</th></tr></thead><tbody id="health-rows"></tbody></table></div>
                </section>
                <section id="modules" aria-labelledby="modules-title" hidden>
                  <div class="head">
                    <div><h2 id="modules-title">Modules</h2><p class="hint">The modules the processor found when the app was built: what each imports, provides and exports.</p></div>
                  </div>
                  <p id="modules-status" class="hint" role="status"></p>
                  <div class="scroll"><table class="data" id="modules-table" hidden><thead><tr><th scope="col">Module</th><th scope="col">Imports</th><th scope="col">Providers</th><th scope="col">Controllers</th><th scope="col">Exports</th></tr></thead><tbody id="module-rows"></tbody></table></div>
                </section>
                <section id="routes-section"><h2 id="routes-title">Routes</h2><div class="scroll"><table aria-labelledby="routes-title"><thead><tr><th scope="col">Method</th><th scope="col">Path</th><th scope="col">Handler</th></tr></thead><tbody id="routes"></tbody></table></div></section>
                <section id="typed-config-section" aria-labelledby="typed-config-title">
                  <div class="head">
                    <div><h2 id="typed-config-title">Typed config</h2>
                      <p class="hint" id="config-version"></p>
                      <p class="hint" id="config-restart" hidden></p></div>
                    <button type="button" id="config-reload">Reload config</button>
                  </div>
                  <p id="config-status" class="hint" role="status"></p>
                  <p class="hint" id="typed-config-empty" hidden>No <code>@Config</code> records are read yet. Declare one, such as
                    <code>@Config("payments") record PaymentsConfig(URI gatewayUrl, @Default("10s") Duration timeout) {}</code>, and ask
                    for it in a constructor.</p>
                  <table id="typed-config" hidden><thead><tr><th scope="col">Key</th><th scope="col">Type</th><th scope="col">Value</th><th scope="col">Source</th></tr></thead></table>
                </section>
                <section id="config-section"><h2>Configuration</h2><table><thead><tr><th>Key</th><th>Value</th><th>Source</th></tr></thead><tbody id="config"></tbody></table></section>
            """;

        /** The end of the sections, and the scripts for queries, jobs, queues, mail and config. */
        static final String SCRIPTS = """
              </main>
              <script>
                /*marlin:routes*/
                // The page asks only for what this app serves: a section whose module isn't
                // installed gets no request, so the app's log has no 404s for it.
                const nativeFetch = window.fetch.bind(window);
                window.fetch = (url, options) => {
                  if (typeof url === "string" && url.startsWith("/_marlin/api/")) {
                    const key = ((options && options.method) || "GET").toUpperCase() + " " + url.split("?")[0];
                    if (!MARLIN_ROUTES.has(key)) return Promise.resolve(new Response(null, { status: 404, statusText: "Not installed" }));
                  }
                  return nativeFetch(url, options);
                };
                const cell = (text, cls) => { const td = document.createElement("td"); const c = document.createElement("code"); c.textContent = text; if (cls) c.className = cls; td.append(c); return td; };
                const el = (tag, props, ...children) => { const e = document.createElement(tag); Object.assign(e, props || {}); e.append(...children.filter(c => c !== null && c !== undefined)); return e; };
                const ms = v => (v < 1 ? v.toFixed(2) : v < 100 ? v.toFixed(1) : Math.round(v).toString()) + " ms";
                // The theme: the system's, or light or dark as chosen here; kept in this browser.
                const themeButton = document.getElementById("theme");
                function showTheme() {
                  const t = document.documentElement.dataset.theme || "system";
                  themeButton.textContent = "Theme: " + t[0].toUpperCase() + t.slice(1);
                  themeButton.setAttribute("aria-label", "Theme: " + t + ". Switch to " + { system: "light", light: "dark", dark: "the system's" }[t]);
                }
                themeButton.addEventListener("click", () => {
                  const next = { system: "light", light: "dark", dark: "system" }[document.documentElement.dataset.theme || "system"];
                  if (next === "system") delete document.documentElement.dataset.theme; else document.documentElement.dataset.theme = next;
                  try { localStorage.setItem("marlin.theme", next); } catch { /* not kept */ }
                  showTheme();
                });
                showTheme();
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
                  if (r.requestId) detail.append(el("p", { className: "hint" }, "Request id ", el("code", {}, r.requestId), el("span", { className: "to-logs" }, " · ", logsFor(r.requestId))));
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
                      el("td", { className: "sql", role: "cell" }, again ? el("span", { className: "again", title: "The same SQL ran " + again.times + " times in this request" }, again.times + "×", el("span", { className: "sr" }, " same SQL in this request")) : null, el("code", {}, s.sql), toConsole(s.sql))));
                  });
                  const th = (text, cls) => el("th", { className: cls || "", role: "columnheader", scope: "col" }, text);
                  return el("div", { className: "scroll" }, el("table", { className: "statements", role: "table" },
                    el("thead", {}, el("tr", { role: "row" }, th("#", "num"), th("Timeline"), th("Time", "num"), th("Rows", "num"), th("SQL"))), body));
                }
                // With the SQL workspace on, a statement opens there to run or explain again.
                function toConsole(sql) {
                  if (!window.openInConsole) return null;
                  const b = el("button", { type: "button", className: "link open-console", textContent: "Open in SQL" });
                  b.addEventListener("click", () => window.openInConsole(sql, false));
                  return el("div", {}, b);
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
                // The next runs in the browser's time, so a schedule can be checked by eye.
                function upcoming(list) {
                  const year = new Date().getFullYear();
                  const out = el("div", { className: "facts" }, "Next, your time: ");
                  list.forEach((iso, i) => {
                    const d = new Date(iso);
                    const options = { weekday: "short", day: "numeric", month: "short", hour: "2-digit", minute: "2-digit" };
                    if (d.getFullYear() !== year) options.year = "numeric";
                    if (i) out.append(" · ");
                    out.append(el("time", { dateTime: iso }, d.toLocaleString(undefined, options)));
                  });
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
                    td("Schedule", "wide schedule", ...(j.schedules.length ? j.schedules.map(s => el("div", {}, el("code", {}, s))) : [el("span", { className: "hint" }, "Off: its schedule is set to -")]),
                      ...(j.upcoming && j.upcoming.length ? [upcoming(j.upcoming)] : [])),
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
                const mailSection = document.getElementById("mail");
                const mailStatus = document.getElementById("mail-status");
                const mailRefresh = document.getElementById("mail-refresh");
                const mailClear = document.getElementById("mail-clear");
                const mailLayout = mailSection.querySelector(".mail");
                const mailView = { id: null, view: "html", width: "desktop", ids: "", message: null, shown: null };
                let mailMessage = null;
                let mailPoll = null;
                const size = n => n < 1024 ? n + " B" : n < 1048576 ? Math.round(n / 1024) + " KB" : (n / 1048576).toFixed(1) + " MB";
                const mailFile = (id, f) => "/_marlin/api/mail/file?id=" + encodeURIComponent(id) + "&index=" + f.index;
                function mailItem(m) {
                  const files = m.attachments.length;
                  const button = el("button", { type: "button" },
                    el("span", { className: "subject", title: m.subject }, m.subject),
                    stamp(m.createdAt),
                    el("span", { className: "to" }, "To " + m.to.concat(m.cc, m.bcc).map(a => a.includes(" <") ? a.slice(0, a.indexOf(" <")) : a).join(", ")),
                    files ? el("span", { className: "files" }, files === 1 ? "1 file" : files + " files") : null);
                  button.setAttribute("aria-current", String(m.id === mailView.id));
                  button.addEventListener("click", () => {
                    if (mailView.id === m.id) return;
                    mailView.id = m.id;
                    mailView.view = m.hasHtml ? "html" : "text";
                    showMailList(lastMail);
                    document.querySelector("#mail-list button[aria-current='true']").focus();
                    loadMail();
                  });
                  return el("li", {}, button);
                }
                function pressed(label, on, action) {
                  const b = el("button", { type: "button", textContent: label });
                  b.setAttribute("aria-pressed", String(on));
                  b.addEventListener("click", action);
                  return b;
                }
                function fact(list, label, value) {
                  if (!value || (Array.isArray(value) && !value.length)) return;
                  list.append(el("dt", {}, label), el("dd", {}, Array.isArray(value) ? value.join(", ") : value));
                }
                function mailDetail(m) {
                  const facts = el("dl", { className: "facts-list" });
                  fact(facts, "From", m.from); fact(facts, "To", m.to); fact(facts, "Cc", m.cc); fact(facts, "Bcc", m.bcc);
                  fact(facts, "Reply-To", m.replyTo);
                  facts.append(el("dt", {}, "Sent"), el("dd", {}, stamp(m.createdAt), " · " + size(m.size)));
                  facts.append(el("dt", {}, "Message-ID"), el("dd", {}, el("code", {}, m.id)));
                  const show = view => () => { mailView.view = view; render(); };
                  const views = el("div");
                  views.setAttribute("role", "group");
                  views.setAttribute("aria-label", "Show the email as");
                  if (m.hasHtml) views.append(pressed("HTML", mailView.view === "html", show("html")));
                  views.append(pressed("Text", mailView.view === "text", show("text")), pressed("Headers", mailView.view === "headers", show("headers")));
                  const bar = el("div", { className: "views" }, views);
                  if (m.hasHtml && mailView.view === "html") {
                    const widths = el("div", { className: "widths" });
                    widths.setAttribute("role", "group");
                    widths.setAttribute("aria-label", "Preview width");
                    widths.append(pressed("Desktop", mailView.width === "desktop", () => { mailView.width = "desktop"; render(); }),
                      pressed("Phone", mailView.width === "phone", () => { mailView.width = "phone"; render(); }));
                    bar.append(widths);
                  }
                  let body;
                  if (mailView.view === "html" && m.hasHtml) {
                    body = el("iframe", { className: "preview" + (mailView.width === "phone" ? " phone" : ""), title: "Preview of the email " + m.subject,
                      src: "/_marlin/api/mail/html?id=" + encodeURIComponent(m.id) });
                    body.setAttribute("sandbox", "");
                    body.setAttribute("referrerpolicy", "no-referrer");
                  } else if (mailView.view === "headers") {
                    const rows = Object.entries(m.headers);
                    body = rows.length
                      ? el("table", {}, el("thead", {}, el("tr", {}, el("th", {}, "Header"), el("th", {}, "Value"))), el("tbody", {}, ...rows.map(([k, v]) => { const tr = el("tr"); tr.append(cell(k), cell(v)); return tr; })))
                      : el("p", { className: "hint" }, "No headers besides From, To, Subject and the rest above. Add one with .header(name, value).");
                  } else {
                    body = el("pre", { className: "mail-text" }, m.text || "This email has no text.");
                  }
                  const parts = [el("h3", { className: "title" }, m.subject), facts, bar, body];
                  if (m.attachments.length) {
                    parts.push(el("h3", { className: "sub" }, "Files"),
                      el("ul", { className: "mail-files" }, ...m.attachments.map(f => el("li", {},
                        el("a", { href: mailFile(m.id, f), download: f.filename }, f.filename),
                        el("span", { className: "facts" }, " · " + f.contentType + " · " + size(f.size) + (f.inline ? " · shown in the HTML" : ""))))));
                  }
                  if (m.links.length) {
                    parts.push(el("h3", { className: "sub" }, "Links"),
                      el("ul", { className: "mail-links" }, ...m.links.map(href => el("li", {}, el("a", { href, target: "_blank", rel: "noopener noreferrer" }, href)))));
                  }
                  return parts;
                  function render() {
                    const label = document.activeElement && document.activeElement.closest(".views") ? document.activeElement.textContent : null;
                    document.getElementById("mail-detail").replaceChildren(...mailDetail(m));
                    const again = label && [...document.querySelectorAll("#mail-detail .views button")].find(b => b.textContent === label);
                    if (again) again.focus();
                  }
                }
                function loadMail() {
                  const id = mailView.id;
                  if (id === mailView.shown) return;
                  mailView.shown = id;
                  if (!id) { document.getElementById("mail-detail").replaceChildren(); return; }
                  if (mailView.message && mailView.message.id === id) { document.getElementById("mail-detail").replaceChildren(...mailDetail(mailView.message)); return; }
                  fetch("/_marlin/api/mail/message?id=" + encodeURIComponent(id))
                    .then(r => { if (!r.ok) throw new Error("HTTP " + r.status); return r.json(); })
                    .then(m => { if (mailView.id !== m.id) return; mailView.message = m; if (!m.hasHtml && mailView.view === "html") mailView.view = "text"; document.getElementById("mail-detail").replaceChildren(...mailDetail(m)); })
                    .catch(e => say(mailStatus, "Couldn't load that email (" + e.message + ").", true));
                }
                let lastMail = [];
                function showMailList(messages) {
                  lastMail = messages;
                  document.getElementById("mail-list").replaceChildren(...messages.map(mailItem));
                }
                function loadMailList() {
                  clearTimeout(mailPoll);
                  mailRefresh.disabled = true;
                  fetch("/_marlin/api/mail").then(r => {
                    if (r.status === 404) return null;
                    if (!r.ok) throw new Error("HTTP " + r.status);
                    return r.json();
                  }).then(data => {
                    if (!data) { mailSection.hidden = true; return; }
                    const first = mailSection.hidden;
                    mailSection.hidden = false;
                    const notes = [];
                    if (data.kept) notes.push("They're kept here instead of being sent (marlin.mail.transport is memory).");
                    if (data.queue) notes.push("mailer.queue(...) sends from queue " + data.queue + ".");
                    if (data.redirectTo.length) notes.push("Every email goes to " + data.redirectTo.join(", ") + " (marlin.mail.redirect-to).");
                    document.getElementById("mail-note").textContent = notes.join(" ");
                    mailClear.hidden = !data.kept || !data.messages.length;
                    if (!data.kept) {
                      say(mailStatus, "Emails go to " + data.transport + ", so they aren't kept here. To see them here instead, set marlin.mail.transport: memory in application-dev.yml.", false);
                      mailLayout.hidden = true;
                    } else if (!data.messages.length) {
                      const m = mailMessage || { text: "No emails yet. Send one with mailer.send(Email.to(...)...) or mailer.queue(...) and it shows up here.", error: false };
                      say(mailStatus, m.text, m.error);
                      mailMessage = null;
                      mailLayout.hidden = true;
                      mailView.id = null;
                      mailView.ids = "";
                      loadMail();
                    } else {
                      say(mailStatus, mailMessage ? mailMessage.text : "", mailMessage ? mailMessage.error : false);
                      mailMessage = null;
                      mailLayout.hidden = false;
                      if (!data.messages.some(m => m.id === mailView.id)) { mailView.id = data.messages[0].id; mailView.view = data.messages[0].hasHtml ? "html" : "text"; }
                      const ids = data.messages.map(m => m.id).join(" ");
                      if (ids !== mailView.ids) { mailView.ids = ids; showMailList(data.messages); loadMail(); }
                    }
                    if (data.kept && !document.hidden) mailPoll = setTimeout(loadMailList, 4000);
                  }).catch(e => {
                    mailSection.hidden = false;
                    say(mailStatus, "Couldn't load the emails (" + e.message + "). Is the app still running?", true);
                  }).finally(() => { mailRefresh.disabled = false; });
                }
                mailRefresh.addEventListener("click", () => { mailView.ids = ""; loadMailList(); });
                mailClear.addEventListener("click", () => {
                  const n = lastMail.length;
                  if (!confirm("Clear " + (n === 1 ? "the kept email" : "all " + n + " kept emails") + "? They weren't sent, so they'll be gone.")) return;
                  mailClear.disabled = true;
                  mailClear.textContent = "Clearing…";
                  devPost("/_marlin/api/mail/clear")
                    .then(() => { mailView.id = null; mailView.message = null; mailView.ids = ""; mailMessage = { text: n === 1 ? "Cleared 1 email." : "Cleared " + n + " emails.", error: false }; })
                    .catch(e => { mailMessage = { text: "Couldn't clear the emails (" + e.message + ").", error: true }; })
                    .finally(() => {
                      mailClear.disabled = false;
                      mailClear.textContent = "Clear";
                      say(mailStatus, mailMessage.text, mailMessage.error);
                      mailStatus.focus();
                      loadMailList();
                    });
                });
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadMailList(); });
                loadMailList();
                fetch("/_marlin/api/info").then(r => r.json()).then(i => {
                  document.getElementById("info").replaceChildren(...[`v${i.version}`, `Profiles: ${i.profiles.join(", ") || "none"}`,
                    `Java ${i.java}`, `Up ${span(i.uptimeSeconds)}`].map(text => el("span", {}, text)));
                });
                const STREAMS = { SERVER_STREAMING: "stream of replies", CLIENT_STREAMING: "stream of requests", BIDI_STREAMING: "streams both ways" };
                fetch("/_marlin/api/routes").then(r => r.json()).then(routes => {
                  const body = document.getElementById("routes");
                  routes.filter(r => !r.internal).forEach(r => {
                    const source = cell(r.source);
                    // Who may call it, as the build resolved it; "(app default)" marks routes on the root module's @Authenticated.
                    if (r.access) source.append(el("div", { className: "hint" }, "Access: " + r.access));
                    // What the exceptions it declares answer: a status, or the mapper that shapes it.
                    if (r.errors && r.errors.length) source.append(el("div", { className: "hint" }, "Throws: " + r.errors.map(e =>
                      simple(e.exception) + " → " + (e.status ? e.status + (e.title ? " " + e.title : "") : simple(e.mapper))).join(", ")));
                    const tr = document.createElement("tr"); tr.append(cell(r.method, "method"), cell(r.path), source); body.append(tr);
                  });
                  // gRPC methods, when the app serves any (marlin-grpc answers this in dev).
                  return fetch("/_marlin/api/grpc").then(r => r.ok ? r.json() : null).then(grpc => {
                    (grpc ? grpc.rpcs : []).forEach(r => {
                      const path = cell(r.method);
                      if (STREAMS[r.kind]) path.append(el("div", { className: "hint" }, STREAMS[r.kind]));
                      const source = cell(r.source);
                      const chain = [];
                      if (r.guards && r.guards.length) chain.push("Guards: " + r.guards.map(simple).join(", "));
                      if (r.interceptors && r.interceptors.length) chain.push("Interceptors: " + r.interceptors.map(simple).join(", "));
                      if (chain.length) source.append(el("div", { className: "hint" }, chain.join(" · ")));
                      const tr = document.createElement("tr"); tr.append(cell("gRPC", "method"), path, source); body.append(tr);
                    });
                  });
                }).catch(() => {});
                function loadTypedConfig() {
                  return fetch("/_marlin/api/config/records").then(r => r.json()).then(data => {
                  const records = data.records;
                  const table = document.getElementById("typed-config");
                  table.querySelectorAll("tbody").forEach(b => b.remove());
                  document.getElementById("config-version").textContent = "Version " + data.version
                    + (data.last && data.last.applied ? " · last change " + new Date(data.last.at).toLocaleTimeString([], { hour12: false }) + ", from " + data.last.trigger : "");
                  const restart = document.getElementById("config-restart");
                  restart.hidden = data.restartRequired.length === 0;
                  restart.textContent = "Changed, but read at startup, so the app still uses the old value until it restarts: " + data.restartRequired.join(", ");
                  document.getElementById("typed-config-empty").hidden = records.length > 0;
                  table.hidden = records.length === 0;
                  records.forEach(rec => {
                    const body = el("tbody");
                    const head = el("th", { scope: "colgroup", colSpan: 4 }, rec.record, el("span", { className: "prefix" }, rec.prefix + ".*" + (rec.module ? " · scoped to " + rec.module.split(".").pop() : "")));
                    body.append(el("tr", { className: "record" }, head));
                    rec.keys.forEach(k => {
                      const key = cell(k.key);
                      if (k.description) key.append(el("span", { className: "about" }, k.description));
                      const value = k.value === null ? el("td", {}, el("span", { className: "unset" }, "not set")) : cell(k.value);
                      const type = cell(k.type);
                      if (k.live) type.append(el("span", { className: "live", title: "Changes while the app runs" }, "live"));
                      body.append(el("tr", {}, key, type, value, el("td", { className: "source" }, k.source)));
                    });
                    table.append(body);
                  });
                  });
                }
                loadTypedConfig();
                document.getElementById("config-reload").addEventListener("click", () => {
                  const button = document.getElementById("config-reload");
                  const status = document.getElementById("config-status");
                  if (button.getAttribute("aria-disabled") === "true") return;
                  button.setAttribute("aria-disabled", "true");
                  status.className = "hint";
                  status.textContent = "Reloading…";
                  fetch("/_marlin/api/config/reload", { method: "POST", headers: { "X-Marlin-Dev": "1" } })
                    .then(r => r.ok ? r.json() : Promise.reject(new Error("The server answered " + r.status)))
                    .then(c => {
                      if (!c.applied) {
                        status.className = "hint error";
                        status.textContent = "Rejected, nothing changed:\\n" + c.error;
                      } else if (c.changed.length === 0) {
                        status.textContent = "Nothing changed since version " + c.version + ".";
                      } else {
                        status.textContent = "Version " + c.version + ": " + c.changed.length + " key" + (c.changed.length === 1 ? "" : "s") + " changed"
                          + (c.live.length ? "; live now: " + c.live.join(", ") : "") + ".";
                      }
                      return loadTypedConfig();
                    })
                    .catch(e => { status.className = "hint error"; status.textContent = "Couldn't reload: " + e.message; })
                    .finally(() => { button.removeAttribute("aria-disabled"); });
                });
                fetch("/_marlin/api/config").then(r => r.json()).then(config => {
                  const body = document.getElementById("config");
                  Object.entries(config).forEach(([k, v]) => { const tr = document.createElement("tr"); tr.append(cell(k), cell(v.value), cell(v.source)); body.append(tr); });
                });
            """;

        /** The overview, logs, caches, health and modules sections, and the section links. */
        static final String SECTIONS = """
                const SECTIONS = [["overview", "Overview"], ["queries", "Queries"], ["data", "Data"], ["sql-section", "SQL"], ["documents", "Documents"], ["logs", "Logs"], ["jobs-section", "Jobs"], ["queues-section", "Queues"], ["locks-section", "Locks"], ["devices-section", "Devices"], ["network-section", "Networks"], ["webhooks-section", "Webhooks"], ["flags-section", "Flags"], ["firebase-section", "Firebase"], ["app-events-section", "App events"], ["events", "Events"], ["sockets-section", "WebSockets"], ["mail", "Mail"],
                  ["caches", "Caches"], ["health", "Health"], ["modules", "Modules"], ["routes-section", "Routes"], ["typed-config-section", "Typed config"], ["config-section", "Configuration"]];
                // Sections the app has are hidden until their data loads; the address (#logs) says which one shows.
                const available = () => SECTIONS.filter(([id]) => !document.getElementById(id).hidden);
                let navIds = null;
                let shown = null;
                function updateNav() {
                  const list = available();
                  const ids = list.map(([id]) => id).join(" ");
                  // Rebuilt only when sections come or go, so a focused link keeps its focus while sections refresh.
                  if (ids !== navIds) {
                    navIds = ids;
                    document.getElementById("sections").replaceChildren(...list.map(([id, label]) => el("a", { href: "#" + id, textContent: label })));
                  }
                  route();
                }
                function route() {
                  const list = available();
                  // A section's own views follow a slash: #data/entities/Order.
                  const target = list.find(([id]) => "#" + id === location.hash.split("/")[0]) || list[0];
                  const id = target ? target[0] : null;
                  SECTIONS.forEach(([s]) => document.getElementById(s).classList.toggle("away", s !== id));
                  document.querySelectorAll("#sections a").forEach(a => {
                    if (a.hash === "#" + id) a.setAttribute("aria-current", "page"); else a.removeAttribute("aria-current");
                  });
                  if (id === shown) return;
                  shown = id;
                  document.title = (target ? target[1] + " · " : "") + "Dev UI · Black Marlin";
                  // On narrow screens the links scroll sideways: bring the current one into view.
                  document.querySelector("#sections a[aria-current]")?.scrollIntoView({ block: "nearest", inline: "nearest" });
                }
                window.addEventListener("hashchange", () => { route(); window.scrollTo(0, 0); });
                new MutationObserver(updateNav).observe(document.querySelector("main"), { subtree: true, attributes: true, attributeFilter: ["hidden"] });
                updateNav();
                const num = n => n === null || n === undefined ? "–" : n.toLocaleString();
                const msOr = v => v === null || v === undefined ? "–" : ms(v);
                const percent = v => v === null || v === undefined || isNaN(v) ? "–" : (v > 0 && v < 0.1 ? (v * 100).toFixed(1) : Math.round(v * 100)) + "%";
                const bytes = n => n === null || n === undefined ? "–" : n < 1048576 ? Math.round(n / 1024) + " KB" : n < 1073741824 ? Math.round(n / 1048576) + " MB" : (n / 1073741824).toFixed(1) + " GB";
                const numCell = (content, cls) => el("td", { className: "num" + (cls ? " " + cls : "") }, content);
                function getJson(url) {
                  return fetch(url).then(r => {
                    if (r.status === 404) return null;
                    if (!r.ok) return r.json().then(p => { throw new Error(p.detail || "HTTP " + r.status); }, () => { throw new Error("HTTP " + r.status); });
                    return r.json();
                  });
                }
                function routeLabel(method, route) {
                  return route === "unmatched" ? el("span", { className: "none" }, method + " (no matching route)")
                    : el("span", {}, el("code", { className: "method" }, method), " ", el("code", {}, route));
                }
                const overview = document.getElementById("overview");
                const overviewStatus = document.getElementById("overview-status");
                const overviewRefresh = document.getElementById("overview-refresh");
                const overviewMore = document.getElementById("overview-more");
                const BUSIEST = 10;
                let overviewAll = false;
                let overviewPoll = null;
                let lastOverview = null;
                function figure(label, value, extra, cls) {
                  return el("div", {}, el("dt", {}, label), el("dd", { className: cls || "" }, value, extra ? el("small", {}, " " + extra) : null));
                }
                function showOverview(o) {
                  const q = o.requests, j = o.jvm;
                  document.getElementById("overview-hint").textContent = "Totals since the app started " + span(o.uptimeSeconds) + " ago, from its metrics. Refreshes every 5 seconds.";
                  document.getElementById("figures").replaceChildren(
                    figure("Requests", num(q.count)),
                    figure("Server errors", num(q.errors), q.count ? percent(q.errors / q.count) : null, q.errors ? "failed-text" : ""),
                    figure("Mean time", msOr(q.meanMs)),
                    figure("95th percentile", msOr(q.p95Ms)),
                    figure("Heap in use", bytes(j.heapUsed), j.heapMax ? "of " + bytes(j.heapMax) : null),
                    figure("Process CPU", percent(j.cpu), j.processors ? "of " + j.processors + (j.processors === 1 ? " core" : " cores") : null),
                    figure("Threads", num(j.threads)),
                    figure("Garbage collection", num(j.gcCollections), (j.gcCollections === 1 ? "run, " : "runs, ") + ms(j.gcSeconds * 1000)));
                  say(overviewStatus, q.count ? "" : "No requests yet. Call one of your routes and its totals show here.", false);
                  const routes = overviewAll ? o.routes : o.routes.slice(0, BUSIEST);
                  document.getElementById("overview-routes").hidden = !o.routes.length;
                  document.getElementById("overview-route-rows").replaceChildren(...routes.map(r => el("tr", {},
                    el("td", { className: "name" }, routeLabel(r.method, r.route)),
                    numCell(num(r.count)), numCell(num(r.errors), r.errors ? "failed-text" : ""), numCell(msOr(r.meanMs)), numCell(msOr(r.p95Ms)))));
                  overviewMore.hidden = o.routes.length <= BUSIEST;
                  overviewMore.textContent = overviewAll ? "Show the busiest " + BUSIEST : "Show all " + o.routes.length + " routes";
                  overviewMore.setAttribute("aria-expanded", String(overviewAll));
                  document.getElementById("overview-pools").hidden = !o.pools.length;
                  document.getElementById("overview-pool-rows").replaceChildren(...o.pools.map(p => el("tr", {},
                    el("td", { className: "name" }, el("code", {}, p.pool)), numCell(num(p.active)), numCell(num(p.idle)),
                    numCell(num(p.pending), p.pending ? "loop" : ""), numCell(num(p.size)), numCell(num(p.waits)), numCell(msOr(p.waitP95Ms)))));
                  document.getElementById("overview-calls").hidden = !o.calls.length;
                  document.getElementById("overview-call-rows").replaceChildren(...o.calls.map(c => el("tr", {},
                    el("td", { className: "name" }, el("code", {}, c.client)), numCell(num(c.count)), numCell(num(c.errors), c.errors ? "failed-text" : ""),
                    numCell(msOr(c.meanMs)), numCell(msOr(c.p95Ms)))));
                }
                function loadOverview() {
                  clearTimeout(overviewPoll);
                  overviewRefresh.disabled = true;
                  getJson("/_marlin/api/overview").then(o => {
                    if (!o) { overview.hidden = true; return; }
                    overview.hidden = false;
                    lastOverview = o;
                    showOverview(o);
                  }).catch(e => {
                    overview.hidden = false;
                    say(overviewStatus, "Couldn't load the overview (" + e.message + "). Is the app still running?", true);
                  }).finally(() => {
                    overviewRefresh.disabled = false;
                    if (!document.hidden && !overview.hidden) overviewPoll = setTimeout(loadOverview, 5000);
                  });
                }
                overviewRefresh.addEventListener("click", loadOverview);
                overviewMore.addEventListener("click", () => { overviewAll = !overviewAll; if (lastOverview) showOverview(lastOverview); });
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadOverview(); });
                loadOverview();
                const logs = document.getElementById("logs");
                const logsStatus = document.getElementById("logs-status");
                const logsLevel = document.getElementById("logs-level");
                const logsRequest = document.getElementById("logs-request");
                const logsRefresh = document.getElementById("logs-refresh");
                const logsClear = document.getElementById("logs-clear");
                const openTraces = new Set();
                let logsPoll = null;
                let logsShown = null;
                let logsMessage = null;
                let typing = null;
                const clock = iso => { const d = new Date(iso); return d.toLocaleTimeString([], { hour12: false }) + "." + String(d.getMilliseconds()).padStart(3, "0"); };
                function filterByRequest(id) {
                  logsRequest.value = id;
                  logsLevel.value = "";
                  loadLogs(true);
                }
                function logsFor(id) {
                  const b = el("button", { type: "button", className: "link", textContent: "Show its logs" });
                  b.addEventListener("click", () => { filterByRequest(id); location.hash = "#logs"; });
                  return b;
                }
                function logLine(e) {
                  const short = e.logger.includes(".") ? e.logger.slice(e.logger.lastIndexOf(".") + 1) : e.logger;
                  const values = Object.entries(e.values || {});
                  const meta = el("div", { className: "meta" });
                  if (e.requestId) {
                    if (logsRequest.value.trim() === e.requestId) {
                      meta.append(el("span", {}, "request ", el("code", {}, e.requestId)));
                    } else {
                      const b = el("button", { type: "button", className: "link", textContent: e.requestId });
                      b.setAttribute("aria-label", "Show only request " + e.requestId);
                      b.addEventListener("click", () => filterByRequest(e.requestId));
                      meta.append(el("span", {}, "request ", b));
                    }
                  }
                  if (e.thread) meta.append(el("span", {}, "thread " + e.thread));
                  let trace = null;
                  if (e.error) {
                    trace = el("details", { open: openTraces.has(e.id) }, el("summary", {}, "Stack trace"), el("pre", {}, e.error));
                    trace.addEventListener("toggle", () => trace.open ? openTraces.add(e.id) : openTraces.delete(e.id));
                  }
                  return el("li", { className: "log level-" + e.level },
                    el("time", { dateTime: e.at, title: new Date(e.at).toLocaleString() }, clock(e.at)),
                    el("span", { className: "level" }, e.level),
                    el("code", { className: "logger", title: e.logger }, short),
                    el("div", { className: "msg" }, e.message, ...values.map(([k, v]) => el("span", { className: "kv" }, k + "=" + v))),
                    meta.childNodes.length ? meta : null,
                    trace);
                }
                function loadLogs(announce) {
                  clearTimeout(logsPoll);
                  logsRefresh.disabled = true;
                  const request = logsRequest.value.trim();
                  const query = "?level=" + encodeURIComponent(logsLevel.value) + "&request=" + encodeURIComponent(request);
                  getJson("/_marlin/api/logs" + query).then(data => {
                    if (!data) { logs.hidden = true; document.body.classList.remove("has-logs"); return; }
                    logs.hidden = false;
                    document.body.classList.add("has-logs");
                    const key = query + " " + data.events.map(e => e.id).join(",");
                    if (key !== logsShown) {
                      logsShown = key;
                      document.getElementById("log-list").replaceChildren(...data.events.map(logLine));
                    }
                    logsClear.disabled = !data.events.length && !request && !logsLevel.value;
                    const filtered = request || logsLevel.value;
                    const n = data.events.length;
                    const m = logsMessage || { text: n ? (filtered ? (n === 1 ? "1 event matches." : n + " events match.") : "")
                      : filtered ? "Nothing logged matches. Clear the filters to see every event." : "Nothing logged yet. Log with System.getLogger(...) or SLF4J and it shows here.", error: false };
                    logsMessage = null;
                    say(logsStatus, m.text, m.error);
                    if (announce) logsStatus.focus();
                  }).catch(e => {
                    logs.hidden = false;
                    say(logsStatus, "Couldn't load the logs (" + e.message + "). Is the app still running?", true);
                  }).finally(() => {
                    logsRefresh.disabled = false;
                    if (!document.hidden && !logs.hidden) logsPoll = setTimeout(() => loadLogs(false), 4000);
                  });
                }
                logsLevel.addEventListener("change", () => loadLogs(false));
                logsRequest.addEventListener("input", () => { clearTimeout(typing); typing = setTimeout(() => loadLogs(false), 300); });
                logsRefresh.addEventListener("click", () => loadLogs(false));
                logsClear.addEventListener("click", () => {
                  if (!confirm("Clear the kept log events? The app's console output isn't affected.")) return;
                  logsClear.disabled = true;
                  devPost("/_marlin/api/logs/clear")
                    .then(() => { openTraces.clear(); logsMessage = { text: "Cleared the log events.", error: false }; })
                    .catch(e => { logsMessage = { text: "Couldn't clear the logs (" + e.message + ").", error: true }; })
                    .finally(() => loadLogs(true));
                });
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadLogs(false); });
                loadLogs(false);
                const caches = document.getElementById("caches");
                const cachesStatus = document.getElementById("caches-status");
                const cachesRefresh = document.getElementById("caches-refresh");
                let cachesMessage = null;
                function cacheRow(c) {
                  const lookups = c.hits + c.misses;
                  const clear = el("button", { type: "button", textContent: "Clear" });
                  clear.setAttribute("aria-label", "Clear cache " + c.name);
                  clear.disabled = c.store === "off";
                  clear.addEventListener("click", () => {
                    if (!confirm("Clear cache " + c.name + " on every instance? The next calls run the method again.")) return;
                    clear.disabled = true;
                    clear.textContent = "Clearing…";
                    devPost("/_marlin/api/caches/clear?name=" + encodeURIComponent(c.name))
                      .then(() => { cachesMessage = { text: "Cleared " + c.name + ".", error: false }; })
                      .catch(e => { cachesMessage = { text: "Couldn't clear " + c.name + ": " + e.message, error: true }; })
                      .finally(() => loadCaches(true));
                  });
                  return el("tr", {},
                    el("td", { className: "name" }, el("div", { className: "job-name" }, c.name), el("code", { className: "source" }, c.source)),
                    el("td", {}, c.store === "off" ? el("span", { className: "none", title: "Calls go straight to the method" }, "off") : c.store),
                    numCell(c.ttlSeconds === null ? el("span", { className: "none" }, "no limit") : span(c.ttlSeconds)),
                    numCell(num(c.hits)), numCell(num(c.misses)), numCell(lookups ? percent(c.hits / lookups) : "–"),
                    numCell(num(c.bypasses)), numCell(num(c.evictions)), el("td", { className: "action" }, clear));
                }
                function loadCaches(announce) {
                  cachesRefresh.disabled = true;
                  getJson("/_marlin/api/caches").then(list => {
                    if (!list) { caches.hidden = true; return; }
                    caches.hidden = false;
                    document.getElementById("caches-table").hidden = !list.length;
                    document.getElementById("cache-rows").replaceChildren(...list.map(cacheRow));
                    const m = cachesMessage || { text: list.length ? "" : "No caches yet. Add @Cached(\\"name\\") to a method of a provider.", error: false };
                    cachesMessage = null;
                    say(cachesStatus, m.text, m.error);
                    if (announce) cachesStatus.focus();
                  }).catch(e => {
                    caches.hidden = false;
                    say(cachesStatus, "Couldn't load the caches (" + e.message + "). Is the app still running?", true);
                  }).finally(() => { cachesRefresh.disabled = false; });
                }
                cachesRefresh.addEventListener("click", () => loadCaches(false));
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadCaches(false); });
                loadCaches(false);
                const events = document.getElementById("events");
                const eventsStatus = document.getElementById("events-status");
                const eventsRefresh = document.getElementById("events-refresh");
                const parkedStatus = document.getElementById("parked-status");
                const lettersBox = document.getElementById("dead-letters");
                const lettersStatus = document.getElementById("dead-letters-status");
                let eventsMessage = null;
                let eventsPoll = null;
                let letterTopic = null;
                function reader(c) {
                  const facts = [c.group ? "group " + c.group : "the app's group", c.attempts + " attempts"];
                  if (c.concurrency > 1) facts.push(c.concurrency + " at once");
                  if (c.interceptors && c.interceptors.length) facts.push("through " + c.interceptors.map(simple).join(", "));
                  const lag = c.lag === null || c.lag === undefined ? null
                    : el("span", { className: c.lag > 0 ? "lag-behind" : "" }, c.lag > 0 ? num(c.lag) + " behind" : "up to date");
                  return el("div", { className: "reader" }, el("code", {}, c.source),
                    el("p", { className: "facts" }, facts.join(" · "), lag ? " · " : null, lag));
                }
                function topicRow(t, kafka) {
                  const records = t.records.length > 1 ? el("div", { className: "facts" }, t.records.length + " records: " + t.records.join(", ")) : null;
                  const action = el("td", { className: "action" });
                  if (kafka && t.consumers.length) {
                    const show = el("button", { type: "button", textContent: "Dead letters" });
                    show.setAttribute("aria-label", "Show the latest dead letters of " + t.topic);
                    show.setAttribute("aria-pressed", String(letterTopic === t.topic));
                    show.addEventListener("click", () => { letterTopic = letterTopic === t.topic ? null : t.topic; loadEvents(false); });
                    action.append(show);
                  }
                  return el("tr", { className: letterTopic === t.topic ? "selected" : "" },
                    el("td", { className: "name" }, el("div", { className: "job-name" }, el("code", {}, t.topic))),
                    el("td", { className: "wide" }, el("code", { title: t.type }, simple(t.type)), records),
                    el("td", { className: "wide" }, ...(t.consumers.length ? t.consumers.map(reader) : [el("span", { className: "none" }, "None in this app")])),
                    action);
                }
                function parkedItem(e) {
                  const retry = el("button", { type: "button", textContent: "Retry" });
                  retry.setAttribute("aria-label", "Retry parked event " + e.id);
                  retry.addEventListener("click", () => outboxAct(retry, "retry", e.id, "Retrying", "Event " + e.id + " is waiting again; the relay sends it next."));
                  const remove = el("button", { type: "button", textContent: "Remove" });
                  remove.setAttribute("aria-label", "Remove parked event " + e.id);
                  remove.addEventListener("click", () => {
                    if (confirm("Remove event " + e.id + " for " + e.topic + "? It won't be sent.")) outboxAct(remove, "remove", e.id, "Removing", "Removed event " + e.id + ".");
                  });
                  const facts = [e.topic, e.key ? "key " + e.key : "no key", e.attempts === 1 ? "tried once" : "tried " + e.attempts + " times"];
                  return el("li", { className: "qjob" },
                    el("div", {}, el("code", { className: "id" }, "Event " + e.id)),
                    el("div", { className: "actions" }, retry, remove),
                    el("div", { className: "facts" }, facts.join(" · ") + " · parked ", e.parkedAt ? stamp(e.parkedAt) : "–"),
                    e.error ? el("pre", { className: "error-text" }, e.error) : null,
                    el("code", { className: "payload" }, e.payload));
                }
                function letterItem(l) {
                  const facts = [l.key ? "key " + l.key : "no key"];
                  if (l.attempts) facts.push(l.attempts === "1" ? "tried once" : "tried " + l.attempts + " times");
                  if (l.consumer) facts.push(l.consumer);
                  return el("li", { className: "qjob letter" },
                    el("div", {}, el("code", { className: "id" }, "Partition " + l.partition + ", offset " + l.offset)),
                    el("div", { className: "facts" }, facts.join(" · ") + " · ", stamp(l.at)),
                    l.error ? el("pre", { className: "error-text" }, l.error) : null,
                    el("code", { className: "payload" }, l.payload));
                }
                function outboxAct(button, action, id, doing, done) {
                  button.disabled = true;
                  button.textContent = doing + "…";
                  devPost("/_marlin/api/events/" + action + "?id=" + id)
                    .then(() => { eventsMessage = { text: done, error: false }; })
                    .catch(e => { eventsMessage = { text: "Couldn't change event " + id + ": " + e.message, error: true }; })
                    .finally(() => loadEvents(true));
                }
                function loadParked(outbox, announce) {
                  const box = document.getElementById("events-outbox");
                  box.hidden = !outbox;
                  if (!outbox) return;
                  document.getElementById("outbox-figures").replaceChildren(
                    figure("Waiting", num(outbox.waiting)),
                    figure("Oldest waiting", outbox.oldestSeconds === null ? "–" : span(outbox.oldestSeconds)),
                    figure("Parked", num(outbox.parked), null, outbox.parked ? "failed-text" : ""));
                  document.getElementById("outbox-store").textContent = outbox.store === "DatabaseOutbox" ? "Kept in Postgres, table marlin_outbox." : "Kept by " + outbox.store + ".";
                  // A message from Retry or Remove stays until the next action or Refresh, through automatic refreshes.
                  const m = eventsMessage;
                  if (!outbox.parked) {
                    say(parkedStatus, m ? m.text : "", m ? m.error : false);
                    document.getElementById("parked-list").replaceChildren();
                    if (announce && m) parkedStatus.focus();
                    return;
                  }
                  getJson("/_marlin/api/events/parked?limit=50").then(list => {
                    say(parkedStatus, m ? m.text : list.length === 50 ? "Showing the first 50 parked events." : "", m ? m.error : false);
                    document.getElementById("parked-list").replaceChildren(...(list || []).map(parkedItem));
                    if (announce) parkedStatus.focus();
                  }).catch(e => say(parkedStatus, "Couldn't load the parked events (" + e.message + ").", true));
                }
                function loadLetters() {
                  lettersBox.hidden = !letterTopic;
                  if (!letterTopic) return;
                  const topic = letterTopic;
                  document.getElementById("dead-letters-title").textContent = "Latest dead letters on " + topic + ".dlt";
                  say(lettersStatus, "Reading " + topic + ".dlt…", false);
                  getJson("/_marlin/api/events/dead-letters?topic=" + encodeURIComponent(topic) + "&limit=20").then(data => {
                    if (topic !== letterTopic) return;
                    const letters = data ? data.letters : [];
                    say(lettersStatus, letters.length ? (letters.length === 20 ? "The 20 newest, newest first." : "") : "No dead letters on " + topic + ".dlt: its consumers handled everything.", false);
                    document.getElementById("dead-letter-list").replaceChildren(...letters.map(letterItem));
                  }).catch(e => say(lettersStatus, "Couldn't read the dead letters (" + e.message + ").", true));
                }
                function loadEvents(announce) {
                  clearTimeout(eventsPoll);
                  eventsRefresh.disabled = true;
                  getJson("/_marlin/api/events").then(data => {
                    if (!data) { events.hidden = true; return; }
                    events.hidden = false;
                    const kafka = data.mode === "kafka";
                    const note = [];
                    if (kafka) note.push("Brokers: " + data.brokers + ".");
                    else note.push("Events go to " + (data.mode === "test" ? "TestEvents" : data.mode) + ", not Kafka: nothing is sent.");
                    const noteNode = document.getElementById("events-note");
                    noteNode.replaceChildren(note.join(" "));
                    if (data.asyncapi) noteNode.append(" ", el("a", { href: data.asyncapi, textContent: "AsyncAPI document" }));
                    const status = !data.topics.length ? { text: "No events yet. Write one with marlin g event order-placed, then publish it with events.publish(...).", error: false }
                      : data.lagError ? { text: "Couldn't read consumer lag: " + data.lagError + ".", error: true } : { text: "", error: false };
                    say(eventsStatus, status.text, status.error);
                    document.getElementById("events-table").hidden = !data.topics.length;
                    if (letterTopic && !data.topics.some(t => t.topic === letterTopic)) letterTopic = null;
                    document.getElementById("event-rows").replaceChildren(...data.topics.map(t => topicRow(t, kafka)));
                    loadParked(data.outbox, announce);
                    loadLetters();
                    const busy = (data.outbox && data.outbox.waiting) || data.topics.some(t => t.consumers.some(c => c.lag > 0));
                    if (busy && !document.hidden) eventsPoll = setTimeout(() => loadEvents(false), 2000);
                  }).catch(e => {
                    events.hidden = false;
                    say(eventsStatus, "Couldn't load the events (" + e.message + "). Is the app still running?", true);
                  }).finally(() => { eventsRefresh.disabled = false; });
                }
                eventsRefresh.addEventListener("click", () => { eventsMessage = null; loadEvents(false); });
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadEvents(false); });
                loadEvents(false);
                const health = document.getElementById("health");
                const healthStatus = document.getElementById("health-status");
                const healthRefresh = document.getElementById("health-refresh");
                function healthDetails(result) {
                  const rows = Object.entries(result).filter(([k]) => k !== "status" && k !== "durationMs");
                  return rows.length ? el("ul", { className: "details-list" }, ...rows.map(([k, v]) => el("li", {}, el("b", {}, k + ": "),
                    typeof v === "object" && v !== null ? JSON.stringify(v) : String(v)))) : el("span", { className: "none" }, "–");
                }
                function loadHealth() {
                  healthRefresh.disabled = true;
                  healthRefresh.textContent = "Checking…";
                  getJson("/_marlin/api/health").then(h => {
                    if (!h) { health.hidden = true; return; }
                    health.hidden = false;
                    const up = h.status === "UP";
                    const checks = Object.entries(h.checks || {});
                    const why = h.reason ? "The app is " + h.reason + "." : up ? (checks.length ? "Every check passed." : "The app is ready.")
                      : checks.filter(([, r]) => r.status !== "UP").map(([n]) => n).join(", ") + (checks.filter(([, r]) => r.status !== "UP").length === 1 ? " is down." : " are down.");
                    document.getElementById("health-state").replaceChildren(el("span", { className: up ? "status-ok" : "status-down" }, up ? "Up" : "Down"),
                      el("span", { className: "hint" }, " · " + why));
                    document.getElementById("health-table").hidden = !checks.length;
                    document.getElementById("health-rows").replaceChildren(...checks.map(([name, r]) => el("tr", {},
                      el("td", { className: "name" }, el("code", {}, name)),
                      el("td", {}, el("span", { className: r.status === "UP" ? "status-ok" : "status-down" }, r.status === "UP" ? "Up" : "Down")),
                      numCell(r.durationMs === undefined ? "–" : r.durationMs + " ms"),
                      el("td", { className: "name" }, healthDetails(r)))));
                    say(healthStatus, checks.length ? "" : "No health checks besides the app itself. Provide a HealthCheck to add one, such as for a service you depend on.", false);
                  }).catch(e => {
                    health.hidden = false;
                    say(healthStatus, "Couldn't check health (" + e.message + "). Is the app still running?", true);
                  }).finally(() => { healthRefresh.disabled = false; healthRefresh.textContent = "Check again"; });
                }
                healthRefresh.addEventListener("click", loadHealth);
                loadHealth();
                const simple = type => type.slice(type.lastIndexOf(".") + 1);
                const names = list => list.length ? el("div", { className: "names" }, ...list.map(t => el("code", { title: t }, simple(t)))) : el("span", { className: "none" }, "–");
                getJson("/_marlin/api/modules").then(list => {
                  const modules = document.getElementById("modules");
                  if (!list) return;
                  modules.hidden = false;
                  document.getElementById("modules-table").hidden = !list.length;
                  say(document.getElementById("modules-status"), list.length ? "" : "No modules recorded. Rebuild the app so the processor writes META-INF/marlin/marlin-metadata.json.", false);
                  document.getElementById("module-rows").replaceChildren(...list.map(m => el("tr", {},
                    el("td", { className: "name" }, el("div", { className: "job-name" }, m.name, m.global ? el("span", { className: "global", title: "@Global: its exports can be injected in every module. Only the root module imports it." }, "global") : null), el("code", { className: "source" }, m.type.slice(0, Math.max(0, m.type.lastIndexOf("."))))),
                    el("td", {}, names(m.imports || [])), el("td", {}, names(m.providers || [])), el("td", {}, names(m.controllers || [])), el("td", {}, names(m.exports || [])))));
                }).catch(e => {
                  document.getElementById("modules").hidden = false;
                  say(document.getElementById("modules-status"), "Couldn't load the modules (" + e.message + ").", true);
                });
            """;

        static final String END = """
                  </script>
                </body>
                </html>
                """;
    }
}
