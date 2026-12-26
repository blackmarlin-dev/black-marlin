---
title: 5. The TypeScript client
---

# 5. The TypeScript client

In this part a TypeScript script signs in, saves a bookmark and lists the shelf, through a client
Marlin writes from your routes.

## Write the client

Frontends usually live in their own folder or repository. Here it's `web/`, beside the backend:

```bash
marlin ts-client --out web/src/api.ts
```

```text
Wrote web/src/api.ts: 16 routes.
Saved ts-client.out: web/src/api.ts in marlin.yml; `marlin dev` rewrites the client
when the API changes.
```

One file, no dependencies. It has a method for each route, a type for each record, and the
validation rules from part 3. The types come from the Java records:

```ts
/** `com.example.shelf.bookmarks.dto.CreateBookmarkRequest` */
export interface CreateBookmarkRequest {
  url: string;
  title: string;
  note?: string | null;
}
```

`url` and `title` are required because they're `@NotBlank`; `note` may be left out. Rename a
component in Java, and `marlin dev` rewrites the client, so TypeScript shows every call that needs
to change.

## Call it

Give `web/` a `package.json`, so Node treats the files as modules:

```json title="web/package.json"
{
  "name": "shelf-web",
  "private": true,
  "type": "module",
  "scripts": {
    "start": "node src/main.ts"
  }
}
```

And the script:

```ts title="web/src/main.ts"
import { ApiError, createClient, tokens } from "./api.ts";

const auth = tokens();
const api = createClient({ baseUrl: process.env.API_URL ?? "http://localhost:6275", auth });

/** Runs a call that may have been made on an earlier run: then the server answers 409. */
async function once(call: () => Promise<unknown>): Promise<void> {
  try {
    await call();
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 409)) throw e;
  }
}

const email = "ada@example.com";
const password = "correct horse battery";
await once(() => api.accounts.register({ body: { email, password } }));
await api.accounts.signIn({ body: { email, password } });

await once(() =>
  api.bookmarks.create({
    body: { url: "https://docs.oracle.com/en/java/javase/25/", title: "Java 25 documentation" },
  }),
);
for (const b of await api.bookmarks.findAll()) {
  console.log(`${b.title}  ${b.url}`);
}
```

- `createClient` takes the API's address. `BookmarksController` becomes `api.bookmarks`, and each
  method keeps its handler's name: `findAll`, `create`, `update`.
- `tokens()` keeps the tokens that `signIn` returns and sends the access token with each call. It
  refreshes the token before it expires, and after a 401.
- A failed call throws `ApiError`, with the `status` and the problem body. `once` uses it so the
  script can run again: the second time, the account and the bookmark exist already, and the
  server answers 409.

With `marlin dev` running, in another terminal:

```bash
cd web
npm start
```

```text
JEP index  https://openjdk.org/jeps/0
Java 25 documentation  https://docs.oracle.com/en/java/javase/25/
```

Node 22.18 and newer run TypeScript files as they are, without a build step. In a web app, Vite,
Next.js and the others import `api.ts` like any other file.

## Check before sending

The validators run the same rules the server does, so a form can show errors without a round
trip:

```ts
import { validators } from "./api.ts";

validators.CreateBookmarkRequest.validate({ url: "openjdk.org", title: "" });
// { ok: false,
//   fields: { url: "must start with http:// or https://", title: "must not be blank" } }
```

The server still checks everything; the client's copy only saves a request.

## Keep it current

`marlin dev` rewrites `web/src/api.ts` when a route or record changes, because `marlin.yml` now
says where it goes. In CI, fail the build when someone changed the API but not the client:

```bash
marlin ts-client --check
```

For React, Vue, Svelte or Angular, `marlin ts-client --react` (or `--vue`, `--svelte`,
`--angular`) also writes hooks over a query cache. [TypeScript client](../../apis/typescript-client.md)
covers them, browser sign-in with a session cookie, uploads, paging and publishing the client as
an npm package.

:::tip Coming from NestJS
| NestJS | Black Marlin |
| --- | --- |
| `@nestjs/swagger` plus openapi-generator or orval | `marlin ts-client`, read from the routes at build time |
| Generated client with its own runtime dependency | One file with no dependencies |
| class-validator rules on the server only | The same rules in `validators` |
:::

```bash
cd ..
git add -A && git commit -m "TypeScript client"
```

**Next:** [6. Deployment](deployment.md).
