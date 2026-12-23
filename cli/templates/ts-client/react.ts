// React hooks over the query cache of a client written by `marlin ts-client --react` (ADR 0043).
// It's the same in every generated client; don't edit it.
import { useEffect, useMemo, useSyncExternalStore } from "react";
import type { Slice } from "./runtime";
import type { InfiniteState, Mutable, MutationOptions, MutationState, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";

/** A query's state as a hook returns it, with `refetch`. */
export type QueryResult<T> = QueryState<T> & { refetch(): Promise<unknown> };

export interface SuspenseResult<T> extends QueryResult<T> {
  data: T;
}

export type InfiniteResult<T> = InfiniteState<T> & { fetchNext(): Promise<void>; refetch(): Promise<unknown> };

export interface MutationResult<A, R> extends MutationState<R> {
  /** Runs the change. Errors go to `error` and `onError`, not to the caller. */
  mutate(args: A): void;
  /** Runs the change and resolves to its answer, or rejects with its error. */
  mutateAsync(args: A): Promise<R>;
  reset(): void;
}

interface Hooks {
  /**
   * The data of a call, from the cache and kept current: `const { data, status } = useQuery(api.orders.findOne, { id })`.
   * `select` picks from the data, such as one field.
   */
  useQuery<A, R, S = R>(call: Queryable<A, R>, args: A, options?: QueryOptions<R> & { select?: (data: R) => S }): QueryResult<S>;
  /** Like useQuery, but suspends until there's data, for a `<Suspense>` boundary, and throws errors to the error boundary. */
  useSuspenseQuery<A, R>(call: Queryable<A, R>, args: A, options?: Omit<QueryOptions<R>, "enabled" | "placeholderData">): SuspenseResult<R>;
  /** The pages of a paged call: `items`, `hasNext` and `fetchNext()`. */
  useInfiniteQuery<A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor">,
                                                            options?: QueryOptions<Slice<T>[]>): InfiniteResult<T>;
  /**
   * A change: `const save = useMutation(api.orders.update); save.mutate({ id, body })`. When it
   * succeeds, the client refreshes the queries it affects.
   */
  useMutation<A, R, C = unknown>(call: Mutable<A, R>, options?: MutationOptions<A, R, C>): MutationResult<A, R>;
}

/**
 * The hooks, bound to a cache. Make them once, beside the client:
 *
 * ```ts
 * export const cache = createCache();
 * export const api = createClient({ baseUrl, cache });
 * export const { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation } = createHooks(cache);
 * ```
 */
export function createHooks(cache: QueryCache): Hooks {
  const keyOf = (call: Queryable<never, unknown>, args: unknown) => JSON.stringify([call.route.method, call.route.path, args ?? {}]);

  function useQuery<A, R, S = R>(call: Queryable<A, R>, args: A, options: QueryOptions<R> & { select?: (data: R) => S } = {}): QueryResult<S> {
    const key = keyOf(call as Queryable<never, unknown>, args);
    // One query per call and arguments; the options are passed on in the effect below.
    const query = useMemo(() => cache.query(call, args, options), [key]);
    useEffect(() => {
      query.setOptions(options);
    });
    const state = useSyncExternalStore(query.subscribe, query.get, query.get);
    const select = options.select;
    const data = useMemo(() => (state.data === undefined || !select ? state.data : select(state.data)) as S | undefined,
      [state.data, select]);
    return useMemo(() => ({ ...state, data, refetch: query.refetch }), [state, data, query]);
  }

  function useSuspenseQuery<A, R>(call: Queryable<A, R>, args: A, options: Omit<QueryOptions<R>, "enabled" | "placeholderData"> = {}): SuspenseResult<R> {
    const result = useQuery(call, args, options);
    if (result.data === undefined) {
      if (result.status === "error") throw result.error;
      throw cache.fetch(call, args, options).catch(() => {});
    }
    return result as SuspenseResult<R>;
  }

  function useInfiniteQuery<A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor">,
                                                                     options: QueryOptions<Slice<T>[]> = {}): InfiniteResult<T> {
    const key = keyOf(call as Queryable<never, unknown>, args);
    // One query per call and arguments; the options are passed on in the effect below.
    const query = useMemo(() => cache.infinite(call, args, options), [key]);
    useEffect(() => {
      query.setOptions(options);
    });
    const state = useSyncExternalStore(query.subscribe, query.get, query.get);
    return useMemo(() => ({ ...state, fetchNext: query.fetchNext, refetch: query.refetch }), [state, query]);
  }

  function useMutation<A, R, C = unknown>(call: Mutable<A, R>, options: MutationOptions<A, R, C> = {}): MutationResult<A, R> {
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
