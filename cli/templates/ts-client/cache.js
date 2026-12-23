/**
 * Whether a change on `route` affects a GET route at `path` that reads `reads`: the change's path
 * up to its first parameter (`PUT /orders/{id}` → `/orders`) contains the path, or they share a tag.
 */
export function affects(route, path, reads) {
    if (route.changes?.some((tag) => reads.includes(tag)))
        return true;
    const base = route.path.split("/{")[0].replace(/\/+$/, "");
    return base === "" || path === base || path.startsWith(base + "/");
}
/**
 * Keeps TanStack Query current, for teams that keep it: queries made with `call.options(args)`
 * are refreshed after the changes that affect them, and cleared on signing in and out.
 *
 * ```ts
 * const queryClient = new QueryClient();
 * const api = createClient({ baseUrl, cache: tanstack(queryClient) });
 * useQuery(api.orders.findOne.options({ id }));
 * ```
 */
export function tanstack(queryClient) {
    return {
        changed(route) {
            queryClient.invalidateQueries({
                predicate: (query) => {
                    const meta = query.meta;
                    return typeof meta?.path === "string" && affects(route, meta.path, Array.isArray(meta.reads) ? meta.reads : []);
                },
            });
        },
        reset() {
            queryClient.clear();
        },
    };
}
/**
 * Fetches a call, sending the ETag of the data the cache has, so unchanged data comes back as a
 * 304 without a body (ADR 0043).
 */
async function fetchCall(call, args, signal, etag) {
    const pending = call(args, { signal, headers: etag ? { "If-None-Match": etag } : undefined });
    if (typeof pending.result !== "function")
        return { data: await pending, etag: null, unchanged: false };
    const answer = await pending.result();
    if (!answer.ok)
        throw answer.error;
    return { data: answer.data, etag: answer.response?.headers.get("ETag") ?? null, unchanged: answer.status === 304 };
}
const PENDING = { data: undefined, error: undefined, status: "pending", fetching: false, stale: true, updatedAt: 0 };
const IDLE = { status: "idle", data: undefined, error: undefined };
/** A route as data: without its body check, a function. */
function plainRoute(route) {
    const { validate: _, ...plain } = route;
    return plain;
}
/**
 * Storage in IndexedDB, for more data than localStorage holds:
 * `createCache({ persist: { storage: indexedDbStorage() } })`.
 */
export function indexedDbStorage(database = "marlin-cache") {
    let opened = null;
    const open = () => opened ??= new Promise((resolve, reject) => {
        const request = indexedDB.open(database, 1);
        request.onupgradeneeded = () => request.result.createObjectStore("cache");
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
    });
    const run = (mode, work) => open().then((db) => new Promise((resolve, reject) => {
        const request = work(db.transaction("cache", mode).objectStore("cache"));
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => reject(request.error);
    }));
    return {
        getItem: (key) => run("readonly", (store) => store.get(key)).then((value) => (typeof value === "string" ? value : null)),
        setItem: (key, value) => run("readwrite", (store) => store.put(value, key)),
        removeItem: (key) => run("readwrite", (store) => store.delete(key)),
    };
}
/** Lets Node exit while the cache's timers wait, as in scripts and server-side rendering. */
function cacheUnref(timer) {
    timer.unref?.();
    return timer;
}
/** Sorts object keys, so `{ a, b }` and `{ b, a }` are one key. */
function cacheStable(value) {
    if (Array.isArray(value))
        return value.map(cacheStable);
    if (value === null || typeof value !== "object")
        return value;
    const out = {};
    for (const k of Object.keys(value).sort()) {
        const v = value[k];
        if (v !== undefined)
            out[k] = cacheStable(v);
    }
    return out;
}
/**
 * A query cache. Give it to the client, then query through it, or through the framework bindings
 * that `marlin ts-client --react` (or --vue, --svelte, --angular) writes:
 *
 * ```ts
 * const cache = createCache();
 * const api = createClient({ baseUrl, cache });
 * const order = cache.query(api.orders.findOne, { id });
 * order.subscribe(() => render(order.get()));
 * ```
 */
