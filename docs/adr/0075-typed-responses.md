# 0075. Typed responses: `Response<T>`

**Status:** accepted; before launch · **Date:** 2026-12-27 · **Builds on:** [0002](0002-readable-compile-time-wiring.md), [0033](0033-typescript-client.md)

## Context
A route answers with its return value and one status: 200, or the `@Status` on the method. For a
status that depends on what happened, such as 200 when a job finished and 202 when it was only
queued, the Controllers page says to inject `Context` and call `ctx.status(202)`. Headers work
the same way (`ctx.header(...)`).

That works, but it reads badly:
- the status is set as a side effect, far from the `return`;
- nothing tells OpenAPI or the TypeScript client that the route can answer 202;
- developers coming from Spring look for `ResponseEntity`, and from NestJS for `@Res()` or
  `@HttpCode`, and don't find either.

Spring's `ResponseEntity<?>` is the familiar answer, but its wildcard loses the body's type, so
generated contracts can't describe it. Marlin can keep the type, because the processor reads the
return type at build time.

## Decision

### The type
`dev.blackmarlin.core.http.Response<T>` is an immutable value: a status, headers and a body of
type `T`. Static factories name the common answers, and withers add headers:

```java
@Post("/imports")
@Status({200, 202})
public Response<ImportResult> importAll(@CurrentUser Principal caller,
                                        @Body ImportRequest request) {
    if (request.bookmarks().size() <= 20) {
        return Response.ok(imports.now(caller.subject(), request.bookmarks()));
    }
    return Response.accepted(imports.later(caller.subject(), request.bookmarks()));
}
```

| Factory | Status | Body |
| --- | --- | --- |
| `Response.ok(body)` | 200 | `body` |
| `Response.created(body, location)` | 201, with `Location` | `body` |
| `Response.accepted(body)` | 202 | `body` |
| `Response.noContent()` | 204 | none (`Response<Void>`) |
| `Response.status(code, body)` | any | `body` |
| `Response.redirect(location)` / `seeOther(location)` | 302 / 303 | none |

Withers return a new `Response`: `.header(name, value)`, `.location(uri)`, `.eTag(tag)`,
`.cacheControl(value)`, `.cookie(Cookie)`. Names follow what Spring and NestJS developers
already say ("ok", "created", "accepted", "no content") so the IDE's completion is the
documentation.

Errors stay exceptions (`HttpStatusException`, `@ErrorStatus`, validation), because they become
the app's problem+json in one place. `Response.status(404, body)` works, but the Controllers page
recommends throwing, and the build warns when a `Response` route lists a 4xx or 5xx in `@Status`,
naming the exception to throw instead.

### What the build knows
- `@Status` takes several codes: `@Status({200, 202})`. The first is the default, used by
  OpenAPI's first response and by a route that returns a plain value. `@Status(201)` keeps
  working.
- A route returning `Response<T>` without `@Status` documents 200 only. In the dev and test
  profiles, answering a status the route doesn't list logs a warning naming the route and the
  `@Status` to add, so the contract and the code don't drift.
- `T` is the body's schema in OpenAPI for every listed 2xx; `Response<Void>` and `noContent()`
  have none. `marlin-metadata.json` gets `"statuses": [200, 202]` and `"response": true` for the
  route; the CLI's metadata reader and the OpenAPI builder change with it (AGENTS.md).
- The TypeScript client still returns the body. Routes with several 2xx statuses also get
  `withStatus()`, which returns `{ status, data }`, for screens that act on 202.
- `Promise<Response<T>>` works like `Promise<T>`.
- The processor rejects `Response` without a type argument, `Response<?>`, and a
  `Response<Download>`, `Response<View>` or `Response` on an event stream route, each naming the
  fix (`Download` and `View` already set their own headers; streams always answer 200).

### Outside annotated routes
`ctx.respond(response)` sends one from any handler, so Express-style routes and middleware use
the same type.

## Not doing
- An untyped `Response<?>` or `Object` body.
- Reading method bodies to infer statuses: the processor reads declarations only.
- Replacing `@Status` or `ctx.status`: both stay for the simple cases.

## Consequences
- Small, additive API in core; nothing existing changes meaning.
- Metadata, the CLI's reader, OpenAPI and the TypeScript client change together in one release.
- The Controllers page replaces "inject `Context` and call `ctx.status(202)`" with `Response<T>`
  as the first answer for dynamic statuses and headers.
