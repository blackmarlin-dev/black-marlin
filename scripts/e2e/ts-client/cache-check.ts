// The e2e's check of the client's query cache (ADR 0043): queries against the tsshop app through
// createCache, refreshed by path, by @Reads/@Changes tags and by records a PUT returns.
// Usage: node dist/cache-check.js http://127.0.0.1:<port>
declare const process: { argv: string[]; exit(code: number): never };
import { createCache, createClient, tanstack, type Query, type QueryState } from "./api";
import { Client, type RouteDef } from "./api/runtime";

const baseUrl = process.argv[2];
let sent = 0;
const cache = createCache({ listen: false });
const api = createClient({ baseUrl, cache, onRequest: () => { sent++; } });

function assert(condition: unknown, message: string): asserts condition {
  if (!condition) throw new Error(message);
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

async function until(what: string, done: () => boolean): Promise<void> {
  for (let i = 0; i < 200; i++) {
    if (done()) return;
    await sleep(25);
  }
  throw new Error(`timed out waiting for ${what}`);
}

/** Watches a query, as a component would. */
function watch<T>(query: Query<T>): { states: QueryState<T>[]; stop: () => void } {
  const states: QueryState<T>[] = [];
  const stop = query.subscribe(() => states.push(query.get()));
  return { states, stop };
}

async function main() {
  // A query fetches once and shares its entry; fresh data isn't fetched again.
  const created = await api.orders.create({ body: { name: "Cached shoes" } });
  const id = created.id!;
  const one = cache.query(api.orders.findOne, { id });
  assert(one.get().status === "pending", "pending before anyone watches");
  const watching = watch(one);
  await until("the first answer", () => one.get().status === "success");
  assert(one.get().data?.name === "Cached shoes" && !one.get().fetching, `findOne: ${JSON.stringify(one.get())}`);
  assert(watching.states.some((s) => s.fetching), "the fetch shows in the state");
  let before = sent;
  const again = await cache.fetch(api.orders.findOne, { id }, { staleTime: 60_000 });
  assert(again.name === "Cached shoes" && sent === before, "fresh data comes from the cache");
  before = sent;
  await Promise.all([cache.fetch(api.orders.findAll, {}), cache.fetch(api.orders.findAll, {})]);
  assert(sent === before + 1, `one request for two fetches of the same query: ${sent - before}`);

  // A PUT that answers with the record updates its query directly, without a GET.
  before = sent;
  await api.orders.update({ id, body: { name: "Red shoes" } });
  assert(one.get().data?.name === "Red shoes", `the PUT's answer is the new data: ${one.get().data?.name}`);
  await sleep(50);
  assert(sent === before + 1, `no refetch of the record the PUT returned: ${sent - before} requests`);

  // A change under /orders refreshes the list in use.
  const list = cache.query(api.orders.findAll, {});
  const listed = watch(list);
  await until("the list", () => list.get().status === "success" && !list.get().fetching);
  const count = list.get().data!.length;
  await api.orders.create({ body: { name: "Blue shoes" } });
  await until("the list after a create", () => list.get().data?.length === count + 1);

  // Different paths, one tag: POST /checkout has @Changes("stock"), GET /stock has @Reads("stock").
  const stock = cache.query(api.stock.level, {});
  const stocked = watch(stock);
  await until("the stock", () => stock.get().status === "success");
  const left = stock.get().data!.left;
  await api.stock.checkout();
  await until("the stock after checkout", () => stock.get().data?.left === left - 1);

  // invalidate() by tag and by path; a query nobody watches is only marked stale.
  before = sent;
  cache.invalidate("stock");
  await until("the stock refetched by tag", () => sent === before + 1 && !stock.get().fetching);
  stocked.stop();
  before = sent;
  cache.invalidate("/stock");
  await sleep(50);
  assert(sent === before && cache.entries().some((e) => e.state.stale), "unwatched queries wait until they're used");

  // An optimistic change and putting it back.
  const previous = cache.set(api.orders.findOne, { id }, (o) => ({ ...o!, name: "Optimistic" }));
  assert(one.get().data?.name === "Optimistic" && previous?.name === "Red shoes", "set");
  cache.set(api.orders.findOne, { id }, previous!);
  assert(one.get().data?.name === "Red shoes", "rolled back");

  // Signing in or out clears the cache; what's watched fetches again.
  cache.clear();
  assert(one.get().status === "pending", "cleared");
  await until("refetched after clearing", () => one.get().status === "success");
  watching.stop();
  listed.stop();

  // Placeholder data shows until the answer and is never kept; errors keep the last data.
  const missing = cache.query(api.orders.findOne, { id: "00000000-0000-0000-0000-000000000000" },
    { placeholderData: { id: "x", name: "…" } as never });
  assert((missing.get().data as { name?: string } | undefined)?.name === "…", "placeholder");
  const failing = watch(missing);
  await until("the 404", () => missing.get().status === "error");
  assert(missing.get().data === undefined || (missing.get().data as { name?: string }).name === "…", "the placeholder isn't kept as data");
  failing.stop();

  // Unused queries are dropped after gcTime.
  const short = createCache({ gcTime: 30, listen: false });
  const shortApi = createClient({ baseUrl, cache: short });
  const brief = short.query(shortApi.orders.findAll, {});
  const stopBrief = brief.subscribe(() => {});
  await until("the brief query", () => brief.get().status === "success");
  stopBrief();
  await sleep(100);
  assert(short.entries().length === 0, `gc: ${short.entries().length} entries left`);

  // Infinite pages follow `next`, and a refresh fetches as many pages as were shown.
  let pageCalls = 0;
  const paged = new Client({
    baseUrl: "http://fake.test",
    fetch: async (input) => {
      pageCalls++;
      const cursor = new URL((input as Request).url).searchParams.get("cursor");
      const page = cursor === null ? { items: [1, 2], next: "c2" } : { items: [3], next: null };
      return new Response(JSON.stringify(page), { headers: { "Content-Type": "application/json" } });
    },
  });
  const route: RouteDef = { method: "GET", path: "/things", params: { cursor: "query" }, returns: "json" };
  const things = Object.assign((args: { cursor?: string | null }, o?: { signal?: AbortSignal }) =>
    paged.call(route, args, o) as Promise<{ items: number[]; next: string | null }>, { key: (args?: unknown) => ["things", args ?? {}], route });
  const pages = cache.infinite(things, {});
  const stopPages = pages.subscribe(() => {});
  await until("the first page", () => pages.get().status === "success");
  assert(pages.get().hasNext && pages.get().items.join() === "1,2", `first page: ${pages.get().items}`);
  await pages.fetchNext();
  assert(!pages.get().hasNext && pages.get().items.join() === "1,2,3", `next page: ${pages.get().items}`);
  pageCalls = 0;
  await pages.refetch();
  assert(pageCalls === 2 && pages.get().items.join() === "1,2,3", `a refresh fetches both pages: ${pageCalls}`);
  stopPages();

  // TanStack Query keeps its own cache; the link refreshes the queries a change affects.
  const asked: boolean[] = [];
  const fakeQueryClient = {
    invalidateQueries: (filters: { predicate: (query: { meta?: Record<string, unknown> }) => boolean }) => {
      asked.push(filters.predicate({ meta: api.stock.level.options({}).meta }));
      asked.push(filters.predicate({ meta: api.orders.findAll.options({}).meta }));
    },
    clear: () => {},
  };
  const tanstackApi = createClient({ baseUrl, cache: tanstack(fakeQueryClient) });
  await tanstackApi.stock.checkout();
  assert(asked.join() === "true,false", `tanstack invalidation: ${asked}`);
  const options = api.orders.findOne.options({ id });
  assert(JSON.stringify(options.queryKey) === JSON.stringify(["orders", "findOne", { id }]) && options.meta.path === "/orders/{id}",
    `tanstack options: ${JSON.stringify(options)}`);
  assert((await options.queryFn({ signal: new AbortController().signal })).name === "Red shoes", "queryFn");

  console.log("cache OK: " + sent + " requests");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
