package dev.blackmarlin.dev;

/**
 * The Dev UI's SQL workspace (ADR 0074): every table beside an editor, as in a database client. It
 * reads the schema and pages of rows from marlin-data's console endpoints, and runs SQL through the
 * console (ADR 0042), so it's there only when the console is: in dev, for requests from this machine.
 * The script is in parts because Java caps one string constant at 64 KB.
 */
final class DevUiSql {

    private DevUiSql() {
    }

    /** The workspace's styles. */
    static final String STYLE = """
                /* ---- The SQL workspace (ADR 0074): edge to edge and full height, like a database client. */
                main:has(> #sql-section:not(.away)) { max-width: none; padding: 0; }
                #sql-section { display: grid; grid-template-rows: auto minmax(0, 1fr); height: 100vh; padding: 0; border: 0; border-radius: 0; overflow: hidden; background: var(--surface); font-size: 13px; }
                #sql-section.away, #sql-section[hidden] { display: none; }
                #sql-section [hidden] { display: none !important; }
                #sql-section button { font-size: 13px; }
                #sql-section .ic { display: inline-flex; flex: none; width: 14px; height: 14px; }
                #sql-section .ic svg { width: 100%; height: 100%; fill: none; stroke: currentColor; stroke-width: 2; stroke-linecap: round; stroke-linejoin: round; }
                #sql-section .ic.fill svg { fill: currentColor; stroke: none; }
                #sql-section kbd { font: 11px var(--mono); color: inherit; opacity: 0.85; }
                button.sm { min-height: 28px; padding: 0 10px; border-radius: 6px; display: inline-flex; align-items: center; gap: 6px; }
                button.icon { min-height: 28px; width: 28px; padding: 0; display: inline-flex; align-items: center; justify-content: center; border-color: transparent; background: none; color: var(--muted); border-radius: 6px; }
                button.icon:hover { background: var(--hover); color: var(--ink); border-color: transparent; }
                button.primary { background: var(--blue); border-color: var(--blue); color: var(--on-blue); font-weight: 600; }
                button.primary:hover { background: var(--blue-strong); border-color: var(--blue-strong); color: var(--on-blue); }
                button.primary[aria-disabled="true"] { background: var(--line); border-color: var(--line); color: var(--muted); }
                .ws-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 14px; min-height: 44px; padding: 6px 10px 6px 16px; box-sizing: border-box; border-bottom: 1px solid var(--line); background: var(--ground); }
                .ws-conn { display: flex; align-items: center; gap: 8px; min-width: 0; font: 12px var(--mono); color: var(--muted); white-space: nowrap; }
                .ws-conn .db { color: var(--ink); font-weight: 700; }
                .ws-conn .dot { width: 8px; height: 8px; border-radius: 50%; background: var(--muted); flex: none; }
                .ws-conn .dot.ok { background: var(--green); }
                .ws-conn .dot.down { background: var(--red); }
                .ws-conn .sep { opacity: 0.6; }
                .chip { display: inline-flex; align-items: center; gap: 6px; height: 22px; padding: 0 8px; border: 1px solid var(--line); border-radius: 4px; color: var(--muted); font-size: 12px; font-weight: 600; white-space: nowrap; }
                .chip.writes { color: var(--amber); border-color: var(--warn-line); background: var(--warn-bg); }
                .ws-limits { color: var(--muted); font-size: 12px; white-space: nowrap; }
                .ws-bar .grow { flex: 1; }
                .ws-tx { display: flex; align-items: center; gap: 8px; padding: 2px 2px 2px 10px; border: 1px solid var(--warn-line); border-radius: 6px; background: var(--warn-bg); color: var(--amber); font-weight: 600; }
                .ws-tx[hidden] { display: none; }
                .ws-tx button { min-height: 26px; }
                #ws-status { flex: 1 1 4rem; min-width: 0; font-size: 12px; color: var(--muted); text-align: right; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                #ws-status.error { color: var(--red); }
                @media (max-width: 1400px) and (min-width: 1101px) { .t-tools .lbl { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; } }
                @media (max-width: 1360px) { .ws-bar:has(.ws-tx:not([hidden])) .ws-limits { display: none; } }
                .ws-body { display: grid; grid-template-columns: var(--ws-side, 264px) 1px minmax(0, 1fr); min-height: 0; }
                .ws-side { display: grid; grid-template-rows: auto minmax(0, 1fr); min-height: 0; background: var(--ground); }
                .ws-side-tabs { display: flex; gap: 2px; padding: 6px 8px 0; border-bottom: 1px solid var(--line); }
                .ws-side-tabs [role="tab"] { min-height: 32px; padding: 0 10px; border: 0; border-radius: 6px 6px 0 0; background: none; color: var(--muted); font-weight: 600; }
                .ws-side-tabs [role="tab"]:hover { color: var(--ink); }
                .ws-side-tabs [role="tab"][aria-selected="true"] { color: var(--ink); box-shadow: inset 0 -2px 0 var(--blue); }
                .ws-pane { display: grid; grid-template-rows: auto minmax(0, 1fr); min-height: 0; }
                .ws-pane[hidden] { display: none; }
                .ws-find { display: flex; gap: 4px; padding: 8px; }
                .ws-find input { flex: 1; min-width: 0; height: 30px; box-sizing: border-box; padding: 0 8px; border: 1px solid var(--control); border-radius: 6px; background: var(--surface); color: var(--ink); font: inherit; font-size: 13px; }
                .ws-tree { overflow: auto; padding: 0 0 12px; outline: none; }
                .ti { display: flex; align-items: center; gap: 6px; height: 28px; padding: 0 10px 0 calc(6px + var(--d, 0) * 16px); white-space: nowrap; cursor: pointer; color: var(--ink); user-select: none; }
                .ti:hover { background: var(--hover); }
                .ti[aria-selected="true"] { background: var(--tint); box-shadow: inset 2px 0 0 var(--blue); }
                .ti:focus-visible { outline: 2px solid var(--blue); outline-offset: -2px; }
                .ti .tw { width: 16px; height: 16px; color: var(--muted); transition: transform 120ms ease; }
                .ti[aria-expanded="true"] > .tw { transform: rotate(90deg); }
                .ti .tw.none { visibility: hidden; }
                .ti .k-ic { color: var(--muted); }
                .ti .nm { overflow: hidden; text-overflow: ellipsis; }
                .ti .ti-meta { margin-left: auto; padding-left: 8px; color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }
                .ti .mapped { width: 6px; height: 6px; border-radius: 50%; background: var(--blue); flex: none; }
                .ti.col { font: 12px var(--mono); }
                .ti.col .ti-meta { font: 11px var(--mono); max-width: 45%; overflow: hidden; text-overflow: ellipsis; }
                .ti .key { color: var(--amber); }
                .ws-empty { padding: 12px 14px; color: var(--muted); font-size: 13px; }
                .ws-empty.error { color: var(--red); }
                .ws-history { list-style: none; margin: 0; padding: 4px 0 12px; overflow: auto; }
                .ws-history button { display: block; width: 100%; min-height: 0; padding: 7px 12px; border: 0; border-radius: 0; background: none; text-align: left; font: 12px/1.45 var(--mono); color: var(--ink); white-space: pre-wrap; overflow-wrap: anywhere; display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
                .ws-history button:hover { background: var(--hover); color: var(--ink); }
                .ws-history li + li { border-top: 1px solid var(--line); }
                .ws-split { position: relative; z-index: 3; background: var(--line); }
                .ws-split::before { content: ""; position: absolute; }
                .ws-split:hover, .ws-split.drag { background: var(--blue); }
                .ws-split:focus-visible { outline: 2px solid var(--blue); outline-offset: 0; }
                .ws-split.v { cursor: col-resize; }
                .ws-split.v::before { inset: 0 -4px; }
                .ws-split.h { height: 1px; cursor: row-resize; }
                .ws-split.h::before { inset: -4px 0; }
                .ws-main { display: grid; grid-template-rows: auto minmax(0, 1fr); min-width: 0; min-height: 0; }
                .ws-tabs { display: flex; align-items: stretch; height: 36px; background: var(--ground); border-bottom: 1px solid var(--line); overflow-x: auto; scrollbar-width: none; }
                .ws-tab { display: flex; align-items: center; max-width: 240px; border-right: 1px solid var(--line); color: var(--muted); }
                .ws-tab.on { background: var(--surface); color: var(--ink); box-shadow: inset 0 2px 0 var(--blue); margin-bottom: -1px; }
                .ws-tab [role="tab"] { display: flex; align-items: center; gap: 6px; min-width: 0; height: 100%; min-height: 0; padding: 0 4px 0 12px; border: 0; border-radius: 0; background: none; color: inherit; font-weight: 500; }
                .ws-tab [role="tab"]:hover { color: var(--ink); }
                .ws-tab [role="tab"]:focus-visible { outline-offset: -2px; }
                .ws-tab .nm { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                .ws-tab .x { margin-right: 4px; min-height: 22px; width: 22px; }
                .ws-tab:not(.on):not(:hover):not(:focus-within) .x { opacity: 0; }
                .ws-new { align-self: center; margin: 0 4px; }
                .ws-panel { min-height: 0; display: grid; }
                .ws-panel[hidden] { display: none; }
                #ws-query { grid-template-rows: auto auto minmax(72px, var(--ws-editor, 260px)) auto minmax(0, 1fr); }
                #ws-query > .q-tools { grid-row: 1; }
                #ws-query > .q-params { grid-row: 2; }
                #ws-query > .q-editor { grid-row: 3; }
                #ws-query > .ws-split { grid-row: 4; }
                #ws-query > .r { grid-row: 5; }
                .q-tools { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding: 6px 10px; border-bottom: 1px solid var(--line); }
                .q-tools .hint { margin-left: 6px; font-size: 12px; }
                .q-params { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 12px; padding: 6px 10px; border-bottom: 1px solid var(--line); background: var(--ground); font-size: 12px; color: var(--muted); }
                .q-params[hidden] { display: none; }
                .q-params label { display: inline-flex; align-items: center; gap: 6px; font-weight: 600; }
                .q-params input { width: 11rem; height: 26px; box-sizing: border-box; padding: 0 8px; border: 1px solid var(--control); border-radius: 4px; background: var(--surface); color: var(--ink); font: 12px var(--mono); }
                .q-editor { position: relative; display: flex; overflow: auto; min-height: 0; background: var(--surface); font: 13px/20px var(--mono); cursor: text; }
                .q-gutter { position: sticky; left: 0; z-index: 1; flex: none; min-width: 2ch; min-height: 100%; box-sizing: border-box; padding: 10px 10px 10px 12px; border-right: 1px solid var(--line); background: var(--ground); color: var(--muted); text-align: right; white-space: pre; user-select: none; font-variant-numeric: tabular-nums; }
                .q-gutter .e { color: var(--red); font-weight: 700; }
                .q-code { position: relative; flex: 1 0 auto; }
                .q-code pre { margin: 0; min-height: 100%; box-sizing: border-box; padding: 10px 16px 10px 12px; white-space: pre; tab-size: 2; color: var(--ink); font: inherit; pointer-events: none; }
                .q-code textarea { position: absolute; inset: 0; width: 100%; height: 100%; margin: 0; box-sizing: border-box; padding: 10px 16px 10px 12px; border: 0; outline: none; resize: none; overflow: hidden; white-space: pre; tab-size: 2; background: transparent; color: transparent; caret-color: var(--ink); font: inherit; }
                .q-code textarea::selection { background: var(--sel); color: transparent; }
                .q-code textarea::placeholder { color: var(--muted); }
                .q-editor:focus-within { outline: 1px solid var(--blue); outline-offset: -1px; }
                .sx-kw { color: var(--sx-kw); }
                .sx-type { color: var(--sx-type); }
                .sx-fn { color: var(--sx-fn); }
                .sx-str { color: var(--sx-str); }
                .sx-num { color: var(--sx-num); }
                .sx-com { color: var(--sx-com); font-style: italic; }
                .sx-param { color: var(--sx-param); font-weight: 700; }
                .sx-err { text-decoration: underline wavy var(--red); text-underline-offset: 3px; text-decoration-skip-ink: none; }
                .r { display: grid; grid-template-rows: auto minmax(0, 1fr); min-height: 0; }
                .r-head { display: flex; align-items: center; gap: 4px 10px; flex-wrap: wrap; min-height: 36px; padding: 0 8px 0 4px; border-bottom: 1px solid var(--line); background: var(--ground); }
                .r-tabs { display: flex; align-self: stretch; }
                .r-tabs [role="tab"] { min-height: 0; height: 100%; padding: 0 10px; border: 0; border-radius: 0; background: none; color: var(--muted); font-weight: 600; font-size: 12px; }
                .r-tabs [role="tab"]:hover { color: var(--ink); }
                .r-tabs [role="tab"][aria-selected="true"] { color: var(--ink); box-shadow: inset 0 -2px 0 var(--blue); }
                .r-sum { padding-left: 8px; color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }
                .r-sum.error { color: var(--red); font-weight: 600; }
                .r-head .grow { flex: 1; }
                .r-body { position: relative; min-height: 0; overflow: auto; }
                .r-quiet { display: grid; place-content: center; gap: 10px; height: 100%; min-height: 120px; padding: 16px; color: var(--muted); text-align: center; }
                .r-quiet p { margin: 0; }
                .r-quiet .keys { display: flex; flex-wrap: wrap; justify-content: center; gap: 6px 18px; font-size: 12px; }
                .r-quiet kbd { padding: 1px 5px; border: 1px solid var(--line); border-radius: 4px; background: var(--surface); }
                .r-error { padding: 14px 16px; max-width: 72rem; }
                .r-error .msg { margin: 0 0 10px; color: var(--red); font: 600 13px/1.5 var(--mono); white-space: pre-wrap; overflow-wrap: anywhere; }
                .r-error dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 6px 16px; margin: 0; font-size: 13px; }
                .r-error dt { color: var(--muted); font-weight: 600; }
                .r-error dd { margin: 0; overflow-wrap: anywhere; }
                .r-error code { font-size: 12px; }
                .r-note { margin: 10px 0 0; color: var(--amber); font-size: 13px; }
                .r-plan { margin: 0; padding: 12px 16px; font: 12px/1.6 var(--mono); white-space: pre; color: var(--ink); }
                .r-msgs { list-style: none; margin: 0; padding: 8px 16px; font: 12px/1.6 var(--mono); }
                .r-msgs li { padding: 4px 0; border-bottom: 1px solid var(--line); white-space: pre-wrap; }
                .r-changed { padding: 16px; font-size: 14px; }
                .r-cap { position: sticky; left: 0; padding: 8px 12px; color: var(--muted); font-size: 12px; }
                .g { border-collapse: separate; border-spacing: 0; table-layout: fixed; width: max-content; font: 12px/1.4 var(--mono); }
                .g:focus-visible { outline: none; }
                .g:focus-visible td.on { box-shadow: inset 0 0 0 2px var(--blue); }
                .g th, .g td { height: 28px; padding: 0 8px; box-sizing: border-box; border: 0; border-right: 1px solid var(--line); border-bottom: 1px solid var(--line); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; text-align: left; vertical-align: middle; }
                .g thead th { position: sticky; top: 0; z-index: 2; height: 40px; padding: 0; background: var(--ground); color: var(--ink); font: 600 12px system-ui, sans-serif; overflow: visible; }
                .g thead th.on { box-shadow: inset 0 0 0 2px var(--blue); }
                .g .h { display: flex; flex-direction: column; justify-content: center; align-items: flex-start; gap: 1px; width: 100%; height: 100%; min-height: 0; padding: 0 18px 0 8px; border: 0; border-radius: 0; background: none; color: inherit; font: inherit; text-align: left; overflow: hidden; position: relative; }
                .g .h:hover { background: var(--hover); color: var(--ink); }
                .g .h .name { display: flex; align-items: center; gap: 4px; max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                .g .h .name .ic { width: 12px; height: 12px; color: var(--amber); }
                .g .h small { font: 400 11px var(--mono); color: var(--muted); max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
                .g .h .arrow { position: absolute; right: 6px; top: 50%; transform: translateY(-50%); color: var(--blue); font-size: 11px; }
                .g .rz { position: absolute; top: 0; right: -4px; bottom: 0; width: 8px; z-index: 3; cursor: col-resize; touch-action: none; }
                .g .rz:hover, .g .rz.drag { background: linear-gradient(var(--blue), var(--blue)) center / 2px 100% no-repeat; }
                .g .rn { position: sticky; left: 0; z-index: 1; width: 56px; background: var(--ground); color: var(--muted); text-align: right; font-variant-numeric: tabular-nums; font-weight: 400; }
                .g thead .rn { z-index: 4; }
                .g tbody tr:hover td { background: var(--hover); }
                .g td.on { background: var(--tint); }
                .g td.n { text-align: right; font-variant-numeric: tabular-nums; }
                .g td.null { color: var(--muted); font-style: italic; }
                .g td.b { color: var(--sx-num); }
                .g .g-filters td, .g .g-filters th { position: sticky; top: 40px; z-index: 2; height: 34px; padding: 3px; background: var(--surface); }
                .g .g-filters th.rn { z-index: 4; background: var(--ground); }
                .g .g-filters input { width: 100%; height: 26px; box-sizing: border-box; padding: 0 6px; border: 1px solid var(--line); border-radius: 4px; background: var(--surface); color: var(--ink); font: 12px var(--mono); }
                .g .g-filters input:hover { border-color: var(--control); }
                .g .g-filters input.set { border-color: var(--blue); background: var(--tint); }
                .g .g-filters input::placeholder { color: var(--muted); opacity: 0.8; }
                .r-body.g-scroll { scroll-padding: 40px 0 0 56px; }
                .t-body.g-scroll { scroll-padding: 74px 0 0 56px; }
                #ws-table { grid-template-rows: auto auto minmax(0, 1fr) auto; }
                #ws-table > .t-head { grid-row: 1; }
                #ws-table > .t-alert { grid-row: 2; }
                #ws-table > .t-body { grid-row: 3; }
                #ws-table > .t-foot { grid-row: 4; }
                .t-alert { display: flex; align-items: flex-start; gap: 10px; padding: 8px 8px 8px 16px; border-bottom: 1px solid var(--line); background: color-mix(in srgb, var(--red) 9%, var(--surface)); box-shadow: inset 3px 0 0 var(--red); }
                .t-alert[hidden] { display: none; }
                .t-alert p { flex: 1; margin: 4px 0; color: var(--red); font: 600 12.5px/1.5 var(--mono); white-space: pre-wrap; overflow-wrap: anywhere; }
                .t-head { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 14px; padding: 8px 10px 8px 16px; border-bottom: 1px solid var(--line); }
                .t-title { margin: 0; font: 600 14px var(--mono); overflow-wrap: anywhere; }
                .t-title span { color: var(--muted); font-weight: 400; }
                .t-facts { color: var(--muted); font-size: 12px; white-space: nowrap; }
                .t-head .grow { flex: 1; }
                .seg { display: inline-flex; padding: 2px; border: 1px solid var(--line); border-radius: 7px; background: var(--ground); }
                .seg [role="tab"] { min-height: 26px; padding: 0 10px; border: 0; border-radius: 5px; background: none; color: var(--muted); font-weight: 600; }
                .seg [role="tab"]:hover { color: var(--ink); }
                .seg [role="tab"][aria-selected="true"] { background: var(--surface); color: var(--ink); box-shadow: 0 0 0 1px var(--line); }
                .t-body { position: relative; min-height: 0; overflow: auto; }
                .t-body.loading::after { content: ""; position: absolute; inset: 0; background: var(--surface); opacity: 0.5; }
                .t-foot { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 12px; min-height: 40px; padding: 0 10px 0 16px; border-top: 1px solid var(--line); background: var(--ground); color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }
                .t-foot .grow { flex: 1; }
                .t-foot select { height: 28px; padding: 0 6px; border: 1px solid var(--control); border-radius: 6px; background: var(--surface); color: var(--ink); font: inherit; }
                .t-foot label { display: inline-flex; align-items: center; gap: 6px; }
                .t-error { padding: 14px 16px; }
                .t-struct { padding: 4px 16px 24px; }
                .t-struct h4 { margin: 18px 0 6px; font-size: 13px; }
                .t-struct table { font-size: 13px; }
                .t-struct td, .t-struct th { padding: 6px 10px; white-space: nowrap; }
                .t-struct td.wrap { white-space: normal; overflow-wrap: anywhere; min-width: 16rem; }
                .t-struct .k { display: inline-flex; align-items: center; gap: 4px; margin-right: 8px; font-size: 12px; }
                .t-struct .k .ic { width: 12px; height: 12px; }
                .menu { position: fixed; z-index: 30; min-width: 190px; padding: 4px; border: 1px solid var(--line); border-radius: 8px; background: var(--raised); box-shadow: 0 10px 28px rgb(0 0 0 / 0.18); }
                .menu[hidden] { display: none; }
                .menu [role="menuitem"] { display: block; width: 100%; min-height: 32px; padding: 0 10px; border: 0; border-radius: 5px; background: none; color: var(--ink); text-align: left; }
                .menu [role="menuitem"]:hover, .menu [role="menuitem"]:focus { background: var(--hover); color: var(--ink); outline: none; }
                dialog.cell { width: min(760px, calc(100vw - 32px)); max-height: min(80vh, 760px); padding: 0; border: 1px solid var(--line); border-radius: 10px; background: var(--surface); color: var(--ink); box-shadow: 0 24px 60px rgb(0 0 0 / 0.3); }
                dialog.cell::backdrop { background: rgb(10 15 26 / 0.5); }
                dialog.cell[open] { display: grid; grid-template-rows: auto minmax(0, 1fr) auto; }
                .cell-head { display: flex; align-items: flex-start; gap: 12px; padding: 14px 14px 10px 18px; border-bottom: 1px solid var(--line); }
                .cell-head h3 { margin: 0; font: 600 14px var(--mono); overflow-wrap: anywhere; }
                .cell-head p { margin: 2px 0 0; color: var(--muted); font-size: 12px; }
                .cell-head .grow { flex: 1; }
                .cell-value { margin: 0; padding: 14px 18px; overflow: auto; font: 12px/1.6 var(--mono); white-space: pre-wrap; overflow-wrap: anywhere; }
                .cell-foot { display: flex; align-items: center; gap: 8px; padding: 10px 14px 12px 18px; border-top: 1px solid var(--line); }
                .cell-foot .hint { flex: 1; font-size: 12px; }
                .g tr.changed th.rn { box-shadow: inset 3px 0 0 var(--warn-line); color: var(--amber); }
                .g td.editing { padding: 0; overflow: visible; position: relative; box-shadow: inset 0 0 0 2px var(--blue); background: var(--surface); }
                .g td.editing input { width: 100%; height: 100%; box-sizing: border-box; padding: 0 44px 0 8px; border: 0; outline: none; background: transparent; color: var(--ink); font: inherit; }
                .g td.saving { opacity: 0.6; }
                .g .g-null { position: absolute; right: 3px; top: 50%; transform: translateY(-50%); min-height: 0; height: 20px; padding: 0 5px; border-radius: 3px; font: 600 10px var(--mono); color: var(--muted); background: var(--ground); border: 1px solid var(--line); }
                .g .g-null:hover { color: var(--ink); border-color: var(--control); }
                .t-tools { display: inline-flex; gap: 6px; }
                .ws-tx-text { color: inherit; font-weight: 600; text-decoration: underline dotted; text-underline-offset: 3px; }
                .ws-tx-text:hover { color: inherit; }
                .ws-changes { position: fixed; z-index: 30; width: min(560px, calc(100vw - 32px)); max-height: 60vh; overflow: auto; padding: 10px 12px 12px; border: 1px solid var(--line); border-radius: 8px; background: var(--raised); box-shadow: 0 10px 28px rgb(0 0 0 / 0.18); }
                .ws-changes h3 { margin: 0 0 6px; font-size: 13px; }
                .ws-changes ol { margin: 0; padding-left: 20px; }
                .ws-changes li { margin: 8px 0 0; font-size: 12px; color: var(--muted); }
                .ws-changes .where { font-weight: 600; }
                .ws-changes pre { margin: 3px 0 0; padding: 6px 8px; border: 1px solid var(--line); border-radius: 5px; background: var(--ground); color: var(--ink); font: 12px/1.5 var(--mono); white-space: pre-wrap; overflow-wrap: anywhere; }
                .cell-edit { margin: 0; padding: 14px 18px; min-height: 240px; border: 0; outline: none; resize: none; background: var(--surface); color: var(--ink); font: 12px/1.6 var(--mono); }
                .cell-edit:focus-visible { box-shadow: inset 0 0 0 2px var(--blue); }
                .cell-edit:disabled { color: var(--muted); }
                .cell-null { display: inline-flex; align-items: center; gap: 6px; font: 600 12px var(--mono); color: var(--muted); }
                dialog.row-form[open] { display: block; }
                .row-form form { display: grid; grid-template-rows: auto minmax(0, 1fr) auto; max-height: min(80vh, 760px); }
                .row-fields { overflow: auto; padding: 8px 18px; }
                .rf { display: grid; grid-template-columns: minmax(0, 1.2fr) 7rem minmax(0, 1.6fr); gap: 10px; align-items: center; padding: 7px 0; border-bottom: 1px solid var(--line); }
                .rf label { display: grid; gap: 1px; min-width: 0; }
                .rf label code { font-size: 12px; font-weight: 600; overflow-wrap: anywhere; }
                .rf label small { color: var(--muted); font-size: 11px; overflow-wrap: anywhere; }
                .rf select, .rf input { height: 30px; box-sizing: border-box; padding: 0 8px; border: 1px solid var(--control); border-radius: 6px; background: var(--surface); color: var(--ink); font: 12px var(--mono); min-width: 0; }
                .rf input:disabled, .rf select:disabled { opacity: 0.7; }
                .rf input::placeholder { color: var(--muted); font-style: italic; }
                @media (max-width: 640px) { .rf { grid-template-columns: minmax(0, 1fr) 6.5rem; } .rf input { grid-column: 1 / -1; } }
                .complete { position: fixed; z-index: 40; min-width: 220px; max-width: min(420px, calc(100vw - 16px)); max-height: 240px; overflow: auto; margin: 0; padding: 4px; list-style: none; border: 1px solid var(--line); border-radius: 7px; background: var(--raised); box-shadow: 0 8px 22px rgb(0 0 0 / 0.16); font: 12px/1.4 var(--mono); }
                .complete li { display: flex; gap: 14px; align-items: baseline; padding: 4px 8px; border-radius: 5px; cursor: pointer; }
                .complete li:hover { background: var(--hover); }
                .complete li[aria-selected="true"] { background: var(--sel); }
                .qc-label { color: var(--ink); white-space: nowrap; }
                .qc-column { color: var(--ink); }
                .qc-table, .qc-view { color: var(--sx-type); }
                .qc-schema { color: var(--sx-fn); }
                .qc-keyword { color: var(--sx-kw); }
                .qc-detail { margin-left: auto; color: var(--muted); font-size: 11px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
                .plan { padding: 10px 16px 16px; }
                .plan-facts { margin: 0 0 10px; color: var(--muted); font-size: 12px; }
                .plan-tree, .plan-tree ul { margin: 0; padding: 0; list-style: none; }
                .plan-tree ul { margin-left: 9px; padding-left: 14px; border-left: 1px solid var(--line); }
                .pn { padding: 2px 0; }
                .pn-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 10px; padding: 5px 8px; border-radius: 6px; font: 12px/1.45 var(--mono); }
                .pn-row:hover { background: var(--hover); }
                .pn.slow > .pn-row { background: var(--warn-bg); box-shadow: inset 2px 0 0 var(--amber); }
                .pn-name { color: var(--ink); font-weight: 600; overflow-wrap: anywhere; }
                .pn-row .grow { flex: 1; }
                .pn-flag { padding: 0 6px; border: 1px solid var(--line); border-radius: 4px; color: var(--muted); font: 600 11px/18px system-ui, sans-serif; white-space: nowrap; }
                .pn-flag.slow { border-color: var(--warn-line); color: var(--amber); }
                .pn-flag.off { border-color: var(--red); color: var(--red); cursor: help; }
                .pn-bar { width: 72px; height: 6px; border-radius: 3px; background: var(--tint); overflow: hidden; }
                .pn-bar i { display: block; height: 100%; background: var(--blue); }
                .pn.slow > .pn-row .pn-bar i { background: var(--amber); }
                .pn-time { min-width: 72px; text-align: right; color: var(--ink); font-variant-numeric: tabular-nums; }
                .pn-rows { min-width: 150px; text-align: right; color: var(--muted); font-variant-numeric: tabular-nums; }
                .pn-details { margin: 0 0 2px 8px; padding: 0 8px 4px; color: var(--muted); font: 11.5px/1.55 var(--mono); overflow-wrap: anywhere; }
                @media (max-width: 640px) { .pn-rows, .pn-time { min-width: 0; text-align: left; } .pn-bar { display: none; } }
                @media (max-width: 860px) {
                  #sql-section { height: auto; min-height: calc(100vh - 96px); overflow: visible; }
                  .ws-body { grid-template-columns: minmax(0, 1fr); }
                  .ws-side { max-height: 260px; border-bottom: 1px solid var(--line); }
                  .ws-split.v { display: none; }
                  #ws-query { grid-template-rows: auto auto 220px auto minmax(360px, auto); }
                  #ws-table { grid-template-rows: auto auto minmax(420px, auto) auto; }
                  .q-tools .hint { display: none; }
                }
                @media (max-width: 1100px) and (min-width: 861px) {
                  .ws-body { grid-template-columns: var(--ws-side, 220px) 1px minmax(0, 1fr); }
                }
                .t-body > .ws-empty, .r-body > .r-changed { position: sticky; left: 0; }
            """;

