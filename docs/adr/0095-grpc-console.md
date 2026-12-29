# 0095. A gRPC console: read a service and call it

**Status:** Proposed, after launch · **Date:** 2026-12-29 · **Builds on:** [0037](0037-grpc-services-from-proto-files.md), [0042](0042-dev-ui-data-section.md), [0050](0050-guards-and-interceptors-beyond-http.md)

## Context
HTTP routes have Swagger UI: every route, its body and its answers on one page, with a button
that sends a request. gRPC has no page like that. In dev, Marlin serves reflection
(`marlin.grpc.reflection`), so a developer can do this:

```sh
grpcurl -plaintext -d '{"name": "Ada"}' \
    localhost:6275 com.acme.shop.greeter.Greeter/Hello
```

But that needs grpcurl installed, the full service name typed out, the request written from
memory of the `.proto` file, and a token pasted into `-H` for anything that isn't `@Public`.
The Dev UI's Routes section lists each rpc with its access, and nothing more.

Marlin already holds everything a console needs:
- the metadata's `grpc` section, with each service, its rpcs (kind, request, response, access)
  and its module;
- the generated descriptors, which describe every message field by field;
- the app's own gRPC port, where guards, authenticators, interceptors and error mapping run.

## Decision

### GC1. A gRPC section in the Dev UI
A new section, **gRPC**, appears when the app serves gRPC. On the left are the services, grouped
by module, with their rpcs. Picking an rpc shows two panes.

**Reference.**
- The full method name, how it streams (unary, server, client or both) and its access rule, as
  in the Routes section.
- The request and response messages as field tables: number, name, JSON name, type, `repeated`,
  `map<K, V>` and `optional`, each `oneof` as a group, enums with their values. A nested message
  opens in place, and a message that contains itself says so rather than recursing.
- The statuses the handler can answer, from ADR 0051's declared statuses mapped through ADR
  0037's table.

**Try it.**
- A JSON editor holding an example request built from the descriptor. Scalars get their zero
  values, enums their first named value, a `oneof` its first member, a `repeated` field one item
  and a map one entry. Nesting stops three levels down. Well-known types get their JSON forms,
  such as `"2026-12-29T10:00:00Z"` for a `Timestamp` and `"1.5s"` for a `Duration`.
- Metadata rows (name and value), with an `authorization` row ready for a bearer token, and a
  deadline (10s by default).
- **Send** shows the reply as JSON, then the status code and message, the trailers, the error
  details (`google.rpc.BadRequest` field errors as a list) and the time taken.
- Server-streaming replies appear one by one as they arrive, numbered, with a **Cancel** button.
  For client streaming and bidirectional streams, the editor takes a JSON array, sent one message
  at a time before the client half-closes. The replies still appear as they arrive.
- **Copy as grpcurl** copies the same call as a command, with the metadata as `-H` flags, so
  it can be run against another environment.
- The last 20 calls per rpc are kept in the browser's local storage, never on the server, and
  any one can be loaded back into the editor.

**How the call is made.** A browser can't speak gRPC: it can't read HTTP/2 trailers. So the
page posts the call to the app, `POST /_marlin/api/grpc/call` with the method, the JSON, the
metadata and the deadline. marlin-grpc turns the JSON into a protobuf message using the
descriptor, then calls **its own port** with a `GrpcChannel` on the loopback address. The call
goes through everything a real client's does: the authenticator reads the metadata, guards and
interceptors run, errors map to statuses. A result in the console therefore matches what
grpcurl would get. Streamed replies come back to the page as server-sent events (ADR 0064).

**When it's on.** Like reflection, only when the Dev UI is (the `dev` profile). The endpoint
requires the Dev UI's `X-Marlin-Dev` header, like the SQL console's writes, so another site
can't make the browser post to it. Outside dev, `/_marlin/api/grpc/call` doesn't exist.

**JSON.** protobuf's own proto3 JSON mapping (`JsonFormat` in `protobuf-java-util`) converts
both ways. It's the mapping grpcurl, Postman and grpc-gateway use, so 64-bit integers are
strings, enums are names, field names are lowerCamelCase and `Any` carries its `@type`. A
request that doesn't parse answers 400 naming the field, such as
`Unknown field "nmae" in com.acme.shop.greeter.HelloRequest: did you mean "name"?`.

