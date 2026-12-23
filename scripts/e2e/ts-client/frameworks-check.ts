// The e2e's check of `marlin ts-client --vue --svelte --angular`: each framework reads an order
// through the query cache, follows a change of id, and renames it, in jsdom. Svelte's mount needs
// the browser build, so run it with node --conditions=browser.
// Usage: node --conditions=browser dist/frameworks-check.js http://127.0.0.1:<port>
declare const process: { argv: string[]; exit(code: number): never };
declare const require: (id: string) => unknown;
import { JSDOM } from "jsdom";

const dom = new JSDOM("<!doctype html><html><body><div id=\"vue\"></div><div id=\"svelte\"></div></body></html>",
  { url: "http://localhost/" });
// The DOM's names as globals, as in a browser: document, Node, Text, SVGElement and the rest.
const globals = globalThis as unknown as Record<string, unknown>;
const browser = dom.window as unknown as Record<string, unknown>;
for (const name of Object.getOwnPropertyNames(dom.window)) {
  if (!(name in globals)) globals[name] = browser[name];
}
globals.window = dom.window;

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

async function until(what: string, done: () => boolean, shown?: () => unknown): Promise<void> {
  for (let i = 0; i < 200 && !done(); i++) await sleep(25);
  if (!done()) throw new Error(`timed out waiting for ${what}: ${JSON.stringify(shown?.())}`);
}

async function main() {
  // Loaded after the DOM exists.
  const { createCache, createClient } = await import("./api");
  const baseUrl = process.argv[2];
  const cache = createCache({ listen: false });
  const api = createClient({ baseUrl, cache });
  const make = async (name: string) => (await api.orders.create({ body: { name } })).id!;

  // Vue: a component's setup() reads through useQuery, whose arguments follow a ref.
  {
    const vue = await import("vue");
    const { createComposables } = await import("./api/vue");
    const { useQuery, useMutation } = createComposables(cache);
    const first = await make("Vue shoes");
    const second = await make("Vue boots");
    const id = vue.ref(first);
    let rename: ((name: string) => void) | null = null;
    const app = vue.createApp({
      setup() {
        const order = useQuery(api.orders.findOne, () => ({ id: id.value }));
        const save = useMutation(api.orders.update);
        rename = (name) => save.mutate({ id: id.value, body: { name } });
        return () => vue.h("p", order.data.value?.name ?? order.status.value);
      },
    });
    const root = document.getElementById("vue")!;
    app.mount(root);
    await until("Vue's first order", () => root.textContent === "Vue shoes", () => root.textContent);
    id.value = second;
    await until("Vue following the id", () => root.textContent === "Vue boots", () => root.textContent);
    rename!("Renamed in Vue");
    await until("Vue's rename", () => root.textContent === "Renamed in Vue", () => root.textContent);
    app.unmount();
  }

  // Svelte 5: a compiled component reads `$order` from a store made in $derived.
  {
    const { compile } = require("svelte/compiler") as { compile(source: string, options: object): { js: { code: string } } };
    const { writeFileSync } = require("node:fs") as { writeFileSync(path: string, text: string): void };
    const source = `<script>
  let { stores, call, id, rename } = $props();
  const order = $derived(stores.query(call, { id }));
  const save = stores.mutation(rename);
</script>
<p>{$order.data?.name ?? $order.status}</p>
<button onclick={() => save.mutate({ id, body: { name: "Renamed in Svelte" } })}>{$save.status}</button>`;
    writeFileSync(`${__dirname}/Order.svelte.mjs`, compile(source, { generate: "client", dev: false }).js.code);
    const svelte = await import("svelte") as { mount(c: unknown, o: object): object; unmount(c: object): void; flushSync(): void };
    const component = (await import(`${__dirname}/Order.svelte.mjs`) as { default: unknown }).default;
    const { createStores } = await import("./api/svelte");
    const stores = createStores(cache);
    const id = await make("Svelte shoes");
    const target = document.getElementById("svelte")!;
    const mounted = svelte.mount(component, { target, props: { stores, call: api.orders.findOne, id, rename: api.orders.update } });
    const text = () => target.querySelector("p")?.textContent;
    await until("Svelte's order", () => text() === "Svelte shoes", text);
    (target.querySelector("button") as HTMLButtonElement).click();
    await until("Svelte's rename", () => text() === "Renamed in Svelte" && target.querySelector("button")?.textContent === "success", text);
    svelte.unmount(mounted);
  }

  // Angular: signals in an injection context, following a signal id, stopped when it's destroyed.
  {
    await import("@angular/compiler");
    const ng = await import("@angular/core");
    const { createApplication } = await import("@angular/platform-browser");
    const app = await createApplication({ providers: [ng.provideZonelessChangeDetection()] });
    const { createSignals } = await import("./api/angular");
    const { injectQuery, injectMutation } = createSignals(cache);
    const first = await make("Angular shoes");
    const second = await make("Angular boots");
    const id = ng.signal(first);
    const component = ng.createEnvironmentInjector([], app.injector);
    const order = ng.runInInjectionContext(component, () => injectQuery(api.orders.findOne, () => ({ id: id() })));
    // Outside an injection context, with the injector given.
    const save = injectMutation(api.orders.update, { injector: component });
    await until("Angular's first order", () => order.data()?.name === "Angular shoes", () => order.state());
    id.set(second);
    await until("Angular following the id", () => order.data()?.name === "Angular boots", () => order.state());
    save.mutate({ id: second, body: { name: "Renamed in Angular" } });
    await until("Angular's rename", () => order.data()?.name === "Renamed in Angular" && save.status() === "success", () => order.state());
    component.destroy();
    // Destroyed: the signal no longer follows the cache.
    await api.orders.update({ id: second, body: { name: "After destroy" } });
    await sleep(50);
    if (order.data()?.name !== "Renamed in Angular") throw new Error(`still watching after destroy: ${order.data()?.name}`);
    app.destroy();
  }

  console.log("frameworks OK");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
