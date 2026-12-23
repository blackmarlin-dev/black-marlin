// React hooks over the query cache of a client written by `marlin ts-client --react` (ADR 0043).
// It's the same in every generated client; don't edit it.
import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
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
        const [state, setState] = useState({ status: "idle", data: undefined, error: undefined });
        const latest = useRef(options);
        useEffect(() => {
            latest.current = options;
        });
        const mounted = useRef(true);
        useEffect(() => {
            mounted.current = true;
            return () => {
                mounted.current = false;
            };
        }, []);
        const mutateAsync = useCallback(async (args) => {
            const o = latest.current;
            if (mounted.current)
                setState({ status: "pending", data: undefined, error: undefined });
            let context;
            try {
                context = await o.onMutate?.(args);
                const data = await call(args);
                if (mounted.current)
                    setState({ status: "success", data, error: undefined });
                await o.onSuccess?.(data, args, context);
                await o.onSettled?.(data, undefined, args, context);
                return data;
            }
            catch (error) {
                if (mounted.current)
                    setState({ status: "error", data: undefined, error });
                await o.onError?.(error, args, context);
                await o.onSettled?.(undefined, error, args, context);
                throw error;
            }
        }, [call]);
        const mutate = useCallback((args) => {
            mutateAsync(args).catch(() => { });
        }, [mutateAsync]);
        const reset = useCallback(() => setState({ status: "idle", data: undefined, error: undefined }), []);
        return useMemo(() => ({ ...state, mutate, mutateAsync, reset }), [state, mutate, mutateAsync, reset]);
    }
    return { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation };
}
