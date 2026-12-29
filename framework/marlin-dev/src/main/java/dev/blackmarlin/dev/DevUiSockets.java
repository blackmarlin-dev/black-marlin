package dev.blackmarlin.dev;

/**
 * The Dev UI's WebSockets section (ADR 0069, phase 2): each {@code @Socket} class with what it
 * takes and sends, the connections open on this instance, the rooms with their presence members
 * (ADR 0096), and the last messages either way, from {@code /_marlin/api/sockets}, which
 * marlin-sockets serves in development. Without marlin-sockets the route answers 404 and the
 * section stays hidden. It reuses the Jobs and Queues sections' table and list styles.
 */
final class DevUiSockets {

    private DevUiSockets() {
    }

    static final String STYLE = """
                #sockets-status:empty, #socket-connections-status:empty, #socket-rooms-status:empty, #socket-messages-status:empty { display: none; }
                #sockets-status.error { color: var(--red); }
                #socket-connections, #socket-rooms, #socket-messages { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 4px; }
                .sockets-table td.types code + code::before { content: ", "; color: var(--muted); }
                .sockets-table td.types { min-width: 8rem; }
                .sockets-table th { white-space: nowrap; }
                .sockets-table td:first-child { max-width: 22rem; }
                .sockets-table .source { overflow-wrap: anywhere; }
                .sockets-table td.access, .sockets-table td.statuses { white-space: nowrap; }
                @media (max-width: 720px) {
                  .sockets-table td:first-child { max-width: none; }
                  .sockets-table td.access, .sockets-table td.statuses { white-space: normal; }
                  .socket-connections tr { grid-template-columns: repeat(3, minmax(0, 1fr)); }
                  .socket-connections td:not(.num) { grid-column: 1 / -1; }
                  .socket-connections td.wide.num { grid-column: auto; }
                }
                .members { list-style: none; margin: 4px 0 0; padding: 0; grid-column: 1 / -1; display: grid; gap: 2px; font-size: 14px; }
                .members .status { color: var(--muted); }
                #socket-message-list .id { font-size: 14px; }
                #socket-message-list .direction { color: var(--muted); font-weight: 400; margin-right: 6px; }
                #socket-message-list .payload { max-height: 7.5rem; overflow-y: auto; }
            """;

    static final String MARKUP = """
                <section id="sockets-section" aria-labelledby="sockets-title" hidden>
                  <div class="head">
                    <div><h2 id="sockets-title">WebSockets</h2><p class="hint">The app's @Socket classes, and the connections, rooms and messages on this instance. Presence members are from every instance.</p></div>
                    <button type="button" id="sockets-refresh">Refresh</button>
                  </div>
                  <p id="sockets-status" class="hint" role="status">Loading sockets…</p>
                  <div class="scroll"><table class="jobs sockets-table" id="sockets-table" hidden><thead><tr><th scope="col">Socket</th><th scope="col">Who may connect</th><th scope="col">Takes</th><th scope="col">Sends</th><th scope="col">Presence</th></tr></thead><tbody id="socket-rows"></tbody></table></div>
                  <div id="socket-connections">
                    <h3 class="sub" id="socket-connections-title">Connections</h3>
                    <p id="socket-connections-status" class="hint" role="status"></p>
                    <div class="scroll"><table class="jobs socket-connections" id="socket-connections-table" hidden aria-labelledby="socket-connections-title"><thead><tr><th scope="col">Caller</th><th scope="col">Rooms</th><th scope="col">Opened</th><th scope="col" class="num">Received</th><th scope="col" class="num">Sent</th><th scope="col" class="num">Waiting</th></tr></thead><tbody id="socket-connection-rows"></tbody></table></div>
                  </div>
                  <div id="socket-rooms">
                    <h3 class="sub" id="socket-rooms-title">Rooms</h3>
                    <p id="socket-rooms-status" class="hint" role="status"></p>
                    <ul class="qjobs" id="socket-room-list" aria-labelledby="socket-rooms-title"></ul>
                  </div>
                  <div id="socket-messages">
                    <h3 class="sub" id="socket-messages-title">Recent messages</h3>
                    <p id="socket-messages-status" class="hint" role="status"></p>
                    <ul class="qjobs" id="socket-message-list" aria-labelledby="socket-messages-title"></ul>
                  </div>
                </section>
            """;

