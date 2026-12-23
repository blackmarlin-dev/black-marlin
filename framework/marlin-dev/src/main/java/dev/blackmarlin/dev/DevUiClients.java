package dev.blackmarlin.dev;

/**
 * The Dev UI's Devices and Networks sections (ADR 0059): the devices accounts sign in on, from
 * {@code /_marlin/api/devices}, which marlin-devices serves, and the addresses they come from,
 * from {@code /_marlin/api/network}, which marlin-network serves. Each answers 404 without its
 * module, and its section stays hidden. They reuse the Jobs section's table styles, which turn
 * rows into cards on narrow screens.
 */
final class DevUiClients {

    private DevUiClients() {
    }

    static final String STYLE = """
                #devices-status:empty, #devices-note:empty, #network-status:empty, #network-note:empty { display: none; }
                #devices-status.error, #network-status.error { color: var(--red); }
                #devices-note, #network-note { margin: 4px 0 0; }
                .client-state { font-weight: 600; }
                .client-state.out { color: var(--muted); font-weight: 400; }
                .client-flags { display: flex; flex-wrap: wrap; gap: 4px; }
                .client-flag { padding: 1px 6px; border: 1px solid var(--amber); border-radius: 4px; color: var(--amber); font-size: 12px; font-weight: 600; }
                .clients td.seen { white-space: nowrap; }
            """;

    static final String MARKUP = """
                <section id="devices-section" aria-labelledby="devices-title" hidden>
                  <div class="head">
                    <div><h2 id="devices-title">Devices</h2><p class="hint">The devices accounts sign in on, most recently seen first. The device's details are what its client declared.</p>
                      <p id="devices-note" class="hint"></p></div>
                    <button type="button" id="devices-refresh">Refresh</button>
                  </div>
                  <p id="devices-status" class="hint" role="status">Loading devices…</p>
                  <div class="scroll"><table class="jobs clients" id="devices-table" aria-labelledby="devices-title" hidden><thead><tr><th>Device</th><th>Account</th><th>State</th><th>Last seen</th></tr></thead><tbody id="devices"></tbody></table></div>
                </section>
                <section id="network-section" aria-labelledby="network-title" hidden>
                  <div class="head">
                    <div><h2 id="network-title">Networks</h2><p class="hint">The addresses signed-in accounts come from: one row per account, device and address, most recent first.</p>
                      <p id="network-note" class="hint"></p></div>
                    <button type="button" id="network-refresh">Refresh</button>
                  </div>
                  <p id="network-status" class="hint" role="status">Loading networks…</p>
                  <div class="scroll"><table class="jobs clients" id="network-table" aria-labelledby="network-title" hidden><thead><tr><th>Address</th><th>Network</th><th>Place</th><th>Flags</th><th>Account</th><th>Seen</th></tr></thead><tbody id="sightings"></tbody></table></div>
                </section>
            """;