    /** The connection bar, the table list, the tabs, the editor and the results. */
    static final String MARKUP = """
                <section id="sql-section" aria-labelledby="sql-title" hidden>
                  <h2 id="sql-title" class="sr">SQL workspace</h2>
                  <div class="ws-bar">
                    <div class="ws-conn" id="ws-conn"><span class="dot" aria-hidden="true"></span><span>Connecting…</span></div>
                    <span class="chip" id="ws-mode" hidden></span>
                    <span class="ws-limits" id="ws-limits"></span>
                    <span id="ws-status" role="status"></span>
                    <div class="ws-tx" id="ws-tx" role="region" aria-label="Uncommitted changes" hidden>
                      <button type="button" class="link ws-tx-text" id="ws-tx-text" aria-expanded="false" aria-controls="ws-changes">Uncommitted changes</button>
                      <button type="button" class="sm primary" id="ws-commit">Commit</button>
                      <button type="button" class="sm" id="ws-rollback">Roll back</button>
                    </div>
                  </div>
                  <div class="ws-body" id="ws-body">
                    <div class="ws-side">
                      <div class="ws-side-tabs" role="tablist" aria-label="Database">
                        <button type="button" role="tab" id="ws-side-tables" aria-controls="ws-tables" aria-selected="true">Tables</button>
                        <button type="button" role="tab" id="ws-side-history" aria-controls="ws-history-pane" aria-selected="false" tabindex="-1">History</button>
                      </div>
                      <div class="ws-pane" id="ws-tables" role="tabpanel" aria-labelledby="ws-side-tables">
                        <div class="ws-find">
                          <input id="ws-filter" type="search" placeholder="Filter tables" aria-label="Filter tables" spellcheck="false" autocomplete="off">
                          <button type="button" class="icon" id="ws-refresh" aria-label="Refresh the schema" title="Refresh the schema"></button>
                        </div>
                        <div class="ws-tree" id="ws-tree" role="tree" aria-label="Schemas, tables and views"></div>
                      </div>
                      <div class="ws-pane" id="ws-history-pane" role="tabpanel" aria-labelledby="ws-side-history" hidden>
                        <p class="ws-empty" id="ws-history-empty">Queries you run show here, newest first.</p>
                        <ol class="ws-history" id="ws-history" aria-label="Recent queries"></ol>
                      </div>
                    </div>
                    <div class="ws-split v" id="ws-split-side" role="separator" aria-orientation="vertical" aria-label="Resize the table list" tabindex="0"></div>
                    <div class="ws-main">
                      <div class="ws-tabs" id="ws-tabs" role="tablist" aria-label="Open tabs"></div>
                      <div class="ws-panel" id="ws-query" role="tabpanel" hidden>
                        <div class="q-tools">
                          <button type="button" class="sm primary" id="q-run"><span class="ic fill" data-icon="play"></span>Run <kbd id="q-run-keys"></kbd></button>
                          <button type="button" class="sm" id="q-all">Run all</button>
                          <button type="button" class="sm" id="q-explain">Explain</button>
                          <button type="button" class="sm" id="q-cancel" hidden>Cancel</button>
                          <span class="hint" id="q-keys"></span>
                        </div>
                        <div class="q-params" id="q-params" role="group" aria-label="Parameters of the statement" hidden></div>
                        <div class="q-editor" id="q-editor">
                          <div class="q-gutter" id="q-gutter" aria-hidden="true">1</div>
                          <div class="q-code">
                            <pre aria-hidden="true"><code id="q-hl"></code></pre>
                            <textarea id="q-sql" wrap="off" spellcheck="false" autocomplete="off" autocapitalize="off" aria-label="SQL" aria-describedby="q-keys" aria-multiline="true" aria-autocomplete="list" aria-controls="q-complete"></textarea>
                          </div>
                        </div>
                        <div class="ws-split h" id="ws-split-editor" role="separator" aria-orientation="horizontal" aria-label="Resize the editor" tabindex="0"></div>
                        <div class="r" role="region" aria-label="Results">
                          <div class="r-head" id="r-head"></div>
                          <div class="r-body g-scroll" id="r-body"></div>
                        </div>
                      </div>
                      <div class="ws-panel" id="ws-table" role="tabpanel" hidden>
                        <div class="t-head" id="t-head"></div>
                        <div class="t-alert" id="t-alert" role="alert" hidden><p id="t-alert-text"></p><button type="button" class="icon" id="t-alert-close" aria-label="Dismiss the error" title="Dismiss"></button></div>
                        <div class="t-body g-scroll" id="t-body"></div>
                        <div class="t-foot" id="t-foot"></div>
                      </div>
                    </div>
                  </div>
                  <ul class="complete" id="q-complete" role="listbox" aria-label="Suggestions" hidden></ul>
                  <div class="menu" id="ws-menu" role="menu" aria-label="Copy as" hidden>
                    <button type="button" role="menuitem" data-as="csv" tabindex="-1">CSV</button>
                    <button type="button" role="menuitem" data-as="tsv" tabindex="-1">TSV (pastes into a spreadsheet)</button>
                    <button type="button" role="menuitem" data-as="json" tabindex="-1">JSON</button>
                    <button type="button" role="menuitem" data-as="insert" tabindex="-1">SQL insert statements</button>
                  </div>
                  <div class="ws-changes" id="ws-changes" role="region" aria-labelledby="ws-changes-title" hidden>
                    <h3 id="ws-changes-title">Waiting for Commit</h3>
                    <ol id="ws-changes-list"></ol>
                  </div>
                  <dialog class="cell row-form" id="ws-row" aria-labelledby="ws-row-title">
                    <form method="dialog" id="ws-row-form">
                      <div class="cell-head"><div class="grow"><h3 id="ws-row-title">Add a row</h3><p id="ws-row-sub"></p></div><button type="button" class="icon" id="ws-row-close" aria-label="Close"></button></div>
                      <div class="row-fields" id="ws-row-fields"></div>
                      <div class="cell-foot"><span class="hint" id="ws-row-note" role="alert"></span><button type="button" class="sm" id="ws-row-cancel">Cancel</button><button type="submit" class="sm primary" id="ws-row-save">Add row</button></div>
                    </form>
                  </dialog>
                  <dialog class="cell" id="ws-cell" aria-labelledby="ws-cell-title">
                    <div class="cell-head"><div class="grow"><h3 id="ws-cell-title"></h3><p id="ws-cell-sub"></p></div><button type="button" class="icon" id="ws-cell-close" aria-label="Close"></button></div>
                    <pre class="cell-value" id="ws-cell-value" tabindex="0"></pre>
                    <textarea class="cell-edit" id="ws-cell-edit" spellcheck="false" aria-labelledby="ws-cell-title" hidden></textarea>
                    <div class="cell-foot"><span class="hint" id="ws-cell-note"></span>
                      <label class="cell-null" id="ws-cell-null-label" hidden><input type="checkbox" id="ws-cell-null"> NULL</label>
                      <button type="button" class="sm" id="ws-cell-copy">Copy value</button>
                      <button type="button" class="sm primary" id="ws-cell-save" hidden>Save</button></div>
                  </dialog>
                </section>
            """;