### GC2. `marlin grpc` in the CLI
- `marlin grpc list` prints the services and rpcs, from the metadata, with how each streams.
  No app needs to be running.
- `marlin grpc describe Greeter/Hello` prints the reference pane as text.
- `marlin grpc call Greeter/Hello '{"name": "Ada"}'` sends a call. A short name works when it's
  unique in the app; a clash lists the full names to choose from. `-H 'authorization: Bearer …'`
  adds metadata, `--deadline 5s` sets a deadline, and `-d @request.json` reads the body from a
  file. Streamed replies print as they arrive, one JSON object per line.
- `marlin grpc call` goes through the running dev app's `/_marlin/api/grpc/call`, as the Dev UI
  does. The CLI needs no gRPC client of its own, and the result is the same as the page's. With no
  app running it says so, naming `marlin dev`. For a deployed server, `--print` prints the grpcurl
  command instead.
- In a workspace, `--project apps/x` picks the app, as other commands do.

### GC3. A reference page from the `.proto` files
- `marlin add grpc` sets the protobuf plugin to write a descriptor set with source info, so the
  comments in the `.proto` files reach the app (`META-INF/marlin/grpc.desc`). The Dev UI shows
  each service's, rpc's, message's and field's comment in the reference pane. Apps set up before
  this get a note from `marlin doctor` naming the one line to add.
- `marlin grpc docs` writes the reference for every service as Markdown (`--out grpc.md`),
  or as HTML (`--format html`). It reads `src/main/proto` with `cli/src/proto.rs`, so it needs
  no build. It's the gRPC counterpart of the app's OpenAPI document, for teams who publish
  their API docs.

## Alternatives considered
- **gRPC-Web in the browser.** That needs a gRPC-Web endpoint or a proxy, plus generated
  JavaScript clients or a reflection client in the page. Calling the app's own port from the
  server side is simpler, and it runs the real path, guards and all.
- **Calling the handler in-process.** That would be faster, but it would skip the authenticator,
  the interceptors and the error mapping, and the console would answer differently from a real
  client.
- **Our own JSON mapping over the descriptors.** It would avoid `protobuf-java-util` and its
  Gson dependency. But the proto3 mapping has many edge cases (well-known types, `Any`, `NaN`,
  int64 as strings, `oneof` conflicts), and a second, subtly different mapping would make the
  console disagree with grpcurl. The library is Google's own, pinned with protobuf's version.
- **A gRPC client in the CLI (tonic and prost-reflect).** That would let `marlin grpc call`
  reach any server, at the cost of a large dependency in the CLI and a second implementation of
  the JSON mapping. grpcurl already covers other servers, so the CLI prints its command for them.

## Not doing
- The console outside dev. A production console is an admin tool, with its own access rules;
  reflection stays off outside dev too.
- Typing a bidirectional stream message by message while it's open. The array form covers most
  testing; an open stream can come later if people ask.
- Calling other apps' gRPC services from this app's console. Each app's Dev UI calls its own; a
  workspace runs each app's.
- gRPC transcoding (JSON over HTTP into gRPC services) in the app. That belongs to the gateway
  (ADR 0066).

## Phases
1. **GC1:** the Dev UI section with its reference and call panes, `/_marlin/api/grpc/call`,
   and streamed replies.
2. **GC2:** `marlin grpc list`, `describe` and `call`.
3. **GC3:** comments from a descriptor set, and `marlin grpc docs`.

## Consequences
- gRPC services get the same "read it, try it" page that HTTP routes have, without installing
  anything.
- marlin-grpc gains `protobuf-java-util`, and with it Gson, for every app that serves gRPC.
- The console's calls are real calls, so they show in the logs, metrics, traces and audit log
  like any other. That's intended: nothing is hidden or faked.
- `marlin add grpc`'s Gradle snippet grows by the descriptor-set lines, so the e2e covers them.
