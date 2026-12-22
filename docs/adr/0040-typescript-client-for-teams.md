# 0040. The TypeScript client for teams: one file, from a running app, as a package

**Status:** accepted; built (T1–T3) · **Date:** 2026-12-20 · **Builds on:** [0033](0033-typescript-client.md)

## Context
`marlin ts-client` (ADR 0033) writes six files into a frontend folder from the backend's compiled
metadata. That suits one developer with both projects on one machine. Two things get in the way
for other setups:

- **Six files for something nobody edits.** The client is regenerated, never changed by hand, yet
  it has to be copied, reviewed and imported as a folder.
- **Frontend developers need the backend.** The generator reads `build/.../marlin-metadata.json`,
  so a frontend developer needs the backend repository, Java and a build to get or refresh the
  client. In teams where backend and frontend developers are different people, and often in
  different repositories, that's the wrong way round. Nothing tells the frontend that its client
  is older than the API it's calling, either.

## Decision
- **One file by default.** `--out` ending in `.ts` writes one file: `marlin ts-client --out
  ../web/src/api.ts`. The parts that were files become sections of it, and `index.ts`'s exports
  become the file's exports. Bundlers drop what isn't used from one module as well as from six.
  `--out` naming a folder still writes the six files, so existing projects with `ts-client.out`
  in `marlin.yml` keep working. The docs and examples switch to the single file.
- **`--from` chooses where the contract comes from:**
  - the project, as now, when it's left out;
  - a file: `--from contract/marlin-metadata.json`, for teams that commit or share it;
  - a running app: `--from https://staging.acme.com`, which reads `GET /_marlin/client.json`.
  The frontend then needs only the `marlin` binary, not the backend's code, Java or build.
- **`/_marlin/client.json`** is what the client is made from: routes, records, enums, unions,
  checks, the sign-in routes and the API fingerprint. It leaves out what the client doesn't need:
  config keys, modules, access rules, jobs and the rest of the metadata.
  - It's on in the `dev` profile, like the Dev UI.
  - In other profiles it's off unless `marlin.client.contract.enabled: true`. Then it requires
    `Authorization: Bearer` with the `marlin.client.contract.token` secret, because it lists every
    route. Staging turns it on, and production usually leaves it off.
  - `marlin ts-client --from <url> --token-env STAGING_CONTRACT_TOKEN` reads the token from the
    environment, never from a flag, so it stays out of shell history and CI logs.
- **`--package <name>` writes an npm package**, for backend CI to publish:
  ```bash
  marlin ts-client --package @acme/orders-api --out build/client   # then: npm publish build/client
  ```
  The folder has `package.json` (the name, the app's version unless `--version` says otherwise,
  `"type": "module"`, `exports`, `types` and `"sideEffects": false`), `index.js` and
  `index.d.ts`. The generator writes the JavaScript and the type declarations itself, so no
  TypeScript compiler or Node is needed to build it. Frontend developers `npm i @acme/orders-api`
  and see each call that an upgrade broke as a type error. Marlin doesn't publish: CI runs
  `npm publish` with its own registry token.
- **A stale client warns.** The processor writes a fingerprint of the client contract into the
  metadata. The client carries it, and the app sends it in a `Marlin-Api` response header, which
  Marlin's CORS exposes. When they differ, the client calls the `onStaleApi` hook, or warns once
  in the console without one. Calls still go ahead: an old mobile app talking to a newer API is
  normal, and many changes don't break it.
- **`marlin ts-client --check --from <url>`** exits 1 when the committed client doesn't match the
  running app, for the frontend's CI.
- The metadata gains the fingerprint, so `cli/src/metadata.rs` reads it. The OpenAPI document
  doesn't change.

## Consequences
- A frontend developer can generate and refresh the client from staging with one binary, or
  install it as a package with no Marlin tools at all.
- Backend changes reach the frontend as a versioned package or a `--check` failure, not as
  errors at run time.
