package dev.blackmarlin.dev;

/**
 * The Dev UI's Webhooks and Flags sections (ADR 0060): the endpoints subscribers added and the
 * latest deliveries, from {@code /_marlin/api/webhooks}, which marlin-webhooks serves; and every
 * feature flag with its rule, from {@code /_marlin/api/flags}, which marlin-flags serves, with a
 * button to turn database flags on or off for everyone. Each answers 404 without its module, and
 * its section stays hidden. The Firebase section (ADR 0063) shows what marlin-firebase checks, from
 * {@code /_marlin/api/firebase}: the project, the features in use, and the latest token checks and
 * pushes with why they failed. Tokens are never shown.
 */
final class DevUiBatteries {

    private DevUiBatteries() {
    }

    static final String STYLE = """
                #webhooks-status:empty, #webhooks-note:empty, #flags-status:empty, #flags-note:empty, #flags-message:empty { display: none; }
                #webhooks-status.error, #flags-status.error, #flags-message.error { color: var(--red); }
                #webhooks-note, #flags-note { margin: 4px 0 0; }
                .delivery-state { font-weight: 600; }
                .delivery-state.failed { color: var(--red); }
                .delivery-state.pending { color: var(--amber); }
                .flag-rule { display: flex; flex-wrap: wrap; gap: 4px; }
                .flag-tag { padding: 1px 6px; border: 1px solid var(--line); border-radius: 4px; font-size: 12px; }
                .flag-state { font-weight: 600; }
                .flag-state.off { color: var(--muted); font-weight: 400; }
                #firebase-status:empty, #firebase-note:empty { display: none; }
                #firebase-status.error { color: var(--red); }
                #firebase-note { margin: 4px 0 0; }
            """;

    static final String MARKUP = """
                <section id="webhooks-section" aria-labelledby="webhooks-title" hidden>
                  <div class="head">
                    <div><h2 id="webhooks-title">Webhooks</h2><p class="hint">The endpoints subscribers added, and the latest deliveries to them. Secrets are never shown.</p>
                      <p id="webhooks-note" class="hint"></p></div>
                    <button type="button" id="webhooks-refresh">Refresh</button>
                  </div>
                  <p id="webhooks-status" class="hint" role="status">Loading webhooks…</p>
                  <div class="scroll"><table class="jobs clients" id="endpoints-table" aria-label="Webhook endpoints" hidden><thead><tr><th>Endpoint</th><th>Events</th><th>State</th><th>Added</th></tr></thead><tbody id="endpoints"></tbody></table></div>
                  <div class="scroll"><table class="jobs clients" id="deliveries-table" aria-label="Webhook deliveries" hidden><thead><tr><th>Delivery</th><th>Endpoint</th><th>State</th><th>Last attempt</th></tr></thead><tbody id="deliveries"></tbody></table></div>
                </section>
                <section id="flags-section" aria-labelledby="flags-title" hidden>
                  <div class="head">
                    <div><h2 id="flags-title">Flags</h2><p class="hint">Every feature flag and who it's on for. Flags in configuration are fixed; database flags can be turned on or off here.</p>
                      <p id="flags-note" class="hint"></p></div>
                    <button type="button" id="flags-refresh">Refresh</button>
                  </div>
                  <p id="flags-status" class="hint" role="status">Loading flags…</p>
                  <p id="flags-message" class="hint" role="status" aria-live="polite"></p>
                  <div class="scroll"><table class="jobs clients" id="flags-table" aria-labelledby="flags-title" hidden><thead><tr><th>Flag</th><th>On for</th><th>Set in</th><th></th></tr></thead><tbody id="flags"></tbody></table></div>
                </section>
                <section id="firebase-section" aria-labelledby="firebase-title" hidden>
                  <div class="head">
                    <div><h2 id="firebase-title">Firebase</h2><p class="hint">The Firebase ID tokens, session cookies and App Check tokens the app checked, the pushes it sent, and the changes it made to users, newest first. Tokens are never shown.</p>
                      <p id="firebase-note" class="hint"></p></div>
                    <button type="button" id="firebase-refresh">Refresh</button>
                  </div>
                  <p id="firebase-status" class="hint" role="status">Loading Firebase…</p>
                  <div class="scroll"><table class="jobs clients" id="firebase-table" aria-labelledby="firebase-title" hidden><thead><tr><th>Check</th><th>Who</th><th>Result</th><th>When</th></tr></thead><tbody id="firebase-checks"></tbody></table></div>
                </section>
            """;