    /** The editor: tokens, highlighting, statements under the caret, and running them. It opens the function the next two parts close. */
    static final String SCRIPT = """
                // ---- The SQL workspace (ADR 0074): the database's tables beside an editor, as in a database client.
                const sqlWorkspace = (() => {
                  const $ = id => document.getElementById(id);
                  const section = $("sql-section");
                  const MAC = /Mac|iPhone|iPad/.test(navigator.platform || "");
                  const MOD = MAC ? "⌘" : "Ctrl+";
                  const HEADERS = { "X-Marlin-Dev": "1", "Content-Type": "application/json" };
                  const ICONS = {
                    chevron: '<path d="m9 18 6-6-6-6"/>',
                    left: '<path d="m15 18-6-6 6-6"/>',
                    table: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M3 10h18M9 10v10"/>',
                    view: '<path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z"/><circle cx="12" cy="12" r="3"/>',
                    matview: '<path d="m12 3 9 4.5-9 4.5-9-4.5z"/><path d="m3 12 9 4.5 9-4.5"/><path d="m3 16.5 9 4.5 9-4.5"/>',
                    schema: '<ellipse cx="12" cy="5" rx="8" ry="3"/><path d="M4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5"/><path d="M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
                    key: '<circle cx="7.5" cy="15.5" r="4.5"/><path d="m21 2-9.6 9.6M15.5 7.5l3 3L22 7l-3-3"/>',
                    link: '<path d="M10 13a5 5 0 0 0 7.5.5l3-3a5 5 0 0 0-7-7l-1.7 1.7"/><path d="M14 11a5 5 0 0 0-7.5-.5l-3 3a5 5 0 0 0 7 7l1.7-1.7"/>',
                    query: '<path d="m4 17 6-6-6-6M12 19h8"/>',
                    x: '<path d="M18 6 6 18M6 6l12 12"/>',
                    refresh: '<path d="M21 12a9 9 0 1 1-2.6-6.4L21 8"/><path d="M21 3v5h-5"/>',
                    play: '<path d="M7 4.5v15a1 1 0 0 0 1.5.9l12-7.5a1 1 0 0 0 0-1.8l-12-7.5A1 1 0 0 0 7 4.5z"/>',
                    plus: '<path d="M12 5v14M5 12h14"/>',
                    copy: '<rect x="9" y="9" width="12" height="12" rx="2"/><path d="M5 15V5a2 2 0 0 1 2-2h10"/>'
                  };
                  function icon(name, cls) {
                    const span = el("span", { className: "ic" + (cls ? " " + cls : "") });
                    span.setAttribute("aria-hidden", "true");
                    span.innerHTML = '<svg viewBox="0 0 24 24">' + ICONS[name] + "</svg>";
                    return span;
                  }
                  function call(url, body) {
                    const options = body === undefined ? { headers: HEADERS } : { method: "POST", headers: HEADERS, body: JSON.stringify(body) };
                    return fetch(url, options).then(r => r.json().then(b => {
                      if (!r.ok) throw new Error(b.detail || b.title || "HTTP " + r.status);
                      return b;
                    }, () => { throw new Error(r.status === 404 ? "the app doesn't serve the SQL workspace" : "HTTP " + r.status); }));
                  }
                  const plural = (n, one, many) => n.toLocaleString() + " " + (n === 1 ? one : many || one + "s");
                  const compact = n => n < 1000 ? String(n) : n < 1e6 ? (n / 1000).toFixed(n < 10000 ? 1 : 0).replace(/\\.0$/, "") + "k" : (n / 1e6).toFixed(1).replace(/\\.0$/, "") + "M";
                  let statusTimer = null;
                  function status(text, error) {
                    const box = $("ws-status");
                    box.textContent = text;
                    box.title = text || "";
                    box.className = error ? "error" : "";
                    clearTimeout(statusTimer);
                    if (text && !error) statusTimer = setTimeout(() => { box.textContent = ""; }, 5000);
                  }

                  // ---- SQL text: tokens for highlighting, and where each statement starts and ends.
                  const KEYWORDS = new Set(("select from where and or not in is null like ilike similar between exists case when then else end as on join left right inner outer full cross natural using "
                    + "group by order having limit offset fetch first next rows row only distinct all any some union intersect except insert into values update set delete returning "
                    + "create alter drop table view index unique primary key foreign references constraint default check if cascade restrict truncate begin commit rollback savepoint "
                    + "release transaction with recursive materialized refresh concurrently schema sequence grant revoke to explain analyze verbose buffers format asc desc nulls last "
                    + "lateral window over partition filter within true false do language function procedure returns trigger for each execute declare return add column rename "
                    + "extension comment vacuum copy lock share mode nowait skip locked of current_date current_time current_timestamp current_user session_user collate array cast "
                    + "interval zone at local conflict nothing temporary temp unlogged owner tablespace isolation level read write committed serializable repeatable generated "
                    + "always identity stored domain enum policy enable disable owned replace").split(" "));
                  const TYPES = new Set(("int int2 int4 int8 integer smallint bigint serial bigserial smallserial numeric decimal real float float4 float8 double precision money text "
                    + "varchar char character varying bool boolean date time timestamp timestamptz timetz uuid json jsonb bytea inet cidr macaddr xml tsvector tsquery point "
                    + "line polygon box circle bit varbit oid regclass name citext hstore vector geometry geography daterange tstzrange int4range int8range numrange").split(" "));
                  const code = (s, i) => i < s.length ? s.charCodeAt(i) : -1;
                  const isDigit = c => c >= 48 && c <= 57;
                  const isStart = c => (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || c === 95 || c > 127;
                  const isPart = c => isStart(c) || isDigit(c) || c === 36;
                  const isSpace = c => c === 32 || c === 10 || c === 9 || c === 13 || c === 12;
                  const OPERATORS = "+-*/<>=~!@#%^&|`?:";
                  function quoted(s, i, q, escapes) {
                    while (i < s.length) {
                      const ch = s[i];
                      if (escapes && ch === "\\\\") { i += 2; continue; }
                      if (ch === q) {
                        if (s[i + 1] === q) { i += 2; continue; }
                        return i + 1;
                      }
                      i++;
                    }
                    return s.length;
                  }
                  /** Postgres' tokens, as far as highlighting and splitting need: strings, comments and dollar quotes stay whole. */
                  function lex(s) {
                    const out = [];
                    const n = s.length;
                    let i = 0;
                    while (i < n) {
                      const start = i;
                      const c = code(s, i);
                      let t;
                      if (isSpace(c)) {
                        while (i < n && isSpace(code(s, i))) i++;
                        t = "ws";
                      } else if (c === 45 && code(s, i + 1) === 45) {
                        while (i < n && s[i] !== "\\n") i++;
                        t = "com";
                      } else if (c === 47 && code(s, i + 1) === 42) {
                        let depth = 1;
                        i += 2;
                        while (i < n && depth) {
                          if (s[i] === "/" && s[i + 1] === "*") { depth++; i += 2; } else if (s[i] === "*" && s[i + 1] === "/") { depth--; i += 2; } else i++;
                        }
                        t = "com";
                      } else if (c === 39) {
                        i = quoted(s, i + 1, "'", false);
                        t = "str";
                      } else if ((c === 69 || c === 101) && s[i + 1] === "'") {
                        i = quoted(s, i + 2, "'", true);
                        t = "str";
                      } else if (c === 34) {
                        i = quoted(s, i + 1, '"', false);
                        t = "ident";
                      } else if (c === 36 && isDigit(code(s, i + 1))) {
                        i++;
                        while (i < n && isDigit(code(s, i))) i++;
                        t = "param";
                      } else if (c === 36 && (s[i + 1] === "$" || isStart(code(s, i + 1)))) {
                        let j = i + 1;
                        while (j < n && isPart(code(s, j)) && s[j] !== "$") j++;
                        if (s[j] === "$") {
                          const tag = s.slice(i, j + 1);
                          const end = s.indexOf(tag, j + 1);
                          i = end < 0 ? n : end + tag.length;
                          t = "str";
                        } else {
                          i++;
                          t = "op";
                        }
                      } else if (isDigit(c) || (c === 46 && isDigit(code(s, i + 1)))) {
                        while (i < n && (isDigit(code(s, i)) || s[i] === "." || s[i] === "_")) i++;
                        if ((s[i] === "e" || s[i] === "E") && (isDigit(code(s, i + 1)) || ((s[i + 1] === "+" || s[i + 1] === "-") && isDigit(code(s, i + 2))))) {
                          i += 2;
                          while (i < n && isDigit(code(s, i))) i++;
                        }
                        t = "num";
                      } else if (isStart(c)) {
                        while (i < n && isPart(code(s, i))) i++;
                        const word = s.slice(start, i).toLowerCase();
                        t = KEYWORDS.has(word) ? "kw" : TYPES.has(word) ? "type" : "word";
                        if (t === "word") {
                          let j = i;
                          while (j < n && isSpace(code(s, j))) j++;
                          if (s[j] === "(") t = "fn";
                        }
                      } else if (c === 63) {
                        i++;
                        t = "param";
                      } else if (c === 59) {
                        i++;
                        t = "semi";
                      } else if ("(),[]".includes(s[i])) {
                        i++;
                        t = "punct";
                      } else {
                        i++;
                        while (i < n && OPERATORS.includes(s[i]) && !(s[i] === "-" && s[i + 1] === "-") && !(s[i] === "/" && s[i + 1] === "*")) i++;
                        t = "op";
                      }
                      out.push({ t, s: start, e: i });
                    }
                    return out;
                  }
                  const CLASSES = { kw: "sx-kw", type: "sx-type", fn: "sx-fn", str: "sx-str", num: "sx-num", com: "sx-com", param: "sx-param" };
                  const escapeHtml = s => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
                  /** The SQL as HTML, each token in its colour; the token at errorAt (an offset) gets a wavy underline. */
                  function highlight(s, errorAt) {
                    const tokens = lex(s);
                    let mark = -1;
                    if (errorAt !== null && errorAt !== undefined) {
                      mark = tokens.findIndex(t => t.t !== "ws" && t.s <= errorAt && errorAt < t.e);
                      if (mark < 0) mark = tokens.findIndex(t => t.s >= errorAt && t.t !== "ws");
                      if (mark < 0) for (let k = tokens.length - 1; k >= 0; k--) if (tokens[k].t !== "ws") { mark = k; break; }
                    }
                    let html = "";
                    tokens.forEach((t, k) => {
                      const text = escapeHtml(s.slice(t.s, t.e));
                      const cls = (CLASSES[t.t] || "") + (k === mark ? " sx-err" : "");
                      html += cls.trim() ? '<span class="' + cls.trim() + '">' + text + "</span>" : text;
                    });
                    return html;
                  }
                  /** Each statement's range: split at semicolons outside strings, comments and dollar quotes; comments alone don't count. */
                  function statements(s) {
                    const list = [];
                    let start = 0;
                    let real = false;
                    const add = (from, to, after) => {
                      while (from < to && isSpace(code(s, from))) from++;
                      while (to > from && isSpace(code(s, to - 1))) to--;
                      list.push({ s: from, e: to, after });
                    };
                    for (const t of lex(s)) {
                      if (t.t === "semi") {
                        if (real) add(start, t.s, t.e);
                        start = t.e;
                        real = false;
                      } else if (t.t !== "ws" && t.t !== "com") {
                        real = true;
                      }
                    }
                    if (real) add(start, s.length, s.length);
                    return list;
                  }
                  /** The statement the caret is in, or just after; between statements, the one before. */
                  function statementAt(s, caret) {
                    const list = statements(s);
                    let before = null;
                    for (const r of list) {
                      if (caret >= r.s && caret <= r.after) return r;
                      if (r.after <= caret) before = r;
                    }
                    return before || list[0] || null;
                  }
                  const placeholders = s => lex(s).filter(t => t.t === "param" && s[t.s] === "?").length;

                  // ---- The editor: a textarea over its highlighted copy, so typing, selection and undo are the browser's own.
                  const editor = $("q-sql");
                  const editorBox = $("q-editor");
                  const shown = $("q-hl");
                  const gutter = $("q-gutter");
                  const LINE = 20;
                  let charWidth = 0;
                  let tabReleases = false;
                  function measure() {
                    const probe = el("span", { textContent: "0".repeat(100) });
                    probe.style.cssText = "position:absolute;visibility:hidden;white-space:pre;font:13px/20px var(--mono)";
                    editorBox.append(probe);
                    charWidth = probe.getBoundingClientRect().width / 100;
                    probe.remove();
                  }
                  function paint() {
                    const t = current();
                    const errorAt = t && t.kind === "query" ? t.errorAt : null;
                    const s = editor.value;
                    shown.innerHTML = highlight(s, errorAt) + "\\n";
                    const lines = s.split("\\n").length;
                    const errorLine = errorAt === null || errorAt === undefined ? -1 : s.slice(0, errorAt).split("\\n").length;
                    let numbers = "";
                    for (let k = 1; k <= lines; k++) numbers += (k > 1 ? "\\n" : "") + (k === errorLine ? '<span class="e">' + k + "</span>" : k);
                    gutter.innerHTML = numbers;
                  }
                  function revealCaret() {
                    if (!charWidth && editorBox.offsetWidth) measure();
                    const pos = editor.selectionEnd;
                    const before = editor.value.slice(0, pos);
                    const line = before.split("\\n").length - 1;
                    const col = pos - before.lastIndexOf("\\n") - 1;
                    const top = 10 + line * LINE;
                    if (top < editorBox.scrollTop) editorBox.scrollTop = top - 10;
                    else if (top + LINE > editorBox.scrollTop + editorBox.clientHeight) editorBox.scrollTop = top + LINE + 10 - editorBox.clientHeight;
                    const left = 12 + col * (charWidth || 7.8);
                    const view = editorBox.clientWidth - gutter.offsetWidth;
                    if (left < editorBox.scrollLeft + 24) editorBox.scrollLeft = Math.max(0, left - 48);
                    else if (left > editorBox.scrollLeft + view - 24) editorBox.scrollLeft = left - view + 48;
                  }
                  /** Inserts text as typing would, so Undo takes it back. */
                  function insert(text) {
                    editor.focus();
                    programmatic = true;
                    try {
                      if (!document.execCommand("insertText", false, text)) {
                        editor.setRangeText(text, editor.selectionStart, editor.selectionEnd, "end");
                        editor.dispatchEvent(new Event("input"));
                      }
                    } finally {
                      programmatic = false;
                    }
                  }
                  function lineRange() {
                    const s = editor.value;
                    const from = s.lastIndexOf("\\n", editor.selectionStart - 1) + 1;
                    let to = editor.selectionEnd;
                    if (to > from && s[to - 1] === "\\n" && to > editor.selectionStart) to--;
                    const end = s.indexOf("\\n", to);
                    return [from, end < 0 ? s.length : end];
                  }
                  function replaceLines(change) {
                    const [from, to] = lineRange();
                    const lines = editor.value.slice(from, to).split("\\n");
                    const next = change(lines).join("\\n");
                    editor.setSelectionRange(from, to);
                    insert(next);
                    editor.setSelectionRange(from, from + next.length);
                  }
                  function indent(out) {
                    if (!out && editor.selectionStart === editor.selectionEnd) { insert("  "); return; }
                    replaceLines(lines => lines.map(l => out ? l.replace(/^ {1,2}|^\\t/, "") : (l ? "  " + l : l)));
                  }
                  function toggleComment() {
                    replaceLines(lines => {
                      const used = lines.filter(l => l.trim());
                      const all = used.length && used.every(l => /^\\s*--/.test(l));
                      if (all) return lines.map(l => l.replace(/^(\\s*)-- ?/, "$1"));
                      const pad = Math.min(...used.map(l => l.match(/^\\s*/)[0].length));
                      return lines.map(l => l.trim() ? l.slice(0, pad) + "-- " + l.slice(pad) : l);
                    });
                  }
                  const PAIRS = { "(": ")", "[": "]", "'": "'", '"': '"' };
                  editor.addEventListener("keydown", e => {
                    const mod = e.metaKey || e.ctrlKey;
                    if (offer) {
                      const step = { ArrowDown: 1, ArrowUp: -1, PageDown: 8, PageUp: -8 }[e.key];
                      if (step) { e.preventDefault(); moveOffer(step); return; }
                      if ((e.key === "Enter" && !mod) || e.key === "Tab") { e.preventDefault(); accept(); return; }
                      if (e.key === "Escape") { e.preventDefault(); showOffer(null); return; }
                      if (e.key === "ArrowLeft" || e.key === "ArrowRight" || e.key === "Home" || e.key === "End") showOffer(null);
                    }
                    if (e.key === " " && e.ctrlKey) { e.preventDefault(); showOffer(suggest(true)); return; }
                    if (e.key !== "Escape" && e.key !== "Tab" && e.key !== "Shift") tabReleases = false;
                    if (e.key === "Enter" && mod) { e.preventDefault(); run(e.shiftKey ? "explain" : e.altKey ? "all" : "statement"); return; }
                    if (e.key === "Escape") {
                      if (busy) cancel();
                      else { tabReleases = true; status("Tab now moves to the next control.", false); }
                      return;
                    }
                    if (e.key === "Tab" && !mod && !e.altKey) {
                      if (tabReleases) { tabReleases = false; return; }
                      e.preventDefault();
                      indent(e.shiftKey);
                      return;
                    }
                    if (mod && e.key === "/") { e.preventDefault(); toggleComment(); return; }
                    if (mod || e.altKey) return;
                    const s = editor.value, a = editor.selectionStart, b = editor.selectionEnd;
                    if (e.key === "Enter" && !e.shiftKey) {
                      e.preventDefault();
                      const lineStart = s.lastIndexOf("\\n", a - 1) + 1;
                      const pad = s.slice(lineStart, a).match(/^[ \\t]*/)[0];
                      const opens = s[a - 1] === "(" && s[a] === ")";
                      if (opens) {
                        insert("\\n" + pad + "  \\n" + pad);
                        editor.setSelectionRange(a + pad.length + 3, a + pad.length + 3);
                      } else insert("\\n" + pad);
                      return;
                    }
                    if (e.key === "Backspace" && a === b && a > 0 && PAIRS[s[a - 1]] === s[a]) {
                      e.preventDefault();
                      editor.setSelectionRange(a - 1, a + 1);
                      insert("");
                      return;
                    }
                    if ((e.key === ")" || e.key === "]" || e.key === "'" || e.key === '"') && a === b && s[a] === e.key) {
                      e.preventDefault();
                      editor.setSelectionRange(a + 1, a + 1);
                      return;
                    }
                    if (PAIRS[e.key]) {
                      const quote = e.key === "'" || e.key === '"';
                      if (a !== b) {
                        e.preventDefault();
                        const inner = s.slice(a, b);
                        insert(e.key + inner + PAIRS[e.key]);
                        editor.setSelectionRange(a + 1, a + 1 + inner.length);
                        return;
                      }
                      const next = s[a] || "";
                      const prev = s[a - 1] || "";
                      if ((next === "" || /[\\s),;\\]]/.test(next)) && !(quote && /[\\w'"]/.test(prev))) {
                        e.preventDefault();
                        insert(e.key + PAIRS[e.key]);
                        editor.setSelectionRange(a + 1, a + 1);
                      }
                    }
                  });
                  let paramsFrame = 0;
                  editor.addEventListener("input", e => {
                    const t = current();
                    if (t && t.kind === "query") {
                      t.sql = editor.value;
                      if (t.errorAt !== null) t.errorAt = null;
                      saveSoon();
                    }
                    paint();
                    revealCaret();
                    if (!programmatic && (e.inputType === "insertText" || (e.inputType === "deleteContentBackward" && offer))) showOffer(suggest(false));
                    else if (offer) showOffer(null);
                    cancelAnimationFrame(paramsFrame);
                    paramsFrame = requestAnimationFrame(renderParams);
                  });
                  editor.addEventListener("mousedown", () => showOffer(null));
                  ["keyup", "click"].forEach(type => editor.addEventListener(type, () => {
                    cancelAnimationFrame(paramsFrame);
                    paramsFrame = requestAnimationFrame(renderParams);
                  }));
                  editorBox.addEventListener("mousedown", e => {
                    if (e.target === editorBox || e.target === gutter) { e.preventDefault(); editor.focus(); }
                  });
                  // ---- Completion: keywords, schemas, tables, and the columns of the tables the statement reads.
                  const offerBox = $("q-complete");
                  let offer = null;
                  let programmatic = false;
                  const SORTED_KEYWORDS = [...KEYWORDS].sort();
                  /** The tables after from, join, update and into, with their aliases. */
                  function tablesIn(sql) {
                    const toks = lex(sql).filter(t => t.t !== "ws" && t.t !== "com");
                    const text = t => t ? sql.slice(t.s, t.e) : "";
                    const name = t => !t ? null : t.t === "ident" ? text(t).slice(1, -1).replace(/""/g, '"') : t.t === "word" || t.t === "type" ? text(t).toLowerCase() : null;
                    const found = [];
                    for (let i = 0; i < toks.length; i++) {
                      if (toks[i].t !== "kw" || !["from", "join", "update", "into"].includes(text(toks[i]).toLowerCase())) continue;
                      let j = i + 1;
                      while (name(toks[j])) {
                        let schemaName = null, table = name(toks[j]);
                        j++;
                        if (text(toks[j]) === "." && name(toks[j + 1])) { schemaName = table; table = name(toks[j + 1]); j += 2; }
                        if (toks[j] && text(toks[j]).toLowerCase() === "as") j++;
                        let alias = null;
                        if (toks[j] && (toks[j].t === "word" || toks[j].t === "ident")) { alias = name(toks[j]); j++; }
                        found.push({ schema: schemaName, table, alias });
                        if (text(toks[j]) !== ",") break;
                        j++;
                      }
                    }
                    return found;
                  }
                  function relFor(ref) {
                    if (!schema) return null;
                    const order = ref.schema ? schema.schemas.filter(x => x.name === ref.schema)
                      : [schema.schemas.find(x => x.name === schema.connection.schema), ...schema.schemas].filter(x => x);
                    for (const sc of order) {
                      const t = sc.tables.find(x => x.name === ref.table);
                      if (t) return t;
                    }
                    return null;
                  }
                  /** What fits at the caret; null when nothing does, or inside a string or comment. */
                  function suggest(force) {
                    if (!schema || editor.selectionEnd !== editor.selectionStart) return null;
                    const s = editor.value, pos = editor.selectionStart;
                    const last = lex(s.slice(0, pos)).pop();
                    if (last && last.e === pos && ["str", "com", "ident", "num", "param"].includes(last.t)) return null;
                    let from = pos;
                    while (from > 0 && isPart(code(s, from - 1))) from--;
                    const prefix = s.slice(from, pos).toLowerCase();
                    let qualifier = null;
                    if (s[from - 1] === ".") {
                      let q = from - 1;
                      while (q > 0 && isPart(code(s, q - 1))) q--;
                      qualifier = s.slice(q, from - 1).toLowerCase();
                    }
                    if (!force && !prefix && !qualifier) return null;
                    const stmt = statementAt(s, pos);
                    const refs = tablesIn(stmt ? s.slice(stmt.s, Math.max(stmt.e, pos)) : s).map(r => ({ ...r, rel: relFor(r) })).filter(r => r.rel);
                    const items = [];
                    const add = (label, kind, detail, text) => {
                      if (label.toLowerCase().startsWith(prefix) && !items.some(i => i.label === label && i.kind === kind)) items.push({ label, kind, detail, text: text || label });
                    };
                    if (qualifier) {
                      const sc = schema.schemas.find(x => x.name === qualifier);
                      if (sc) sc.tables.forEach(t => add(t.name, t.kind === "view" ? "view" : "table", t.kind, quoteName(t.name)));
                      const ref = refs.find(r => r.alias === qualifier) || refs.find(r => r.table === qualifier);
                      const target = ref ? ref.rel : relFor({ table: qualifier });
                      if (target) target.columns.forEach(c => add(c.name, "column", c.type, quoteName(c.name)));
                    } else {
                      // Right after from, join, update, into or table, only a table fits.
                      const words = lex(s.slice(0, from)).filter(x => x.t === "kw" || x.t === "word" || x.t === "punct" || x.t === "op");
                      const prev = words.length ? s.slice(words[words.length - 1].s, words[words.length - 1].e).toLowerCase() : "";
                      const tableOnly = ["from", "join", "update", "into", "table", "truncate"].includes(prev);
                      if (!tableOnly) refs.forEach(r => r.rel.columns.forEach(c => add(c.name, "column", c.type + " · " + (r.alias || r.table), quoteName(c.name))));
                      schema.schemas.forEach(sc => sc.tables.forEach(t => {
                        const here = sc.name === schema.connection.schema;
                        add(here ? t.name : sc.name + "." + t.name, t.kind === "view" ? "view" : "table", t.kind, (here ? "" : quoteName(sc.name) + ".") + quoteName(t.name));
                      }));
                      schema.schemas.forEach(sc => add(sc.name, "schema", "schema", quoteName(sc.name)));
                      if (prefix && !tableOnly) SORTED_KEYWORDS.forEach(k => add(k, "keyword", "keyword", k));
                    }
                    if (!items.length || (!force && items.length === 1 && items[0].label.toLowerCase() === prefix)) return null;
                    return { from, to: pos, items: items.slice(0, 60), at: 0 };
                  }
                  function showOffer(o) {
                    offer = o;
                    if (!o) {
                      offerBox.hidden = true;
                      editor.removeAttribute("aria-activedescendant");
                      return;
                    }
                    offerBox.replaceChildren(...o.items.map((it, i) => {
                      const li = el("li", { id: "qc-" + i }, el("span", { className: "qc-" + it.kind + " qc-label" }, it.label), el("span", { className: "qc-detail" }, it.detail));
                      li.setAttribute("role", "option");
                      li.setAttribute("aria-selected", String(i === o.at));
                      li.addEventListener("mousedown", e => { e.preventDefault(); accept(i); });
                      return li;
                    }));
                    offerBox.hidden = false;
                    const before = editor.value.slice(0, o.from);
                    const line = before.split("\\n").length - 1, col = o.from - before.lastIndexOf("\\n") - 1;
                    const box = editorBox.getBoundingClientRect();
                    const x = box.left + gutter.offsetWidth + 12 + col * (charWidth || 7.8) - editorBox.scrollLeft;
                    const below = box.top + 10 + (line + 1) * LINE - editorBox.scrollTop + 2;
                    const height = offerBox.offsetHeight;
                    offerBox.style.left = Math.round(Math.max(8, Math.min(x, innerWidth - offerBox.offsetWidth - 8))) + "px";
                    offerBox.style.top = Math.round(below + height > innerHeight - 8 ? below - LINE - height - 4 : below) + "px";
                    editor.setAttribute("aria-activedescendant", "qc-" + o.at);
                  }
                  function moveOffer(d) {
                    offer.at = (offer.at + d + offer.items.length) % offer.items.length;
                    [...offerBox.children].forEach((li, i) => li.setAttribute("aria-selected", String(i === offer.at)));
                    offerBox.children[offer.at].scrollIntoView({ block: "nearest" });
                    editor.setAttribute("aria-activedescendant", "qc-" + offer.at);
                  }
                  function accept(i) {
                    const o = offer, it = o.items[i === undefined ? o.at : i];
                    showOffer(null);
                    editor.setSelectionRange(o.from, o.to);
                    insert(it.text);
                  }
                  editor.addEventListener("blur", () => showOffer(null));
                  editorBox.addEventListener("scroll", () => showOffer(null));

                  /** What Run sends: the selection, or the statement the caret is in, or every statement. */
                  function target(mode) {
                    const s = editor.value;
                    let a = editor.selectionStart, b = editor.selectionEnd;
                    if (b > a) {
                      while (a < b && isSpace(code(s, a))) a++;
                      while (b > a && isSpace(code(s, b - 1))) b--;
                      while (b > a && s[b - 1] === ";") b--;
                      return { s: a, e: b };
                    }
                    if (mode === "all") {
                      const list = statements(s);
                      return list.length ? { s: list[0].s, e: list[list.length - 1].e, many: list.length > 1 } : null;
                    }
                    return statementAt(s, a);
                  }
                  function renderParams() {
                    const t = current();
                    const box = $("q-params");
                    if (!t || t.kind !== "query") return;
                    const r = target("statement");
                    const n = r ? placeholders(editor.value.slice(r.s, r.e)) : 0;
                    t.params = t.params || [];
                    box.hidden = n === 0;
                    if (box.querySelectorAll("input").length === n) return;
                    const inputs = Array.from({ length: n }, (_, k) => {
                      const input = el("input", { type: "text", spellcheck: false, autocomplete: "off", value: t.params[k] ?? "", placeholder: "null" });
                      input.setAttribute("aria-label", "Parameter " + (k + 1) + ", empty for null");
                      input.addEventListener("input", () => { t.params[k] = input.value; });
                      input.addEventListener("keydown", e => { if (e.key === "Enter") { e.preventDefault(); run("statement"); } });
                      return el("label", {}, "?" + (k + 1), input);
                    });
                    box.replaceChildren(el("span", {}, n === 1 ? "This statement has a parameter:" : "This statement has " + n + " parameters:"), ...inputs);
                  }

                  // ---- Tabs: queries and tables, kept in this browser between visits.
                  const STORE = "marlin.sql.tabs";
                  const HISTORY = "marlin.console.history";
                  let tabs = [];
                  let activeId = null;
                  let nextQuery = 1;
                  let settings = null;
                  let schema = null;
                  let busy = false;
                  const current = () => tabs.find(t => t.id === activeId) || null;
                  const newId = () => "t" + Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
                  function queryTab(sql) { return { id: newId(), kind: "query", title: "Query " + nextQuery++, sql: sql || "", params: [], errorAt: null }; }
                  let saveTimer = 0;
                  function saveSoon() { clearTimeout(saveTimer); saveTimer = setTimeout(save, 400); }
                  function save() {
                    const plain = tabs.map(t => t.kind === "query" ? { id: t.id, kind: "query", title: t.title, sql: t.sql }
                      : { id: t.id, kind: "table", schema: t.schema, table: t.table, view: t.view, limit: t.limit, sort: t.sort, filters: t.filters });
                    try { localStorage.setItem(STORE, JSON.stringify({ tabs: plain, active: activeId, next: nextQuery })); } catch { /* private mode: nothing kept */ }
                  }
                  function restore() {
                    try {
                      const saved = JSON.parse(localStorage.getItem(STORE) || "null");
                      if (saved && Array.isArray(saved.tabs)) {
                        tabs = saved.tabs.filter(t => t && (t.kind === "query" || (t.kind === "table" && t.table)))
                          .map(t => t.kind === "query" ? { ...t, params: [], errorAt: null } : { ...t, offset: 0, filters: t.filters || {}, sort: t.sort || [] });
                        activeId = saved.active;
                        nextQuery = saved.next || tabs.length + 1;
                      }
                    } catch { /* start fresh */ }
                    if (!tabs.length) tabs.push(queryTab(""));
                    if (!current()) activeId = tabs[0].id;
                  }
                  const tabTitle = t => t.kind === "query" ? t.title : t.table;
                  function renderTabs() {
                    const strip = $("ws-tabs");
                    const add = el("button", { type: "button", className: "icon ws-new", title: "New query (" + MOD + "⇧K)" }, icon("plus"));
                    add.setAttribute("aria-label", "New query tab");
                    add.addEventListener("click", () => openQuery("", [], false));
                    strip.replaceChildren(...tabs.map(t => {
                      const on = t.id === activeId;
                      const b = el("button", { type: "button", id: "wst-" + t.id, tabIndex: on ? 0 : -1, title: t.kind === "table" ? t.schema + "." + t.table : t.title },
                        icon(t.kind === "query" ? "query" : "table"), el("span", { className: "nm" }, tabTitle(t)));
                      b.setAttribute("role", "tab");
                      b.setAttribute("aria-selected", String(on));
                      b.setAttribute("aria-controls", t.kind === "query" ? "ws-query" : "ws-table");
                      b.addEventListener("click", () => activate(t.id));
                      b.addEventListener("keydown", e => {
                        const at = tabs.indexOf(t);
                        const to = { ArrowRight: at + 1, ArrowLeft: at - 1, Home: 0, End: tabs.length - 1 }[e.key];
                        if (to !== undefined) { e.preventDefault(); activate(tabs[(to + tabs.length) % tabs.length].id, true); }
                        if (e.key === "Delete") { e.preventDefault(); close(t.id, true); }
                      });
                      const x = el("button", { type: "button", className: "icon x", tabIndex: -1, title: "Close" }, icon("x"));
                      x.setAttribute("aria-label", "Close " + tabTitle(t));
                      x.addEventListener("click", e => { e.stopPropagation(); close(t.id); });
                      const wrap = el("div", { className: "ws-tab" + (on ? " on" : "") }, b, x);
                      wrap.setAttribute("role", "presentation");
                      return wrap;
                    }), add);
                    strip.querySelector(".ws-tab.on")?.scrollIntoView({ block: "nearest", inline: "nearest" });
                  }
                  function stash() {
                    const t = current();
                    if (t && t.kind === "query") {
                      t.sql = editor.value;
                      t.caret = [editor.selectionStart, editor.selectionEnd];
                      t.scroll = [editorBox.scrollTop, editorBox.scrollLeft];
                    }
                  }
                  function activate(id, focusTab) {
                    if (id !== activeId) stash();
                    activeId = id;
                    const t = current();
                    renderTabs();
                    $("ws-query").hidden = t.kind !== "query";
                    $("ws-table").hidden = t.kind !== "table";
                    $("ws-query").setAttribute("aria-labelledby", "wst-" + t.id);
                    $("ws-table").setAttribute("aria-labelledby", "wst-" + t.id);
                    if (t.kind === "query") showQuery(t); else showTable(t);
                    markTree();
                    if (focusTab) $("wst-" + id).focus();
                    save();
                  }
                  function close(id, focusTab) {
                    const at = tabs.findIndex(t => t.id === id);
                    if (at < 0) return;
                    tabs.splice(at, 1);
                    if (!tabs.length) tabs.push(queryTab(""));
                    if (activeId === id) { activeId = null; activate(tabs[Math.min(at, tabs.length - 1)].id, focusTab); } else { renderTabs(); save(); }
                  }
                  function showQuery(t) {
                    editor.value = t.sql || "";
                    paint();
                    const [a, b] = t.caret || [editor.value.length, editor.value.length];
                    editor.setSelectionRange(a, b);
                    const [top, left] = t.scroll || [0, 0];
                    editorBox.scrollTop = top;
                    editorBox.scrollLeft = left;
                    $("q-params").replaceChildren();
                    renderParams();
                    showResult(t);
                  }

                  // ---- Running SQL.
                  let tick = 0;
                  function setBusy(on) {
                    busy = on;
                    ["q-run", "q-all", "q-explain"].forEach(id => $(id).setAttribute("aria-disabled", String(on)));
                    $("q-cancel").hidden = !on;
                  }
                  function cancel() {
                    fetch("/_marlin/api/data/cancel", { method: "POST", headers: HEADERS }).catch(() => {});
                    status("Asked Postgres to stop the query…", false);
                  }
                  function remember(sql) {
                    const list = [sql, ...recent().filter(s => s !== sql)].slice(0, 50);
                    try { localStorage.setItem(HISTORY, JSON.stringify(list)); } catch { /* private mode: no history */ }
                    renderHistory();
                  }
                  const recent = () => { try { return JSON.parse(localStorage.getItem(HISTORY) || "[]"); } catch { return []; } };
                  function run(mode) {
                    const t = current();
                    if (busy || !t || t.kind !== "query") return;
                    const range = target(mode);
                    if (!range) { status("Type a statement first.", true); editor.focus(); return; }
                    const sql = editor.value.slice(range.s, range.e);
                    const n = placeholders(sql);
                    if (n && mode === "all" && range.many) { status("Run the statements with ? one at a time: each takes its own values.", true); return; }
                    const params = n ? Array.from({ length: n }, (_, k) => { const v = (t.params || [])[k]; return v === undefined || v === "" ? null : v; }) : [];
                    t.errorAt = null;
                    paint();
                    setBusy(true);
                    remember(sql);
                    const started = performance.now();
                    t.result = { running: true, explain: mode === "explain" };
                    showResult(t);
                    clearInterval(tick);
                    tick = setInterval(() => {
                      const box = document.querySelector("#r-head .running");
                      if (box) box.textContent = (mode === "explain" ? "Explaining… " : "Running… ") + ((performance.now() - started) / 1000).toFixed(1) + " s";
                    }, 100);
                    const lines = editor.value.slice(0, range.s).split("\\n").length;
                    const last = lines + sql.split("\\n").length - 1;
                    call("/_marlin/api/data/query", { sql, params, explain: mode === "explain", plan: "json" })
                      .then(r => {
                        t.result = { ...r, explain: mode === "explain", at: range.s, lines: lines === last ? "line " + lines : "lines " + lines + "–" + last, pick: null };
                        if (r.error && r.position) t.errorAt = range.s + r.position - 1;
                        pending(r.pending);
                        if (r.pending && !r.error && mode !== "explain" && isWrite(sql)) logChange(t.title, sql);
                      })
                      .catch(e => { t.result = { failed: e.message }; })
                      .finally(() => {
                        clearInterval(tick);
                        setBusy(false);
                        if (current() === t) { paint(); showResult(t); }
                      });
                  }
                  $("q-run").addEventListener("click", () => run("statement"));
                  $("q-all").addEventListener("click", () => run("all"));
                  $("q-explain").addEventListener("click", () => run("explain"));
                  $("q-cancel").addEventListener("click", cancel);
                  const isPlan = r => r.columns && r.columns.length === 1 && r.columns[0].name === "QUERY PLAN";
                  function showResult(t) {
                    const head = $("r-head"), body = $("r-body");
                    const r = t.result;
                    if (!r) {
                      head.replaceChildren(el("span", { className: "r-sum" }, "No results yet"));
                      body.replaceChildren(el("div", { className: "r-quiet" },
                        el("p", {}, "Run a statement to see its rows here."),
                        el("div", { className: "keys" },
                          el("span", {}, el("kbd", {}, MOD + "↵"), " runs the statement at the caret"),
                          el("span", {}, el("kbd", {}, (MAC ? "⌥⌘" : "Ctrl+Alt+") + "↵"), " runs them all"),
                          el("span", {}, el("kbd", {}, (MAC ? "⇧⌘" : "Ctrl+Shift+") + "↵"), " explains it"))));
                      return;
                    }
                    if (r.running) {
                      head.replaceChildren(el("span", { className: "r-sum running" }, r.explain ? "Explaining…" : "Running…"),
                        el("span", { className: "r-sum" }, "Esc or Cancel stops it"));
                      return;
                    }
                    if (r.failed) {
                      head.replaceChildren(el("span", { className: "r-sum error" }, "Couldn't run it"));
                      body.replaceChildren(el("div", { className: "r-error" }, el("p", { className: "msg", role: "alert" }, r.failed + ". Is the app still running?")));
                      return;
                    }
                    if (r.error) {
                      head.replaceChildren(el("span", { className: "r-sum error" }, (r.explain ? "Couldn't explain it" : "Postgres refused it") + " · " + ms(r.ms)));
                      const facts = el("dl");
                      const fact = (label, value) => { if (value) facts.append(el("dt", {}, label), el("dd", {}, value)); };
                      if (t.errorAt !== null) {
                        const before = editor.value.slice(0, t.errorAt);
                        const line = before.split("\\n").length, col = t.errorAt - before.lastIndexOf("\\n");
                        const go = el("button", { type: "button", className: "link" }, "Line " + line + ", column " + col);
                        go.addEventListener("click", () => { editor.focus(); editor.setSelectionRange(t.errorAt, t.errorAt); revealCaret(); });
                        fact("Where", go);
                      }
                      fact("Detail", r.detail);
                      fact("Hint", r.hint);
                      fact("Context", r.where);
                      fact("SQLSTATE", r.sqlState ? el("code", {}, r.sqlState) : null);
                      body.replaceChildren(el("div", { className: "r-error" }, el("p", { className: "msg", role: "alert" }, r.error), facts,
                        r.note ? el("p", { className: "r-note" }, r.note) : null));
                      return;
                    }
                    const results = r.results || [];
                    const notices = r.notices || [];
                    const views = results.map((x, k) => ({ label: results.length > 1 ? "Result " + (k + 1) : "Result", result: x }));
                    if (notices.length) views.push({ label: "Messages (" + notices.length + ")", notices });
                    if (r.pick === null || r.pick >= views.length) {
                      const rows = results.findIndex(x => x.columns);
                      r.pick = rows >= 0 ? rows : 0;
                    }
                    const view = views[r.pick];
                    const parts = [];
                    if (views.length > 1) {
                      const strip = el("div", { className: "r-tabs" });
                      strip.setAttribute("role", "tablist");
                      strip.setAttribute("aria-label", "Results");
                      views.forEach((v, k) => {
                        const b = el("button", { type: "button", tabIndex: k === r.pick ? 0 : -1 }, v.label);
                        b.setAttribute("role", "tab");
                        b.setAttribute("aria-selected", String(k === r.pick));
                        b.addEventListener("click", () => { r.pick = k; showResult(t); });
                        b.addEventListener("keydown", e => {
                          const to = { ArrowRight: k + 1, ArrowLeft: k - 1 }[e.key];
                          if (to !== undefined) { r.pick = (to + views.length) % views.length; showResult(t); $("r-head").querySelector("[aria-selected=true]").focus(); }
                        });
                        strip.append(b);
                      });
                      parts.push(strip);
                    }
                    const x = view && view.result;
                    let summary = (r.explain ? "Explained" : "Ran " + r.lines) + " in " + ms(r.ms);
                    if (x && x.columns && !isPlan(x)) {
                      const shownRows = x.rows.length;
                      summary = (x.more ? shownRows.toLocaleString() + " of " + (x.moreCounted ? "" : "more than ") + (shownRows + x.more).toLocaleString() + " rows" : plural(shownRows, "row"))
                        + " · " + ms(r.ms) + " · " + r.lines;
                    } else if (x && x.updated !== undefined) {
                      summary = plural(x.updated, "row") + " changed · " + ms(r.ms) + " · " + r.lines;
                    }
                    parts.push(el("span", { className: "r-sum" }, summary + (r.note ? " · " + r.note : "")));
                    parts.push(el("span", { className: "grow" }));
                    const plan = x ? planJson(x) : null;
                    if (plan) {
                      r.planView = r.planView || "tree";
                      const seg = el("div", { className: "seg" });
                      seg.setAttribute("role", "tablist");
                      seg.setAttribute("aria-label", "Plan view");
                      [["tree", "Tree"], ["text", "Text"]].forEach(([v, label]) => {
                        const b = el("button", { type: "button", tabIndex: r.planView === v ? 0 : -1 }, label);
                        b.setAttribute("role", "tab");
                        b.setAttribute("aria-selected", String(r.planView === v));
                        b.addEventListener("click", () => { r.planView = v; showResult(t); });
                        b.addEventListener("keydown", e => { if (e.key === "ArrowRight" || e.key === "ArrowLeft") { r.planView = r.planView === "tree" ? "text" : "tree"; showResult(t); $("r-head").querySelector(".seg [aria-selected=true]").focus(); } });
                        seg.append(b);
                      });
                      const copyPlan = el("button", { type: "button", className: "sm" }, icon("copy"), "Copy plan");
                      copyPlan.addEventListener("click", () => copy(planText(plan[0]), "Copied the plan as text."));
                      parts.push(seg, copyPlan);
                    }
                    if (x && x.columns && x.columns.length && !isPlan(x)) parts.push(copyButton(() => ({ columns: x.columns, rows: x.sorted || x.rows, table: guessTable(editor.value.slice(r.at)) })));
                    head.replaceChildren(...parts);
                    if (view && view.notices) { body.replaceChildren(el("ul", { className: "r-msgs" }, ...view.notices.map(m => el("li", {}, m)))); return; }
                    if (!x) { body.replaceChildren(el("div", { className: "r-changed" }, "Done: the statement returned nothing.")); return; }
                    if (plan) { body.replaceChildren(r.planView === "text" ? el("pre", { className: "r-plan" }, planText(plan[0])) : planTree(plan[0])); return; }
                    if (isPlan(x)) { body.replaceChildren(el("pre", { className: "r-plan" }, x.rows.map(row => row[0]).join("\\n"))); return; }
                    if (x.updated !== undefined) { body.replaceChildren(el("div", { className: "r-changed" }, plural(x.updated, "row") + " changed." + (r.pending ? " Commit or roll back above." : ""))); return; }
                    if (!x.columns.length) { body.replaceChildren(el("div", { className: "r-changed" }, "Done.")); return; }
                    const grid = makeGrid({ columns: x.columns, rows: x.rows, first: 1, label: "Result, " + summary, table: guessTable(editor.value.slice(r.at)),
                      sort: x.sort || null, onSort: sort => { x.sort = sort; x.sorted = sortRows(x.rows, x.columns, sort); grid.update(x.sorted, 1); grid.setSort(sort); } });
                    if (x.sorted) grid.update(x.sorted, 1);
                    body.replaceChildren(...[grid.node, x.more ? el("p", { className: "r-cap" }, "The console sends the first " + x.rows.length.toLocaleString()
                      + " rows. Add a limit or a where clause, or raise marlin.dev.console.max-rows.") : null].filter(c => c));
                  }
                  // ---- Plans: Postgres' JSON plan as a tree, each step with its own time; or as psql prints it.
                  function planJson(x) {
                    if (!isPlan(x) || x.rows.length !== 1 || typeof x.rows[0][0] !== "string" || !x.rows[0][0].startsWith("[")) return null;
                    try { return JSON.parse(x.rows[0][0]); } catch { return null; }
                  }
                  const stepTotal = n => (n["Actual Total Time"] || 0) * (n["Actual Loops"] || 0);
                  const stepSelf = n => Math.max(0, stepTotal(n) - (n.Plans || []).reduce((a, c) => a + stepTotal(c), 0));
                  function stepName(n) {
                    let name = n["Node Type"];
                    const join = n["Join Type"];
                    if (join && join !== "Inner") name = name.endsWith(" Join") ? name.slice(0, -5) + " " + join + " Join" : name + " " + join + " Join";
                    if (n["Strategy"] && n["Node Type"] === "Aggregate" && n["Strategy"] !== "Plain") name = { Hashed: "HashAggregate", Sorted: "GroupAggregate", Mixed: "MixedAggregate" }[n["Strategy"]] || name;
                    if (n["Index Name"]) name += (n["Node Type"] === "Bitmap Index Scan" ? " on " : " using ") + n["Index Name"];
                    if (n["Relation Name"]) name += " on " + n["Relation Name"] + (n["Alias"] && n["Alias"] !== n["Relation Name"] ? " " + n["Alias"] : "");
                    else if (n["CTE Name"]) name += " on " + n["CTE Name"];
                    return name;
                  }
                  const DETAILS = ["Index Cond", "Recheck Cond", "Hash Cond", "Merge Cond", "Join Filter", "Filter", "Sort Key", "Group Key", "Sort Method"];
                  function stepDetails(n) {
                    const out = DETAILS.filter(k => n[k] !== undefined).map(k => k + ": " + (Array.isArray(n[k]) ? n[k].join(", ") : n[k]));
                    if (n["Rows Removed by Filter"]) out.push("Rows Removed by Filter: " + n["Rows Removed by Filter"].toLocaleString());
                    if (n["Shared Hit Blocks"] || n["Shared Read Blocks"]) out.push("Buffers: shared hit=" + (n["Shared Hit Blocks"] || 0) + (n["Shared Read Blocks"] ? " read=" + n["Shared Read Blocks"] : ""));
                    return out;
                  }
                  function planText(top) {
                    const analyzed = top.Plan["Actual Total Time"] !== undefined;
                    const lines = [];
                    const walk = (n, depth) => {
                      const pad = depth ? " ".repeat(depth * 6 - 4) : "";
                      let line = pad + (depth ? "->  " : "") + stepName(n) + "  (cost=" + n["Startup Cost"].toFixed(2) + ".." + n["Total Cost"].toFixed(2) + " rows=" + n["Plan Rows"] + " width=" + n["Plan Width"] + ")";
                      if (analyzed) line += n["Actual Loops"] ? " (actual time=" + n["Actual Startup Time"].toFixed(3) + ".." + n["Actual Total Time"].toFixed(3) + " rows=" + n["Actual Rows"] + " loops=" + n["Actual Loops"] + ")" : " (never executed)";
                      lines.push(line);
                      stepDetails(n).forEach(d => lines.push(pad + (depth ? "      " : "  ") + d));
                      (n.Plans || []).forEach(c => walk(c, depth + 1));
                    };
                    walk(top.Plan, 0);
                    if (top["Planning Time"] !== undefined) lines.push("Planning Time: " + top["Planning Time"].toFixed(3) + " ms");
                    if (top["Execution Time"] !== undefined) lines.push("Execution Time: " + top["Execution Time"].toFixed(3) + " ms");
                    return lines.join("\\n");
                  }
                  function planTree(top) {
                    const root = top.Plan;
                    const analyzed = root["Actual Total Time"] !== undefined;
                    const all = [];
                    const collect = n => { all.push(n); (n.Plans || []).forEach(collect); };
                    collect(root);
                    const slowest = analyzed && all.length > 1 ? all.reduce((a, b) => stepSelf(b) > stepSelf(a) ? b : a) : null;
                    const whole = top["Execution Time"] || stepTotal(root) || 1;
                    // Under a Limit, a step that stopped early returns fewer rows than planned: that's not a bad estimate.
                    const node = (n, limited) => {
                      const flags = [];
                      if (n === slowest && stepSelf(n) > 0) flags.push(el("span", { className: "pn-flag slow" }, "slowest step"));
                      if (analyzed && n["Actual Loops"]) {
                        const got = n["Actual Rows"], guess = n["Plan Rows"], f = Math.max(got, 1) / Math.max(guess, 1);
                        if (f >= 10 || (f <= 0.1 && !limited)) flags.push(el("span", { className: "pn-flag off", title: "Postgres guessed " + guess.toLocaleString() + " rows and got " + got.toLocaleString() + ". Stale statistics (run analyze) or a condition it can't estimate." },
                          "estimate off " + Math.round(f >= 1 ? f : 1 / f).toLocaleString() + "×"));
                      }
                      if (analyzed && !n["Actual Loops"]) flags.push(el("span", { className: "pn-flag" }, "never ran"));
                      const share = analyzed ? Math.min(100, stepSelf(n) / whole * 100) : 0;
                      const bar = el("span", { className: "pn-bar", title: share.toFixed(1) + "% of the time" }, el("i", { style: "width:" + Math.max(share, share > 0 ? 1 : 0) + "%" }));
                      bar.setAttribute("aria-hidden", "true");
                      const rows = analyzed ? (n["Actual Loops"] ? n["Actual Rows"].toLocaleString() + " rows" + (n["Actual Loops"] > 1 ? " × " + n["Actual Loops"].toLocaleString() + " loops" : "") + " · est. " + n["Plan Rows"].toLocaleString() : "est. " + n["Plan Rows"].toLocaleString() + " rows")
                        : "est. " + n["Plan Rows"].toLocaleString() + " rows · cost " + n["Total Cost"].toFixed(2);
                      const time = analyzed ? el("span", { className: "pn-time" }, ms(stepSelf(n)) + ((n.Plans || []).length ? " own" : "")) : null;
                      const details = stepDetails(n);
                      return el("li", { className: "pn" + (n === slowest ? " slow" : "") },
                        el("div", { className: "pn-row" }, el("span", { className: "pn-name" }, stepName(n)), ...flags, el("span", { className: "grow" }), analyzed ? bar : null, time, el("span", { className: "pn-rows" }, rows)),
                        details.length ? el("div", { className: "pn-details" }, ...details.map(d => el("div", {}, d))) : null,
                        (n.Plans || []).length ? el("ul", {}, ...n.Plans.map(c => node(c, limited || n["Node Type"] === "Limit"))) : null);
                    };
                    const facts = analyzed ? "Planning " + ms(top["Planning Time"] || 0) + " · execution " + ms(top["Execution Time"] || 0) + ". Each step shows its own time, without the steps under it."
                      : "Not run: these are Postgres' estimates. Writes are off, so a statement that changes data is only planned.";
                    return el("div", { className: "plan" }, el("p", { className: "plan-facts" }, facts), el("ul", { className: "plan-tree" }, node(root, false)));
                  }

                  const guessTable = sql => { const m = /\\bfrom\\s+((?:"[^"]+"|[\\w$]+)(?:\\.(?:"[^"]+"|[\\w$]+))?)/i.exec(sql || ""); return m ? m[1] : "my_table"; };
            """;

