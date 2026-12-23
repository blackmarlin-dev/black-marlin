// Angular signals over the query cache of a client written by `marlin ts-client --angular` (ADR 0043).
// It's the same in every generated client; don't edit it.
import * as ng from "@angular/core";
/**
 * The signals, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { injectQuery, injectInfiniteQuery, injectMutation } = createSignals(cache);
 * ```
 *
 * They stop watching when the component is destroyed.
 */
export function createSignals(cache) {
    const destroyRef = (options) => options?.injector?.get(ng.DestroyRef) ?? ng.inject(ng.DestroyRef);
    /** Follows a query that's made again whenever the arguments' key changes. */
    function follow(call, args, options, make) {
        const read = () => (typeof args === "function" ? args() : args);
        let query = null;
        let stop = null;
        let key = "";
        const state = ng.signal(undefined);
        const start = (a) => {
            key = JSON.stringify(call.key(a));
            stop?.();
            const q = make(a);
            query = q;
            state.set(q.get());
            stop = q.subscribe(() => state.set(q.get()));
        };
        start(ng.untracked(read));
        if (typeof args === "function") {
            ng.effect(() => {
                const a = read();
                ng.untracked(() => {
                    if (JSON.stringify(call.key(a)) !== key)
                        start(a);
                });
            }, { injector: options?.injector });
        }
        destroyRef(options).onDestroy(() => stop?.());
        return { state: state.asReadonly(), current: () => query };
    }
    function injectQuery(call, args, options = {}) {
        const { state, current } = follow(call, args, options, (a) => cache.query(call, a, options));
        return {
            data: ng.computed(() => state().data),
            error: ng.computed(() => state().error),
            status: ng.computed(() => state().status),
            fetching: ng.computed(() => state().fetching),
            stale: ng.computed(() => state().stale),
            updatedAt: ng.computed(() => state().updatedAt),
            state,
            refetch: () => current().refetch(),
        };
    }
    function injectInfiniteQuery(call, args, options = {}) {
        const { state, current } = follow(call, args, options, (a) => cache.infinite(call, a, options));
        return {
            data: ng.computed(() => state().data),
            error: ng.computed(() => state().error),
            status: ng.computed(() => state().status),
            fetching: ng.computed(() => state().fetching),
            stale: ng.computed(() => state().stale),
            updatedAt: ng.computed(() => state().updatedAt),
            items: ng.computed(() => state().items),
            hasNext: ng.computed(() => state().hasNext),
            state,
            refetch: () => current().refetch(),
            fetchNext: () => current().fetchNext(),
        };
    }
    function injectMutation(call, options = {}) {
        const mutation = cache.mutation(call, options);
        const state = ng.signal(mutation.get());
        const stop = mutation.subscribe(() => state.set(mutation.get()));
        destroyRef(options).onDestroy(stop);
        return {
            status: ng.computed(() => state().status),
            data: ng.computed(() => state().data),
            error: ng.computed(() => state().error),
            mutate: mutation.mutate,
            mutateAsync: mutation.mutateAsync,
            reset: mutation.reset,
        };
    }
    return { injectQuery, injectInfiniteQuery, injectMutation };
}
