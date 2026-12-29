// The runtime of a client written by `marlin ts-client`: requests, errors, retries, idempotency
// keys, forms and paging. It's the same in every generated client; don't edit it.
/** Sends `Authorization: Bearer <token>`, with a fixed token or one read on each request. */
export function bearer(token) {
    return {
        async apply(headers) {
            const value = typeof token === "function" ? await token() : token;
            if (value)
                headers.set("Authorization", `Bearer ${value}`);
        },
    };
}
/**
 * A call that failed: the server answered an error (`status` and its problem document), the
 * body failed its checks before sending (400, with `fields`), or the server couldn't be reached
 * (status 0, with `cause`).
 */
export class ApiError extends Error {
    status;
    title;
    detail;
    type;
    problem;
    /** Each invalid field and its message, such as `fields.email`. */
    fields;
    /** The response, when the server answered. */
    response;
    constructor(status, problem, response, cause) {
        const title = problem.title ?? (status === 0 ? "The server couldn't be reached" : `HTTP ${status}`);
        super(problem.detail ? `${title}: ${problem.detail}` : title, cause === undefined ? undefined : { cause });
        this.name = "ApiError";
        this.status = status;
        this.title = title;
        this.detail = problem.detail;
        this.type = problem.type;
        this.problem = problem;
        this.response = response;
        const fields = {};
        for (const e of problem.errors ?? []) {
            if (!(e.field in fields))
                fields[e.field] = e.message;
        }
        this.fields = fields;
    }
    /**
     * Whether `error` is an ApiError: with `status` when one is given, or matching a declared error,
     * such as `ApiError.is(error, errors.OrderNotFound)`, by status and its type or title.
     */
    static is(error, status) {
        if (!(error instanceof ApiError))
            return false;
        if (status === undefined)
            return true;
        if (typeof status === "number")
            return error.status === status;
        return error.status === status.status
            && (status.type === undefined || error.type === status.type)
            && (status.title === undefined || error.title === status.title);
    }
}
function pending(exchange) {
    const data = exchange.then((r) => r.data);
    // A call used only through result() shouldn't report its error as unhandled.
    data.catch(() => { });
    return Object.assign(data, {
        result: () => exchange.then((r) => ({ ok: true, data: r.data, error: null, status: r.response?.status ?? 200, response: r.response }), (e) => {
            if (!(e instanceof ApiError))
                throw e;
            return { ok: false, data: null, error: e, status: e.status, response: e.response };
        }),
    });
}
const RETRIED = new Set([429, 502, 503, 504]);
/** Sends calls for a generated client. */
export class Client {
    options;
    base;
    /** The fingerprint of the API this client was generated for, if it knows it. */
    fingerprint;
    staleSeen = false;
    // For an app with devices (ADR 0059): the device's key, and its details until they're sent.
    devices;
    deviceKey = null;
    deviceInfo = null;
    constructor(options, api, features = {}) {
        if (!options || !options.baseUrl) {
            throw new TypeError("createClient needs a baseUrl, such as createClient({ baseUrl: \"https://api.example.com\" }).");
        }
        this.options = options;
        this.base = options.baseUrl.replace(/\/+$/, "");
        this.fingerprint = api;
        this.devices = features.devices === true && options.device !== false;
        options.auth?.attach?.(this);
        options.cache?.attach?.(this);
    }
    /** Adds the device's key, and on the first request its details, for an app with devices. */
    async deviceHeaders(h) {
        const device = this.options.device || {};
        this.deviceKey ??= deviceKey(device.storage);
        h.set("X-Device-Id", await this.deviceKey);
        if (!this.deviceInfo) {
            this.deviceInfo = (async () => {
                const info = { ...browserDevice(), ...(device.appVersion ? { appVersion: device.appVersion } : {}) };
                try {
                    Object.assign(info, await device.info?.());
                }
                catch {
                    // The app's own details failed: send what the client found.
                }
                return base64url(new TextEncoder().encode(JSON.stringify(info)));
            })();
            const details = await this.deviceInfo;
            if (details)
                h.set("X-Marlin-Device", details);
        }
    }
    /** Tells, once, when the server's API isn't the one this client was generated for. */
    checkApi(response) {
        const server = response.headers.get("Marlin-Api");
        if (this.staleSeen || !this.fingerprint || !server || server === this.fingerprint)
            return;
        this.staleSeen = true;
        const api = { client: this.fingerprint, server };
        if (this.options.onStaleApi) {
            this.options.onStaleApi(api);
        }
        else {
            console.warn(`The API has changed since this client was generated (client ${api.client}, server ${api.server}). ` +
                "Generate it again with marlin ts-client, or update the package. Calls still go ahead.");
        }
    }
    call(route, args, options = {}) {
        if (route.returns === "events") {
            throw new TypeError(`${route.method} ${route.path} is an event stream: call it with handlers, such as ` +
                "api.group.name(args, { onEvent(event) { ... } }).");
        }
        const changes = route.method !== "GET" && route.method !== "HEAD";
        return pending(this.exchange(route, args, options).then((r) => {
            if (changes)
                this.tellCache(() => this.options.cache?.changed(route, args ?? {}, r.data));
            return r;
        }).catch(async (e) => {
            if (e instanceof ApiError)
                await this.options.onError?.(e, { method: route.method, path: route.path });
            throw e;
        }));
    }
    async exchange(route, args, options) {
        const values = args ?? {};
        const url = this.url(route, values);
        const headers = new Headers();
        for (const [name, where] of Object.entries(route.params)) {
            const value = values[name];
            if (where === "header" && value !== undefined && value !== null)
                headers.set(name, String(value));
        }
        let body;
        if (route.body) {
            const value = values.body;
            if ((options.validate ?? this.options.validate ?? true) && route.validate && value !== undefined) {
                const result = route.validate(value);
                if (!result.ok) {
                    const errors = Object.entries(result.fields).map(([field, message]) => ({ field, message }));
                    throw new ApiError(400, { title: "Invalid request", status: 400, detail: "Some fields aren't valid; nothing was sent.", errors });
                }
            }
            body = encode(route.body, value, headers);
        }
        if (route.idempotent)
            headers.set("Idempotency-Key", uuid());
        const retries = isSafe(route) ? options.retries ?? this.options.retries ?? 2 : 0;
        return this.send(route, url, headers, body, options, retries);
    }
    /**
     * Opens a route's server-sent events with fetch, so the client's headers and credentials go
     * with it, and reconnects when the connection drops, sending Last-Event-ID.
     */
    events(route, args, handlers, options = {}) {
        const stop = new AbortController();
        if (options.signal?.aborted)
            stop.abort();
        options.signal?.addEventListener("abort", () => stop.abort(), { once: true });
        let lastEventId = options.lastEventId;
        let retry = options.retry ?? 3_000;
        const run = async () => {
            for (let failures = 0; !stop.signal.aborted;) {
                let wait = retry;
                try {
                    const headers = { ...options.headers, Accept: "text/event-stream" };
                    if (lastEventId !== undefined)
                        headers["Last-Event-ID"] = lastEventId;
                    const { response } = await this.exchange(route, args, { headers, signal: stop.signal, timeout: options.timeout, retries: 0, validate: false });
                    if (!response?.body) {
                        throw new ApiError(0, { title: "This fetch can't stream responses",
                            detail: "Server-sent events need a fetch whose Response has a body stream, such as a browser's, Node's or Bun's." });
                    }
                    failures = 0;
                    handlers.onOpen?.();
                    await readEvents(response.body, stop.signal, (event) => {
                        if (event.id !== undefined)
                            lastEventId = event.id;
                        handlers.onEvent(event);
                    }, (ms) => { retry = ms; });
                    if (stop.signal.aborted)
                        return;
                    handlers.onError?.(new ApiError(0, { title: "The event stream ended", detail: `${route.method} ${route.path}` }), true);
                }
                catch (e) {
                    if (stop.signal.aborted)
                        return;
                    const error = e instanceof ApiError ? e : new ApiError(0, { title: "The event stream failed", detail: String(e) }, undefined, e);
                    const retrying = error.status === 0 || RETRIED.has(error.status);
                    handlers.onError?.(error, retrying);
                    if (!retrying)
                        return;
                    wait = (error.response && retryAfter(error.response)) ?? Math.max(retry, backoff(failures++));
                }
                await abortableSleep(wait, stop.signal);
            }
        };
        const closed = run();
        return {
            close: () => stop.abort(),
            get lastEventId() { return lastEventId; },
            closed,
        };
    }
    // Open sockets, so a change of user reconnects them as the new one.
    live = new Set();
    /**
     * Opens a WebSocket (ADR 0069) with typed messages both ways. It reconnects when the
     * connection drops, getting a fresh ticket from POST /_marlin/socket-ticket each time when the
     * client signs in, since a browser can't send headers with a WebSocket.
     */
    socket(def, args, options = {}) {
        this.socketUrl(def, args);
        const socket = new LiveSocket(this, def, args, options, (s) => this.live.delete(s));
        this.live.add(socket);
        return socket;
    }
    /** A socket's address, ws: or wss:, with its query values and a ticket. */
    socketUrl(def, args, ticket) {
        const query = new URLSearchParams();
        for (const [name, required] of Object.entries(def.query)) {
            const value = args?.[name];
            if (value === undefined || value === null || value === "") {
                if (required)
                    throw new TypeError(`WS ${def.path} needs ${name}.`);
                continue;
            }
            query.append(name, String(value));
        }
        if (ticket)
            query.set("ticket", ticket);
        const where = globalThis.location?.href;
        if (!/^https?:/i.test(this.base) && !where) {
            throw new TypeError(`A socket needs an absolute baseUrl, such as "https://api.example.com", not "${this.base}".`);
        }
        const base = new URL(this.base || "/", where).href.replace(/\/+$/, "").replace(/^http/i, "ws");
        const search = query.toString();
        return base + def.path + (search ? `?${search}` : "");
    }
    /** A single-use ticket for the signed-in caller, or undefined when nobody is signed in. */
    async socketTicket() {
        if (!this.options.auth)
            return undefined;
        try {
            const { data } = await this.exchange(TICKET, undefined, { retries: 1 });
            return data.ticket;
        }
        catch (e) {
            // Signed out: connect as nobody, which a @Public socket allows.
            if (e instanceof ApiError && e.status === 401)
                return undefined;
            throw e;
        }
    }
    /**
     * The signed-in user changed: a cache forgets what it held, which was the last user's. The
     * generated tokens() and session() call it on signing in and out.
     */
    identityChanged() {
        this.tellCache(() => this.options.cache?.reset());
        for (const socket of this.live)
            socket.restart();
    }
    tellCache(tell) {
        try {
            tell();
        }
        catch (e) {
            // A cache's failure isn't the call's.
            console.error("The client's cache failed to update", e);
        }
    }
    /** Every page of a keyset-paged route, following `next` until there's none. */
    async *pages(route, args, options) {
        let cursor = args?.cursor ?? undefined;
        for (;;) {
            const page = (await this.call(route, { ...args, cursor }, options));
            yield page;
            if (!page.next)
                return;
            cursor = page.next;
        }
    }
    /** The address of a route with these arguments, plus `query`, such as for a link to open. */
    href(route, args, query) {
        const url = this.url(route, args ?? {});
        const extra = new URLSearchParams(query ?? {}).toString();
        return extra ? url + (url.includes("?") ? "&" : "?") + extra : url;
    }
    url(route, values) {
        let path = route.path;
        const query = new URLSearchParams();
        for (const [name, where] of Object.entries(route.params)) {
            const value = values[name];
            if (where === "path") {
                if (value === undefined || value === null || value === "") {
                    throw new TypeError(`${route.method} ${route.path} needs ${name}.`);
                }
                path = path.replace(`{${name}}`, encodeURIComponent(String(value)));
            }
            else if (where === "query" && value !== undefined && value !== null) {
                for (const item of Array.isArray(value) ? value : [value])
                    query.append(name, String(item));
            }
        }
        const search = query.toString();
        return this.base + path + (search ? `?${search}` : "");
    }
    async send(route, url, headers, body, options, retries) {
        const auth = options.auth === false ? undefined : this.options.auth;
        let recoveries = 0;
        for (let attemptNo = 0;; attemptNo++) {
            const h = new Headers(headers);
            const shared = typeof this.options.headers === "function" ? await this.options.headers() : this.options.headers;
            for (const [k, v] of Object.entries(shared ?? {}))
                if (!h.has(k))
                    h.set(k, v);
            for (const [k, v] of Object.entries(options.headers ?? {}))
                h.set(k, v);
            if (!h.has("Accept"))
                h.set("Accept", "application/json, application/problem+json");
            await auth?.apply(h, route.method);
            if (this.devices)
                await this.deviceHeaders(h);
            const timeout = options.timeout ?? this.options.timeout ?? 30_000;
            const controller = new AbortController();
            const timer = setTimeout(() => controller.abort(new DOMException("timed out", "TimeoutError")), timeout);
            const onAbort = () => controller.abort(options.signal?.reason);
            options.signal?.addEventListener("abort", onAbort, { once: true });
            let request = new Request(url, {
                method: route.method,
                headers: h,
                body,
                signal: controller.signal,
                credentials: this.options.auth?.credentials,
            });
            request = (await this.options.onRequest?.(request)) ?? request;
            let response;
            try {
                response = await (this.options.fetch ?? fetch)(request);
            }
            catch (e) {
                clearTimeout(timer);
                options.signal?.removeEventListener("abort", onAbort);
                if (options.signal?.aborted)
                    throw e;
                if (attemptNo < retries) {
                    await sleep(backoff(attemptNo));
                    continue;
                }
                const timedOut = controller.signal.aborted;
                throw new ApiError(0, {
                    title: timedOut ? "The server didn't answer in time" : "The server couldn't be reached",
                    detail: timedOut ? `No answer within ${timeout} ms.` : `${route.method} ${url}`,
                }, undefined, e);
            }
            clearTimeout(timer);
            options.signal?.removeEventListener("abort", onAbort);
            this.options.auth?.observe?.(response);
            this.checkApi(response);
            await this.options.onResponse?.(response, request);
            if (response.ok) {
                // An event stream's body is read as it arrives, by events().
                if (route.returns === "events")
                    return { data: undefined, response };
                const data = await read(route, response);
                await this.options.auth?.received?.(data, route);
                return { data, response };
            }
            if (route.returns === "optional" && response.status === 404)
                return { data: null, response };
            // Asked with If-None-Match, as the query cache does: unchanged, so no data; `.result()` has the 304.
            if (response.status === 304 && request.headers.has("If-None-Match"))
                return { data: undefined, response };
            if (RETRIED.has(response.status) && attemptNo < retries) {
                await sleep(response.status === 429 ? retryAfter(response) ?? backoff(attemptNo) : backoff(attemptNo));
                continue;
            }
            const problem = await readProblem(response);
            // Twice at most: a refresh, then a step-up.
            if ((response.status === 401 || response.status === 403) && recoveries < 2 && options.recover !== false && auth?.recover) {
                recoveries++;
                if (await auth.recover(response, problem, request)) {
                    attemptNo--;
                    continue;
                }
            }
            throw new ApiError(response.status, problem, response);
        }
    }
}
const TICKET = { method: "POST", path: "/_marlin/socket-ticket", params: {}, returns: "json" };
/** Closes that reconnecting won't fix: a normal close, bad data, a policy, or a refusal (4400s) other than an expired token. */
function finalClose(code) {
    return [1000, 1003, 1007, 1008, 1009, 1010].includes(code) || (code >= 4400 && code < 4500 && code !== 4401);
}
const MAX_WAITING = 1_000;
class LiveSocket {
    client;
    def;
    args;
    options;
    done;
    state = "connecting";
    ws = null;
    stopped = false;
    restarting = false;
    failures = 0;
    timer;
    waiting = [];
    handlers = new Map();
    raw = new Set();
    states = new Set();
    closes = new Set();
    changes = new Set();
    rooms = new Map();
    presence;
    constructor(client, def, args, options, done) {
        this.client = client;
        this.def = def;
        this.args = args;
        this.options = options;
        this.done = done;
        const self = this;
        this.presence = {
            members(room) {
                const name = room ?? self.onlyRoom();
                return name === undefined ? [] : [...(self.rooms.get(name)?.values() ?? [])];
            },
            rooms: () => [...this.rooms.keys()],
            onChange: (handler) => this.add(this.changes, handler),
            setStatus: (status) => {
                if (!this.def.presence)
                    throw new TypeError(`WS ${this.def.path} doesn't track presence: put @Presence on the socket.`);
                if (this.def.presence.length > 0 && !this.def.presence.includes(status)) {
                    throw new TypeError(`A status on ${this.def.path} is one of ${this.def.presence.join(", ")}, not "${status}".`);
                }
                this.send("presence.status", { status });
            },
        };
        if (options.signal?.aborted) {
            this.stop(1000, "");
            return;
        }
        options.signal?.addEventListener("abort", () => this.close(), { once: true });
        void this.connect();
    }
    send(type, data) {
        if (!type)
            throw new TypeError("A message needs a type, such as send(\"say\", { text: \"hello\" }).");
        this.sendRaw(JSON.stringify({ type, data: data ?? null }));
    }
    sendRaw(data) {
        if (this.stopped)
            throw new Error(`The socket to ${this.def.path} is closed; open a new one.`);
        if (this.ws && this.state === "open") {
            this.ws.send(data);
            return;
        }
        if (this.waiting.length >= MAX_WAITING) {
            throw new Error(`${MAX_WAITING} messages are waiting for ${this.def.path} to connect; wait for onState("open").`);
        }
        this.waiting.push(data);
    }
    on(type, handler) {
        let set = this.handlers.get(type);
        if (!set)
            this.handlers.set(type, (set = new Set()));
        return this.add(set, handler);
    }
    onRaw(handler) {
        return this.add(this.raw, handler);
    }
    onState(handler) {
        return this.add(this.states, handler);
    }
    onClose(handler) {
        return this.add(this.closes, handler);
    }
    close(code = 1000, reason = "") {
        if (this.stopped)
            return;
        const ws = this.ws;
        this.stop(code, reason);
        ws?.close(code, reason);
    }
    /** Connects again at once, such as after the user signed in or out. */
    restart() {
        if (this.stopped)
            return;
        if (this.ws) {
            this.restarting = true;
            this.ws.close(1000, "Signing in again");
        }
        else {
            clearTimeout(this.timer);
            this.failures = 0;
            void this.connect();
        }
    }
    add(set, handler) {
        set.add(handler);
        return () => set.delete(handler);
    }
    onlyRoom() {
        if (this.rooms.size <= 1)
            return this.rooms.keys().next().value;
        throw new TypeError(`WS ${this.def.path} has several rooms (${[...this.rooms.keys()].join(", ")}): name one, such as members("${this.rooms.keys().next().value}").`);
    }
    setState(state) {
        if (this.state === state)
            return;
        this.state = state;
        this.each(this.states, (h) => h(state));
    }
    each(set, run) {
        for (const handler of [...set]) {
            try {
                run(handler);
            }
            catch (e) {
                // One handler's failure isn't the others'.
                console.error(`A handler for WS ${this.def.path} failed`, e);
            }
        }
    }
    async connect() {
        if (this.stopped)
            return;
        let opened = false;
        try {
            const ticket = await this.client.socketTicket();
            if (this.stopped)
                return;
            const Impl = this.options.WebSocket ?? globalThis.WebSocket;
            if (!Impl) {
                this.stop(1006, "No WebSocket here");
                throw new TypeError("There's no WebSocket here. Pass one: api.sockets.name(args, { WebSocket }).");
            }
            const ws = new Impl(this.client.socketUrl(this.def, this.args, ticket));
            ws.binaryType = "arraybuffer";
            this.ws = ws;
            ws.onopen = () => {
                opened = true;
                this.failures = 0;
                this.setState("open");
                for (const data of this.waiting.splice(0))
                    ws.send(data);
            };
            ws.onmessage = (event) => this.receive(event.data);
            ws.onclose = (event) => {
                if (this.ws === ws)
                    this.ws = null;
                this.dropped(event.code, event.reason, opened);
            };
        }
        catch (e) {
            if (this.stopped) {
                if (e instanceof TypeError)
                    throw e;
                return;
            }
            // The ticket couldn't be had, such as with the server unreachable: try again.
            this.dropped(1006, String(e), false);
        }
    }
    dropped(code, reason, opened) {
        if (this.stopped)
            return;
        if (this.restarting) {
            this.restarting = false;
            this.setState("connecting");
            void this.connect();
            return;
        }
        if (this.options.reconnect === false || (opened && finalClose(code)) || (!opened && code >= 4400 && code < 4500 && code !== 4401)) {
            this.stop(code, reason);
            return;
        }
        this.setState("reconnecting");
        // An expired token reconnects at once with a fresh ticket; anything else backs off, up to 30s.
        const wait = code === 4401 ? 0 : Math.min(500 * 2 ** this.failures++, 30_000) * (0.5 + Math.random() / 2);
        this.timer = setTimeout(() => void this.connect(), wait);
    }
    stop(code, reason) {
        if (this.stopped)
            return;
        this.stopped = true;
        clearTimeout(this.timer);
        this.waiting.length = 0;
        this.done(this);
        this.setState("closed");
        this.each(this.closes, (h) => h(code, reason));
    }
    receive(data) {
        let message;
        if (typeof data === "string") {
            try {
                message = JSON.parse(data);
            }
            catch {
                message = undefined;
            }
        }
        if (!message || typeof message !== "object" || typeof message.type !== "string") {
            this.each(this.raw, (h) => h(data));
            return;
        }
        const { type, data: body } = message;
        if (type.startsWith("presence."))
            this.presenceChanged(type, body);
        const set = this.handlers.get(type);
        if (set)
            this.each(set, (h) => h(body));
    }
    presenceChanged(type, data) {
        if (!data || typeof data.room !== "string")
            return;
        const room = data.room;
        let members = this.rooms.get(room);
        if (type === "presence.state") {
            members = new Map(data.members.map((m) => [m.subject, { subject: m.subject, status: m.status, since: m.since }]));
            this.rooms.set(room, members);
        }
        else if (type === "presence.joined") {
            if (!members)
                this.rooms.set(room, (members = new Map()));
            members.set(data.subject, { subject: data.subject, status: data.status, since: data.since });
        }
        else if (type === "presence.left") {
            members?.delete(data.subject);
        }
        else if (type === "presence.status") {
            const member = members?.get(data.subject);
            if (member)
                members.set(data.subject, { ...member, status: data.status });
        }
        else {
            return;
        }
        if (members && members.size === 0 && type === "presence.left")
            this.rooms.delete(room);
        const now = [...(this.rooms.get(room)?.values() ?? [])];
        this.each(this.changes, (h) => h(room, now));
    }
}
/** Called by the generated `api.chat.live()` with the chat socket and the sync call. */
export function chatLive(socket, syncCall, options = {}) {
    let cursor = options.cursor;
    const deliver = options.deliver !== false;
    const fail = options.onError ?? ((error) => console.error("The chat sync failed:", error));
    const handlers = new Set();
    // Delivered numbers waiting to go, highest per conversation, sent together at the end of the tick.
    const due = new Map();
    let flushing = false;
    let running = null;
    let again = false;
    const delivered = (conversationId, seq) => {
        if (!deliver || (due.get(conversationId) ?? 0) >= seq)
            return;
        due.set(conversationId, seq);
        if (flushing)
            return;
        flushing = true;
        queueMicrotask(() => {
            flushing = false;
            for (const [id, upTo] of due)
                socket.send("delivered", { conversationId: id, seq: upTo });
            due.clear();
        });
    };
    const sync = () => {
        if (running) {
            again = true;
            return running;
        }
        running = (async () => {
            try {
                do {
                    again = false;
                    let page;
                    do {
                        page = await syncCall(cursor === undefined ? {} : { since: cursor });
                        for (const c of page.conversations)
                            if (!c.left && c.lastSeq > c.deliveredUpTo)
                                delivered(c.id, c.lastSeq);
                        for (const m of page.messages)
                            delivered(m.conversationId, m.seq);
                        cursor = page.cursor;
                        options.onCursor?.(page.cursor);
                        for (const handler of [...handlers])
                            handler(page);
                    } while (page.more);
                } while (again);
            }
            finally {
                running = null;
            }
        })();
        return running;
    };
    const stops = [
        socket.on("message.new", (m) => delivered(m.conversationId, m.seq)),
        // A conversation made after the socket opened: join its presence room, and take what's in it.
        socket.on("conversation.new", (c) => {
            socket.send("join", { conversationId: c.id });
            if (c.lastSeq > 0)
                delivered(c.id, c.lastSeq);
        }),
        socket.onState((state) => {
            if (state === "open")
                sync().catch(fail);
        }),
    ];
    if (socket.state === "open")
        sync().catch(fail);
    return {
        socket,
        onSync(handler) {
            handlers.add(handler);
            return () => void handlers.delete(handler);
        },
        sync,
        read(conversationId, seq) {
            socket.send("read", { conversationId, seq });
        },
        get cursor() {
            return cursor;
        },
        close() {
            stops.forEach((stop) => stop());
            socket.close();
        },
    };
}
/** Keeps tokens in memory only: signed out when the page or app reloads. */
export function memoryStore() {
    const items = new Map();
    return {
        getItem: (k) => items.get(k) ?? null,
        setItem: (k, v) => void items.set(k, v),
        removeItem: (k) => void items.delete(k),
    };
}
/** Refreshed this long before the access token expires, so a call doesn't race the expiry. */
const EARLY = 30_000;
/**
 * Bearer tokens from any call that returns them (sign-in, a second factor, refresh, step-up, an
 * OAuth2 exchange), refreshed before they expire and after a 401. Concurrent calls wait for one
 * refresh; in browsers, so do other tabs (Web Locks), because refresh tokens are single-use.
 */
