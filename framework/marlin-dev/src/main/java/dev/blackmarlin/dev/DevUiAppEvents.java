package dev.blackmarlin.dev;

/**
 * The Dev UI's App events section (ADR 0089, phase 2): each event type with its {@code @OnEvent}
 * listeners and how often it was emitted, the recent emits, and the failures of async and
 * after-commit listeners, from {@code /_marlin/api/app-events}, which marlin-events serves.
 * Without marlin-events the route answers 404 and the section stays hidden. It reuses the Jobs
 * and Queues sections' table and list styles.
 */
final class DevUiAppEvents {

    private DevUiAppEvents() {
    }

    static final String STYLE = """
                #app-events-status:empty, #app-recent-status:empty, #app-failures-status:empty { display: none; }
                #app-events-status.error { color: var(--red); }
                #app-recent, #app-failures { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 4px; }
                .listener + .listener { margin-top: 10px; }
                .app-events td.listeners { min-width: 18rem; }
                #app-recent-list .qjob, #app-failure-list .qjob { padding: 10px 0; }
                #app-recent-list .id, #app-failure-list .id { font-size: 14px; }
            """;

    static final String MARKUP = """
                <section id="app-events-section" aria-labelledby="app-events-title" hidden>
                  <div class="head">
                    <div><h2 id="app-events-title">App events</h2><p class="hint">Records sent with AppEvents.emit inside this app, and the @OnEvent methods that take them. Counts and recent emits are since the app started.</p></div>
                    <button type="button" id="app-events-refresh">Refresh</button>
                  </div>
                  <p id="app-events-status" class="hint" role="status">Loading app events…</p>
                  <div class="scroll"><table class="jobs app-events" id="app-events-table" hidden><thead><tr><th>Event</th><th>Listeners</th><th class="num">Emitted</th></tr></thead><tbody id="app-event-rows"></tbody></table></div>
                  <div id="app-failures" hidden>
                    <h3 class="sub" id="app-failures-title">Listener failures</h3>
                    <p class="hint">Async and after-commit listeners run after the emitter has moved on, so what they throw is logged and kept here instead.</p>
                    <ul class="qjobs" id="app-failure-list" aria-labelledby="app-failures-title"></ul>
                  </div>
                  <div id="app-recent">
                    <h3 class="sub" id="app-recent-title">Recent emits</h3>
                    <p id="app-recent-status" class="hint" role="status"></p>
                    <ul class="qjobs" id="app-recent-list" aria-labelledby="app-recent-title"></ul>
                  </div>
                </section>
            """;

    static final String SCRIPT = """
                const appEventsSection = document.getElementById("app-events-section");
                const appEventsRefresh = document.getElementById("app-events-refresh");
                const appEventsStatus = document.getElementById("app-events-status");
                let appEventsPoll = null;
                const appTimes = (n, one, many) => n === 1 ? one : n + " " + many;
                function whenText(l) {
                  const when = l.when === "AFTER_COMMIT" ? "After the commit" : "At once";
                  return (l.async ? when + ", on its own thread" : when) + (l.order ? " · order " + l.order : "");
                }
                function listenerCell(t) {
                  if (!t.listeners.length) return [el("span", { className: "hint" }, "None: emitted, but no @OnEvent method takes it")];
                  return t.listeners.map(l => el("div", { className: "listener" },
                    el("code", { className: "source" }, l.source),
                    el("div", { className: "facts" }, whenText(l)),
                    l.failures ? el("div", { className: "failed-text" }, "Failed " + appTimes(l.failures, "once", "times")) : null));
                }
                function appEventRow(t) {
                  const td = (label, cls, ...children) => { const c = el("td", { className: cls }, ...children); c.dataset.label = label; return c; };
                  return el("tr", {},
                    td("Event", "", el("div", { className: "job-name" }, t.name), el("code", { className: "source" }, t.type)),
                    td("Listeners", "wide listeners", ...listenerCell(t)),
                    td("Emitted", "wide num", t.emitted === 0 ? "Not yet" : t.emitted === 1 ? "Once" : t.emitted + " times"));
                }
                function emitItem(e) {
                  return el("li", { className: "qjob" },
                    el("div", { className: "id" }, e.name),
                    el("div", { className: "facts" }, stamp(e.at), " · ", e.listeners ? appTimes(e.listeners, "1 listener", "listeners") : "no listeners"),
                    el("code", { className: "payload" }, e.event));
                }
                function failureItem(f) {
                  return el("li", { className: "qjob" },
                    el("div", { className: "id" }, el("code", {}, f.source)),
                    el("div", { className: "facts" }, f.name + " · " + f.how + " · ", stamp(f.at)),
                    el("code", { className: "payload" }, f.event),
                    el("p", { className: "error-text" }, f.error));
                }
                function loadAppEvents() {
                  clearTimeout(appEventsPoll);
                  appEventsRefresh.disabled = true;
                  fetch("/_marlin/api/app-events").then(r => {
                    if (r.status === 404) return null;
                    if (!r.ok) throw new Error("HTTP " + r.status);
                    return r.json();
                  }).then(data => {
                    if (!data) { appEventsSection.hidden = true; return; }
                    appEventsSection.hidden = false;
                    appEventsStatus.className = "hint";
                    appEventsStatus.textContent = data.types.length ? "" : "No events yet. Put @OnEvent on a public method of a provider, taking the event's record, and emit it with appEvents.emit(...).";
                    document.getElementById("app-events-table").hidden = !data.types.length;
                    document.getElementById("app-event-rows").replaceChildren(...data.types.map(appEventRow));
                    document.getElementById("app-failures").hidden = !data.failures.length;
                    document.getElementById("app-failure-list").replaceChildren(...data.failures.map(failureItem));
                    document.getElementById("app-recent-status").textContent = data.recent.length ? "The last " + data.kept + ", newest first." : "None since the app started.";
                    document.getElementById("app-recent-list").replaceChildren(...data.recent.map(emitItem));
                    if (!document.hidden && !appEventsSection.classList.contains("away")) appEventsPoll = setTimeout(loadAppEvents, 3000);
                  }).catch(e => {
                    appEventsSection.hidden = false;
                    appEventsStatus.className = "hint error";
                    appEventsStatus.textContent = "Couldn't load the app events (" + e.message + "). Is the app still running?";
                  }).finally(() => { appEventsRefresh.disabled = false; });
                }
                appEventsRefresh.addEventListener("click", loadAppEvents);
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadAppEvents(); });
                window.addEventListener("hashchange", () => { if (location.hash.split("/")[0] === "#app-events-section") loadAppEvents(); });
                loadAppEvents();
            """;
}