/** The server's stream of changes (ADR 0043), under the client's baseUrl. */
const LIVE_CHANGES = { method: "GET", path: "/_marlin/changes", params: {}, returns: "events" };
export function createCache(options = {}) {
    const entries = new Map();
    const staleTime = options.staleTime ?? 0;
    const gcTime = options.gcTime ?? 300_000;
    const persist = options.persist;
    const saveKey = persist?.key ?? "marlin-cache";
    let listening = false;
    let client = null;
    let offline = globalThis.navigator?.onLine === false;
    const queue = [];
    let flushing = false;
    // Counts sign-ins: a change started before one never waits in the queue after it.
    let identity = 0;
    const signedOut = () => new Error("The signed-in user changed before this change was sent.");
    // Saving waits until the saved data is loaded, so it isn't overwritten first.
    let loaded = !persist;
    // Cleared before it was loaded, as by signing in: the saved data is dropped when it arrives.
    let discard = false;
    let saveTimer = null;
    let live = null;
    let liveClosed = false;
    let liveWarned = false;
    let markRestored = () => { };
    const restored = new Promise((resolve) => {
        markRestored = resolve;
    });
    if (!persist)
        markRestored();
    const hash = (key) => JSON.stringify([options.scope?.() ?? null, ...key.map(cacheStable)]);
    const notify = (entry) => {
        for (const listener of [...entry.watchers.keys()])
            listener();
    };
    const setState = (entry, change) => {
        entry.state = { ...entry.state, ...change };
        if (change.updatedAt !== undefined || change.status === "pending")
            saveSoon();
        notify(entry);
    };
    const save = () => {
        if (!persist || !client || !loaded)
            return;
        const changes = queue.filter((c) => c.route && c.route.body !== "multipart")
            .map((c) => ({ route: plainRoute(c.route), args: c.args }));
        const queries = cache.dehydrate().queries;
        try {
            const saved = { v: 1, api: client.fingerprint ?? null, at: Date.now(), queries, changes };
            const done = queries.length === 0 && changes.length === 0
                ? persist.storage.removeItem(saveKey)
                : persist.storage.setItem(saveKey, JSON.stringify(saved));
            Promise.resolve(done).catch(() => { });
        }
        catch {
            // Full storage, or data that isn't JSON: the cache works on without saving.
        }
    };
    // At most one write a second.
    const saveSoon = () => {
        if (!persist || saveTimer)
            return;
        saveTimer = cacheUnref(setTimeout(() => {
            saveTimer = null;
            save();
        }, 1000));
    };
    const loadSaved = (text) => {
        try {
            const saved = text ? JSON.parse(text) : null;
            if (saved && !discard && saved.v === 1 && saved.api === (client?.fingerprint ?? null) && Date.now() - saved.at <= (persist?.maxAge ?? 86_400_000)) {
                cache.hydrate(saved);
                queue.unshift(...saved.changes.map((c) => ({
                    route: c.route, args: c.args, send: () => client.call(c.route, c.args),
                })));
            }
            else if (saved) {
                Promise.resolve(persist?.storage.removeItem(saveKey)).catch(() => { });
            }
        }
        catch {
            // Saved data that can't be read is dropped at the next save.
        }
        loaded = true;
        markRestored();
        flush();
    };
    const isStale = (entry, fresh = staleTime) => entry.invalid || entry.state.status !== "success" || Date.now() - entry.state.updatedAt >= fresh;
    const entryOf = (key, route, args, run, initial) => {
        const id = hash(key);
        let entry = entries.get(id);
        if (!entry) {
            entry = {
                key, route, args, run, invalid: false, inflight: null, controller: null, watchers: new Map(), gc: null, intervals: new Map(), etag: null,
                state: initial === undefined ? PENDING : { ...PENDING, data: initial, status: "success" },
            };
            entries.set(id, entry);
            scheduleGc(id, entry);
        }
        else if (!entry.run) {
            // Hydrated data, now used by a query.
            entry.run = run;
            entry.args = args;
        }
        return entry;
    };
    const scheduleGc = (id, entry) => {
        if (entry.gc)
            clearTimeout(entry.gc);
        entry.gc = cacheUnref(setTimeout(() => {
            if (entry.watchers.size === 0 && entries.get(id) === entry) {
                entries.delete(id);
                saveSoon();
            }
        }, gcTime));
    };
    const load = (entry) => {
        if (entry.inflight)
            return entry.inflight;
        if (!entry.run)
            return Promise.resolve(entry.state.data);
        const controller = new AbortController();
        entry.controller = controller;
        setState(entry, { fetching: true });
        const run = entry.run(controller.signal, entry.state.status === "success" ? entry.etag : null).then((fetched) => {
            if (entry.controller !== controller)
                return entry.state.data;
            entry.invalid = false;
            if (fetched.unchanged) {
                setState(entry, { error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
                return entry.state.data;
            }
            entry.etag = fetched.etag;
            setState(entry, { data: fetched.data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
            return fetched.data;
        }, (error) => {
            if (entry.controller !== controller)
                return entry.state.data;
            setState(entry, { error, status: "error", fetching: false });
            throw error;
        }).finally(() => {
            if (entry.inflight === run)
                entry.inflight = null;
        });
        entry.inflight = run;
        // A query's failure is in its state; only fetch() callers see it thrown.
        run.catch(() => { });
        return run;
    };
    const markStale = (entry) => {
        entry.invalid = true;
        if (!entry.state.stale)
            setState(entry, { stale: true });
        const used = [...entry.watchers.values()].some((o) => o.enabled !== false);
        if (used)
            load(entry);
    };
    const refetchWhere = (wanted) => {
        for (const entry of entries.values()) {
            const watching = [...entry.watchers.values()].filter((o) => o.enabled !== false);
            if (watching.some(wanted) && isStale(entry, Math.min(...watching.map((o) => o.staleTime ?? staleTime))))
                load(entry);
        }
    };
    // A change someone made: the queries that read its tags, or sit under its path, refetch.
    const liveChange = (path, tags) => {
        for (const entry of entries.values()) {
            const reads = entry.route.reads ?? [];
            const under = path !== null && (path === "" || entry.route.path === path || entry.route.path.startsWith(path + "/"));
            if (!under && !tags.some((tag) => reads.includes(tag)))
                continue;
            // A fetch that started before the change may answer with the data from before it.
            entry.controller?.abort();
            entry.controller = null;
            entry.inflight = null;
            markStale(entry);
        }
    };
    const openLive = () => {
        if (!options.live || !client || live || liveClosed)
            return;
        let opened = false;
        live = client.events(LIVE_CHANGES, undefined, {
            onOpen: () => {
                // Changes made while the stream was down weren't heard.
                if (opened)
                    cache.invalidate();
                opened = true;
            },
            onEvent: (event) => {
                if (event.name !== "changes")
                    return;
                const change = (event.data ?? {});
                const tags = Array.isArray(change.tags) ? change.tags.filter((t) => typeof t === "string") : [];
                liveChange(typeof change.path === "string" ? change.path : null, tags);
            },
            onError: (error, retrying) => {
                if (retrying || liveWarned)
                    return;
                liveWarned = true;
                console.warn(error.status === 404
                    ? "Live changes are off on the server: set marlin.client.changes.enabled: true, or remove live from createCache()."
                    : `Live changes stopped (${error.status}): ${error.message}. Queries refresh on focus and after this tab's changes.`);
            },
        });
    };
    const listen = () => {
        if (listening || options.listen === false)
            return;
        const target = globalThis;
        if (typeof target.addEventListener !== "function")
            return;
        listening = true;
        target.addEventListener("visibilitychange", () => {
            if (target.document?.visibilityState !== "hidden")
                cache.focus();
        });
        target.addEventListener("focus", () => cache.focus());
        target.addEventListener("online", () => cache.online());
        target.addEventListener("offline", () => cache.online(false));
    };
    /** Sends the queued changes in order, until one can't reach the server. */
    const flush = async () => {
        if (flushing || offline || !loaded)
            return;
        flushing = true;
        try {
            while (queue.length > 0 && !offline) {
                const change = queue[0];
                try {
                    const data = await change.send();
                    queue.shift();
                    change.resolve?.(data);
                }
                catch (error) {
                    // Unreachable because the network went: it waits for the next time it's back. Any other
                    // failure fails it, as it would have without the queue.
                    if (error?.status === 0 && offline)
                        break;
                    queue.shift();
                    change.reject?.(error);
                }
                saveSoon();
            }
        }
        finally {
            flushing = false;
        }
    };
    /** Runs a change, or queues it while offline when it may wait. */
    const send = (call, args, queueing, startedAs, paused) => {
        if (!queueing || (!offline && queue.length === 0))
            return call(args);
        if (startedAs !== identity)
            return Promise.reject(signedOut());
        return new Promise((resolve, reject) => {
            queue.push({ route: call.route, args, send: () => call(args), resolve: resolve, reject });
            if (offline)
                paused();
            saveSoon();
            flush();
        });
    };
    const watch = (entry, options, placeholder) => {
        let opts = options;
        let lastState = null;
        let lastView = null;
        let listener = null;
        const startInterval = () => {
            if (!listener)
                return;
            const old = entry.intervals.get(listener);
            if (old)
                clearInterval(old);
            entry.intervals.delete(listener);
            if (opts.refetchInterval && opts.enabled !== false) {
                entry.intervals.set(listener, cacheUnref(setInterval(() => load(entry), opts.refetchInterval)));
            }
        };
        const query = {
            get: () => {
                if (entry.state === lastState && lastView)
                    return lastView;
                lastState = entry.state;
                const shown = entry.state.data === undefined ? placeholder() : undefined;
                lastView = (shown === undefined ? entry.state : { ...entry.state, data: shown });
                return lastView;
            },
            subscribe: (onChange) => {
                listener = onChange;
                entry.watchers.set(onChange, opts);
                if (entry.gc)
                    clearTimeout(entry.gc);
                listen();
                if (opts.enabled !== false && isStale(entry, opts.staleTime ?? staleTime))
                    load(entry);
                startInterval();
                return () => {
                    const interval = entry.intervals.get(onChange);
                    if (interval)
                        clearInterval(interval);
                    entry.intervals.delete(onChange);
                    entry.watchers.delete(onChange);
                    if (listener === onChange)
                        listener = null;
                    if (entry.watchers.size === 0)
                        scheduleGc(hash(entry.key), entry);
                };
            },
            refetch: () => load(entry).then((d) => d, () => undefined),
            setOptions: (next) => {
                const wasEnabled = opts.enabled !== false;
                opts = next;
                if (!listener)
                    return;
                entry.watchers.set(listener, opts);
                startInterval();
                if (!wasEnabled && opts.enabled !== false && isStale(entry, opts.staleTime ?? staleTime))
                    load(entry);
            },
        };
        return query;
    };
    const callEntry = (call, args, initial) => entryOf(call.key(args), call.route, (args ?? {}), (signal, etag) => fetchCall(call, args, signal, etag), initial);
    /** A PUT or PATCH of one record (a path with a parameter) and the GET of that same record. */
    const sameTarget = (entry, route, args) => (route.method === "PUT" || route.method === "PATCH") && route.path.includes("{")
        && entry.route.method === "GET" && entry.route.path === route.path
        && Object.entries(route.params).every(([name, where]) => where !== "path" || String(entry.args[name]) === String(args[name]));
    const cache = {
        query: (call, args, options = {}) => watch(callEntry(call, args, options.initialData), options, () => options.placeholderData),
        infinite: (call, args, options = {}) => {
            const page = (cursor, signal) => call({ ...args, cursor: cursor ?? undefined }, { signal });
            let entry;
            // A refresh fetches as many pages as were shown, following the new cursors.
            const run = async (signal) => {
                const shown = Math.max(1, entry.state.data?.length ?? 1);
                const pages = [];
                let cursor = undefined;
                do {
                    const next = await page(cursor, signal);
                    pages.push(next);
                    cursor = next.next;
                } while (cursor && pages.length < shown);
                return { data: pages, etag: null, unchanged: false };
            };
            entry = entryOf(["infinite", ...call.key(args)], call.route, args, run, options.initialData);
            const base = watch(entry, options, () => options.placeholderData);
            let lastPages = null;
            let lastView = null;
            const infinite = {
                ...base,
                get: () => {
                    const state = base.get();
                    if (state === lastPages && lastView)
                        return lastView;
                    lastPages = state;
                    const pages = state.data ?? [];
                    lastView = { ...state, items: pages.flatMap((p) => p.items), hasNext: pages.length > 0 && !!pages[pages.length - 1].next };
                    return lastView;
                },
                fetchNext: async () => {
                    const pages = entry.state.data ?? [];
                    const cursor = pages.length > 0 ? pages[pages.length - 1].next : undefined;
                    if (pages.length > 0 && !cursor)
                        return;
                    if (entry.inflight)
                        await entry.inflight.catch(() => { });
                    setState(entry, { fetching: true });
                    try {
                        const next = await page(cursor);
                        setState(entry, { data: [...pages, next], error: undefined, status: "success", fetching: false, updatedAt: Date.now() });
                    }
                    catch (error) {
                        setState(entry, { error, status: "error", fetching: false });
                    }
                },
            };
            return infinite;
        },
        fetch: async (call, args, options = {}) => {
            const entry = callEntry(call, args);
            if (!isStale(entry, options.staleTime ?? staleTime))
                return entry.state.data;
            return (await load(entry));
        },
        prefetch: async (call, args, options) => {
            await cache.fetch(call, args, options).catch(() => { });
        },
        get: (call, args) => entries.get(hash(call.key(args)))?.state.data,
        set: (call, args, data) => {
            const entry = callEntry(call, args);
            const before = entry.state.data;
            const next = typeof data === "function" ? data(before) : data;
            // A fetch already running would overwrite it with older data.
            entry.controller?.abort();
            entry.controller = null;
            entry.inflight = null;
            // Not the server's data any more, so a 304 mustn't keep it.
            entry.etag = null;
            setState(entry, { data: next, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
            entry.invalid = false;
            return before;
        },
        invalidate: (target) => {
            for (const entry of entries.values()) {
                const hit = target === undefined
                    || (typeof target === "function" && entry.route === target.route)
                    || (typeof target === "string" && (target.startsWith("/")
                        ? entry.route.path === target || entry.route.path.startsWith(target.replace(/\/+$/, "") + "/")
                        : entry.route.reads?.includes(target) === true));
                if (hit)
                    markStale(entry);
            }
        },
        clear: () => {
            for (const entry of entries.values()) {
                entry.controller?.abort();
                entry.controller = null;
                entry.inflight = null;
                entry.invalid = false;
                entry.etag = null;
                setState(entry, PENDING);
                if ([...entry.watchers.values()].some((o) => o.enabled !== false))
                    load(entry);
            }
            for (const [id, entry] of entries) {
                if (entry.watchers.size === 0)
                    entries.delete(id);
            }
            // At once, so another user never finds the last one's data after a reload.
            if (!loaded)
                discard = true;
            if (saveTimer)
                clearTimeout(saveTimer);
            saveTimer = null;
            save();
        },
        focus: () => refetchWhere((o) => o.refetchOnFocus !== false),
        online: (online = true) => {
            offline = !online;
            if (!online)
                return;
            refetchWhere((o) => o.refetchOnReconnect !== false);
            flush();
        },
        mutation: (call, initial = {}) => {
            let opts = initial;
            let state = IDLE;
            let run = 0;
            const listeners = new Set();
            listen();
            // Only the latest run shows in the state.
            const show = (id, next) => {
                if (id !== run)
                    return;
                state = next;
                for (const listener of [...listeners])
                    listener();
            };
            const mutateAsync = async (args) => {
                const id = ++run;
                const o = opts;
                const startedAs = identity;
                show(id, { status: "pending", data: undefined, error: undefined });
                let context;
                try {
                    context = await o.onMutate?.(args);
                    const data = await send(call, args, (o.offline ?? options.offline) === "queue", startedAs, () => show(id, { status: "paused", data: undefined, error: undefined }));
                    show(id, { status: "success", data, error: undefined });
                    await o.onSuccess?.(data, args, context);
                    await o.onSettled?.(data, undefined, args, context);
                    return data;
                }
                catch (error) {
                    show(id, { status: "error", data: undefined, error });
                    await o.onError?.(error, args, context);
                    await o.onSettled?.(undefined, error, args, context);
                    throw error;
                }
            };
            return {
                get: () => state,
                subscribe: (listener) => {
                    listeners.add(listener);
                    return () => {
                        listeners.delete(listener);
                    };
                },
                mutate: (args) => {
                    mutateAsync(args).catch(() => { });
                },
                mutateAsync,
                reset: () => {
                    run++;
                    state = IDLE;
                    for (const listener of [...listeners])
                        listener();
                },
                setOptions: (next) => {
                    opts = next;
                },
            };
        },
        queued: () => queue.map((c) => ({ route: c.route, args: c.args })),
        dehydrate: () => ({
            queries: [...entries].filter(([, e]) => e.state.status === "success" && e.state.data !== undefined
                && (e.route.returns === "json" || e.route.returns === "optional" || e.route.returns === "text"))
                .map(([id, e]) => ({ id, key: e.key, route: plainRoute(e.route), args: e.args, data: e.state.data, updatedAt: e.state.updatedAt,
                etag: e.etag })),
        }),
        hydrate: (state) => {
            for (const q of state?.queries ?? []) {
                const entry = entries.get(q.id);
                const data = { data: q.data, error: undefined, status: "success", stale: Date.now() - q.updatedAt >= staleTime, updatedAt: q.updatedAt };
                if (!entry) {
                    const created = {
                        key: q.key, route: q.route, args: q.args, run: null, invalid: false, inflight: null, controller: null,
                        watchers: new Map(), gc: null, intervals: new Map(), state: { ...PENDING, ...data }, etag: q.etag ?? null,
                    };
                    entries.set(q.id, created);
                    scheduleGc(q.id, created);
                }
                else if (entry.state.updatedAt < q.updatedAt) {
                    entry.etag = q.etag ?? null;
                    setState(entry, data);
                }
            }
        },
        restored,
        entries: () => [...entries.values()].map((e) => ({ key: e.key, state: e.state })),
        changed: (route, args, data) => {
            for (const entry of entries.values()) {
                // A PUT or PATCH that answers with the record it changed updates that record's query directly.
                if (data !== undefined && data !== null && typeof data === "object" && sameTarget(entry, route, args)
                    && entry.key[0] !== "infinite") {
                    entry.controller?.abort();
                    entry.controller = null;
                    entry.inflight = null;
                    entry.invalid = false;
                    entry.etag = null;
                    setState(entry, { data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
                }
                else if (affects(route, entry.route.path, entry.route.reads ?? [])) {
                    markStale(entry);
                }
            }
        },
        reset: () => {
            // Changes waiting to be sent were the last user's.
            identity++;
            for (const change of queue.splice(0))
                change.reject?.(signedOut());
            cache.clear();
            // The stream heard what the last user could see: listen again as the new one.
            live?.close();
            live = null;
            openLive();
        },
        close: () => {
            liveClosed = true;
            live?.close();
            live = null;
        },
        attach: (attached) => {
            if (client)
                return;
            client = attached;
            listen();
            openLive();
            if (!persist) {
                flush();
                return;
            }
            let text;
            try {
                text = persist.storage.getItem(saveKey);
            }
            catch {
                text = null;
            }
            // localStorage answers at once, so the first render has the data; AsyncStorage and IndexedDB later.
            if (text && typeof text.then === "function") {
                text.then(loadSaved, () => loadSaved(null));
            }
            else {
                loadSaved(text);
            }
        },
    };
    return cache;
}