    static final String SCRIPT = """
                // ISO-8601 durations as words, in the largest whole unit: PT720H is "30 days", PT5M "5 minutes".
                function words(iso) {
                  const m = /^P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:([\\d.]+)S)?)?$/.exec(iso || "");
                  if (!m) return iso;
                  const seconds = (Number(m[1] || 0) * 86400) + (Number(m[2] || 0) * 3600) + (Number(m[3] || 0) * 60) + Number(m[4] || 0);
                  const unit = [[86400, "day"], [3600, "hour"], [60, "minute"], [1, "second"]].find(([size]) => seconds >= size && seconds % size === 0);
                  if (!unit) return iso;
                  const n = seconds / unit[0];
                  return n + " " + unit[1] + (n === 1 ? "" : "s");
                }
                const cellIn = (label, cls, ...children) => { const c = el("td", { className: cls }, ...children); c.dataset.label = label; return c; };
                function loadSection(url, section, button, status, what, render) {
                  button.disabled = true;
                  getJson(url).then(data => {
                    if (!data) { section.hidden = true; return; }
                    section.hidden = false;
                    status.className = "hint";
                    render(data);
                  }).catch(e => {
                    section.hidden = false;
                    status.className = "hint error";
                    status.textContent = "Couldn't load the " + what + " (" + e.message + "). Is the app still running?";
                  }).finally(() => { button.disabled = false; });
                }

                const devicesSection = document.getElementById("devices-section");
                const devicesRefresh = document.getElementById("devices-refresh");
                const devicesStatus = document.getElementById("devices-status");
                function deviceState(d) {
                  if (d.signedOut) return [el("div", { className: "client-state out" }, "Signed out"), el("div", { className: "facts" }, stamp(d.signedOut))];
                  const out = [];
                  if (d.trustedUntil) out.push(el("div", { className: "client-state" }, "Trusted"), el("div", { className: "facts" }, "Skips the second factor until ", stamp(d.trustedUntil)));
                  else out.push(el("div", { className: "client-state" }, "Signed in"));
                  if (d.isNew) out.push(el("div", { className: "facts warn" }, "New: DeviceContext.isNew() is true"));
                  return out;
                }
                function deviceRow(d) {
                  const about = [d.platform, d.os, d.browser, d.model, d.appVersion && "app " + d.appVersion].filter(Boolean).join(" · ");
                  return el("tr", {},
                    cellIn("Device", "", el("div", { className: "job-name" }, d.name), el("div", { className: "facts" }, about || "Declared nothing")),
                    cellIn("Account", "wide", el("code", {}, d.account)),
                    cellIn("State", "wide", ...deviceState(d)),
                    cellIn("Last seen", "wide seen", stamp(d.lastSeen), el("div", { className: "facts" }, "First ", stamp(d.firstSeen))));
                }
                function loadDevices() {
                  loadSection("/_marlin/api/devices", devicesSection, devicesRefresh, devicesStatus, "devices", data => {
                    document.getElementById("devices-note").textContent = "New devices: " + data.newDevice
                      + (data.newDevice === "notify" ? (data.notice ? " (by " + data.notice + ")" : " (no notice: add marlin-mail or a NewDeviceNotice)") : "")
                      + ". Trusted for " + words(data.trustFor) + ", new for " + words(data.newFor) + ", deleted after " + words(data.retention) + " unseen.";
                    devicesStatus.textContent = data.devices.length ? ""
                      : "No devices yet. Sign in with an X-Device-Id header, as the generated TypeScript client does, and the device shows here.";
                    document.getElementById("devices-table").hidden = !data.devices.length;
                    document.getElementById("devices").replaceChildren(...data.devices.map(deviceRow));
                  });
                }
                devicesRefresh.addEventListener("click", loadDevices);

                const networkSection = document.getElementById("network-section");
                const networkRefresh = document.getElementById("network-refresh");
                const networkStatus = document.getElementById("network-status");
                function flags(s) {
                  const on = [["tor", "Tor"], ["vpn", "VPN"], ["proxy", "Proxy"], ["hosting", "Hosting"]].filter(([k]) => s[k] === true)
                    .map(([, label]) => el("span", { className: "client-flag" }, label));
                  return on.length ? [el("div", { className: "client-flags" }, ...on)] : [el("span", { className: "none" }, "None known")];
                }
                function sightingRow(s) {
                  const d = s.details || {};
                  const place = [d.city, d.region, d.country].filter(Boolean).join(", ");
                  return el("tr", {},
                    cellIn("Address", "", el("code", { className: "job-name" }, s.ip), el("div", { className: "facts" }, "IPv" + s.version)),
                    cellIn("Network", "wide", d.isp ? el("div", {}, d.isp) : el("span", { className: "none" }, "Unknown"),
                      d.asn ? el("div", { className: "facts" }, "AS" + d.asn) : null),
                    cellIn("Place", "wide", place ? el("div", {}, place) : el("span", { className: "none" }, "Unknown")),
                    cellIn("Flags", "wide", ...flags(s)),
                    cellIn("Account", "wide", el("code", {}, s.accountId), el("div", { className: "facts" }, s.deviceId ? "Device " + s.deviceId.slice(0, 8) : "No device")),
                    cellIn("Seen", "wide seen", stamp(s.lastSeen), el("div", { className: "facts" }, s.count === 1 ? "Once" : s.count + " times", ", first ", stamp(s.firstSeen))));
                }
                function source(label, file, setting) {
                  if (!file) return label + ": none (set " + setting + ")";
                  return label + ": " + (file.type || "loaded") + (file.built ? ", built " + new Date(file.built).toLocaleDateString() : "");
                }
                function loadNetwork() {
                  loadSection("/_marlin/api/network", networkSection, networkRefresh, networkStatus, "networks", data => {
                    const tor = !data.tor.enabled ? "off" : data.tor.loaded ? data.tor.addresses.toLocaleString() + " exits" : "not downloaded yet";
                    document.getElementById("network-note").textContent = [
                      source("ASN file", data.asnDatabase, "marlin.network.asn-database"),
                      source("City file", data.cityDatabase, "marlin.network.city-database"),
                      "Tor list: " + tor,
                      "VPN and proxy: " + (data.intelligence ? "from your NetworkIntelligence" : "unknown (no NetworkIntelligence)"),
                      "Written at most every " + words(data.touchEvery) + ", deleted after " + words(data.retention) + " unseen"].join(". ") + ".";
                    networkStatus.textContent = data.sightings.length ? ""
                      : "No sightings yet. Requests from signed-in callers show here, one row per account, device and address.";
                    document.getElementById("network-table").hidden = !data.sightings.length;
                    document.getElementById("sightings").replaceChildren(...data.sightings.map(sightingRow));
                  });
                }
                networkRefresh.addEventListener("click", loadNetwork);

                document.addEventListener("visibilitychange", () => { if (!document.hidden) { loadDevices(); loadNetwork(); } });
                window.addEventListener("hashchange", () => {
                  const at = location.hash.split("/")[0];
                  if (at === "#devices-section") loadDevices();
                  if (at === "#network-section") loadNetwork();
                });
                loadDevices();
                loadNetwork();
            """;
}
