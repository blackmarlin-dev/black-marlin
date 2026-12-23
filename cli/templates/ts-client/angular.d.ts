import * as ng from "@angular/core";
import type { Slice } from "./runtime";
import type { InfiniteState, Mutable, MutationOptions, MutationState, QueryCache, QueryOptions, QueryState, Queryable } from "./cache";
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
    injectInfiniteQuery<A extends {
        cursor?: string | null;
    }, T>(call: Queryable<A, Slice<T>>, args: Omit<A, "cursor"> | (() => Omit<A, "cursor">), options?: QueryOptions<Slice<T>[]> & InjectOptions): InfiniteSignals<T>;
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
export declare function createSignals(cache: QueryCache): Signals;
export {};
