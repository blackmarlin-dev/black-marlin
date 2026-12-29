// The e2e's check of `marlin ts-client`: calls the tsshop app through the generated client and
// fails on anything unexpected. Usage: node dist/check.js http://127.0.0.1:<port>
declare const process: { argv: string[]; exit(code: number): never };
import { ApiError, createClient } from "./api";
import { Client } from "./api/runtime";

const baseUrl = process.argv[2];
let sent = 0;
const failed: string[] = [];
const api = createClient({
  baseUrl,
  onRequest: () => {
    sent++;
  },
  onError: (error, call) => {
    failed.push(`${call.method} ${call.path} ${error.status}`);
  },
});

// A socket's state, read without the narrowing an earlier assert left: close() and
// events change it.
function stateOf(socket: { readonly state: string }): string {
  return socket.state;
}

function assert(condition: unknown, message: string): asserts condition {
  if (!condition) throw new Error(message);
}

async function main() {
  // Grouped calls: create, read, update, delete.
  const created = await api.orders.create({ body: { name: "Blue shoes" } }).result();
  assert(created.ok && created.status === 201, `create: ${created.status}`);
  const order = created.data;
  assert(order.name === "Blue shoes" && typeof order.id === "string", `create: ${JSON.stringify(order)}`);
  const read = await api.orders.findOne({ id: order.id! });
  assert(read.id === order.id, "findOne");
  const same = await api.get("/orders/{id}", { id: order.id! });
  assert(same.name === "Blue shoes", "typed path call");
  await api.orders.update({ id: order.id!, body: { name: "Red shoes" } });
  assert((await api.orders.findAll()).some((o) => o.name === "Red shoes"), "findAll after update");
  await api.orders.delete({ id: order.id! });

  // Errors: a 404 with its problem document; validation before sending, with the server's messages.
  const missing = await api.orders.findOne({ id: order.id! }).result();
  assert(!missing.ok && missing.status === 404 && missing.error.status === 404 && missing.response?.status === 404, `404: ${missing.status}`);
  assert(failed.length === 1 && failed[0] === "GET /orders/{id} 404", `onError: ${failed}`);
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
  const bad = await api.payments.list({ limit: 0 }).result();
  assert(bad.error?.status === 400 && bad.error.fields.limit === "must be at least 1", `query check: ${JSON.stringify(bad.error?.problem)}`);
  await api.payments.cancel({ id: payment.id! });
  assert((await api.payments.find({ id: payment.id! })) === null, "cancel");

  // Cache keys, unknown paths, unreachable servers.
  assert(JSON.stringify(api.orders.findOne.key({ id: "1" })) === JSON.stringify(["orders", "findOne", { id: "1" }]), "key");
  const down = await createClient({ baseUrl: "http://127.0.0.1:9", retries: 0 }).orders.findAll().result();
  assert(down.error?.status === 0 && down.response === undefined, `unreachable: ${down.error?.message}`);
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
  const once = await flaky.orders.create({ body: { name: "x" } }).result();
  assert(once.error?.status === 503 && keys.length === 1 && keys[0] === null, `no retry for a plain POST: ${keys.length}`);

  // The API fingerprint: a client generated from this app matches its Marlin-Api header; one
  // generated for another version is told once, and its calls still go ahead.
  const told: string[] = [];
  await createClient({ baseUrl, onStaleApi: (a) => told.push(`current client: ${a.server}`) }).orders.findAll();
  const older = new Client({ baseUrl, onStaleApi: (a) => told.push(a.client) }, "0000000000000000");
  for (let i = 0; i < 2; i++) {
    const listed = await older.call({ method: "GET", path: "/orders", params: {}, returns: "json" }, {}).result();
    assert(listed.ok, `an older client's call: ${listed.status}`);
  }
  assert(told.join() === "0000000000000000", `stale API: ${told.join()}`);

  // Paging follows `next` until there's none, sending each cursor back.
  const cursors: (string | null)[] = [];
  const paged = new Client({
    baseUrl: "http://fake.test",
    fetch: async (input) => {
      const cursor = new URL((input as Request).url).searchParams.get("cursor");
      cursors.push(cursor);
      const page = cursor === null ? { items: [1, 2], next: "c2" } : { items: [3], next: null };
      return new Response(JSON.stringify(page), { headers: { "Content-Type": "application/json" } });
    },
  });
  const items: number[] = [];
  for await (const page of paged.pages<number>({ method: "GET", path: "/things", params: { cursor: "query" }, returns: "json" }, {})) {
    items.push(...page.items);
  }
  assert(items.join() === "1,2,3" && cursors.join() === ",c2", `pages: ${items} ${cursors}`);

  // Server-sent events: each event as it's sent. The server ends the first connection after two;
  // the client reconnects with Last-Event-ID, after the server's retry hint, and gets the third.
  const seen: string[] = [];
  let opened = 0;
  await new Promise<void>((resolve, reject) => {
    const timer = setTimeout(() => {
      live.close();
      reject(new Error(`events timed out: ${seen.join()}`));
    }, 10_000);
    const live = api.payments.live({ count: 3 }, {
      onOpen: () => {
        opened++;
      },
      onEvent: (event) => {
        seen.push(`${event.name}:${event.id}:${JSON.stringify(event.data)}`);
        if (event.id === "3") {
          clearTimeout(timer);
          live.close();
          resolve();
        }
      },
      onError: (error, retrying) => {
        if (!retrying) {
          clearTimeout(timer);
          reject(error);
        }
      },
    });
  });
  assert(opened === 2 && seen.join() === 'tick:1:{"n":1},tick:2:{"n":2},tick:3:{"n":3}', `events: ${opened} opens, ${seen.join()}`);
  // A bad argument is a 400 before any stream opens, and the client doesn't reconnect.
  const refused = await new Promise<ApiError>((resolve) => {
    api.payments.live({ count: 0 }, {
      onEvent: () => {},
      onError: (error, retrying) => {
        if (!retrying) resolve(error);
      },
    });
  });
  assert(refused.status === 400 && refused.fields.count === "must be at least 1", `events refused: ${refused.status}`);

  await sockets();
  console.log("ts-client OK: " + sent + " requests");
}

