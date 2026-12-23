// React hooks over the query cache of a client written by `marlin ts-client --react` (ADR 0043).
// It's the same in every generated client; don't edit it.
import { useEffect, useMemo, useSyncExternalStore } from "react";
/**
 * The hooks, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation } = createHooks(cache);
 * ```
 */
export function createHooks(cache) {
    const keyOf = (call, args) => JSON.stringify([call.route.method, call.route.path, args ?? {}]);
    function useQuery(call, args, options = {}) {
        const key = keyOf(call, args);
        // One query per call and arguments; the options are passed on in the effect below.
        const query = useMemo(() => cache.query(call, args, options), [key]);
        useEffect(() => {
            query.setOptions(options);
        });
        const state = useSyncExternalStore(query.subscribe, query.get, query.get);
        const select = options.select;
        const data = useMemo(() => (state.data === undefined || !select ? state.data : select(state.data)), [state.data, select]);
        return useMemo(() => ({ ...state, data, refetch: query.refetch }), [state, data, query]);
    }
    function useSuspenseQuery(call, args, options = {}) {
        const result = useQuery(call, args, options);
        if (result.data === undefined) {
            if (result.status === "error")
                throw result.error;
            throw cache.fetch(call, args, options).catch(() => { });
        }
        return result;
    }
    function useInfiniteQuery(call, args, options = {}) {
        const key = keyOf(call, args);
        // One query per call and arguments; the options are passed on in the effect below.
        const query = useMemo(() => cache.infinite(call, args, options), [key]);
        useEffect(() => {
            query.setOptions(options);
        });
        const state = useSyncExternalStore(query.subscribe, query.get, query.get);
        return useMemo(() => ({ ...state, fetchNext: query.fetchNext, refetch: query.refetch }), [state, query]);
    }
    function useMutation(call, options = {}) {
        // One mutation per call; the options are passed on in the effect below.
        const mutation = useMemo(() => cache.mutation(call, options), [call]);
        useEffect(() => {
            mutation.setOptions(options);
        });
        const state = useSyncExternalStore(mutation.subscribe, mutation.get, mutation.get);
        return useMemo(() => ({ ...state, mutate: mutation.mutate, mutateAsync: mutation.mutateAsync, reset: mutation.reset }), [state, mutation]);
    }
    return { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation };
}
