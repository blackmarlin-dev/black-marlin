// The e2e's check of the client's query cache (ADR 0043): queries against the tsshop app through
// createCache, refreshed by path, by @Reads/@Changes tags, by records a PUT returns and by other
// clients' changes over the live stream.
// Usage: node dist/cache-check.js http://127.0.0.1:<port>
declare const process: { argv: string[]; exit(code: number): never };
import "fake-indexeddb/auto";
import { createCache, createClient, indexedDbStorage, tanstack, type PersistStorage, type Query, type QueryState } from "./api";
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

  // Changes through the cache: the context from onMutate reaches onError.
  let context: unknown;
  const failing404 = cache.mutation(api.orders.update, { onMutate: () => "before", onError: (_e, _a, c) => { context = c; } });
  await failing404.mutateAsync({ id: "00000000-0000-0000-0000-000000000000", body: { name: "Nobody" } }).catch(() => {});
  assert(failing404.get().status === "error" && context === "before", `mutation error: ${failing404.get().status} ${context}`);

  // Saved across reloads (phase 2): data comes back at once from localStorage-like storage.
  const memory = new Map<string, string>();
  const storage: PersistStorage = {
    getItem: (k) => memory.get(k) ?? null,
    setItem: (k, v) => { memory.set(k, v); },
    removeItem: (k) => { memory.delete(k); },
  };
  const saving = createCache({ listen: false, persist: { storage } });
  const savingApi = createClient({ baseUrl, cache: saving });
  await saving.fetch(savingApi.orders.findOne, { id });
  await until("the cache saved", () => memory.has("marlin-cache"));
  before = sent;
  const reloaded = createCache({ listen: false, staleTime: 60_000, persist: { storage } });
  const reloadedApi = createClient({ baseUrl, cache: reloaded, onRequest: () => { sent++; } });
  assert(reloaded.get(reloadedApi.orders.findOne, { id })?.name === "Red shoes", "restored at once");
  assert((await reloaded.fetch(reloadedApi.orders.findOne, { id })).name === "Red shoes" && sent === before, "fresh restored data isn't fetched");
  // A restored query a change affects is updated like any other.
  await reloadedApi.orders.update({ id, body: { name: "Saved shoes" } });
  assert(reloaded.get(reloadedApi.orders.findOne, { id })?.name === "Saved shoes", "the PUT's answer updates restored data");
  // Signing in or out clears what was saved, at once.
  await until("the change saved", () => memory.get("marlin-cache")?.includes("Saved shoes") === true);
  reloaded.reset();
  assert(!memory.has("marlin-cache"), "signing out removes the saved data");
  // Data saved for another version of the API isn't loaded.
  await saving.fetch(savingApi.orders.findOne, { id }, { staleTime: 0 });
  await until("saved again", () => memory.has("marlin-cache"));
  const old = JSON.parse(memory.get("marlin-cache")!);
  assert(typeof old.api === "string" && old.api.length > 0, `the API's fingerprint is saved: ${old.api}`);
  memory.set("marlin-cache", JSON.stringify({ ...old, api: "an-older-api" }));
  const upgraded = createCache({ listen: false, persist: { storage } });
  const upgradedApi = createClient({ baseUrl, cache: upgraded });
  assert(upgraded.get(upgradedApi.orders.findOne, { id }) === undefined && !memory.has("marlin-cache"), "another API's data is dropped");

  // Storage that answers later, like AsyncStorage and IndexedDB: `restored` says when it's in.
  for (const [name, later] of [["async", {
    getItem: async (k: string) => memory.get(k) ?? null,
    setItem: async (k: string, v: string) => { memory.set(k, v); },
    removeItem: async (k: string) => { memory.delete(k); },
  }], ["indexedDB", indexedDbStorage("cache-check")]] as [string, PersistStorage][]) {
    const first = createCache({ listen: false, persist: { storage: later } });
    const firstApi = createClient({ baseUrl, cache: first });
    await first.restored;
    await first.fetch(firstApi.orders.findOne, { id });
    for (let i = 0; i < 100 && !(await later.getItem("marlin-cache")); i++) await sleep(25);
    const second = createCache({ listen: false, persist: { storage: later } });
    const secondApi = createClient({ baseUrl, cache: second });
    await second.restored;
    assert(second.get(secondApi.orders.findOne, { id })?.name === "Saved shoes", `${name} storage restored`);
    second.reset();
  }

  // Server-side rendering: the server's data goes with the page, and the browser starts from it.
  const server = createCache({ listen: false });
  const serverApi = createClient({ baseUrl, cache: server });
  await server.prefetch(serverApi.orders.findOne, { id });
  const page = JSON.stringify(server.dehydrate());
  const browser = createCache({ listen: false, staleTime: 60_000 });
  const browserApi = createClient({ baseUrl, cache: browser, onRequest: () => { sent++; } });
  browser.hydrate(JSON.parse(page));
  before = sent;
  const shown = browser.query(browserApi.orders.findOne, { id });
  assert(shown.get().data?.name === "Saved shoes", `hydrated: ${JSON.stringify(shown.get())}`);
  const stopShown = shown.subscribe(() => {});
  await sleep(50);
  assert(sent === before, "fresh hydrated data isn't fetched");
  browser.invalidate("/orders");
  await until("hydrated data refetched when it's invalid", () => sent === before + 1 && !shown.get().fetching);
  stopShown();

  // Offline: changes that may queue wait, then go in order when the network is back.
  const queueing = createCache({ listen: false, offline: "queue" });
  const queueApi = createClient({ baseUrl, cache: queueing });
  queueing.online(false);
  const rename = queueing.mutation(queueApi.orders.update);
  const statuses: string[] = [];
  rename.subscribe(() => statuses.push(rename.get().status));
  const renamed = rename.mutateAsync({ id, body: { name: "Sent later" } });
  const checkout = queueing.mutation(queueApi.stock.checkout).mutateAsync(undefined);
  await sleep(50);
  assert(rename.get().status === "paused" && queueing.queued().length === 2, `queued: ${rename.get().status} ${queueing.queued().length}`);
  assert((await api.orders.findOne({ id }))!.name === "Saved shoes", "nothing is sent while offline");
  const leftBefore = (await api.stock.level()).left;
  queueing.online();
  assert((await renamed).name === "Sent later" && (await checkout).left === leftBefore - 1, "sent when the network is back");
  assert(statuses.join() === "pending,paused,success" && queueing.queued().length === 0, `statuses: ${statuses}`);
  // A change that doesn't queue is sent at once.
  const now = queueing.mutation(queueApi.stock.checkout, { offline: "fail" });
  queueing.online(false);
  assert((await now.mutateAsync(undefined)).left === leftBefore - 2, "offline: \"fail\" sends at once");
  // Signing out drops what's queued: it was the last user's.
  const dropped = rename.mutateAsync({ id, body: { name: "Never sent" } });
  queueing.reset();
  const why = await dropped.then(() => "sent", (e: Error) => e.message);
  assert(why.includes("signed-in user changed"), `dropped: ${why}`);
  queueing.online();

  // Queued changes are saved, and a reload sends them.
  memory.clear();
  const tab = createCache({ listen: false, offline: "queue", persist: { storage } });
  const tabApi = createClient({ baseUrl, cache: tab });
  tab.online(false);
  tab.mutation(tabApi.orders.update).mutate({ id, body: { name: "After reload" } });
  await until("the queued change saved", () => memory.get("marlin-cache")?.includes("After reload") === true);
  const next = createCache({ listen: false, persist: { storage } });
  createClient({ baseUrl, cache: next });
  let after = "";
  for (let i = 0; i < 100 && after !== "After reload"; i++) {
    after = (await api.orders.findOne({ id }))!.name!;
    if (after !== "After reload") await sleep(25);
  }
  assert(after === "After reload" && next.queued().length === 0, `a reload sends saved changes: ${after}`);

  // ETags (phase 3): revalidating unchanged data is a 304 without a body, and the data stays.
  const answered: number[] = [];
  const tagged = createCache({ listen: false });
  const taggedApi = createClient({ baseUrl, cache: tagged, onResponse: (r) => { answered.push(r.status); } });
  const order = tagged.query(taggedApi.orders.findOne, { id });
  const stopOrder = order.subscribe(() => {});
  await until("the tagged order", () => order.get().status === "success" && !order.get().fetching);
  const kept = order.get().data!.name;
  tagged.invalidate(taggedApi.orders.findOne);
  await until("revalidated", () => answered.length === 2 && !order.get().fetching);
  assert(answered.join() === "200,304" && order.get().data?.name === kept && !order.get().stale, `a 304: ${answered}`);
  // Changed elsewhere: the next revalidation is a 200 with the new data.
  await api.orders.update({ id, body: { name: "Changed elsewhere" } });
  tagged.invalidate(taggedApi.orders.findOne);
  await until("refetched", () => order.get().data?.name === "Changed elsewhere");
  assert(answered.join() === "200,304,200", `changed: ${answered}`);
  // An optimistic change isn't the server's data, so a 304 never keeps it.
  tagged.set(taggedApi.orders.findOne, { id }, (o) => ({ ...o!, name: "Optimistic" }));
  tagged.invalidate(taggedApi.orders.findOne);
  await until("the server's data again", () => order.get().data?.name === "Changed elsewhere" && !order.get().fetching);
  assert(answered.join() === "200,304,200,200", `after set: ${answered}`);
  stopOrder();

  // Live changes (phase 4): changes made by another client refresh what this one shows.
  const liveTab = createCache({ listen: false, live: true });
  const liveApi = createClient({ baseUrl, cache: liveTab });
  const liveStock = liveTab.query(liveApi.stock.level, {});
  const liveOrder = liveTab.query(liveApi.orders.findOne, { id });
  const stopLive = [liveStock.subscribe(() => {}), liveOrder.subscribe(() => {})];
  await until("the live tab's data", () => liveStock.get().status === "success" && liveOrder.get().status === "success");
  // By tag: another client's checkout (@Changes("stock")). Until the stream is open, a change isn't heard.
  let level = liveStock.get().data!.left;
  for (let i = 0; i < 40 && liveStock.get().data?.left !== level - 1; i++) {
    level = (await api.stock.checkout()).left + 1;
    await sleep(50);
  }
  await until("the stock seen live", () => liveStock.get().data?.left === level - 1);
  // By path: another client's PUT /orders/{id}.
  await api.orders.update({ id, body: { name: "Seen live" } });
  await until("the order seen live", () => liveOrder.get().data?.name === "Seen live");
  stopLive.forEach((stop) => stop());
  liveTab.close();

  console.log("cache OK: " + sent + " requests");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