export function tokenAuth(routes, options = {}) {
    const store = options.store ?? memoryStore();
    const key = options.key ?? "marlin.tokens";
    let client;
    let refreshing = null;
    // Read from the store each time: another tab may have refreshed.
    const load = async () => {
        const text = await store.getItem(key);
        if (!text)
            return null;
        try {
            return JSON.parse(text);
        }
        catch {
            return null;
        }
    };
    const forget = async () => {
        await store.removeItem(key);
        client?.identityChanged();
        options.onSignedOut?.();
    };
    const fresh = (t) => t.expiresAt - EARLY > Date.now();
    const refresh = (stale) => {
        refreshing ??= locked(key, async () => {
            const now = await load();
            if (!now)
                return false;
            if (now.accessToken !== stale && fresh(now))
                return true; // refreshed meanwhile
            if (!routes.refresh || !client)
                return false;
            try {
                // received() keeps the new tokens.
                await client.call(routes.refresh, { body: { refreshToken: now.refreshToken } }, { auth: false, retries: 0 });
                return true;
            }
            catch (e) {
                // Refused: the refresh token expired, was used already, or the account was signed out.
                if (ApiError.is(e) && e.status >= 400 && e.status < 500)
                    await forget();
                return false;
            }
        }).finally(() => {
            refreshing = null;
        });
        return refreshing;
    };
    return {
        attach(c) {
            client = c;
        },
        async apply(headers) {
            let t = await load();
            if (t && !fresh(t)) {
                await refresh(t.accessToken);
                t = await load();
            }
            if (t)
                headers.set("Authorization", `Bearer ${t.accessToken}`);
        },
        async received(data, route) {
            if (isTokens(data)) {
                const kept = { accessToken: data.accessToken, refreshToken: data.refreshToken, expiresAt: Date.now() + data.expiresIn * 1000 };
                await store.setItem(key, JSON.stringify(kept));
                // Signing in, not refreshing or stepping up: cached data was someone else's, or nobody's.
                if (route !== routes.refresh && route !== routes.stepUp)
                    client?.identityChanged();
            }
            else if (route === routes.signOut) {
                await store.removeItem(key);
                client?.identityChanged();
            }
        },
        async recover(response, problem, request) {
            if (response.status !== 401)
                return false;
            if (stepUpNeeded(response))
                return stepUp(client, routes, options.onStepUp, response, problem);
            const sent = request.headers.get("Authorization")?.replace(/^Bearer /, "");
            return sent ? refresh(sent) : false;
        },
        async signedIn() {
            return (await load()) !== null;
        },
        async signOut() {
            const t = await load();
            if (t && routes.signOut && client) {
                await client.call(routes.signOut, { body: { refreshToken: t.refreshToken } }, { auth: false, retries: 0 }).result();
            }
            await forget();
        },
    };
}
/**
 * A session cookie, for a browser on the API's site (or with CORS credentials): cookies are sent,
 * and the CSRF token from the session routes goes with each request that changes things. After a
 * reload it's read again from the session route.
 */
