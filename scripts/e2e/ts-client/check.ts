// The e2e's check of `marlin ts-client`: calls the tsshop app through the generated client and
// fails on anything unexpected. Usage: node dist/check.js http://127.0.0.1:<port>
declare const process: { argv: string[]; exit(code: number): never };
import { ApiError, attempt, createClient } from "./api";

const baseUrl = process.argv[2];
let sent = 0;
const api = createClient({
  baseUrl,
  onRequest: () => {
    sent++;
  },
});

function assert(condition: unknown, message: string): asserts condition {
  if (!condition) throw new Error(message);
}

async function main() {
  // Grouped calls: create, read, update, delete.
  const order = await api.orders.create({ body: { name: "Blue shoes" } });
  assert(order.name === "Blue shoes" && typeof order.id === "string", `create: ${JSON.stringify(order)}`);
  const read = await api.orders.findOne({ id: order.id! });
  assert(read.id === order.id, "findOne");
  const same = await api.get("/orders/{id}", { id: order.id! });
  assert(same.name === "Blue shoes", "typed path call");
  await api.orders.update({ id: order.id!, body: { name: "Red shoes" } });
  assert((await api.orders.findAll()).some((o) => o.name === "Red shoes"), "findAll after update");
  await api.orders.delete({ id: order.id! });

  // Errors: a 404 with its problem document; validation before sending, with the server's messages.
  const missing = await attempt(api.orders.findOne({ id: order.id! }));
  assert(missing.error && missing.error.status === 404, `404: ${JSON.stringify(missing)}`);
  const before = sent;
  try {
    await api.orders.create({ body: { name: "  " } });
    throw new Error("a blank name was sent");
  } catch (e) {
    assert(ApiError.is(e, 400) && e.fields.name === "must not be blank", `local check: ${e}`);
  }
  assert(sent === before, "an invalid body isn't sent");
  try {
    await api.orders.create({ body: { name: "x".repeat(201) } }, { validate: false });
    throw new Error("the server took a long name");
  } catch (e) {
    assert(ApiError.is(e, 400) && e.fields.name === "must have at most 200 characters", `server check: ${e}`);
  }
  const nested = api.schemas.PayRequest.validate({ method: "CARD", lines: [{ sku: "a", quantity: 0 }] });
  assert(!nested.ok && nested.fields["lines[0].quantity"] === "must be greater than 0", `nested: ${JSON.stringify(nested)}`);

  // Headers, enums, idempotency keys, Optional answers.
  const payment = await api.payments.pay({ "X-Tenant": "acme", body: { method: "TRANSFER", lines: [{ sku: "a", quantity: 2 }] } });
  assert(payment.tenant === "acme" && payment.method === "TRANSFER" && payment.lines === 1, `pay: ${JSON.stringify(payment)}`);
  assert((await api.payments.find({ id: payment.id! }))?.id === payment.id, "find");
  assert((await api.payments.find({ id: "nope" })) === null, "an empty Optional is null");
  const transfers = await api.payments.list({ method: "TRANSFER", limit: 10 });
  assert(transfers.length >= 1 && transfers.every((p) => p.method === "TRANSFER"), "query parameters");
  const bad = await attempt(api.payments.list({ limit: 0 }));
  assert(bad.error?.status === 400 && bad.error.fields.limit === "must be at least 1", `query check: ${JSON.stringify(bad.error?.problem)}`);
  await api.payments.cancel({ id: payment.id! });
  assert((await api.payments.find({ id: payment.id! })) === null, "cancel");

  // Cache keys, unknown paths, unreachable servers.
  assert(JSON.stringify(api.orders.findOne.key({ id: "1" })) === JSON.stringify(["orders", "findOne", { id: "1" }]), "key");
  const down = await attempt(createClient({ baseUrl: "http://127.0.0.1:9", retries: 0 }).orders.findAll());
  assert(down.error?.status === 0, `unreachable: ${down.error?.message}`);
  // Retries: a call that's safe to repeat is retried on 503 with the same Idempotency-Key; others aren't.
  const keys: (string | null)[] = [];
  let answers = [503, 200];
  const flaky = createClient({
    baseUrl: "http://fake.test",
    fetch: async (input) => {
      const request = input as Request;
      keys.push(request.headers.get("Idempotency-Key"));
      const status = answers.shift() ?? 200;
      return new Response(status === 200 ? JSON.stringify({ id: "p1", lines: 1, attempt: keys.length }) : "", {
        status,
        headers: { "Content-Type": "application/json" },
      });
    },
  });
  const paid = await flaky.payments.pay({ body: { method: "CARD", lines: [{ sku: "a", quantity: 1 }] } });
  assert(paid.attempt === 2 && keys.length === 2 && keys[0] !== null && keys[0] === keys[1], `idempotent retry: ${JSON.stringify(keys)}`);
  keys.length = 0;
  answers = [503, 200];
  const once = await attempt(flaky.orders.create({ body: { name: "x" } }));
  assert(once.error?.status === 503 && keys.length === 1 && keys[0] === null, `no retry for a plain POST: ${keys.length}`);

  console.log("ts-client OK: " + sent + " requests");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
