/** A store over a query or mutation: watched once, while anything reads it. */
function storeOf(source) {
    const runs = new Set();
    let stop = null;
    return {
        subscribe(run) {
            runs.add(run);
            stop ??= source.subscribe(() => {
                const value = source.get();
                for (const each of [...runs])
                    each(value);
            });
            run(source.get());
            return () => {
                runs.delete(run);
                if (runs.size === 0 && stop) {
                    stop();
                    stop = null;
                }
            };
        },
    };
}
/**
 * The stores, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { query, infinite, mutation } = createStores(cache);
 * ```
 */
export function createStores(cache) {
    return {
        query: (call, args, options) => {
            const query = cache.query(call, args, options);
            return { ...storeOf(query), refetch: query.refetch };
        },
        infinite: (call, args, options) => {
            const query = cache.infinite(call, args, options);
            return { ...storeOf(query), fetchNext: query.fetchNext, refetch: query.refetch };
        },
        mutation: (call, options) => {
            const mutation = cache.mutation(call, options);
            return { ...storeOf(mutation), mutate: mutation.mutate, mutateAsync: mutation.mutateAsync, reset: mutation.reset };
        },
    };
}
