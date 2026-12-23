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
const PENDING = { data: undefined, error: undefined, status: "pending", fetching: false, stale: true, updatedAt: 0 };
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
 * A query cache. Give it to the client, then query through it, or through the React hooks that
 * `marlin ts-client --react` writes:
 *
 * ```ts
 * const cache = createCache();
 * const api = createClient({ baseUrl, cache });
 * const order = cache.query(api.orders.findOne, { id });
 * order.subscribe(() => render(order.get()));
 * ```
 */
export function createCache(options = {}) {
    const entries = new Map();
    const staleTime = options.staleTime ?? 0;
    const gcTime = options.gcTime ?? 300_000;
    let listening = false;
    const hash = (key) => JSON.stringify([options.scope?.() ?? null, ...key.map(cacheStable)]);
    const notify = (entry) => {
        for (const listener of [...entry.watchers.keys()])
            listener();
    };
    const setState = (entry, change) => {
        entry.state = { ...entry.state, ...change };
        notify(entry);
    };
    const isStale = (entry, fresh = staleTime) => entry.invalid || entry.state.status !== "success" || Date.now() - entry.state.updatedAt >= fresh;
    const entryOf = (key, route, args, run, initial) => {
        const id = hash(key);
        let entry = entries.get(id);
        if (!entry) {
            entry = {
                key, route, args, run, invalid: false, inflight: null, controller: null, watchers: new Map(), gc: null, intervals: new Map(),
                state: initial === undefined ? PENDING : { ...PENDING, data: initial, status: "success" },
            };
            entries.set(id, entry);
            scheduleGc(id, entry);
        }
        return entry;
    };
    const scheduleGc = (id, entry) => {
        if (entry.gc)
            clearTimeout(entry.gc);
        entry.gc = cacheUnref(setTimeout(() => {
            if (entry.watchers.size === 0 && entries.get(id) === entry)
                entries.delete(id);
        }, gcTime));
    };
    const load = (entry) => {
        if (entry.inflight)
            return entry.inflight;
        const controller = new AbortController();
        entry.controller = controller;
        setState(entry, { fetching: true });
        const run = entry.run(controller.signal).then((data) => {
            if (entry.controller !== controller)
                return entry.state.data;
            entry.invalid = false;
            setState(entry, { data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
            return data;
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
    const callEntry = (call, args, initial) => entryOf(call.key(args), call.route, (args ?? {}), (signal) => call(args, { signal }), initial);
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
                return pages;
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
                setState(entry, PENDING);
                if ([...entry.watchers.values()].some((o) => o.enabled !== false))
                    load(entry);
            }
            for (const [id, entry] of entries) {
                if (entry.watchers.size === 0)
                    entries.delete(id);
            }
        },
        focus: () => refetchWhere((o) => o.refetchOnFocus !== false),
        online: () => refetchWhere((o) => o.refetchOnReconnect !== false),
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
                    setState(entry, { data, error: undefined, status: "success", fetching: false, stale: false, updatedAt: Date.now() });
                }
                else if (affects(route, entry.route.path, entry.route.reads ?? [])) {
                    markStale(entry);
                }
            }
        },
        reset: () => cache.clear(),
    };
    return cache;
}