    static final String SCRIPT = """
                const socketsSection = document.getElementById("sockets-section");
                const socketsRefresh = document.getElementById("sockets-refresh");
                const socketsStatus = document.getElementById("sockets-status");
                let socketsPoll = null;
                const socketCell = (label, cls, ...children) => { const c = el("td", { className: cls }, ...children); c.dataset.label = label; return c; };
                const typeList = (types, none) => types.length ? types.map(t => el("code", {}, t)) : [el("span", { className: "hint" }, none)];
                function socketRow(s) {
                  return el("tr", {},
                    socketCell("Socket", "", el("div", { className: "job-name" }, s.path), el("code", { className: "source" }, s.source)),
                    socketCell("Who may connect", "wide access", s.access === "public" ? "Anyone (@Public)" : s.access),
                    socketCell("Takes", "wide types", ...typeList(s.messages, "Raw frames, or nothing")),
                    socketCell("Sends", "wide types", ...typeList(s.sends, "None listed with @Sends")),
                    socketCell("Presence", "wide statuses", s.presence ? (s.presence.statuses.length ? s.presence.statuses.join(", ") : "Any status") : "Off"));
                }
                function connectionRow(c) {
                  return el("tr", {},
                    socketCell("Caller", "", el("div", { className: "job-name" }, c.subject || "Nobody signed in"), el("code", { className: "source" }, c.path + " · " + c.id.slice(0, 8))),
                    socketCell("Rooms", "wide", c.rooms.length ? c.rooms.join(", ") : el("span", { className: "hint" }, "None")),
                    socketCell("Opened", "wide", stamp(c.openedAt)),
                    socketCell("Received", "wide num", String(c.received)),
                    socketCell("Sent", "wide num", String(c.sent)),
                    socketCell("Waiting", "wide num", String(c.queued)));
                }
                function roomItem(r) {
                  const here = r.connections === 1 ? "1 connection on this instance" : r.connections + " connections on this instance";
                  const members = r.members ? (r.members.length === 1 ? "1 member" : r.members.length + " members") : "no presence";
                  return el("li", { className: "qjob" },
                    el("div", { className: "id" }, r.name),
                    el("div", { className: "facts" }, here + " · " + members),
                    r.members && r.members.length ? el("ul", { className: "members", "ariaLabel": "Members of " + r.name },
                      ...r.members.map(m => el("li", {}, m.subject, " ", el("span", { className: "status" }, "· " + m.status + " · since "), stamp(m.since),
                        m.connections > 1 ? el("span", { className: "status" }, " · " + m.connections + " connections") : null))) : null);
                }
                function socketMessageItem(m) {
                  return el("li", { className: "qjob" },
                    el("div", { className: "id" }, el("span", { className: "direction" }, m.direction === "in" ? "Received" : "Sent"), m.type || (m.text === null ? "Binary" : "Text")),
                    el("div", { className: "facts" }, m.path + " · " + m.connection.slice(0, 8) + " · " + m.size + (m.size === 1 ? " byte · " : " bytes · "), stamp(m.at)),
                    m.text === null ? null : el("code", { className: "payload" }, m.text));
                }
                function loadSockets() {
                  clearTimeout(socketsPoll);
                  socketsRefresh.disabled = true;
                  fetch("/_marlin/api/sockets").then(r => {
                    if (r.status === 404) return null;
                    if (!r.ok) throw new Error("HTTP " + r.status);
                    return r.json();
                  }).then(data => {
                    if (!data) { socketsSection.hidden = true; return; }
                    socketsSection.hidden = false;
                    socketsStatus.className = "hint";
                    socketsStatus.textContent = "";
                    document.getElementById("sockets-table").hidden = !data.sockets.length;
                    document.getElementById("socket-rows").replaceChildren(...data.sockets.map(socketRow));
                    document.getElementById("socket-connections-table").hidden = !data.connections.length;
                    document.getElementById("socket-connections-status").textContent = data.connections.length ? "" : "None open on this instance. Connect with new WebSocket(\\"ws://" + location.host + (data.sockets[0] ? data.sockets[0].path : "/chat") + "\\").";
                    document.getElementById("socket-connection-rows").replaceChildren(...data.connections.map(connectionRow));
                    document.getElementById("socket-rooms-status").textContent = data.rooms.length ? "" : "None yet. A connection joins one with session.join(room).";
                    document.getElementById("socket-room-list").replaceChildren(...data.rooms.map(roomItem));
                    document.getElementById("socket-messages-status").textContent = data.messages.length ? "The last " + data.kept + ", newest first." : "None since the app started.";
                    document.getElementById("socket-message-list").replaceChildren(...data.messages.map(socketMessageItem));
                    if (!document.hidden && !socketsSection.classList.contains("away")) socketsPoll = setTimeout(loadSockets, 3000);
                  }).catch(e => {
                    socketsSection.hidden = false;
                    socketsStatus.className = "hint error";
                    socketsStatus.textContent = "Couldn't load the sockets (" + e.message + "). Is the app still running?";
                  }).finally(() => { socketsRefresh.disabled = false; });
                }
                socketsRefresh.addEventListener("click", loadSockets);
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadSockets(); });
                window.addEventListener("hashchange", () => { if (location.hash.split("/")[0] === "#sockets-section") loadSockets(); });
                loadSockets();
            """;
}