    /** The results grid: sorting, resizing, the selected cell, copying and the cell inspector. */
    static final String SCRIPT_GRID = """
                  const NUMERIC = /^(int[248]?|integer|smallint|bigint|float[48]|real|double precision|numeric|decimal|money|oid|serial\\d?|bigserial|smallserial)\\b/;
                  function sortRows(rows, columns, sort) {
                    if (!sort) return null;
                    const k = columns.findIndex(c => c.name === sort.column);
                    const numeric = NUMERIC.test(columns[k].type || "");
                    const sign = sort.desc ? -1 : 1;
                    return rows.slice().sort((a, b) => {
                      const x = a[k], y = b[k];
                      if (x === null || y === null) return x === y ? 0 : x === null ? 1 : -1;
                      if (numeric || (typeof x === "number" && typeof y === "number")) return (Number(x) - Number(y)) * sign;
                      return String(x).localeCompare(String(y), undefined, { numeric: true }) * sign;
                    });
                  }

                  // ---- The grid: sticky header with each column's type, row numbers, a selected cell, copying and an inspector.
                  let gridSeq = 0;
                  function widthOf(column, rows, k) {
                    let chars = Math.max(column.name.length + 2, (column.type || "").length);
                    for (let r = 0; r < Math.min(rows.length, 60); r++) {
                      const v = rows[r][k];
                      chars = Math.max(chars, v === null ? 4 : Math.min(String(v).length, 48));
                    }
                    return Math.round(Math.min(Math.max(chars * 7.3 + 26, 72), 380));
                  }
                  function display(v) {
                    if (v === null) return "NULL";
                    return typeof v === "string" ? v.replace(/\\s*\\n\\s*/g, " ⏎ ") : String(v);
                  }
                  /**
                   * A grid of rows: opts has columns, rows, first (the first row's number), label, table (for
                   * insert statements), sort and onSort; filters and onFilter add a filter row; keys marks key columns.
                   * With canEdit (a reason a cell can't change, or null) and onEdit (returns a promise), cells edit in
                   * place; onDelete removes the selected row; marked says which rows to flag as changed.
                   */
                  function makeGrid(opts) {
                    const id = "g" + ++gridSeq;
                    const columns = opts.columns;
                    let rows = opts.rows;
                    let first = opts.first;
                    let active = null;
                    let sort = opts.sort || null;
                    const widths = columns.map((c, k) => widthOf(c, rows, k));
                    const cols = el("colgroup", {}, el("col", { style: "width:56px" }), ...widths.map(w => el("col", { style: "width:" + w + "px" })));
                    const table = el("table", { className: "g", tabIndex: 0 });
                    table.setAttribute("role", "grid");
                    table.setAttribute("aria-label", opts.label || "Rows");
                    table.setAttribute("aria-colcount", String(columns.length + 1));
                    const fit = () => { table.style.width = (56 + widths.reduce((a, b) => a + b, 0)) + "px"; };
                    fit();
                    const numeric = columns.map(c => NUMERIC.test(c.type || ""));
                    const rn = el("th", { className: "rn", scope: "col" }, el("span", { className: "sr" }, "Row"));
                    const heads = columns.map((c, k) => {
                      const key = opts.keys && opts.keys.includes(c.name);
                      const button = el("button", { type: "button", className: "h", tabIndex: -1, title: c.name + " · " + c.type + (opts.onSort ? " · click to sort" : "") },
                        el("span", { className: "name" }, key ? icon("key") : null, c.name), el("small", {}, c.type || ""), el("span", { className: "arrow" }));
                      if (opts.onSort) button.addEventListener("click", () => cycleSort(k));
                      else button.style.cursor = "default";
                      const grip = el("span", { className: "rz" });
                      grip.addEventListener("pointerdown", e => {
                        e.preventDefault();
                        e.stopPropagation();
                        grip.setPointerCapture(e.pointerId);
                        grip.classList.add("drag");
                        const startX = e.clientX, startW = widths[k];
                        const move = m => { widths[k] = Math.max(48, Math.round(startW + m.clientX - startX)); cols.children[k + 1].style.width = widths[k] + "px"; fit(); };
                        const up = () => { grip.classList.remove("drag"); grip.removeEventListener("pointermove", move); grip.removeEventListener("pointerup", up); };
                        grip.addEventListener("pointermove", move);
                        grip.addEventListener("pointerup", up);
                      });
                      grip.addEventListener("dblclick", () => { widths[k] = widthOf(c, rows, k) + 40; cols.children[k + 1].style.width = widths[k] + "px"; fit(); });
                      return el("th", { scope: "col" }, button, grip);
                    });
                    const thead = el("thead", {}, el("tr", {}, rn, ...heads));
                    if (opts.filters) {
                      const inputs = columns.map(c => {
                        const value = opts.filters[c.name] || "";
                        const input = el("input", { type: "text", value, spellcheck: false, autocomplete: "off", placeholder: NUMERIC.test(c.type || "") ? "=, >, <" : "contains", className: value ? "set" : "" });
                        input.setAttribute("aria-label", "Filter " + c.name + ". Text: contains; = exact; > < >= <= for ranges; null or !null.");
                        let timer = 0;
                        input.addEventListener("input", () => { input.classList.toggle("set", !!input.value.trim()); clearTimeout(timer); timer = setTimeout(() => opts.onFilter(c.name, input.value), 450); });
                        input.addEventListener("keydown", e => {
                          if (e.key === "Enter") { clearTimeout(timer); opts.onFilter(c.name, input.value); }
                          if (e.key === "Escape" && input.value) { input.value = ""; input.classList.remove("set"); clearTimeout(timer); opts.onFilter(c.name, ""); }
                        });
                        return el("td", {}, input);
                      });
                      thead.append(el("tr", { className: "g-filters" }, el("th", { className: "rn", scope: "row" }, el("span", { className: "sr" }, "Filters")), ...inputs));
                    }
                    const tbody = el("tbody");
                    table.append(cols, thead, tbody);
                    function cellClass(v, k) {
                      if (v === null) return "null";
                      if (typeof v === "boolean") return "b";
                      return numeric[k] || typeof v === "number" ? "n" : "";
                    }
                    function fill() {
                      const frag = document.createDocumentFragment();
                      rows.forEach((row, r) => {
                        const tr = document.createElement("tr");
                        if (opts.marked && opts.marked(row)) tr.className = "changed";
                        const th = document.createElement("th");
                        th.className = "rn";
                        th.scope = "row";
                        th.textContent = String(first + r);
                        tr.append(th);
                        row.forEach((v, k) => {
                          const td = document.createElement("td");
                          const cls = cellClass(v, k);
                          if (cls) td.className = cls;
                          td.textContent = display(v);
                          tr.append(td);
                        });
                        frag.append(tr);
                      });
                      tbody.replaceChildren(frag);
                      table.setAttribute("aria-rowcount", String(rows.length + 1));
                      active = null;
                      table.removeAttribute("aria-activedescendant");
                    }
                    function setSort(next) {
                      sort = next;
                      heads.forEach((th, k) => {
                        const on = sort && sort.column === columns[k].name;
                        th.setAttribute("aria-sort", on ? (sort.desc ? "descending" : "ascending") : "none");
                        th.querySelector(".arrow").textContent = on ? (sort.desc ? "▼" : "▲") : "";
                      });
                    }
                    function cycleSort(k) {
                      const name = columns[k].name;
                      const next = !sort || sort.column !== name ? { column: name, desc: false } : !sort.desc ? { column: name, desc: true } : null;
                      opts.onSort(next);
                    }
                    const cellAt = (r, k) => r < 0 ? heads[k] : tbody.rows[r] && tbody.rows[r].cells[k + 1];
                    function select(r, k) {
                      if (!rows.length && r >= 0) r = -1;
                      r = Math.max(-1, Math.min(rows.length - 1, r));
                      k = Math.max(0, Math.min(columns.length - 1, k));
                      if (active) {
                        const old = cellAt(active.r, active.k);
                        if (old) { old.classList.remove("on"); old.removeAttribute("id"); }
                      }
                      active = { r, k };
                      const td = cellAt(r, k);
                      td.classList.add("on");
                      td.id = id + "-on";
                      table.setAttribute("aria-activedescendant", td.id);
                      td.scrollIntoView({ block: "nearest", inline: "nearest" });
                    }
                    const valueAt = (r, k) => rows[r][k];
                    const where = r => "row " + (first + r);
                    const long = (v, c) => v !== null && (/^jsonb?$|^xml$/.test(c.type || "") || String(v).length > 120 || String(v).includes("\\n"));
                    let editing = false;
                    /** Edits a cell: in place, or in the inspector for long text and JSON. A reason it can't goes to the status bar. */
                    function edit(r, k, typed) {
                      if (!opts.onEdit || r < 0) return false;
                      const reason = opts.canEdit(r, k);
                      if (reason) { status(reason, true); return true; }
                      const column = columns[k], v = valueAt(r, k);
                      const save = value => opts.onEdit(r, k, value).finally(() => { editing = false; fill(); select(r, k); table.focus({ preventScroll: true }); });
                      if (long(v, column) && typed === undefined) {
                        inspect(column, v, where(r), { nullable: opts.nullable ? opts.nullable(k) : true, save });
                        return true;
                      }
                      const td = cellAt(r, k);
                      editing = true;
                      td.classList.add("editing");
                      const input = el("input", { type: "text", value: typed !== undefined ? typed : v === null ? "" : String(v), spellcheck: false, autocomplete: "off" });
                      input.setAttribute("aria-label", "New value for " + column.name + ", " + where(r) + (v === null ? ", now NULL" : "") + ". Enter saves, Escape cancels.");
                      const nullable = opts.nullable ? opts.nullable(k) : true;
                      const toNull = nullable ? el("button", { type: "button", className: "g-null", tabIndex: -1, title: "Set to NULL" }, "NULL") : null;
                      td.replaceChildren(...[input, toNull].filter(x => x));
                      input.focus();
                      if (typed === undefined) input.select(); else input.setSelectionRange(input.value.length, input.value.length);
                      let done = false;
                      const finish = (keep, value, next) => {
                        if (done) return;
                        done = true;
                        const same = value === (v === null ? null : String(v)) || (v === null && value === "");
                        if (!keep || same) {
                          editing = false;
                          fill();
                          select(r, next ? k + 1 : k);
                          table.focus({ preventScroll: true });
                          return;
                        }
                        input.disabled = true;
                        td.classList.add("saving");
                        save(value).then(() => { if (next) select(r, k + 1); });
                      };
                      input.addEventListener("keydown", e => {
                        e.stopPropagation();
                        if (e.key === "Enter") { e.preventDefault(); finish(true, input.value); }
                        if (e.key === "Escape") { e.preventDefault(); finish(false); }
                        if (e.key === "Tab" && !e.shiftKey) { e.preventDefault(); finish(true, input.value, true); }
                      });
                      input.addEventListener("blur", () => setTimeout(() => finish(true, input.value), 0));
                      if (toNull) {
                        toNull.addEventListener("mousedown", e => e.preventDefault());
                        toNull.addEventListener("click", () => finish(true, null));
                      }
                      return true;
                    }
                    tbody.addEventListener("click", e => {
                      const td = e.target.closest("td");
                      if (!td || td.classList.contains("editing")) return;
                      select(td.parentElement.sectionRowIndex, td.cellIndex - 1);
                      table.focus({ preventScroll: true });
                    });
                    tbody.addEventListener("dblclick", e => {
                      const td = e.target.closest("td");
                      if (!td || td.classList.contains("editing")) return;
                      const r = td.parentElement.sectionRowIndex, k = td.cellIndex - 1;
                      if (!(opts.onEdit && !opts.canEdit(r, k) && edit(r, k))) inspect(columns[k], valueAt(r, k), where(r));
                    });
                    table.addEventListener("focus", () => { if (!active && (rows.length || columns.length)) select(rows.length ? 0 : -1, 0); });
                    table.addEventListener("keydown", e => {
                      if (!active || e.target !== table || editing) return;
                      const page = Math.max(1, Math.floor((table.parentElement.clientHeight - 80) / 28));
                      const mod = e.metaKey || e.ctrlKey;
                      const moves = { ArrowDown: [1, 0], ArrowUp: [-1, 0], ArrowRight: [0, 1], ArrowLeft: [0, -1], PageDown: [page, 0], PageUp: [-page, 0] };
                      if (moves[e.key]) { e.preventDefault(); select(active.r + moves[e.key][0], active.k + moves[e.key][1]); return; }
                      if (e.key === "Home") { e.preventDefault(); select(mod ? 0 : active.r, 0); return; }
                      if (e.key === "End") { e.preventDefault(); select(mod ? rows.length - 1 : active.r, columns.length - 1); return; }
                      if ((e.key === "Enter" || e.key === " ") && active.r < 0) { e.preventDefault(); if (opts.onSort) cycleSort(active.k); return; }
                      if ((e.key === "Enter" || e.key === "F2") && active.r >= 0) {
                        e.preventDefault();
                        if (!(opts.onEdit && edit(active.r, active.k))) inspect(columns[active.k], valueAt(active.r, active.k), where(active.r));
                        return;
                      }
                      if (e.key === " " && active.r >= 0) { e.preventDefault(); inspect(columns[active.k], valueAt(active.r, active.k), where(active.r)); return; }
                      if ((e.key === "Delete" || (e.key === "Backspace" && mod)) && active.r >= 0 && opts.onDelete) { e.preventDefault(); opts.onDelete(active.r); return; }
                      if (opts.onEdit && active.r >= 0 && e.key.length === 1 && !mod && !e.altKey && !opts.canEdit(active.r, active.k)) { e.preventDefault(); edit(active.r, active.k, e.key); return; }
                      if (mod && e.key.toLowerCase() === "c" && active.r >= 0 && !String(window.getSelection())) {
                        e.preventDefault();
                        const v = valueAt(active.r, active.k);
                        copy(v === null ? "" : String(v), "Copied the " + columns[active.k].name + " value.");
                      }
                    });
                    fill();
                    setSort(sort);
                    return {
                      node: table,
                      update(next, start, keep) {
                        const at = active;
                        rows = next;
                        first = start;
                        fill();
                        if (keep && at && rows.length) select(Math.min(at.r, rows.length - 1), at.k);
                      },
                      selected: () => active && active.r >= 0 ? active.r : null,
                      setSort
                    };
                  }
                  function copy(text, done) {
                    const fallback = () => {
                      const area = el("textarea", { value: text });
                      area.style.cssText = "position:fixed;opacity:0";
                      document.body.append(area);
                      area.select();
                      const ok = document.execCommand("copy");
                      area.remove();
                      return ok;
                    };
                    (navigator.clipboard ? navigator.clipboard.writeText(text).then(() => true, fallback) : Promise.resolve(fallback()))
                      .then(ok => status(ok ? done : "Couldn't copy: the browser refused.", !ok));
                  }
                  const quoteName = n => /^[a-z_][a-z0-9_$]*$/.test(n) && !KEYWORDS.has(n) ? n : '"' + n.replace(/"/g, '""') + '"';
                  function as(format, columns, rows, table) {
                    if (format === "json") return JSON.stringify(rows.map(r => Object.fromEntries(columns.map((c, k) => [c.name, r[k]]))), null, 2);
                    if (format === "insert") {
                      const literal = v => v === null ? "null" : typeof v === "number" || typeof v === "boolean" ? String(v) : "'" + String(v).replace(/'/g, "''") + "'";
                      const names = columns.map(c => quoteName(c.name)).join(", ");
                      return rows.map(r => "insert into " + table + " (" + names + ") values (" + r.map(literal).join(", ") + ");").join("\\n");
                    }
                    const sep = format === "tsv" ? "\\t" : ",";
                    const field = v => {
                      if (v === null) return "";
                      const s = String(v);
                      if (format === "tsv") return s.replace(/[\\t\\n\\r]+/g, " ");
                      return /[",\\n\\r]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s;
                    };
                    return [columns.map(c => field(c.name)).join(sep), ...rows.map(r => r.map(field).join(sep))].join("\\n");
                  }
                  const menu = $("ws-menu");
                  let menuFor = null;
                  function closeMenu(focusBack) {
                    if (menu.hidden) return;
                    menu.hidden = true;
                    if (menuFor) { menuFor.button.setAttribute("aria-expanded", "false"); if (focusBack) menuFor.button.focus(); }
                    menuFor = null;
                  }
                  function copyButton(source) {
                    const button = el("button", { type: "button", className: "sm" }, icon("copy"), "Copy as…");
                    button.setAttribute("aria-haspopup", "menu");
                    button.setAttribute("aria-expanded", "false");
                    button.addEventListener("click", () => {
                      if (!menu.hidden && menuFor && menuFor.button === button) { closeMenu(true); return; }
                      menuFor = { button, source };
                      const box = button.getBoundingClientRect();
                      menu.hidden = false;
                      menu.style.top = Math.round(box.bottom + 4) + "px";
                      menu.style.left = Math.round(Math.max(8, Math.min(box.right - menu.offsetWidth, innerWidth - menu.offsetWidth - 8))) + "px";
                      button.setAttribute("aria-expanded", "true");
                      menu.querySelector("[role=menuitem]").focus();
                    });
                    return button;
                  }
                  menu.addEventListener("click", e => {
                    const item = e.target.closest("[role=menuitem]");
                    if (!item || !menuFor) return;
                    const { columns, rows, table } = menuFor.source();
                    copy(as(item.dataset.as, columns, rows, table), "Copied " + plural(rows.length, "row") + " as " + item.textContent.split(" (")[0] + ".");
                    closeMenu(true);
                  });
                  menu.addEventListener("keydown", e => {
                    const items = [...menu.querySelectorAll("[role=menuitem]")];
                    const at = items.indexOf(document.activeElement);
                    const to = { ArrowDown: at + 1, ArrowUp: at - 1, Home: 0, End: items.length - 1 }[e.key];
                    if (to !== undefined) { e.preventDefault(); items[(to + items.length) % items.length].focus(); }
                    if (e.key === "Escape" || e.key === "Tab") { e.preventDefault(); closeMenu(true); }
                    if ((e.key === "Enter" || e.key === " ") && at >= 0) { e.preventDefault(); items[at].click(); }
                  });
                  document.addEventListener("pointerdown", e => { if (!menu.hidden && !menu.contains(e.target) && !(menuFor && menuFor.button.contains(e.target))) closeMenu(false); });
                  const dialog = $("ws-cell");
                  let inspected = "";
                  let saving = null;
                  /** Shows a value in full; with edit (nullable, save), it can be changed too. */
                  function inspect(column, value, where, edit) {
                    let text = value === null ? "NULL" : String(value);
                    inspected = value === null ? "" : text;
                    const cut = /… \\((\\d+) (characters|bytes)\\)$/.exec(text);
                    if (!cut && value !== null && /^jsonb?$/.test(column.type)) { try { text = JSON.stringify(JSON.parse(text), null, 2); } catch { /* shown as it came */ } }
                    $("ws-cell-title").textContent = column.name;
                    $("ws-cell-sub").textContent = column.type + " · " + where + (value === null ? "" : " · " + plural(String(value).length, "character"));
                    $("ws-cell-value").textContent = text;
                    $("ws-cell-note").textContent = cut ? (cut[2] === "bytes" ? "The console sends the first 32 bytes of a bytea value; this one has " + Number(cut[1]).toLocaleString() + "."
                      : "The console sends the first 2,000 characters of a value; this one has " + Number(cut[1]).toLocaleString() + ". Select it with substring() to see the rest.") : "";
                    saving = edit || null;
                    const area = $("ws-cell-edit"), none = $("ws-cell-null");
                    $("ws-cell-value").hidden = !!edit;
                    area.hidden = !edit;
                    $("ws-cell-save").hidden = !edit;
                    $("ws-cell-null-label").hidden = !(edit && edit.nullable);
                    if (edit) {
                      area.value = value === null ? "" : text;
                      none.checked = value === null;
                      area.disabled = none.checked;
                      $("ws-cell-note").textContent = "Saved in the open transaction; Commit makes it stick. " + (MOD + "↵ saves.");
                    }
                    dialog.showModal();
                    if (edit) area.focus();
                  }
                  function saveCell() {
                    if (!saving) return;
                    const edit = saving;
                    saving = null;
                    const value = $("ws-cell-null").checked ? null : $("ws-cell-edit").value;
                    dialog.close();
                    edit.save(value);
                  }
                  $("ws-cell-null").addEventListener("change", e => { $("ws-cell-edit").disabled = e.target.checked; });
                  $("ws-cell-save").addEventListener("click", saveCell);
                  $("ws-cell-edit").addEventListener("keydown", e => { if (e.key === "Enter" && (e.metaKey || e.ctrlKey)) { e.preventDefault(); saveCell(); } });
                  dialog.addEventListener("close", () => { saving = null; });
                  $("ws-cell-close").append(icon("x"));
                  $("ws-cell-close").addEventListener("click", () => dialog.close());
                  $("ws-cell-copy").addEventListener("click", () => copy(inspected, "Copied the value."));
                  dialog.addEventListener("click", e => { if (e.target === dialog) dialog.close(); });
            """;