/** WebSockets (ADR 0069): typed both ways through the app, then presence and reconnects (ADR 0096). */
async function sockets() {
  const lobby = api.sockets.lobby({ room: "e2e" });
  const said: string[] = [];
  await new Promise<void>((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`socket: ${said.join()} (${lobby.state})`)), 5_000);
    lobby.on("said", (data) => {
      said.push(`${data.room}:${data.text}`);
      if (said.length === 1) lobby.send("say", { text: "hello" });
      if (said.length === 2) {
        clearTimeout(timer);
        resolve();
      }
    });
  });
  assert(said.join() === "e2e:welcome,e2e:hello", `socket: ${said.join()}`);
  // Bad data is an error message, and the connection stays open.
  const invalid = await new Promise<{ status: number; replyTo: string | null }>((resolve) => {
    const off = lobby.on("error", (error) => {
      off();
      resolve(error);
    });
    lobby.send("say", { text: " " });
  });
  assert(invalid.status === 400 && invalid.replyTo === "say" && stateOf(lobby) === "open", `socket error: ${JSON.stringify(invalid)}`);
  let closedWith = 0;
  lobby.onClose((code) => {
    closedWith = code;
  });
  lobby.close();
  assert(stateOf(lobby) === "closed" && closedWith === 1000, `socket close: ${lobby.state} ${closedWith}`);
  let threw = false;
  try {
    api.sockets.lobby({} as { room: string });
  } catch (e) {
    threw = e instanceof TypeError && e.message === "WS /lobby needs room.";
  }
  assert(threw, "a socket without its query value");

  // Presence and reconnects, with a WebSocket the check plays the server for.
  const opened: FakeSocket[] = [];
  class FakeSocket {
    binaryType = "blob";
    sent: string[] = [];
    onopen: (() => void) | null = null;
    onmessage: ((event: { data: unknown }) => void) | null = null;
    onclose: ((event: { code: number; reason: string }) => void) | null = null;
    constructor(readonly url: string) {
      opened.push(this);
      setTimeout(() => this.onopen?.(), 0);
    }
    send(data: string) {
      this.sent.push(data);
    }
    close(code = 1000, reason = "") {
      setTimeout(() => this.onclose?.({ code, reason }), 0);
    }
    serve(type: string, data: unknown) {
      this.onmessage?.({ data: JSON.stringify({ type, data }) });
    }
  }
  const next = () => new Promise((resolve) => setTimeout(resolve, 10));
  const room = new Client({ baseUrl }).socket({ path: "/room", query: {}, presence: ["online", "away"] }, undefined,
    { WebSocket: FakeSocket as unknown as typeof WebSocket });
  const changes: string[] = [];
  room.presence.onChange((name, members) => changes.push(`${name}=${members.map((m) => `${m.subject}:${m.status}`).join("+")}`));
  await next();
  const first = opened[0];
  assert(first.url === baseUrl.replace("http", "ws") + "/room", `socket url: ${first.url}`);
  first.serve("presence.state", { room: "r", members: [{ subject: "ada", status: "online", since: "2027-01-01T09:00:00Z" }] });
  first.serve("presence.joined", { room: "r", subject: "bob", status: "online", since: "2027-01-01T09:01:00Z" });
  first.serve("presence.status", { room: "r", subject: "bob", status: "away" });
  first.serve("presence.left", { room: "r", subject: "ada" });
  assert(changes.join() === "r=ada:online,r=ada:online+bob:online,r=ada:online+bob:away,r=bob:away", `presence: ${changes.join()}`);
  assert(room.presence.members().map((m) => m.subject).join() === "bob", "presence members");
  room.presence.setStatus("away");
  assert(first.sent.pop() === '{"type":"presence.status","data":{"status":"away"}}', "presence status sent");
  threw = false;
  try {
    room.presence.setStatus("asleep");
  } catch (e) {
    threw = e instanceof TypeError;
  }
  assert(threw, "an unknown status");
  // A dropped connection reconnects; what's sent meanwhile waits for it.
  first.onclose?.({ code: 1006, reason: "" });
  assert(stateOf(room) === "reconnecting", `socket state: ${room.state}`);
  room.send("hello", { n: 1 });
  for (let i = 0; i < 100 && opened.length < 2; i++) await next();
  await next();
  assert(opened.length === 2 && stateOf(room) === "open" && opened[1].sent.join() === '{"type":"hello","data":{"n":1}}',
    `socket reconnect: ${opened.length} ${room.state} ${opened[1]?.sent.join()}`);
  // A close reconnecting won't fix stops it.
  let stopped = 0;
  room.onClose((code) => {
    stopped = code;
  });
  opened[1].onclose?.({ code: 1008, reason: "Over 50 messages a second" });
  await next();
  assert(stateOf(room) === "closed" && stopped === 1008 && opened.length === 2, `socket stop: ${room.state} ${stopped}`);
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