export function sessionAuth(routes, options = {}) {
    let client;
    let csrf = null;
    let signedIn = false;
    let fetching = null;
    const load = () => {
        if (!routes.csrf || !client)
            return Promise.resolve(null);
        // received() keeps the token; not signed in leaves it null.
        fetching ??= client.call(routes.csrf, {}, { recover: false, retries: 0 }).result()
            .then(() => csrf)
            .finally(() => {
            fetching = null;
        });
        return fetching;
    };
    return {
        credentials: "include",
        attach(c) {
            client = c;
        },
        async apply(headers, method) {
            if (method === "GET" || method === "HEAD")
                return;
            if (csrf === null)
                await load();
            if (csrf)
                headers.set("X-CSRF-Token", csrf);
        },
        received(data, route) {
            if (data !== null && typeof data === "object" && typeof data.csrfToken === "string") {
                csrf = data.csrfToken;
                // Signing in, not reading the session again after a reload.
                if (!signedIn && route !== routes.csrf)
                    client?.identityChanged();
                signedIn = true;
            }
            else if (route === routes.endSession) {
                csrf = null;
                if (signedIn)
                    client?.identityChanged();
                signedIn = false;
            }
        },
        async recover(response, problem, request) {
            if (response.status === 401) {
                if (stepUpNeeded(response))
                    return stepUp(client, routes, options.onStepUp, response, problem);
                if (signedIn) {
                    csrf = null;
                    signedIn = false;
                    client?.identityChanged();
                    options.onSignedOut?.();
                }
                return false;
            }
            // A 403 on a change may be a CSRF token that went stale: read it again, and repeat if it changed.
            if (response.status === 403 && request.method !== "GET" && request.method !== "HEAD") {
                const sent = request.headers.get("X-CSRF-Token");
                csrf = null;
                const now = await load();
                return now !== null && now !== sent;
            }
            return false;
        },
        async signOut() {
            if (routes.endSession && client)
                await client.call(routes.endSession, {}, { recover: false }).result();
            csrf = null;
            if (signedIn)
                client?.identityChanged();
            signedIn = false;
            options.onSignedOut?.();
        },
    };
}
function isTokens(data) {
    if (data === null || typeof data !== "object")
        return false;
    const d = data;
    return typeof d.accessToken === "string" && typeof d.refreshToken === "string" && typeof d.expiresIn === "number";
}
/** RFC 9470: the route needs a more recent second factor, not other credentials. */
function stepUpNeeded(response) {
    return (response.headers.get("WWW-Authenticate") ?? "").includes("insufficient_user_authentication");
}
/** Asks the app for a code and posts it to the step-up route; the next sign-in comes back through received(). */
async function stepUp(client, routes, ask, response, problem) {
    if (!client || !routes.stepUp || !ask)
        return false;
    const age = /max_age=(\d+)/.exec(response.headers.get("WWW-Authenticate") ?? "")?.[1];
    let error;
    for (let tries = 0; tries < 5; tries++) {
        const answer = await ask({ problem, maxAge: age === undefined ? undefined : Number(age), error });
        if (!answer)
            return false;
        const done = await client.call(routes.stepUp, { body: answer }, { recover: false, retries: 0 }).result();
        if (done.ok)
            return true;
        if (done.error.status !== 400 && done.error.status !== 401)
            throw done.error;
        error = done.error;
    }
    return false;
}
/** Runs `task` alone across this page's tabs when the browser has Web Locks, else alone in this client. */
function locked(name, task) {
    const locks = globalThis.navigator?.locks;
    return locks ? locks.request(name, task) : task();
}
function isSafe(route) {
    return route.method === "GET" || route.method === "HEAD" || route.idempotent === true;
}
function encode(kind, value, headers) {
    if (value === undefined)
        return undefined;
    if (kind === "json") {
        headers.set("Content-Type", "application/json");
        return JSON.stringify(value);
    }
    const entries = Object.entries((value ?? {})).filter(([, v]) => v !== undefined && v !== null);
    if (kind === "form") {
        const form = new URLSearchParams();
        for (const [k, v] of entries)
            for (const item of Array.isArray(v) ? v : [v])
                form.append(k, String(item));
        return form;
    }
    const form = new FormData();
    for (const [k, v] of entries) {
        for (const item of Array.isArray(v) ? v : [v]) {
            if (typeof Blob !== "undefined" && item instanceof Blob) {
                form.append(k, item, item.name ?? k);
            }
            else if (item && typeof item === "object" && "uri" in item) {
                // React Native's FormData takes { uri, name, type } for a file.
                form.append(k, item);
            }
            else {
                form.append(k, String(item));
            }
        }
    }
    return form;
}
async function read(route, response) {
    if (route.returns === "void" || response.status === 204)
        return undefined;
    if (route.returns === "blob")
        return response.blob();
    if (route.returns === "text")
        return response.text();
    const text = await response.text();
    return text === "" ? undefined : JSON.parse(text);
}
async function readProblem(response) {
    const text = await response.text().catch(() => "");
    try {
        const parsed = JSON.parse(text);
        if (parsed && typeof parsed === "object")
            return parsed;
    }
    catch {
        // Not JSON: a proxy's error page, say.
    }
    return { status: response.status, title: response.statusText || `HTTP ${response.status}`, detail: text.slice(0, 200) || undefined };
}
function retryAfter(response) {
    const value = response.headers.get("Retry-After");
    if (!value)
        return undefined;
    const seconds = Number(value);
    const ms = Number.isFinite(seconds) ? seconds * 1000 : Date.parse(value) - Date.now();
    return Number.isFinite(ms) ? Math.min(Math.max(ms, 0), 30_000) : undefined;
}
function backoff(attemptNo) {
    return Math.min(200 * 2 ** attemptNo, 5_000) * (0.5 + Math.random() / 2);
}
function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}
function abortableSleep(ms, signal) {
    return new Promise((resolve) => {
        const done = () => {
            clearTimeout(timer);
            signal.removeEventListener("abort", done);
            resolve();
        };
        const timer = setTimeout(done, ms);
        signal.addEventListener("abort", done, { once: true });
    });
}
/** Reads server-sent events from a body until it ends or `signal` aborts. */
async function readEvents(body, signal, onEvent, onRetry) {
    const reader = body.getReader();
    const cancel = () => { reader.cancel().catch(() => { }); };
    signal.addEventListener("abort", cancel, { once: true });
    const decoder = new TextDecoder();
    let buffer = "";
    let data = [];
    let name = "";
    let id;
    const line = (text) => {
        if (text === "") {
            if (data.length > 0) {
                const raw = data.join("\n");
                let parsed = raw;
                try {
                    parsed = JSON.parse(raw);
                }
                catch {
                    // Text, not JSON.
                }
                onEvent({ name: name || "message", id, data: parsed, text: raw });
            }
            data = [];
            name = "";
            return;
        }
        if (text.startsWith(":"))
            return;
        const colon = text.indexOf(":");
        const field = colon < 0 ? text : text.slice(0, colon);
        let value = colon < 0 ? "" : text.slice(colon + 1);
        if (value.startsWith(" "))
            value = value.slice(1);
        if (field === "data")
            data.push(value);
        else if (field === "event")
            name = value;
        else if (field === "id" && !value.includes("\0"))
            id = value;
        else if (field === "retry" && /^\d+$/.test(value))
            onRetry(Number(value));
    };
    try {
        for (;;) {
            const { value, done } = await reader.read();
            if (done)
                break;
            buffer += decoder.decode(value, { stream: true });
            for (let end = buffer.indexOf("\n"); end >= 0; end = buffer.indexOf("\n")) {
                line(buffer.slice(0, end).replace(/\r$/, ""));
                buffer = buffer.slice(end + 1);
            }
        }
    }
    catch (e) {
        if (!signal.aborted)
            throw e;
    }
    finally {
        signal.removeEventListener("abort", cancel);
    }
}
const DEVICE_KEY = "marlin-device-key";
/** The device's random key: read from storage, or made once and kept there. */
async function deviceKey(storage) {
    const store = storage ?? globalThis.localStorage;
    try {
        const kept = await store?.getItem(DEVICE_KEY);
        if (kept && /^[A-Za-z0-9_-]{22,128}$/.test(kept))
            return kept;
    }
    catch {
        // Storage that can't be read, such as in a private window: a key for this page.
    }
    const bytes = new Uint8Array(16);
    crypto.getRandomValues(bytes);
    const key = base64url(bytes);
    try {
        await store?.setItem(DEVICE_KEY, key);
    }
    catch {
        // Kept for this page only.
    }
    return key;
}
/** What a browser says about itself: the browser, the OS, the timezone, the language and the screen. */
function browserDevice() {
    const g = globalThis;
    const ua = g.navigator?.userAgent ?? "";
    const data = g.navigator?.userAgentData;
    const info = {};
    if (g.document)
        info.platform = "web";
    const brand = data?.brands?.map((b) => b.brand).find((b) => !/Not.?A.?Brand|Chromium/i.test(b));
    const browser = brand ?? (/Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome"
        : /Safari\//.test(ua) ? "Safari" : undefined);
    const os = data?.platform || (/Windows/.test(ua) ? "Windows" : /iPhone|iPad/.test(ua) ? "iOS" : /Mac OS X/.test(ua) ? "macOS"
        : /Android/.test(ua) ? "Android" : /Linux/.test(ua) ? "Linux" : undefined);
    if (browser)
        info.browser = browser;
    if (os)
        info.os = os;
    try {
        info.timezone = Intl.DateTimeFormat().resolvedOptions().timeZone;
    }
    catch {
        // No Intl time zones in this runtime.
    }
    if (g.navigator?.language)
        info.language = g.navigator.language;
    if (g.screen?.width && g.screen.height)
        info.screen = `${g.screen.width}x${g.screen.height}`;
    return info;
}
function base64url(bytes) {
    let text = "";
    for (const b of bytes)
        text += String.fromCharCode(b);
    return btoa(text).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}
function uuid() {
    const c = globalThis.crypto;
    if (c?.randomUUID)
        return c.randomUUID();
    const bytes = new Uint8Array(16);
    if (c?.getRandomValues)
        c.getRandomValues(bytes);
    else
        for (let i = 0; i < 16; i++)
            bytes[i] = Math.floor(Math.random() * 256);
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
    return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}
const EMAIL = /^[^@\s]+@[^@\s]+\.[^@\s.]+$/;
/** Adds a message to `out` for each check `value` fails, under `field`, as the server's validator does. */
export function check(out, field, value, checks) {
    const add = (message, fallback) => {
        if (!(field in out))
            out[field] = message || fallback;
    };
    for (const c of checks) {
        switch (c.check) {
            case "NotNull":
                if (value === undefined || value === null)
                    add(c.message, "is required");
                break;
            case "NotBlank":
                if (value === undefined || value === null)
                    add(c.message, "is required");
                else if (typeof value === "string" && value.trim() === "")
                    add(c.message, "must not be blank");
                break;
            case "NotEmpty":
                if (value === undefined || value === null)
                    add(c.message, "is required");
                else if (size(value) === 0)
                    add(c.message, "must not be empty");
                break;
            case "Size": {
                if (value === undefined || value === null)
                    break;
                const n = size(value);
                const min = c.min ?? 0;
                const max = c.max ?? Number.MAX_SAFE_INTEGER;
                if (n === undefined || (n >= min && n <= max))
                    break;
                const unit = typeof value === "string" ? "characters" : "items";
                if (c.max === undefined)
                    add(c.message, `must have at least ${min} ${unit}`);
                else if (min === 0)
                    add(c.message, `must have at most ${max} ${unit}`);
                else
                    add(c.message, `must have between ${min} and ${max} ${unit}`);
                break;
            }
            case "Min":
                if (typeof value === "number" && value < c.value)
                    add(c.message, `must be at least ${c.value}`);
                break;
            case "Max":
                if (typeof value === "number" && value > c.value)
                    add(c.message, `must be at most ${c.value}`);
                break;
            case "Positive":
                if (typeof value === "number" && !(value > 0))
                    add(c.message, "must be greater than 0");
                break;
            case "PositiveOrZero":
                if (typeof value === "number" && !(value >= 0))
                    add(c.message, "must be 0 or more");
                break;
            case "Email":
                if (typeof value === "string" && !EMAIL.test(value))
                    add(c.message, "must be a valid email address");
                break;
            case "Pattern":
                if (typeof value === "string" && !new RegExp(`^(?:${c.regexp})$`).test(value))
                    add(c.message, `must match ${c.regexp}`);
                break;
        }
    }
}
function size(value) {
    if (typeof value === "string" || Array.isArray(value))
        return value.length;
    if (value && typeof value === "object")
        return Object.keys(value).length;
    return undefined;
}
/** Joins a path and a field the way the server names nested fields: `items[0].name`. */
export function at(path, field) {
    return typeof field === "number" ? `${path}[${field}]` : path ? `${path}.${field}` : field;
}