    static final String SCRIPT = """
                const webhooksSection = document.getElementById("webhooks-section");
                const webhooksRefresh = document.getElementById("webhooks-refresh");
                const webhooksStatus = document.getElementById("webhooks-status");
                function endpointRow(e) {
                  const state = e.enabled ? [el("div", { className: "delivery-state" }, "Enabled"), e.failures ? el("div", { className: "facts warn" }, e.failures + " failed in a row") : null]
                    : [el("div", { className: "delivery-state failed" }, "Turned off"), el("div", { className: "facts" }, e.disabledReason || "")];
                  return el("tr", {},
                    cellIn("Endpoint", "", el("code", { className: "job-name" }, e.url), el("div", { className: "facts" }, [e.description, e.tenant && "tenant " + e.tenant].filter(Boolean).join(" · ") || e.id)),
                    cellIn("Events", "wide", el("div", { className: "flag-rule" }, ...e.events.map(name => el("code", { className: "flag-tag" }, name)))),
                    cellIn("State", "wide", ...state),
                    cellIn("Added", "wide seen", stamp(e.createdAt)));
                }
                function deliveryRow(d) {
                  const label = { PENDING: "Pending", SUCCEEDED: "Delivered", FAILED: "Failed" }[d.status] || d.status;
                  const answer = d.responseStatus ? "Answered " + d.responseStatus : d.error ? "" : "Not sent yet";
                  return el("tr", {},
                    cellIn("Delivery", "", el("div", { className: "job-name" }, d.event), el("code", { className: "facts" }, d.id)),
                    cellIn("Endpoint", "wide", el("code", {}, d.url || d.endpointId)),
                    cellIn("State", "wide", el("div", { className: "delivery-state " + d.status.toLowerCase() }, label),
                      el("div", { className: "facts" }, [answer, d.attempts === 1 ? "1 attempt" : d.attempts + " attempts"].filter(Boolean).join(" · ")),
                      d.error ? el("div", { className: "facts warn" }, d.error) : null),
                    cellIn("Last attempt", "wide seen", d.lastAttemptAt ? stamp(d.lastAttemptAt) : el("span", { className: "none" }, "None"),
                      el("div", { className: "facts" }, "Sent ", stamp(d.createdAt))));
                }
                function loadWebhooks() {
                  loadSection("/_marlin/api/webhooks", webhooksSection, webhooksRefresh, webhooksStatus, "webhooks", data => {
                    document.getElementById("webhooks-note").textContent = "Up to " + data.attempts + " attempts (" + data.backoff + "), " + words(data.timeout)
                      + " to answer; an endpoint is turned off after " + data.disableAfter + " failed deliveries in a row. Deliveries are deleted after " + words(data.retention) + ".";
                    webhooksStatus.textContent = data.endpoints.length ? ""
                      : "No endpoints yet. Add one with POST /webhooks/endpoints, then webhooks.send(\\"order.paid\\", data) delivers to it.";
                    document.getElementById("endpoints-table").hidden = !data.endpoints.length;
                    document.getElementById("endpoints").replaceChildren(...data.endpoints.map(endpointRow));
                    document.getElementById("deliveries-table").hidden = !data.deliveries.length;
                    document.getElementById("deliveries").replaceChildren(...data.deliveries.map(deliveryRow));
                  });
                }
                webhooksRefresh.addEventListener("click", loadWebhooks);

                const flagsSection = document.getElementById("flags-section");
                const flagsRefresh = document.getElementById("flags-refresh");
                const flagsStatus = document.getElementById("flags-status");
                const flagsMessage = document.getElementById("flags-message");
                function onFor(f) {
                  if (!f.enabled) return [el("span", { className: "flag-state off" }, "Off for everyone"), el("div", { className: "facts" }, "enabled: false")];
                  if (f.everyone) return [el("span", { className: "flag-state" }, "Everyone")];
                  const tags = [];
                  f.roles.forEach(r => tags.push(el("span", { className: "flag-tag" }, "role " + r)));
                  f.tenants.forEach(t => tags.push(el("span", { className: "flag-tag" }, "tenant " + t)));
                  if (f.accounts) tags.push(el("span", { className: "flag-tag" }, f.accounts === 1 ? "1 account" : f.accounts + " accounts"));
                  if (f.percentage) tags.push(el("span", { className: "flag-tag" }, f.percentage + "% of accounts"));
                  return tags.length ? [el("div", { className: "flag-rule" }, ...tags)] : [el("span", { className: "flag-state off" }, "No one")];
                }
                function flagRow(f) {
                  const actions = el("td", { className: "actions" });
                  if (f.source === "database") {
                    const on = f.enabled && f.everyone;
                    const toggle = el("button", { type: "button", textContent: on ? "Turn off" : "Turn on for everyone" });
                    toggle.setAttribute("aria-label", (on ? "Turn off " : "Turn on for everyone ") + f.name);
                    toggle.addEventListener("click", () => {
                      toggle.disabled = true;
                      devPost("/_marlin/api/flags/toggle?name=" + encodeURIComponent(f.name))
                        .then(() => { flagsMessage.className = "hint"; flagsMessage.textContent = f.name + (on ? " is off." : " is on for everyone."); loadFlags(); })
                        .catch(e => { flagsMessage.className = "hint error"; flagsMessage.textContent = "Couldn't change " + f.name + ": " + e.message; toggle.disabled = false; });
                    });
                    actions.append(toggle);
                  }
                  return el("tr", {},
                    cellIn("Flag", "", el("code", { className: "job-name" }, f.name), f.description ? el("div", { className: "facts" }, f.description) : null,
                      f.client ? null : el("div", { className: "facts" }, "Hidden from clients")),
                    cellIn("On for", "wide", ...onFor(f)),
                    cellIn("Set in", "wide", f.source === "config" ? el("span", {}, "Configuration") : el("span", {}, "Database"),
                      f.updatedAt ? el("div", { className: "facts" }, "Changed ", stamp(f.updatedAt), f.updatedBy ? " by " + f.updatedBy : "") : null),
                    actions);
                }
                function loadFlags() {
                  loadSection("/_marlin/api/flags", flagsSection, flagsRefresh, flagsStatus, "flags", data => {
                    document.getElementById("flags-note").textContent = data.unknownRouteFlags.length
                      ? "Routes name flags nobody set, so they answer 404: " + data.unknownRouteFlags.join(", ") + "." : "";
                    flagsStatus.textContent = data.flags.length ? ""
                      : "No flags yet. Add them under marlin.flags in application.yml, or with PUT /flags/{name}.";
                    document.getElementById("flags-table").hidden = !data.flags.length;
                    document.getElementById("flags").replaceChildren(...data.flags.map(flagRow));
                  });
                }
                flagsRefresh.addEventListener("click", loadFlags);

                const firebaseSection = document.getElementById("firebase-section");
                const firebaseRefresh = document.getElementById("firebase-refresh");
                const firebaseStatus = document.getElementById("firebase-status");
                const CHECKS = { "id-token": "ID token", "session-cookie": "Session cookie", "app-check": "App Check", "push": "Push",
                  "custom-token": "Custom token", "make-session-cookie": "New session cookie", "user-disable": "User disabled",
                  "user-enable": "User enabled", "user-delete": "User deleted", "user-revoke": "Sessions revoked", "user-claims": "Claims set" };
                const MADE = new Set(["custom-token", "make-session-cookie", "user-disable", "user-enable", "user-delete", "user-revoke", "user-claims"]);
                function firebaseRow(c) {
                  return el("tr", {},
                    cellIn("Check", "", el("div", { className: "job-name" }, CHECKS[c.kind] || c.kind)),
                    cellIn("Who", "wide", c.who ? el("code", {}, c.who) : el("span", { className: "none" }, "Not verified")),
                    cellIn("Result", "wide", c.ok ? el("div", { className: "delivery-state" }, c.kind === "push" ? "Sent" : MADE.has(c.kind) ? "Done" : "Accepted")
                      : el("div", { className: "delivery-state failed" }, MADE.has(c.kind) ? "Failed" : "Refused"), c.reason ? el("div", { className: "facts warn" }, c.reason) : null),
                    cellIn("When", "wide seen", stamp(c.at)));
                }
                function loadFirebase() {
                  loadSection("/_marlin/api/firebase", firebaseSection, firebaseRefresh, firebaseStatus, "Firebase checks", data => {
                    const on = [data.signIn && "sign-in with ID tokens" + (data.sessionCookie ? " and the " + data.sessionCookie + " session cookie" : ""),
                      data.emulator && "the Auth emulator's unsigned tokens", data.appCheck && "App Check" + (data.limitedUse ? " (also limited-use tokens)" : ""), data.push && "push through FCM", data.users && "custom tokens and users",
                      data.checkRevoked && "revoked-token checks"].filter(Boolean);
                    document.getElementById("firebase-note").textContent = "Project " + (data.projectId || "not set (marlin.firebase.project-id)")
                      + (data.projectNumber ? ", number " + data.projectNumber : "") + ". In use: " + (on.join(", ") || "nothing") + ".";
                    firebaseStatus.textContent = data.checks.length ? ""
                      : "No checks yet. Call a signed-in route with Authorization: Bearer and a Firebase ID token, or an App Check route with X-Firebase-AppCheck, or send a push.";
                    document.getElementById("firebase-table").hidden = !data.checks.length;
                    document.getElementById("firebase-checks").replaceChildren(...data.checks.map(firebaseRow));
                  });
                }
                firebaseRefresh.addEventListener("click", loadFirebase);

                document.addEventListener("visibilitychange", () => { if (!document.hidden) { loadWebhooks(); loadFlags(); loadFirebase(); } });
                window.addEventListener("hashchange", () => {
                  const at = location.hash.split("/")[0];
                  if (at === "#webhooks-section") loadWebhooks();
                  if (at === "#flags-section") loadFlags();
                  if (at === "#firebase-section") loadFirebase();
                });
                loadWebhooks();
                loadFlags();
                loadFirebase();
            """;
}
