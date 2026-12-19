---
title: Frontend client
---

# Frontend client

`marlin ts-client` writes a TypeScript client for your API into a frontend. Every route becomes a
typed call. Every record becomes a type, with a validator that checks it the way the server does.
Errors arrive as one `ApiError` that a form can read field by field. The client is plain
TypeScript with no dependencies, so it runs anywhere `fetch` does: browsers, React Native,
Node 18+, Deno and Bun.

```bash
marlin ts-client --out ../web/src/api     # write it; the folder is saved in marlin.yml
marlin ts-client --check                   # exit 1 when the written client is out of date (CI)
```

```ts
import { createClient } from "./api";

const api = createClient({ baseUrl: "https://api.example.com" });

const order = await api.orders.findOne({ id });
const created = await api.orders.create({ body: { name: "Blue shoes" } });
const paid = await api.payments.list({ method: "CARD", limit: 20 });
```

The client is written from the compiled metadata, the same file `marlin routes` reads. Rerun
the command after changing the API, or keep `marlin dev` running: with `ts-client.out` in
`marlin.yml`, it writes the client again after each build that changed it. TypeScript then marks
every call the change broke.

## What's in the folder

| File | What it has |
| --- | --- |
| `client.ts` | `createClient` and the `Api` type: a group per controller, a method per route |
| `schemas.ts` | A type per record and enum, and a validator per record with constraints |
| `routes.ts` | The route table: method, path, parameters, body, idempotency, result |
| `runtime.ts` | Requests, errors, retries and forms, the same in every client |
| `index.ts` | What you import |

Commit the folder with the frontend. Don't edit it: each file says it's generated, and the next
run replaces it.

## Calls

`OrdersController` becomes `api.orders`, and each handler a method with its own name. When two
controllers would get the same name, the module's name is put in front.

Each call takes one object. Path parameters, query parameters and headers are keys in it by
their names, and the body goes under `body`:

```ts
await api.orders.update({ id, body: { name: "Red shoes" } });
await api.payments.pay({ "X-Tenant": "acme", body: { method: "CARD", lines } });
await api.orders.findAll();                       // nothing to send, no argument
```

Results are typed from what the handler returns:

| Java | TypeScript |
| --- | --- |
| a record or enum | its type from `schemas.ts` |
| `List<T>`, `Set<T>` | `T[]` |
| `Optional<T>` | `T \| null`; `null` when it's empty or the route answers 404 |
| `Slice<T>` | `Slice<T>`, with `pages()` (below) |
| `Download` | `Blob` |
| `void`, or `@Status(204)` | `undefined` |
| `Instant`, `LocalDate`, `UUID` | `string`, as JSON sends them |

Dates stay ISO strings, so the client never turns one into the wrong time zone. Parse them where
you show them.

The same routes can be called by path, checked by TypeScript against the route table:

```ts
const order = await api.get("/orders/{id}", { id });
```

Every call takes options as its second argument: `signal` (an `AbortSignal`), `timeout` in
milliseconds, `headers`, `retries` and `validate`.

## Errors

A call that fails rejects with `ApiError`:

```ts
import { ApiError } from "./api";

try {
  await api.orders.create({ body: form });
} catch (e) {
  if (ApiError.is(e, 400)) setErrors(e.fields);     // { name: "must not be blank" }
  else if (ApiError.is(e, 409)) showConflict(e.detail);
  else throw e;
}

```

For code that would rather branch than catch, `.result()` on any call gives how it ended,
without throwing:

```ts
const res = await api.orders.create({ body: form }).result();
if (res.ok) {
  goTo(`/orders/${res.data.id}`);
} else {
  setErrors(res.error.fields);
}
res.status;                                 // 201, or the error's status (0 when unreachable)
res.response?.headers.get("Location");      // the response, when the server answered
```

`status`, `title`, `detail` and `type` come from the server's
[problem document](requests.md#validating-requests), and the whole document is in `problem`.
`fields` maps each invalid field to its message, with nested fields named the way the server names them, such as `lines[0].quantity`.
When the server can't be reached or doesn't answer in time, `status` is 0 and `cause` says why.

## Validation

Each request body is checked before it's sent, against the same constraints the server checks,
with the same messages. An invalid body rejects with a 400 `ApiError` and nothing is sent. The
server still checks everything; checking first only saves the round trip.

The validators work on their own, for a form that checks as the user types:

```ts
const result = api.schemas.CreateOrderRequest.validate(values);
if (!result.ok) setErrors(result.fields);
```

Pass `{ validate: false }` to a call, or to `createClient`, to skip the check.

## Retries and idempotency

GET and HEAD calls are retried after a network error, 502, 503 or 504, and after 429 once its
`Retry-After` has passed. The default is two retries with backoff; set `retries` on the client
or on a call. A route marked `@Idempotent` gets an `Idempotency-Key` on each call, and its
retries send the same key, so the server applies the call once. Other calls are never retried.

## Paging

A route that returns `Slice<T>` and takes a `cursor` query parameter gets `pages()`, which
follows `next` until there's none:

```ts
for await (const page of api.orders.list.pages({ status: "PAID" })) {
  render(page.items);
}
```

## Forms and uploads

A route that reads a [`@Form` record](files.md#uploads-and-forms) is sent the way the route reads
it, multipart or URL-encoded. Upload fields take a `File` or `Blob` in browsers, or
`{ uri, name, type }` in React Native.

## Credentials

```ts
import { bearer, createClient } from "./api";

const api = createClient({ baseUrl, auth: bearer(() => localStorage.getItem("token")) });
```

`auth` takes any `{ apply(headers, method) }`. It can also give `credentials: "include"` for
cookies, and `recover(response, problem)` to refresh a token after a 401 and send the call again.

## Caching libraries

Each method has `key(args)`, a stable cache key for TanStack Query or SWR:

```ts
useQuery({ queryKey: api.orders.findOne.key({ id }), queryFn: () => api.orders.findOne({ id }) });
```

## Hooks into every call

```ts
const api = createClient({
  baseUrl,
  headers: () => ({ "Accept-Language": i18n.language }),
  onRequest: (request) => request.headers.set("traceparent", currentTrace()),
  onResponse: (response, request) => log(request.method, request.url, response.status),
  onError: (error, call) => {
    if (error.status === 0) toast("You're offline");
    report(`${call.method} ${call.path}`, error);
  },
});
```

`onRequest` and `onResponse` see every attempt, retries included. `onError` sees each call that
fails, once, after its retries, including bodies that failed their checks before sending. The
call still fails with the same error, so the code that made it can handle it too.

## Without a bundler

The files import each other without extensions (`./runtime`), which Vite, Next.js, webpack and
React Native's Metro all resolve. To run the client in Node without a bundler, compile it with
`tsc --module commonjs`, or use a runner such as `tsx`.
