// The e2e's check of `marlin ts-client --react`: a component reads an order with useQuery and
// renames it with useMutation, in jsdom. Usage: node dist/react-check.js http://127.0.0.1:<port>
declare const process: { argv: string[]; exit(code: number): never };
import { JSDOM } from "jsdom";

const dom = new JSDOM("<!doctype html><div id=\"root\"></div>");
Object.assign(globalThis, { window: dom.window, document: dom.window.document, IS_REACT_ACT_ENVIRONMENT: true });

async function main() {
  // Loaded after the DOM exists.
  const { act, createElement } = await import("react");
  const { createRoot } = await import("react-dom/client");
  const { createCache, createClient } = await import("./api");
  const { createHooks } = await import("./api/react");

  const baseUrl = process.argv[2];
  const cache = createCache();
  const api = createClient({ baseUrl, cache });
  const { useQuery, useMutation } = createHooks(cache);
  const order = await api.orders.create({ body: { name: "Hooked shoes" } });
  const id = order.id!;

  const seen: string[] = [];
  function OrderName() {
    const query = useQuery(api.orders.findOne, { id }, { select: (o) => o.name });
    const rename = useMutation(api.orders.update);
    seen.push(query.status);
    return createElement("button", { onClick: () => rename.mutate({ id, body: { name: "Renamed in React" } }) },
      query.data ?? "loading");
  }

  const container = document.getElementById("root")!;
  const root = createRoot(container);
  await act(async () => root.render(createElement(OrderName)));
  const until = async (what: string, done: () => boolean) => {
    for (let i = 0; i < 200 && !done(); i++) {
      await act(() => new Promise((resolve) => setTimeout(resolve, 25)));
    }
    if (!done()) throw new Error(`timed out waiting for ${what}: ${container.textContent}`);
  };
  await until("the order", () => container.textContent === "Hooked shoes");
  if (seen[0] !== "pending") throw new Error(`first render: ${seen}`);
  await act(async () => {
    container.querySelector("button")!.dispatchEvent(new dom.window.MouseEvent("click", { bubbles: true }));
  });
  await until("the rename", () => container.textContent === "Renamed in React");
  await act(async () => root.unmount());
  console.log("react OK: " + seen.length + " renders");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
