// Vue composables over the query cache of a client written by `marlin ts-client --vue` (ADR 0043).
// It's the same in every generated client; don't edit it.
import * as vue from "vue";
/**
 * The composables, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { useQuery, useInfiniteQuery, useMutation } = createComposables(cache);
 * ```
 *
 * Call them in `setup()` or another effect scope; they stop watching when it ends.
 */
export function createComposables(cache) {
    /** Follows a query that's made again whenever the arguments' key changes. */
    function follow(call, args, options, make) {
        let query = null;
        let stop = null;
        const state = vue.shallowRef();
        vue.watch(() => JSON.stringify(call.key(vue.toValue(args))), () => {
            stop?.();
            const q = make(vue.toValue(args), vue.toValue(options) ?? {});
            query = q;
            state.value = q.get();
            stop = q.subscribe(() => {
                state.value = q.get();
            });
        }, { immediate: true });
        vue.watch(() => vue.toValue(options), (next) => query?.setOptions(next ?? {}));
        vue.onScopeDispose(() => stop?.());
        return { state: state, current: () => query };
    }
    function useQuery(call, args, options) {
        const { state, current } = follow(call, args, options, (a, o) => cache.query(call, a, o));
        const data = vue.computed(() => {
            const value = state.value.data;
            const select = vue.toValue(options)?.select;
            return (value === undefined || !select ? value : select(value));
        });
        const view = vue.computed(() => ({ ...state.value, data: data.value }));
        return {
            data,
            error: vue.computed(() => state.value.error),
            status: vue.computed(() => state.value.status),
            fetching: vue.computed(() => state.value.fetching),
            stale: vue.computed(() => state.value.stale),
            updatedAt: vue.computed(() => state.value.updatedAt),
            state: view,
            refetch: () => current().refetch(),
        };
    }
    function useInfiniteQuery(call, args, options) {
        const { state, current } = follow(call, args, options, (a, o) => cache.infinite(call, a, o));
        return {
            data: vue.computed(() => state.value.data),
            error: vue.computed(() => state.value.error),
            status: vue.computed(() => state.value.status),
            fetching: vue.computed(() => state.value.fetching),
            stale: vue.computed(() => state.value.stale),
            updatedAt: vue.computed(() => state.value.updatedAt),
            items: vue.computed(() => state.value.items),
            hasNext: vue.computed(() => state.value.hasNext),
            state,
            refetch: () => current().refetch(),
            fetchNext: () => current().fetchNext(),
        };
    }
    function useMutation(call, options = {}) {
        const mutation = cache.mutation(call, options);
        const state = vue.shallowRef(mutation.get());
        const stop = mutation.subscribe(() => {
            state.value = mutation.get();
        });
        vue.onScopeDispose(stop);
        return {
            status: vue.computed(() => state.value.status),
            data: vue.computed(() => state.value.data),
            error: vue.computed(() => state.value.error),
            mutate: mutation.mutate,
            mutateAsync: mutation.mutateAsync,
            reset: mutation.reset,
        };
    }
    return { useQuery, useInfiniteQuery, useMutation };
}