- Writing JavaScript and declarations directly means the generator produces three outputs (one
  `.ts` file, the folder, and `.js` with `.d.ts`). They share one route table and one runtime,
  and tests type-check and run each.
- `/_marlin/client.json` is a new surface. It's off outside `dev` unless turned on, and needs a
  token when it is.

## Not doing
- Publishing to npm from `marlin`: registry tokens belong to CI.
- A generator on npm (`npx @blackmarlin/ts-client`): the `marlin` binary installs in one step,
  and the package route needs no Marlin tools on the frontend.
- Blocking calls when the fingerprint differs: a newer API often still serves an older client.
- Serving the client file itself from the app (`/_marlin/client.ts`): generating it locally lets
  the frontend choose the output and version it.
- Other languages: still one ADR each, using the same contract.

## Phases
- **T1:** the single file, `--from` a file or URL, `/_marlin/client.json` with its switch and
  token.
- **T2:** `--package` (JavaScript, declarations and `package.json`).
- **T3:** the fingerprint, the `Marlin-Api` header and `onStaleApi`, `--check --from`, and the
  guide's "Working in a team" section.

## As built (T1)
- The single file is the runtime followed by the schemas, route table, client and sign-in
  helpers, without the imports that joined the files. Records are named directly (`Order`, not
  `S.Order`). A record or enum named like one of the client's own names (`Problem`, `Client`,
  `Result`) gets a `_` added. That applies to the folder too, where `export *` used to hide such a
  record silently.
- `/_marlin/client.json` is served by core, next to the health routes. It merges the routes,
  schemas, enums and unions of every `marlin-metadata.json` on the classpath, and adds `app` and
  `version` from `app.name` and `app.version`. The token is compared in constant time.
- Turned on outside `dev` without a token, startup fails naming the fix.
- `--from <url>` fetches with curl, as `marlin contract check` does, and sends the token header
  on curl's stdin, so it isn't in the process list. `--from` runs without a `marlin.yml`, and
  then `--out` is needed every time.

## As built (T2)
- `--package <name> --out <folder>` writes `package.json`, `index.js` and `index.d.ts`. The
  generator writes each part three ways: as TypeScript, as JavaScript with the types left out,
  and as `export declare` declarations. All three come from one route table.
- The runtime's JavaScript and declarations are compiled once from `runtime.ts` by
  `cli/templates/ts-client/compile.sh` and checked in, so `marlin` needs no Node or TypeScript.
  The e2e compiles them again and fails, naming the script, when they differ.
- The version is `--version`, else `app.version` (from the contract with `--from`, or the
  config's `prod` profile), else `version` in `build.gradle.kts`. The name and version are
  checked against npm's rules before anything is written.
- A package's folder isn't saved as `ts-client.out`: CI writes it, and `marlin dev` keeps the
  `.ts` client current.
- The e2e packs the package with `npm pack`, installs it in a separate ES-module frontend,
  type-checks the same calls as the `.ts` client against `index.d.ts`, and runs them against the
  app.

## As built (T3)
- The processor's fingerprint is the first 16 hex characters of a SHA-256 over the routes
  (sorted, so compile order doesn't change it), records, enums and unions it writes. A test
  compiles the same controllers in two orders and gets one fingerprint.
- The app sends `Marlin-Api` on every response, errors and 404s too, whether or not the contract
  route is on. With several metadata files on the classpath it's a hash of their fingerprints,
  the same value the contract carries. Metadata from older processors has none, and then
  nothing is sent.
- CORS always exposes `Marlin-Api`, also when `marlin.cors.expose-headers` replaces the defaults.
- The generated `createClient` passes the fingerprint to `new Client(options, fingerprint)`. The
  client compares it with the header once per client, then calls `onStaleApi` or warns once
  in the console.
- A client generated from the backend's own build reads its metadata, which matches what the
  app serves. An app that puts other Marlin libraries' metadata on its classpath serves a
  combined fingerprint, so its client should be written `--from` the running app.
- The e2e checks all three outputs against the app: the current client isn't told, and a
  client with another fingerprint is told once while its calls still succeed.
