---
title: Coming from Express
---

import Tabs from '@theme/Tabs';
import TabItem from '@theme/TabItem';

# Coming from Express

Express gives you an app, routes and middleware, and leaves the rest to you: which validator,
which logger, how to structure folders, how to inject a database. Black Marlin makes those
choices for you and checks them while the code compiles. You write a little more structure up
front, and in return a missing dependency, an unprotected route or an invalid body never reaches
a request.

An Express-style API for Marlin, routes registered in one file, is planned. Today, apps use
modules and controllers, which is what this page maps to.

## The same route

<Tabs groupId="coming-from">
<TabItem value="express" label="Express">

```js
import express from "express";
import { z } from "zod";

const app = express();
app.use(express.json());

const CreateNote = z.object({ text: z.string().min(1).max(500) });

app.post("/notes", requireUser, async (req, res, next) => {
  const parsed = CreateNote.safeParse(req.body);
  if (!parsed.success) return res.status(400).json(parsed.error.flatten());
  try {
    const note = await notes.create(req.user.id, parsed.data.text);
    res.status(201).json(note);
  } catch (e) {
    next(e);
  }
});

app.listen(3000);
```

</TabItem>
<TabItem value="marlin" label="Black Marlin">

```java
public record CreateNote(@NotBlank @Size(max = 500) String text) {
}

@Controller("/notes")
public class NotesController {

    private final NotesService notes;

    public NotesController(NotesService notes) {
        this.notes = notes;
    }

    @Post
    @Status(201)
    @Authenticated
    public Note create(@CurrentUser Principal caller, @Body CreateNote request) {
        return notes.create(caller.subject(), request.text());
    }
}
```

</TabItem>
</Tabs>

What the Marlin version doesn't need to say:

- **Parsing and validation.** `@Body CreateNote` reads the JSON and checks the constraints before
  the method runs. A bad body answers 400 with every invalid field.
- **Error passing.** An exception thrown anywhere in the request becomes an error response; there's
  no `next(e)`. `HttpStatusException` picks the status.
- **`requireUser`.** `@Authenticated` asks for a signed-in caller, and `@CurrentUser` hands it over.
  A route that says nothing about who may call it doesn't compile.
- **`async`.** Each request runs on its own virtual thread, so `notes.create` is a plain call that
  may wait on the database without blocking other requests.

The controller belongs to a module, which lists the classes it creates and passes in:

```java
@Module(imports = DatabaseModule.class, controllers = NotesController.class,
        providers = {NotesService.class, NotesRepository.class})
public final class NotesModule {
}
```

`marlin g res notes` writes all of these at once, with a migration and a test.

## Names

| Express and its usual packages | Black Marlin |
| --- | --- |
| `app.get(path, handler)` | A `@Get("/path")` method in a `@Controller` |
| `express.Router()` | A controller, or a module of them |
| `req.params`, `req.query`, `req.headers`, `req.body` | `@Param`, `@Query`, `@Header`, `@Body` parameters |
| `res.status(201).json(x)` | `@Status(201)` and `return x` |
| `res.status(cond ? 200 : 202).json(x)` | [`Response<T>`](../overview/controllers.md#choosing-the-status-as-the-route-runs): `return Response.accepted(x)` |
| Middleware `(req, res, next)` | `Middleware`: `(ctx, next) -> { ...; next.run(); }` |
| Error middleware `(err, req, res, next)` | `ErrorMapper` |
| `express.json()` | Built in |
| zod, joi, express-validator | Constraints on records: `@NotBlank`, `@Size`, `@Email`, `@Pattern`, ... |
| passport, jsonwebtoken | `marlin add security`, `marlin add accounts` |
| express-rate-limit | `@RateLimit` |
| cors | `marlin add cors` |
| helmet | Security headers are on by default |
| morgan | One log line per request, built in |
| dotenv | Built in: `.env`, then `.env.<profile>`; real environment variables win |
| multer | `@Form` records with file parts |
| nodemon | `marlin dev` |
| A hand-made `db.js` you import everywhere | A provider, injected through constructors |
| Jest and supertest | `@MarlinTest` and `TestClient` |
| swagger-jsdoc | OpenAPI from the routes, at `/openapi.json` and `/docs` |

## Structure, without designing it

An Express app's folders are whatever the first developer chose. Marlin's CLI picks a layout and
keeps to it: `marlin new --arch layer` (the default) puts `controller/`, `service/`,
`repository/` and `dto/` inside each module's folder, and `--arch feature`, `hexagonal` and
`modular` are the other choices. Every `marlin g` command follows it. See
[Project layouts](../cli/overview.md#project-layouts).

## Java, for a JavaScript developer

- **Types everywhere, checked before running.** A typo in a field name is a compile error, not
  `undefined` at runtime.
- **Records** are the plain objects of Java: `record Note(UUID id, String text) {}` declares the
  fields, the constructor and the JSON shape.
- **`null` instead of `undefined`.** A missing JSON field arrives as `null`.
- **Gradle instead of npm.** `build.gradle.kts` lists dependencies, and `./gradlew` runs the build
  without installing anything globally. [Getting started](getting-started.md#install-java) maps
  nvm to SDKMAN and the rest.

## Not here yet

- **Routes in one file**, without modules: the Express style is planned.
- **Serving a folder of static files**, as `express.static` does, isn't built in. Serve the
  frontend from its own host or CDN, or return a file from a route with `Download`.
- **WebSockets** are planned; [server-sent events](../techniques/server-sent-events.md) push updates
  to browsers today.

## Next

[First steps](first-steps/index.md) builds a whole app in six parts. The
[TypeScript client](../apis/typescript-client.md) gives your frontend typed calls to it.
