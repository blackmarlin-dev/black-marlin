// Angular signals over the query cache of a client written by `marlin ts-client --angular` (ADR 0043).
// It's the same in every generated client; don't edit it.
import * as ng from "@angular/core";
import type { Slice } from "./runtime";
import type { InfiniteQuery, InfiniteState, Mutable, MutationOptions, MutationState, Query, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";

/** A query's state as signals, with `refetch`. */
export interface QuerySignals<T> {
  data: ng.Signal<T | undefined>;
  error: ng.Signal<unknown>;
  status: ng.Signal<QueryState<T>["status"]>;
  fetching: ng.Signal<boolean>;
  stale: ng.Signal<boolean>;
  updatedAt: ng.Signal<number>;
  /** The whole state, as one signal. */
  state: ng.Signal<QueryState<T>>;
  refetch(): Promise<unknown>;
}

export interface InfiniteSignals<T> extends Omit<QuerySignals<Slice<T>[]>, "state"> {
  items: ng.Signal<T[]>;
  hasNext: ng.Signal<boolean>;
  state: ng.Signal<InfiniteState<T>>;
  fetchNext(): Promise<void>;
}

export interface MutationSignals<A, R> {
  status: ng.Signal<MutationState<R>["status"]>;
  data: ng.Signal<R | undefined>;
  error: ng.Signal<unknown>;
  /** Runs the change. Errors go to `error` and `onError`, not to the caller. */
  mutate(args: A): void;
  /** Runs the change and resolves to its answer, or rejects with its error. */
  mutateAsync(args: A): Promise<R>;
  reset(): void;
}

/** Outside a constructor or field initializer, pass the component's injector. */
export interface InjectOptions {
  injector?: ng.Injector;
}

interface Signals {
  /**
   * The data of a call, kept current, in a component's constructor or a field:
   * `order = injectQuery(api.orders.findOne, () => ({ id: this.id() }))`, then `order.data()`.
   * Arguments given as a function are followed: the query changes when the signals they read do.
   */
  injectQuery<A, R>(call: Queryable<A, R>, args: A | (() => A), options?: QueryOptions<R> & InjectOptions): QuerySignals<R>;
  /** The pages of a paged call: `items()`, `hasNext()` and `fetchNext()`. */
  injectInfiniteQuery<A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor"> | (() => Omit<A, "cursor">),
                                                               options?: QueryOptions<Slice<T>[]> & InjectOptions): InfiniteSignals<T>;
  /** A change: `save = injectMutation(api.orders.update)`, then `this.save.mutate({ id, body })` and `save.status()`. */
  injectMutation<A, R, C = unknown>(call: Mutable<A, R>, options?: MutationOptions<A, R, C> & InjectOptions): MutationSignals<A, R>;
}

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
export function createSignals(cache: QueryCache): Signals {
  const destroyRef = (options?: InjectOptions) => options?.injector?.get(ng.DestroyRef) ?? ng.inject(ng.DestroyRef);

  /** Follows a query that's made again whenever the arguments' key changes. */
  function follow<A, Q extends Query<unknown>>(call: Queryable<never, unknown>, args: A | (() => A), options: InjectOptions | undefined,
                                               make: (args: A) => Q) {
    const read = () => (typeof args === "function" ? (args as () => A)() : args);
    let query: Q | null = null;
    let stop: (() => void) | null = null;
    let key = "";
    const state = ng.signal<ReturnType<Q["get"]>>(undefined as never);
    const start = (a: A) => {
      key = JSON.stringify(call.key(a as never));
      stop?.();
      const q = make(a);
      query = q;
      state.set(q.get() as ReturnType<Q["get"]>);
      stop = q.subscribe(() => state.set(q.get() as ReturnType<Q["get"]>));
    };
    start(ng.untracked(read));
    if (typeof args === "function") {
      ng.effect(() => {
        const a = read();
        ng.untracked(() => {
          if (JSON.stringify(call.key(a as never)) !== key) start(a);
        });
      }, { injector: options?.injector });
    }
    destroyRef(options).onDestroy(() => stop?.());
    return { state: state.asReadonly(), current: () => query! };
  }

  function injectQuery<A, R>(call: Queryable<A, R>, args: A | (() => A), options: QueryOptions<R> & InjectOptions = {}): QuerySignals<R> {
    const { state, current } = follow(call as Queryable<never, unknown>, args, options, (a) => cache.query(call, a, options));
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

  function injectInfiniteQuery<A extends { cursor?: string | null }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor"> | (() => Omit<A, "cursor">),
                                                                        options: QueryOptions<Slice<T>[]> & InjectOptions = {}): InfiniteSignals<T> {
    const { state, current } = follow(call as Queryable<never, unknown>, args, options,
      (a): InfiniteQuery<T> => cache.infinite(call, a, options));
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

  function injectMutation<A, R, C = unknown>(call: Mutable<A, R>, options: MutationOptions<A, R, C> & InjectOptions = {}): MutationSignals<A, R> {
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
