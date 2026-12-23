// React hooks over the query cache of a client written by `marlin ts-client --react` (ADR 0043).
// It's the same in every generated client; don't edit it.
import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import type { CallOptions, Slice } from "./runtime";
import type { InfiniteState, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";

/** A query's state as a hook returns it, with `refetch`. */
export type QueryResult<T> = QueryState<T> & { refetch(): Promise<unknown> };

export interface SuspenseResult<T> extends QueryResult<T> {
  data: T;
}

export type InfiniteResult<T> = InfiniteState<T> & { fetchNext(): Promise<void>; refetch(): Promise<unknown> };

export interface MutationOptions<A, R, C> {
  /** Runs before the call, such as an optimistic `cache.set`; what it returns is the context. */
  onMutate?(args: A): C | Promise<C>;
  onSuccess?(data: R, args: A, context: C | undefined): void | Promise<void>;
  /** Runs when the call fails, such as to put back what `onMutate` replaced. */
  onError?(error: unknown, args: A, context: C | undefined): void | Promise<void>;
  onSettled?(data: R | undefined, error: unknown, args: A, context: C | undefined): void | Promise<void>;
}

export interface MutationResult<A, R> {
  status: "idle" | "pending" | "success" | "error";
  data: R | undefined;
  error: unknown;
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
  useMutation<A, R, C = unknown>(call: (args: A, options?: CallOptions) => Promise<R>, options?: MutationOptions<A, R, C>): MutationResult<A, R>;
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

  function useMutation<A, R, C = unknown>(call: (args: A, options?: CallOptions) => Promise<R>,
                                          options: MutationOptions<A, R, C> = {}): MutationResult<A, R> {
    const [state, setState] = useState<{ status: MutationResult<A, R>["status"]; data: R | undefined; error: unknown }>(
      { status: "idle", data: undefined, error: undefined });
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
    const mutateAsync = useCallback(async (args: A): Promise<R> => {
      const o = latest.current;
      if (mounted.current) setState({ status: "pending", data: undefined, error: undefined });
      let context: C | undefined;
      try {
        context = await o.onMutate?.(args);
        const data = await call(args);
        if (mounted.current) setState({ status: "success", data, error: undefined });
        await o.onSuccess?.(data, args, context);
        await o.onSettled?.(data, undefined, args, context);
        return data;
      } catch (error) {
        if (mounted.current) setState({ status: "error", data: undefined, error });
        await o.onError?.(error, args, context);
        await o.onSettled?.(undefined, error, args, context);
        throw error;
      }
    }, [call]);
    const mutate = useCallback((args: A) => {
      mutateAsync(args).catch(() => {});
    }, [mutateAsync]);
    const reset = useCallback(() => setState({ status: "idle", data: undefined, error: undefined }), []);
    return useMemo(() => ({ ...state, mutate, mutateAsync, reset }), [state, mutate, mutateAsync, reset]);
  }

  return { useQuery, useSuspenseQuery, useInfiniteQuery, useMutation };
}
