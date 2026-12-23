package dev.blackmarlin.dev;

/**
 * The Dev UI's Locks section (ADR 0054): the {@code @Leader} methods, who leads each, and the
 * locks this instance holds, from {@code /_marlin/api/locks}, which marlin-locks serves. Without
 * marlin-locks, or without {@code Locks} in the app, the route answers 404 and the section stays
 * hidden. It reuses the Jobs section's table styles.
 */
final class DevUiLocks {

    private DevUiLocks() {
    }

    static final String STYLE = """
                #locks-status:empty, #locks-note:empty, #held-status:empty { display: none; }
                #locks-status.error { color: var(--red); }
                #locks-note { margin: 4px 0 0; }
                #held { margin-top: 16px; border-top: 1px solid var(--line); padding-top: 4px; }
                .leader-state { font-weight: 600; }
                .leader-state.waiting, .leader-state.off, .leader-state.stopped { color: var(--muted); font-weight: 400; }
            """;

    static final String MARKUP = """
                <section id="locks-section" aria-labelledby="locks-title" hidden>
                  <div class="head">
                    <div><h2 id="locks-title">Locks</h2><p class="hint">@Leader methods run on one instance at a time: the one holding their lock. Below them, the locks this instance holds now.</p>
                      <p id="locks-note" class="hint"></p></div>
                    <button type="button" id="locks-refresh">Refresh</button>
                  </div>
                  <p id="locks-status" class="hint" role="status">Loading locks…</p>
                  <div class="scroll"><table class="jobs locks" id="leaders-table" hidden><thead><tr><th>Leader</th><th>On this instance</th><th>Held by</th><th class="num">Led here</th></tr></thead><tbody id="leaders"></tbody></table></div>
                  <div id="held">
                    <h3 class="sub" id="held-title">Held by this instance</h3>
                    <p id="held-status" class="hint" role="status"></p>
                    <div class="scroll"><table class="jobs locks" id="held-table" aria-labelledby="held-title" hidden><thead><tr><th>Lock</th><th class="num">Token</th><th>Lease</th></tr></thead><tbody id="held-locks"></tbody></table></div>
                  </div>
                </section>
            """;

    static final String SCRIPT = """
                const locksSection = document.getElementById("locks-section");
                const locksRefresh = document.getElementById("locks-refresh");
                const locksStatus = document.getElementById("locks-status");
                let locksPoll = null;
                const lease = msLeft => msLeft < 1000 ? "under 1 s" : span(msLeft / 1000);
                function holderCell(h) {
                  if (!h) return [el("span", { className: "hint" }, "No one: the lock is free")];
                  if (h.error) return [el("span", { className: "failed-text" }, "Couldn't read the store"), el("code", { className: "error-text" }, h.error)];
                  return [el("div", {}, h.here ? "This instance" : el("code", {}, h.instance)),
                    el("div", { className: "facts" }, "Token " + h.token + " · lease ends in " + lease(h.leaseLeftMs))];
                }
                function stateCell(l, enabled) {
                  const words = { leading: "Leading", waiting: "Waiting", off: "Off", stopped: "Stopped" };
                  const out = [el("div", { className: "leader-state " + l.state }, words[l.state] || l.state)];
                  if (l.state === "leading" && l.since) out.push(el("div", { className: "facts" }, "Took the lock ", stamp(l.since)));
                  if (l.state === "waiting") out.push(el("div", { className: "facts" }, l.holder && !l.holder.error
                    ? "Takes over if the holder stops or its lease ends"
                    : l.lastError ? "Trying again after a pause" : "Taking the lock"));
                  if (l.state === "off" && enabled === false) out.push(el("div", { className: "facts" }, "Leaders don't run here"));
                  if (l.lastError) out.push(el("div", { className: "failed-text" }, "Last run threw"), el("code", { className: "error-text" }, l.lastError));
                  return out;
                }
                function leaderRow(l, enabled) {
                  const td = (label, cls, ...children) => { const c = el("td", { className: cls }, ...children); c.dataset.label = label; return c; };
                  return el("tr", {},
                    td("Leader", "", el("div", { className: "job-name" }, l.name), el("code", { className: "source" }, l.source),
                      el("div", { className: "facts" }, "Lease " + span(l.leaseMs / 1000))),
                    td("On this instance", "wide", ...stateCell(l, enabled)),
                    td("Held by", "wide", ...holderCell(l.holder)),
                    td("Led here", "wide num", l.terms === 0 ? "Not yet" : l.terms === 1 ? "Once" : l.terms + " times"));
                }
                function heldRow(h) {
                  const td = (label, cls, ...children) => { const c = el("td", { className: cls }, ...children); c.dataset.label = label; return c; };
                  return el("tr", {},
                    td("Lock", "", el("code", {}, h.name)),
                    td("Token", "wide num", String(h.token)),
                    td("Lease", "wide", h.held ? span(h.leaseMs / 1000) + ", renewed while held" : el("span", { className: "failed-text" }, "Lost: renewing failed or another instance took it")));
                }
                function loadLocks() {
                  clearTimeout(locksPoll);
                  locksRefresh.disabled = true;
                  fetch("/_marlin/api/locks").then(r => {
                    if (r.status === 404) return null;
                    if (!r.ok) throw new Error("HTTP " + r.status);
                    return r.json();
                  }).then(data => {
                    if (!data) { locksSection.hidden = true; return; }
                    locksSection.hidden = false;
                    document.getElementById("locks-note").textContent = "Store: " + data.store + ". This instance: " + data.instance + "."
                      + (data.leadersEnabled === false ? " Leaders don't run here: set marlin.leaders.enabled: true to turn them on." : "");
                    locksStatus.className = "hint";
                    locksStatus.textContent = data.leaders.length ? "" : "No leaders yet. Put @Leader(\\"feature:name\\") on a method of a provider to run it on one instance at a time.";
                    document.getElementById("leaders-table").hidden = !data.leaders.length;
                    document.getElementById("leaders").replaceChildren(...data.leaders.map(l => leaderRow(l, data.leadersEnabled)));
                    document.getElementById("held-status").textContent = data.held.length ? "" : "None right now. Locks taken with tryRun, acquire, a @Leader or a scheduled run show here while held.";
                    document.getElementById("held-table").hidden = !data.held.length;
                    document.getElementById("held-locks").replaceChildren(...data.held.map(heldRow));
                    // Leases count down and holders change: refresh while the section is in view.
                    if (!document.hidden && !locksSection.classList.contains("away")) locksPoll = setTimeout(loadLocks, 3000);
                  }).catch(e => {
                    locksSection.hidden = false;
                    locksStatus.className = "hint error";
                    locksStatus.textContent = "Couldn't load the locks (" + e.message + "). Is the app still running?";
                  }).finally(() => { locksRefresh.disabled = false; });
                }
                locksRefresh.addEventListener("click", loadLocks);
                document.addEventListener("visibilitychange", () => { if (!document.hidden) loadLocks(); });
                window.addEventListener("hashchange", () => { if (location.hash.split("/")[0] === "#locks-section") loadLocks(); });
                loadLocks();
            """;
}