    /** The schema tree, table tabs (rows a page at a time, or the structure), and what the rest of the Dev UI calls. */
    static final String SCRIPT_TABLES = """
                  // ---- The schema: every schema, table and view, with columns on demand.
                  const tree = $("ws-tree");
                  const TREE = "marlin.sql.tree";
                  let open = new Set();
                  try { open = new Set(JSON.parse(localStorage.getItem(TREE) || "null") || []); } catch { /* none open */ }
                  let focusKey = null;
                  const rel = (schemaName, table) => schema && (schema.schemas.find(s => s.name === schemaName) || { tables: [] }).tables.find(t => t.name === table);
                  const entityOf = (schemaName, table) => typeof catalog !== "undefined" && catalog ? catalog.entities.find(e => e.table === table
                    || e.table === schemaName + "." + table) : null;
                  function kindIcon(kind) { return icon(kind === "view" ? "view" : kind === "materialized view" ? "matview" : "table", "k-ic"); }
                  function treeItem(o) {
                    const item = el("div", { className: "ti" + (o.column ? " col" : ""), tabIndex: -1, title: o.title || "" });
                    item.setAttribute("role", "treeitem");
                    item.setAttribute("aria-level", String(o.depth + 1));
                    item.dataset.key = o.key;
                    item.style.setProperty("--d", o.depth);
                    if (o.expandable) item.setAttribute("aria-expanded", String(o.open));
                    item.append(icon("chevron", "tw" + (o.expandable ? "" : " none")), ...o.content.filter(c => c));
                    item.addEventListener("click", e => {
                      focusKey = o.key;
                      if (o.expandable && (e.target.closest(".tw") || !o.activate)) toggle(o.key);
                      else if (o.activate) o.activate();
                    });
                    item.addEventListener("dblclick", e => { if (o.expandable && o.activate && !e.target.closest(".tw")) toggle(o.key); });
                    item.addEventListener("keydown", e => treeKeys(e, o));
                    return item;
                  }
                  const schemaOpen = name => open.has("s:" + name) || (!open.has("closed:" + name) && !!schema && name === schema.connection.schema);
                  function toggle(key) {
                    if (key.startsWith("s:")) {
                      const name = key.slice(2);
                      const was = schemaOpen(name);
                      open.delete(was ? key : "closed:" + name);
                      if (was) open.add("closed:" + name); else open.add(key);
                    } else if (open.has(key)) open.delete(key); else open.add(key);
                    try { localStorage.setItem(TREE, JSON.stringify([...open])); } catch { /* not kept */ }
                    renderTree();
                  }
                  function renderTree() {
                    if (!schema) return;
                    const q = $("ws-filter").value.trim().toLowerCase();
                    const items = [];
                    for (const s of schema.schemas) {
                      const tables = s.tables.filter(t => !q || t.name.toLowerCase().includes(q) || (s.name + "." + t.name).toLowerCase().includes(q));
                      if (q && !tables.length) continue;
                      if (!q && !s.tables.length && s.name !== schema.connection.schema) continue;
                      const sKey = "s:" + s.name;
                      const sOpen = q ? true : schemaOpen(s.name);
                      items.push(treeItem({ key: sKey, depth: 0, expandable: true, open: sOpen,
                        content: [icon("schema", "k-ic"), el("span", { className: "nm" }, s.name), el("span", { className: "ti-meta" }, String(s.tables.length))] }));
                      if (!sOpen) continue;
                      if (!tables.length) items.push(el("div", { className: "ws-empty" }, "No tables in " + s.name + " yet."));
                      for (const t of tables) {
                        const tKey = "t:" + s.name + "." + t.name;
                        const entity = entityOf(s.name, t.name);
                        const isView = t.kind === "view";
                        const meta = isView || t.estimate === null ? "" : "~" + compact(t.estimate);
                        const dot = entity ? el("span", { className: "mapped", title: "Read by the " + entity.name + " entity" }) : null;
                        const label = el("span", { className: "nm" }, t.name);
                        const sr = entity ? el("span", { className: "sr" }, ", read by the " + entity.name + " entity") : null;
                        items.push(treeItem({ key: tKey, depth: 1, expandable: t.columns.length > 0, open: open.has(tKey), title: s.name + "." + t.name + " · " + t.kind
                          + (t.estimate !== null && !isView ? " · about " + t.estimate.toLocaleString() + " rows" : "") + (t.comment ? "\\n" + t.comment : ""),
                          content: [kindIcon(t.kind), label, sr, dot, el("span", { className: "ti-meta" }, meta)], activate: () => openTable(s.name, t.name) }));
                        if (!open.has(tKey)) continue;
                        for (const c of t.columns) {
                          const pk = t.primaryKey.includes(c.name);
                          const fk = t.foreignKeys.find(f => f.columns.includes(c.name));
                          items.push(treeItem({ key: tKey + "." + c.name, depth: 2, column: true,
                            title: c.name + " " + c.type + (c.nullable ? "" : " not null") + (c.default ? " default " + c.default : "") + (fk ? " → " + fk.table + "." + fk.references.join(", ") : ""),
                            content: [pk ? icon("key", "key") : fk ? icon("link", "k-ic") : el("span", { className: "ic" }), el("span", { className: "nm" }, c.name),
                              pk ? el("span", { className: "sr" }, ", primary key") : null, fk ? el("span", { className: "sr" }, ", references " + fk.table) : null,
                              el("span", { className: "ti-meta" }, c.type)] }));
                        }
                      }
                    }
                    if (!items.length) items.push(el("p", { className: "ws-empty" }, q ? "No table matches " + q + "." : "This database has no tables yet. Run your migrations, or create one in the editor."));
                    const hadFocus = tree.contains(document.activeElement);
                    tree.replaceChildren(...items);
                    markTree(hadFocus);
                  }
                  function markTree(hadFocus) {
                    const t = current();
                    const key = t && t.kind === "table" ? "t:" + t.schema + "." + t.table : null;
                    const all = [...tree.querySelectorAll("[role=treeitem]")];
                    all.forEach(i => i.setAttribute("aria-selected", String(i.dataset.key === key)));
                    const focus = all.find(i => i.dataset.key === focusKey) || all.find(i => i.dataset.key === key) || all[0];
                    if (focus) focus.tabIndex = 0;
                    if (focus && (hadFocus || tree.contains(document.activeElement)) && document.activeElement !== focus) focus.focus();
                  }
                  function treeKeys(e, o) {
                    const items = [...tree.querySelectorAll("[role=treeitem]")];
                    const at = items.indexOf(e.currentTarget);
                    const go = k => { const next = items[Math.max(0, Math.min(items.length - 1, k))]; if (!next) return; items.forEach(i => { i.tabIndex = -1; }); next.tabIndex = 0; focusKey = next.dataset.key; next.focus(); };
                    const level = i => Number(items[i].getAttribute("aria-level"));
                    if (e.key === "ArrowDown") { e.preventDefault(); go(at + 1); }
                    else if (e.key === "ArrowUp") { e.preventDefault(); go(at - 1); }
                    else if (e.key === "Home") { e.preventDefault(); go(0); }
                    else if (e.key === "End") { e.preventDefault(); go(items.length - 1); }
                    else if (e.key === "ArrowRight" && o.expandable) { e.preventDefault(); if (!o.open) { focusKey = o.key; toggle(o.key); } else go(at + 1); }
                    else if (e.key === "ArrowLeft") {
                      e.preventDefault();
                      if (o.expandable && o.open) { focusKey = o.key; toggle(o.key); }
                      else { let k = at - 1; while (k >= 0 && level(k) >= level(at)) k--; if (k >= 0) go(k); }
                    } else if (e.key === "Enter" || e.key === " ") {
                      e.preventDefault();
                      focusKey = o.key;
                      if (o.activate) o.activate(); else if (o.expandable) toggle(o.key);
                    }
                  }
                  $("ws-filter").addEventListener("input", renderTree);
                  $("ws-filter").addEventListener("keydown", e => { if (e.key === "ArrowDown") { e.preventDefault(); tree.querySelector("[role=treeitem]")?.focus(); } });
                  $("ws-refresh").append(icon("refresh"));
                  $("ws-refresh").addEventListener("click", () => loadSchema(true));
                  function loadSchema(said) {
                    $("ws-refresh").setAttribute("aria-disabled", "true");
                    return call("/_marlin/api/data/schema").then(r => {
                      if (r.error) throw new Error(r.error);
                      schema = r;
                      pending(r.pending);
                      showConnection();
                      renderTree();
                      const t = current();
                      if (t && t.kind === "table") showTable(t);
                      if (said) status("Schema refreshed: " + plural(r.schemas.reduce((n, s) => n + s.tables.length, 0), "table and view", "tables and views") + ".", false);
                    }).catch(e => {
                      const conn = $("ws-conn");
                      conn.replaceChildren(el("span", { className: "dot down" }), el("span", {}, "Not connected"));
                      tree.replaceChildren(el("p", { className: "ws-empty error" }, "Couldn't read the schema: " + e.message + ". Is the database up? Try the refresh button."));
                    }).finally(() => $("ws-refresh").removeAttribute("aria-disabled"));
                  }
                  function showConnection() {
                    const c = schema.connection;
                    const sep = () => el("span", { className: "sep", ariaHidden: "true" }, "·");
                    const conn = $("ws-conn");
                    conn.replaceChildren(el("span", { className: "dot ok", title: "Connected" }), el("span", { className: "sr" }, "Connected to "), el("span", { className: "db" }, c.database), sep(),
                      el("span", {}, c.user + "@" + (c.host || "local")), sep(), el("span", {}, "PostgreSQL " + c.version));
                    conn.title = c.database + " as " + c.user + " on " + (c.host || "a local socket") + ", PostgreSQL " + c.version + ". Unqualified names resolve in " + c.schema + ".";
                    const mode = $("ws-mode");
                    mode.hidden = false;
                    mode.className = "chip" + (c.writes ? " writes" : "");
                    mode.textContent = c.writes ? "Writes on" : "Read only";
                    mode.title = c.writes ? "A statement that changes data waits for Commit or Roll back." : "Each query runs in a transaction that's rolled back. Set marlin.dev.console.writes: true to change data.";
                    $("ws-limits").textContent = (c.timeoutMs / 1000) + " s timeout · " + c.maxRows.toLocaleString() + " rows max";
                  }

                  // ---- A table tab: its rows, a page at a time, filtered and sorted by Postgres; or its structure.
                  function openTable(schemaName, table, filters) {
                    let t = tabs.find(x => x.kind === "table" && x.schema === schemaName && x.table === table);
                    if (!t) {
                      t = { id: newId(), kind: "table", schema: schemaName, table, view: "data", offset: 0, limit: Math.min(100, settings ? settings.maxRows : 100), sort: [], filters: {} };
                      const at = tabs.indexOf(current());
                      tabs.splice(at + 1, 0, t);
                    }
                    if (filters) { t.filters = filters; t.offset = 0; t.page = null; t.grid = null; }
                    show();
                    activate(t.id);
                  }
                  const NUMBERISH = /^(int|integer|smallint|bigint|float|real|double|numeric|decimal|money|oid|bool)/;
                  function filterOf(column, text, type) {
                    const s = text.trim();
                    if (!s) return null;
                    const lower = s.toLowerCase();
                    if (lower === "null" || lower === "is null") return { column, op: "null" };
                    if (lower === "!null" || lower === "not null" || lower === "is not null") return { column, op: "notnull" };
                    const m = /^(<=|>=|<>|!=|=|<|>)\\s*(.*)$/.exec(s);
                    if (m) return { column, op: m[1] === "!=" ? "<>" : m[1], value: m[2] };
                    if (s.startsWith("^")) return { column, op: "starts", value: s.slice(1) };
                    return NUMBERISH.test(type || "") ? { column, op: "=", value: s } : { column, op: "contains", value: s };
                  }
                  function showTable(t) {
                    const r = rel(t.schema, t.table);
                    const head = $("t-head");
                    const entity = entityOf(t.schema, t.table);
                    const facts = r ? r.kind + (r.kind !== "view" && r.estimate !== null ? " · about " + r.estimate.toLocaleString() + " rows" : "") : "";
                    const views = el("div", { className: "seg" });
                    views.setAttribute("role", "tablist");
                    views.setAttribute("aria-label", "Table views");
                    ["data", "structure"].forEach(v => {
                      const b = el("button", { type: "button", tabIndex: t.view === v ? 0 : -1 }, v === "data" ? "Data" : "Structure");
                      b.setAttribute("role", "tab");
                      b.setAttribute("aria-selected", String(t.view === v));
                      b.addEventListener("click", () => { t.view = v; save(); showTable(t); });
                      b.addEventListener("keydown", e => { if (e.key === "ArrowRight" || e.key === "ArrowLeft") { t.view = t.view === "data" ? "structure" : "data"; save(); showTable(t); $("t-head").querySelector(".seg [aria-selected=true]").focus(); } });
                      views.append(b);
                    });
                    const refresh = el("button", { type: "button", className: "icon", title: "Reload the rows" }, icon("refresh"));
                    refresh.setAttribute("aria-label", "Reload the rows");
                    refresh.addEventListener("click", () => { t.page = null; loadRows(t); });
                    const asSql = el("button", { type: "button", className: "sm" }, icon("query"), "Open as SQL");
                    asSql.addEventListener("click", () => {
                      const sql = t.page && t.page.sql ? t.page.sql : "select * from " + quoteName(t.schema) + "." + quoteName(t.table) + " limit 100";
                      openQuery(sql + ";", t.page && t.page.params ? t.page.params : [], false);
                    });
                    const rules = r ? rulesOf(t) : null;
                    let tools = null;
                    if (rules && t.view === "data") {
                      if (rules.readOnly) {
                        tools = el("span", { className: "chip", title: rules.readOnly }, "Read only", el("span", { className: "sr" }, ": " + rules.readOnly));
                      } else {
                        const add = el("button", { type: "button", className: "sm", title: "Add a row" }, icon("plus"), el("span", { className: "lbl" }, "Add row"));
                        add.addEventListener("click", () => openRowForm(t, null));
                        const dup = el("button", { type: "button", className: "sm", title: "Copy the selected row into a new one" }, icon("copy"), el("span", { className: "lbl" }, "Duplicate"));
                        dup.addEventListener("click", () => { const at = t.grid && t.grid.selected(); if (at === null || at === undefined) status("Select a cell in the row to copy first.", true); else openRowForm(t, t.page.rows[at]); });
                        const del = el("button", { type: "button", className: "sm", title: "Delete the selected row (Delete key)" }, icon("x"), el("span", { className: "lbl" }, "Delete"));
                        del.addEventListener("click", () => removeRow(t, t.grid ? t.grid.selected() : null));
                        tools = el("span", { className: "t-tools" }, add, dup, del);
                      }
                    }
                    head.replaceChildren(...[el("h3", { className: "t-title" }, el("span", {}, t.schema + "."), t.table),
                      el("span", { className: "t-facts" }, facts), entity ? el("a", { href: "#data/entities/" + encodeURIComponent(entity.name), className: "t-facts" }, entity.name + " entity") : null,
                      views, el("span", { className: "grow" }), tools, t.view === "data" ? refresh : null, asSql].filter(c => c));
                    if (!schema) { $("t-body").replaceChildren(el("p", { className: "ws-empty" }, "Loading the schema…")); $("t-foot").replaceChildren(); return; }
                    if (!r) {
                      $("t-body").replaceChildren(el("div", { className: "t-error" }, el("p", { className: "ws-empty error" }, "There's no table or view " + t.schema + "." + t.table
                        + " now. It may have been dropped or renamed; close this tab, or refresh the schema.")));
                      $("t-foot").replaceChildren();
                      return;
                    }
                    if (t.view === "structure") { showStructure(t, r); return; }
                    if (t.page && t.grid) { $("t-body").replaceChildren(t.grid.node); footer(t); return; }
                    loadRows(t);
                  }
                  function loadRows(t) {
                    const r = rel(t.schema, t.table);
                    const types = new Map((r ? r.columns : []).map(c => [c.name, c.type]));
                    const filters = Object.entries(t.filters || {}).map(([column, text]) => filterOf(column, text, types.get(column))).filter(f => f);
                    const body = $("t-body");
                    const slow = setTimeout(() => body.classList.add("loading"), 150);
                    if (!t.grid) body.replaceChildren(el("p", { className: "ws-empty" }, "Loading rows…"));
                    call("/_marlin/api/data/rows", { schema: t.schema, table: t.table, offset: t.offset, limit: t.limit, sort: t.sort, filters })
                      .then(page => {
                        pending(page.pending);
                        if (page.error) { t.failed = page; t.page = null; } else { t.failed = null; t.page = page; }
                      })
                      .catch(e => { t.failed = { error: e.message }; t.page = null; })
                      .finally(() => {
                        clearTimeout(slow);
                        body.classList.remove("loading");
                        if (current() !== t || t.view !== "data") return;
                        if (t.failed) {
                          const f = t.failed;
                          const clear = el("button", { type: "button", className: "sm" }, "Clear the filters");
                          clear.addEventListener("click", () => { t.filters = {}; t.grid = null; t.offset = 0; save(); loadRows(t); });
                          body.replaceChildren(el("div", { className: "t-error" }, el("div", { className: "r-error" }, el("p", { className: "msg", role: "alert" }, f.error),
                            f.hint ? el("p", { className: "hint" }, f.hint) : null, Object.keys(t.filters || {}).some(k => t.filters[k]) ? clear : null)));
                          t.grid = null;
                          $("t-foot").replaceChildren();
                          return;
                        }
                        const page = t.page;
                        const same = t.grid && t.grid.names === page.columns.map(c => c.name).join(",");
                        if (same) {
                          t.grid.update(page.rows, t.offset + 1);
                          t.grid.setSort(t.sort[0] || null);
                        } else {
                          const grid = makeGrid({ ...gridEditing(t), columns: page.columns, rows: page.rows, first: t.offset + 1, label: t.schema + "." + t.table + " rows", keys: page.key,
                            sort: t.sort[0] || null, onSort: sort => { t.sort = sort ? [sort] : []; t.offset = 0; save(); loadRows(t); },
                            filters: t.filters || {}, onFilter: (column, text) => { t.filters = { ...t.filters, [column]: text }; if (!text) delete t.filters[column]; t.offset = 0; save(); loadRows(t); } });
                          grid.names = page.columns.map(c => c.name).join(",");
                          t.grid = grid;
                          body.replaceChildren(grid.node);
                        }
                        if (!page.rows.length && !body.querySelector(".ws-empty")) {
                          body.append(el("p", { className: "ws-empty" }, Object.keys(t.filters || {}).length ? "No rows match these filters." : t.table + " has no rows."));
                        } else if (page.rows.length) body.querySelector(":scope > .ws-empty")?.remove();
                        footer(t);
                      });
                  }
                  function footer(t) {
                    const page = t.page;
                    const foot = $("t-foot");
                    if (!page) { foot.replaceChildren(); return; }
                    const from = page.rows.length ? t.offset + 1 : 0, to = t.offset + page.rows.length;
                    const total = page.totalExact ? page.total.toLocaleString() : "more than " + page.total.toLocaleString();
                    const prev = el("button", { type: "button", className: "icon", title: "Previous page" }, icon("left"));
                    prev.setAttribute("aria-label", "Previous page");
                    const next = el("button", { type: "button", className: "icon", title: "Next page" }, icon("chevron"));
                    next.setAttribute("aria-label", "Next page");
                    if (t.offset === 0) prev.setAttribute("aria-disabled", "true");
                    if (to >= page.total && page.totalExact) next.setAttribute("aria-disabled", "true");
                    prev.addEventListener("click", () => { if (t.offset === 0) return; t.offset = Math.max(0, t.offset - t.limit); loadRows(t); });
                    next.addEventListener("click", () => { if (next.getAttribute("aria-disabled") === "true") return; t.offset += t.limit; loadRows(t); });
                    const size = el("select", {});
                    [25, 50, 100, 200, 500, 1000].filter(n => n <= (settings ? settings.maxRows : 500)).concat(settings && settings.maxRows < 25 ? [settings.maxRows] : [])
                      .forEach(n => size.append(el("option", { value: n, textContent: String(n), selected: n === t.limit })));
                    size.addEventListener("change", () => { t.limit = Number(size.value); t.offset = 0; save(); loadRows(t); });
                    const filtered = Object.keys(t.filters || {}).length;
                    foot.replaceChildren(el("span", { role: "status" }, page.rows.length ? "Rows " + from.toLocaleString() + "–" + to.toLocaleString() + " of " + total + (filtered ? " matching" : "") : "No rows" + (filtered ? " match" : "")),
                      prev, next, el("span", { className: "grow" }), el("label", {}, "Rows per page", size), el("span", {}, ms(page.ms)));
                  }
                  function showStructure(t, r) {
                    $("t-foot").replaceChildren();
                    const th = text => el("th", { scope: "col" }, text);
                    const none = () => el("span", { className: "none" }, "–");
                    const out = [el("h4", {}, plural(r.columns.length, "column")), el("div", { className: "scroll" }, el("table", { className: "data" },
                      el("thead", {}, el("tr", {}, th("Column"), th("Type"), th("Null"), th("Default"), th("Key"), th("Comment"))),
                      el("tbody", {}, ...r.columns.map(c => {
                        const fk = r.foreignKeys.find(f => f.columns.includes(c.name));
                        const keys = [];
                        if (r.primaryKey.includes(c.name)) keys.push(el("span", { className: "k" }, icon("key"), "primary"));
                        if (fk) {
                          const link = el("button", { type: "button", className: "link" }, fk.table + "." + fk.references.join(", "));
                          link.addEventListener("click", () => openTable(fk.schema, fk.table));
                          keys.push(el("span", { className: "k" }, icon("link"), link));
                        }
                        return el("tr", {}, el("td", {}, el("code", {}, c.name)), el("td", {}, el("code", {}, c.type)), el("td", {}, c.nullable ? "yes" : "no"),
                          el("td", { className: "wrap" }, c.identity ? el("code", {}, "generated " + c.identity + " as identity") : c.default ? el("code", {}, c.default) : none()),
                          el("td", {}, keys.length ? el("span", {}, ...keys) : none()), el("td", { className: "wrap" }, c.comment || none()));
                      }))))];
                    out.push(el("h4", {}, r.indexes.length ? plural(r.indexes.length, "index", "indexes") : "Indexes"));
                    out.push(r.indexes.length ? el("div", { className: "scroll" }, el("table", { className: "data" },
                      el("thead", {}, el("tr", {}, th("Name"), th("Definition"))),
                      el("tbody", {}, ...r.indexes.map(i => el("tr", {}, el("td", {}, el("code", {}, i.name)), el("td", { className: "wrap" }, el("code", {}, i.definition)))))))
                      : el("p", { className: "hint" }, "No indexes."));
                    const referencedBy = [];
                    schema.schemas.forEach(s => s.tables.forEach(other => other.foreignKeys.forEach(f => {
                      if (f.schema === t.schema && f.table === t.table) referencedBy.push({ schema: s.name, table: other.name, fk: f });
                    })));
                    out.push(el("h4", {}, "Foreign keys"));
                    out.push(r.foreignKeys.length || referencedBy.length ? el("ul", { className: "links-list" },
                      ...r.foreignKeys.map(f => { const b = el("button", { type: "button", className: "link" }, f.table); b.addEventListener("click", () => openTable(f.schema, f.table));
                        return el("li", {}, el("code", {}, f.columns.join(", ")), " references ", b, el("code", {}, " (" + f.references.join(", ") + ")")); }),
                      ...referencedBy.map(x => { const b = el("button", { type: "button", className: "link" }, x.table); b.addEventListener("click", () => openTable(x.schema, x.table));
                        return el("li", {}, b, el("code", {}, "." + x.fk.columns.join(", ")), " references this table"); }))
                      : el("p", { className: "hint" }, "No foreign keys to or from " + t.table + "."));
                    $("t-body").replaceChildren(el("div", { className: "t-struct" }, ...out));
                  }

                  // ---- Changing rows (ADR 0074): each change runs by primary key in the console's transaction and waits for Commit.
                  const changes = [];
                  const changedKeys = new Map();
                  const literal = v => v === null || v === undefined ? "null" : /^-?(0|[1-9]\\d*)(\\.\\d+)?$/.test(String(v)) ? String(v) : "'" + String(v).replace(/'/g, "''") + "'";
                  /** The statement as it ran, its values written in, for the list of changes. */
                  function inline(sql, params) {
                    let k = 0, last = 0, out = "";
                    for (const t of lex(sql)) {
                      if (t.t === "param" && sql[t.s] === "?") { out += sql.slice(last, t.s) + literal(params[k++]); last = t.e; }
                    }
                    return out + sql.slice(last);
                  }
                  function logChange(where, sql) {
                    changes.push({ where, sql });
                    renderChanges();
                  }
                  function renderChanges() {
                    const n = changes.length;
                    $("ws-tx-text").textContent = "Uncommitted changes" + (n ? " (" + n + ")" : "");
                    $("ws-changes-list").replaceChildren(...changes.map(c => el("li", {}, el("span", { className: "where" }, c.where), el("pre", {}, c.sql))));
                    if (!n) showChanges(false);
                  }
                  function showChanges(on) {
                    const panel = $("ws-changes"), button = $("ws-tx-text");
                    if (on && !changes.length) { status("The changes came from statements this browser didn't run, so there's no list. Commit or roll back.", false); return; }
                    panel.hidden = !on;
                    button.setAttribute("aria-expanded", String(on));
                    if (on) {
                      const box = $("ws-tx").getBoundingClientRect();
                      panel.style.top = Math.round(box.bottom + 6) + "px";
                      panel.style.right = Math.round(Math.max(8, innerWidth - box.right)) + "px";
                    }
                  }
                  $("ws-tx-text").addEventListener("click", () => showChanges($("ws-changes").hidden));
                  document.addEventListener("keydown", e => { if (e.key === "Escape" && !$("ws-changes").hidden) { showChanges(false); $("ws-tx-text").focus(); } });
                  document.addEventListener("pointerdown", e => { if (!$("ws-changes").hidden && !$("ws-changes").contains(e.target) && e.target !== $("ws-tx-text")) showChanges(false); });
                  function forgetChanges() {
                    changes.length = 0;
                    changedKeys.clear();
                    renderChanges();
                    const t = current();
                    if (t && t.kind === "table" && t.grid && t.page) t.grid.update(t.page.rows, t.offset + 1, true);
                  }
                  const WRITES = /\\b(insert|update|delete|merge)\\b/i;
                  function isWrite(sql) {
                    const first = lex(sql).find(t => t.t !== "ws" && t.t !== "com");
                    const word = first ? sql.slice(first.s, first.e).toLowerCase() : "";
                    return !["select", "values", "table", "show", "explain"].includes(word) && (word !== "with" || WRITES.test(sql));
                  }
                  /** What a table tab may change: a reason it's read-only, or null; its key; its columns by name. */
                  function rulesOf(t) {
                    const r = rel(t.schema, t.table);
                    const cols = new Map((r ? r.columns : []).map(c => [c.name, c]));
                    const key = r ? r.primaryKey : [];
                    const table = r && (r.kind === "table" || r.kind === "partitioned table");
                    const readOnly = !(settings && settings.writes) ? "Writes are off. Set marlin.dev.console.writes: true in application-dev.yml to change rows here."
                      : !table ? t.table + " is a " + (r ? r.kind : "view") + ", so its rows can't be changed here."
                      : !key.length ? t.table + " has no primary key, so a row can't be picked out safely. Change it with SQL in a query tab." : null;
                    const computed = c => !!c && (c.generated || c.identity === "always");
                    return { r, cols, key, readOnly, computed };
                  }
                  const tableKey = t => t.schema + "." + t.table;
                  function keyOf(t, row) {
                    const names = t.page.columns.map(c => c.name);
                    return Object.fromEntries(rulesOf(t).key.map(k => [k, row[names.indexOf(k)]]));
                  }
                  function markRow(t, row) {
                    const set = changedKeys.get(tableKey(t)) || new Set();
                    set.add(JSON.stringify(keyOf(t, row)));
                    changedKeys.set(tableKey(t), set);
                  }
                  function change(t, body) {
                    tableAlert(null);
                    return call("/_marlin/api/data/edit", { schema: t.schema, table: t.table, ...body }).then(res => {
                      if (res.error) { pending(res.pending); throw new Error(res.error + (res.detail ? " " + res.detail : "") + (res.hint ? " " + res.hint : "") + (res.note ? "\\n" + res.note : "")); }
                      pending(true);
                      logChange(t.table, inline(res.sql, res.params));
                      return res;
                    });
                  }
                  function gridEditing(t) {
                    const rules = rulesOf(t);
                    if (rules.readOnly) return {};
                    const names = () => t.page.columns.map(c => c.name);
                    return {
                      nullable: k => { const c = rules.cols.get(names()[k]); return !c || c.nullable; },
                      canEdit: (r, k) => {
                        const name = names()[k], c = rules.cols.get(name), v = t.page.rows[r][k];
                        if (rules.computed(c)) return name + " is computed by Postgres, so it can't be set.";
                        if (t.page.columns[k].type === "bytea") return "Change bytea values with SQL in a query tab.";
                        if (typeof v === "string" && /… \\((\\d+) (characters|bytes)\\)$/.test(v)) return "This value was cut for display, so it can't be edited here. Use an update in a query tab.";
                        return null;
                      },
                      onEdit: (r, k, value) => {
                        const row = t.page.rows[r], name = names()[k];
                        return change(t, { op: "update", key: keyOf(t, row), values: { [name]: value } }).then(res => {
                          if (res.row) t.page.rows[r] = res.row;
                          markRow(t, t.page.rows[r]);
                          t.grid.update(t.page.rows, t.offset + 1, true);
                          status("Changed " + name + " in row " + (t.offset + r + 1) + "; waits for Commit.", false);
                        }).catch(e => tableAlert(e.message));
                      },
                      onDelete: r => removeRow(t, r),
                      marked: row => { const set = changedKeys.get(tableKey(t)); return !!set && set.has(JSON.stringify(keyOf(t, row))); }
                    };
                  }
                  /** A failed change, in full, above the rows until dismissed or the next change. */
                  function tableAlert(text) {
                    const box = $("t-alert");
                    box.hidden = !text;
                    $("t-alert-text").textContent = text || "";
                  }
                  $("t-alert-close").append(icon("x"));
                  $("t-alert-close").addEventListener("click", () => { tableAlert(null); const t = current(); if (t && t.grid) t.grid.node.focus({ preventScroll: true }); });
                  function removeRow(t, r) {
                    if (r === null || r === undefined) { status("Select a cell in the row to delete first.", true); return; }
                    const row = t.page.rows[r];
                    change(t, { op: "delete", key: keyOf(t, row) }).then(() => {
                      t.page.rows.splice(r, 1);
                      t.page.total = Math.max(0, t.page.total - 1);
                      t.grid.update(t.page.rows, t.offset + 1, true);
                      footer(t);
                      status("Deleted row " + (t.offset + r + 1) + ". Roll back brings it back; Commit makes it final.", false);
                    }).catch(e => tableAlert(e.message));
                  }
                  /** The form for a new row, empty or copied from base (Duplicate). */
                  const rowDialog = $("ws-row");
                  let rowFor = null;
                  function openRowForm(t, base) {
                    const rules = rulesOf(t);
                    rowFor = t;
                    $("ws-row-title").textContent = base ? "Duplicate a row" : "Add a row";
                    $("ws-row-sub").textContent = t.schema + "." + t.table + " · runs in the open transaction, so it waits for Commit";
                    $("ws-row-note").textContent = "";
                    $("ws-row-save").textContent = base ? "Add the copy" : "Add row";
                    const names = t.page ? t.page.columns.map(c => c.name) : [];
                    $("ws-row-fields").replaceChildren(...rules.r.columns.map((c, i) => {
                      const id = "ws-rf-" + i;
                      const computed = rules.computed(c);
                      const keyWithDefault = rules.key.includes(c.name) && (c.default || c.identity);
                      const v = base && names.includes(c.name) ? base[names.indexOf(c.name)] : undefined;
                      let mode = computed ? "computed" : (base && !keyWithDefault && v !== undefined) ? (v === null ? "null" : "value") : (c.default || c.identity || c.nullable) ? "default" : "value";
                      const select = el("select", { id: id + "-m", disabled: computed });
                      select.setAttribute("aria-label", "How to set " + c.name);
                      (computed ? [["computed", "Computed"]] : [["value", "Value"], ["default", "Default"]].concat(c.nullable ? [["null", "NULL"]] : []))
                        .forEach(([value, label]) => select.append(el("option", { value, textContent: label, selected: value === mode })));
                      const input = el("input", { id, type: "text", spellcheck: false, autocomplete: "off", value: mode === "value" && v !== undefined && v !== null ? String(v) : "", disabled: mode !== "value" });
                      input.dataset.column = c.name;
                      const hint = () => { input.placeholder = { computed: "set by Postgres", default: c.identity ? "next identity value" : c.default ? c.default : "NULL (no default)", null: "NULL", value: "" }[select.value]; };
                      hint();
                      select.addEventListener("change", () => { input.disabled = select.value !== "value"; hint(); if (!input.disabled) input.focus(); });
                      const facts = [c.type, c.nullable ? null : "not null", c.identity ? "identity" : c.default ? "default " + c.default : null, rules.key.includes(c.name) ? "primary key" : null].filter(x => x).join(" · ");
                      return el("div", { className: "rf" }, el("label", { htmlFor: id }, el("code", {}, c.name), el("small", {}, facts)), select, input);
                    }));
                    rowDialog.showModal();
                    const firstOpen = $("ws-row-fields").querySelector("input:not(:disabled)");
                    (firstOpen || $("ws-row-save")).focus();
                  }
                  $("ws-row-close").append(icon("x"));
                  $("ws-row-close").addEventListener("click", () => rowDialog.close());
                  $("ws-row-cancel").addEventListener("click", () => rowDialog.close());
                  $("ws-row-form").addEventListener("submit", e => {
                    e.preventDefault();
                    const t = rowFor;
                    const values = {};
                    $("ws-row-fields").querySelectorAll(".rf").forEach(f => {
                      const mode = f.querySelector("select").value, input = f.querySelector("input");
                      if (mode === "value") values[input.dataset.column] = input.value;
                      if (mode === "null") values[input.dataset.column] = null;
                    });
                    $("ws-row-save").setAttribute("aria-disabled", "true");
                    change(t, { op: "insert", values }).then(() => {
                      rowDialog.close();
                      status("Added a row to " + t.table + ". It waits for Commit.", false);
                      if (current() === t) loadRows(t);
                    }).catch(err => { $("ws-row-note").textContent = err.message; $("ws-row-note").className = "hint error"; })
                      .finally(() => $("ws-row-save").removeAttribute("aria-disabled"));
                  });

                  // ---- Uncommitted changes, from any response.
                  function pending(on) {
                    if (on === undefined) return;
                    $("ws-tx").hidden = !on;
                    if (!on && changes.length) {
                      forgetChanges();
                      status("The open transaction was rolled back (a statement failed, or it waited too long), so the changes are gone.", true);
                    }
                    $("ws-tx").title = "This transaction changed data. Your queries see the change; nobody else does until you commit. Without a decision it's rolled back after "
                      + (settings ? settings.pendingMinutes : 2) + " minutes.";
                  }
                  function decide(commit) {
                    const button = $(commit ? "ws-commit" : "ws-rollback");
                    button.setAttribute("aria-disabled", "true");
                    fetch("/_marlin/api/data/" + (commit ? "commit" : "rollback"), { method: "POST", headers: HEADERS })
                      .then(r => r.ok ? null : r.json().then(p => { throw new Error(p.detail || "HTTP " + r.status); }, () => { throw new Error("HTTP " + r.status); }))
                      .then(() => { forgetChanges(); pending(false); status(commit ? "Committed: the changes are saved." : "Rolled back: nothing was saved.", false); refreshOpenTable(); })
                      .catch(e => { pending(false); status(e.message, true); })
                      .finally(() => button.removeAttribute("aria-disabled"));
                  }
                  function refreshOpenTable() { const t = current(); if (t && t.kind === "table" && t.view === "data") loadRows(t); }
                  $("ws-commit").addEventListener("click", () => decide(true));
                  $("ws-rollback").addEventListener("click", () => decide(false));

                  // ---- History, the side tabs and the dividers.
                  function renderHistory() {
                    const list = recent();
                    $("ws-history-empty").hidden = list.length > 0;
                    $("ws-history").replaceChildren(...list.map(sql => {
                      const b = el("button", { type: "button", title: sql }, sql.length > 400 ? sql.slice(0, 400) + "…" : sql);
                      b.addEventListener("click", () => {
                        const t = current();
                        if (t && t.kind === "query" && !editor.value.trim()) { editor.value = sql; t.sql = sql; paint(); renderParams(); editor.focus(); save(); }
                        else openQuery(sql, [], false);
                      });
                      return el("li", {}, b);
                    }));
                  }
                  const sideTabs = [$("ws-side-tables"), $("ws-side-history")];
                  sideTabs.forEach((b, k) => {
                    const pick = focus => sideTabs.forEach((x, j) => { x.setAttribute("aria-selected", String(j === k)); x.tabIndex = j === k ? 0 : -1; $(x.getAttribute("aria-controls")).hidden = j !== k; if (focus && j === k) x.focus(); });
                    b.addEventListener("click", () => pick(false));
                    b.addEventListener("keydown", e => { if (e.key === "ArrowRight" || e.key === "ArrowLeft") { e.preventDefault(); sideTabs[1 - k].click(); sideTabs[1 - k].focus(); } });
                  });
                  function divider(handle, o) {
                    const apply = v => { v = Math.round(Math.max(o.min(), Math.min(o.max(), v))); o.set(v); handle.setAttribute("aria-valuenow", String(v)); return v; };
                    let saved = Number(localStorage.getItem(o.key));
                    if (saved) apply(saved);
                    handle.setAttribute("aria-valuemin", String(o.min()));
                    handle.setAttribute("aria-valuemax", String(o.max()));
                    const keep = v => { try { localStorage.setItem(o.key, String(v)); } catch { /* not kept */ } };
                    handle.addEventListener("pointerdown", e => {
                      e.preventDefault();
                      handle.setPointerCapture(e.pointerId);
                      handle.classList.add("drag");
                      const start = o.horizontal ? e.clientY : e.clientX, from = o.get();
                      let last = from;
                      const move = m => { last = apply(from + (o.horizontal ? m.clientY : m.clientX) - start); };
                      const up = () => { handle.classList.remove("drag"); handle.removeEventListener("pointermove", move); handle.removeEventListener("pointerup", up); keep(last); };
                      handle.addEventListener("pointermove", move);
                      handle.addEventListener("pointerup", up);
                    });
                    handle.addEventListener("keydown", e => {
                      const step = e.shiftKey ? 64 : 16;
                      const d = { ArrowUp: -step, ArrowLeft: -step, ArrowDown: step, ArrowRight: step }[e.key];
                      if (d !== undefined) { e.preventDefault(); keep(apply(o.get() + d)); }
                      if (e.key === "Home") { e.preventDefault(); keep(apply(o.min())); }
                      if (e.key === "End") { e.preventDefault(); keep(apply(o.max())); }
                    });
                  }
                  const body = $("ws-body"), query = $("ws-query");
                  divider($("ws-split-side"), { key: "marlin.sql.side", min: () => 180, max: () => Math.max(220, Math.min(560, innerWidth * 0.45)),
                    get: () => $("ws-split-side").previousElementSibling.offsetWidth, set: v => body.style.setProperty("--ws-side", v + "px") });
                  divider($("ws-split-editor"), { key: "marlin.sql.editor", horizontal: true, min: () => 72, max: () => Math.max(120, query.clientHeight - 140),
                    get: () => editorBox.offsetHeight, set: v => query.style.setProperty("--ws-editor", v + "px") });

                  // ---- Opening the workspace, and what the rest of the Dev UI calls.
                  function show() {
                    if (location.hash.split("/")[0] === "#sql-section") return;
                    location.hash = "sql-section";
                    // The section shows now, not at the hashchange, so the editor can take focus.
                    if (typeof route === "function") route();
                  }
                  function openQuery(sql, values, runIt) {
                    stash();
                    const t = queryTab(sql);
                    t.params = (values || []).map(v => v === null || v === undefined ? "" : String(v));
                    const at = tabs.indexOf(current());
                    tabs.splice(at + 1, 0, t);
                    show();
                    activate(t.id);
                    editor.focus();
                    editor.setSelectionRange(0, 0);
                    if (runIt) run("statement");
                  }
                  document.addEventListener("keydown", e => {
                    if (section.classList.contains("away") || section.hidden || dialog.open) return;
                    if ((e.metaKey || e.ctrlKey) && e.shiftKey && e.key.toLowerCase() === "k") { e.preventDefault(); openQuery("", [], false); }
                  });
                  function start(info) {
                    settings = info;
                    section.hidden = false;
                    $("q-run-keys").textContent = MOD + "↵";
                    $("q-keys").textContent = MOD + "↵ runs the statement at the caret · " + (MAC ? "⌥⌘" : "Ctrl+Alt+") + "↵ runs all · Esc, then Tab, leaves the editor";
                    $("q-run").querySelector("[data-icon]").replaceWith(icon("play", "fill"));
                    editor.placeholder = "Write SQL here. " + MOD + "↵ runs it.";
                    restore();
                    renderHistory();
                    activate(activeId);
                    loadSchema(false);
                  }
                  return { start, openQuery, openTable, placeholders, schemaOf: () => schema };
                })();
            """;
}
