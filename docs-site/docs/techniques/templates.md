---
title: Templates (server-rendered HTML)
---

# Templates

Render HTML pages on the server, like Thymeleaf in Spring or Jinja2 in Flask, and text such as
emails. A route returns a `View`, and marlin-template renders it with one of two engines:

| Engine | Templates | Choose it for |
| --- | --- | --- |
| **jte** (default) | `src/main/jte/*.jte`, with typed `@param` lines and Java expressions | Type safety: templates are compiled to Java with the app, so a wrong method name or type fails the build |
| **Handlebars** | `src/main/resources/templates/*.hbs`, with `{{name}}` placeholders | Logic-less templates that designers and other languages' tooling already know |

Both escape HTML by default. In the dev profile, templates are read from their folder on each
render, so a browser refresh shows an edit without a restart.

## Quick start

`marlin add template` adds jte; `marlin add handlebars` adds Handlebars. An app uses one engine.

```bash
marlin add template
```

```text
Updated build.gradle.kts
Updated src/main/resources/application.yml
Created src/main/java/com/example/shelf/template/TemplateModule.java
Updated src/main/java/com/example/shelf/AppModule.java
Created src/main/jte/layout.jte
Created src/main/jte/welcome.jte
```

It writes `template/TemplateModule`, which provides `Templates` from `marlin.template.*`, a
`layout` and a `welcome` page to start from, and, for jte, the jte Gradle plugin, which compiles
the templates during the build. In the module, trimmed of its comment:

```java
@Module(exports = Templates.class)
public final class TemplateModule {

    @Provides
    static Templates templates(Config config) {
        return Templates.fromConfig(config);
    }
}
```

## Returning a page

A route returns a `View`: the template's name and its model. The shelf app from
[First steps](../introduction/first-steps/index.md) has a public page with the number of
bookmarks saved:

```java
package com.example.shelf.bookmarks.controller;

import com.example.shelf.bookmarks.repository.BookmarksRepository;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.http.View;

/** A public HTML page, rendered from src/main/jte/pages/stats.jte. */
@Public
@Controller("/stats")
public class StatsController {

    private final BookmarksRepository bookmarks;

    public StatsController(BookmarksRepository bookmarks) {
        this.bookmarks = bookmarks;
    }

    @Get
    public View stats() {
        return View.of("pages/stats").with("bookmarks", bookmarks.count());
    }
}
```

`src/main/jte/pages/stats.jte` declares what it takes and calls the layout:

```html
@param long bookmarks

@template.layout(title = "Shelf in numbers", content = @`
    <h1>Shelf in numbers</h1>
    @if(bookmarks == 0)
        <p>Nobody has saved a bookmark yet.</p>
    @elseif(bookmarks == 1)
        <p>One bookmark saved so far.</p>
    @else
        <p>${bookmarks} bookmarks saved so far.</p>
    @endif
`)
```

```bash
curl -i http://localhost:6275/stats
```

```text
HTTP/1.1 200 OK
Cache-Control: no-store
Content-Type: text/html; charset=utf-8

<!doctype html>
<html lang="en">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Shelf in numbers</title>
</head>
<body>
<main>
    <h1>Shelf in numbers</h1>
        <p>11 bookmarks saved so far.</p>
</main>
</body>
</html>
```

- `View.of("pages/stats")` is `src/main/jte/pages/stats.jte`, or
  `src/main/resources/templates/pages/stats.hbs`. `View` is in `dev.blackmarlin.core.http`.
- The page is sent as `text/html; charset=utf-8`. In OpenAPI the route answers `text/html`.
- `.status(422)` answers with another status, such as a form shown again with its errors.
- `ctx.render(view)` does the same from a handler that takes the `Context`.
- To render text outside a request, inject `Templates` and call
  `templates.render("emails/welcome", Map.of("name", name))`. For emails,
  [marlin-mail](mail.md) does this for you: `Email.to(...).template("emails/welcome", model)`.
- `View.of("orders/show", Map.of("order", order))` takes the whole model at once.

## jte

A template declares what it takes with `@param` lines, using Java types:

```html
@import com.acme.orders.Order
@import java.util.List
@param List<Order> orders

@template.layout(title = "Orders", content = @`
    <h1>Orders</h1>
    @if(orders.isEmpty())
        <p>No orders yet.</p>
    @else
        <ul>
        @for(Order order : orders)
            <li>
                <a href="/orders/${order.id()}">${order.number()}</a>: ${order.total()}
            </li>
        @endfor
        </ul>
    @endif
`)
```

- `${...}` is any Java expression, escaped for where it appears: element text or an attribute.
  `$unsafe{...}` writes raw HTML; never use it with user input.
- `@template.layout(...)` calls `layout.jte` with named arguments. A `gg.jte.Content` parameter,
  written ``@`...` ``, passes a block of HTML.
- A parameter with a default, `@param String note = ""`, may be left out of the model.
- The jte Gradle plugin turns each template into Java during the build. A template that calls a
  missing method, or uses a value as the wrong type, fails `./gradlew build` (see
  [When it fails](#when-it-fails)).

## Handlebars

```handlebars
{{#partial "title"}}Orders{{/partial}}
{{#partial "content"}}
  <h1>Orders</h1>
  {{#each orders}}
    <li><a href="/orders/{{id}}">{{number}}</a>: {{total}}</li>
  {{else}}
    <p>No orders yet.</p>
  {{/each}}
{{/partial}}
{{> layout}}
```

- `{{name}}` is HTML-escaped and `{{{name}}}` isn't.
- `{{> layout}}` includes `layout.hbs`. Its `{{#block "content"}}{{/block}}` shows the page's
  `{{#partial "content"}}`.
- Values are read from maps, record components (`{{order.number}}`), getters and public fields.
- `eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `and`, `or` and `not` are registered:
  `{{#if (gt order.total 100)}}`.
- Register your own helpers with
  `HandlebarsTemplates.fromConfig(config, h -> h.registerHelper("money", ...))`.
- A missing value renders as nothing. Unlike jte, Handlebars templates aren't checked at build
  time.

## Forms and CSRF

With [cookie sessions](../security/accounts.md), requests that change things must carry the session's CSRF
token. Every rendered view gets it as `csrfToken` when the request has a session, and a
url-encoded HTML form sends it in a hidden `_csrf` field:

```html
@param String csrfToken
<form method="post" action="/orders">
    <input type="hidden" name="_csrf" value="${csrfToken}">
    <input name="number">
    <button>Create</button>
</form>
```

```java
@Post
@Authenticated
public View create(@Form NewOrder form) {
    ...
}
```

A `multipart/form-data` form, one with files, can't be checked before the route reads it. Send
those from JavaScript with the `X-CSRF-Token` header.

## Settings

| Key | Default | Meaning |
| --- | --- | --- |
| `marlin.template.engine` | `jte` | `jte` or `handlebars` |
| `marlin.template.reload` | on in the dev profile | Read templates from `source-dir` on each render instead of the copies built with the app |
| `marlin.template.source-dir` | `src/main/jte`, or `src/main/resources/templates` for Handlebars | Where reload reads templates |
| `marlin.template.class-dir` | `build/jte-classes` | Where jte compiles reloaded templates |

`marlin dev` doesn't restart the app when only templates change, because reload picks the edit up.

## Testing

A test asks for the page and reads the HTML:

```java
package com.example.shelf.bookmarks.controller;

import static com.example.shelf.bookmarks.controller.BookmarksControllerTest.signedIn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.shelf.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class StatsControllerTest {

    @Test
    void theStatsPageIsHtml(TestClient client) {
        var max = signedIn(client, "max@mail.test");
        max.post("/bookmarks", Map.of("url", "https://jte.gg", "title", "jte"));

        var page = client.get("/stats");

        assertEquals(200, page.status());
        String type = page.header("Content-Type").orElseThrow();
        assertEquals("text/html; charset=utf-8", type);
        assertTrue(page.body().contains("<title>Shelf in numbers</title>"), page.body());
        assertTrue(page.body().contains("saved so far.</p>"), page.body());
    }
}
```

The test profile renders the templates the jte Gradle plugin compiled, as a built app does.

## Coming from Spring Boot or NestJS

| Spring Boot | NestJS | Black Marlin |
| --- | --- | --- |
| `spring-boot-starter-thymeleaf` | `app.setViewEngine('hbs')` | `marlin add template`, or `marlin add handlebars` |
| A `@Controller` method returning `"orders/list"` | `@Render('orders/list')` | A route returning `View.of("orders/list")` |
| `Model.addAttribute("orders", list)` | Returning `{ orders }` | `.with("orders", list)` |
| Thymeleaf, FreeMarker or JTE | Handlebars, Pug or EJS | jte (compiled, typed) or Handlebars |
| `spring.thymeleaf.cache=false` | Restart with `--watch` | Reload in the dev profile, without a restart |
| `${_csrf.token}` | `csurf`'s `req.csrfToken()` | `csrfToken`, given to every view |

## When it fails

**A template that calls something its type doesn't have**, such as `${bookmarks.size()}` on a
`long`, fails the build. javac reports it in the Java file the jte plugin generated, named after
the template, with the expression from the template:

```text
build/generated-sources/jte/gg/jte/generated/precompiled/pages/JtestatsGenerated.java:19:
  error: long cannot be dereferenced
    jteOutput.writeUserContent(bookmarks.size());
```

**A model value of the wrong type**, such as `.with("bookmarks", "11")`, answers 500, and the
log says:

```text
TemplateException: Cannot render 'pages/stats': bookmarks is a String, but pages/stats.jte
  declares @param long bookmarks. Pass a long, or change the @param.
```

**A model without a value the template needs**, such as `.with("count", n)`:

```text
TemplateException: Cannot render 'pages/stats': the model has no bookmarks, and
  pages/stats.jte declares @param long bookmarks. Add .with("bookmarks", ...) to the View.
```

**A template name that doesn't exist**, such as `View.of("pages/stat")`:

```text
TemplateException: No template 'pages/stat': create src/main/jte/pages/stat.jte, or fix
  the name. Built apps use the templates the jte Gradle plugin compiled; rebuild after
  adding one.
```

**A missing value of an object type is a warning, in dev.** A `String` or record the model leaves
out renders as nothing, because jte can't tell it from a value that's `null`. With reload on
(the `dev` profile), Marlin reads the template's `@param` lines and logs each one the model has
no key for, once:

```text
WARN  marlin.template  pages/stats.jte declares @param String owner, but the model has no
  owner, so it renders as nothing. Add .with("owner", ...) to the View, or give it a
  default: @param String owner = "".
```

A param with a default, or a key the View sets to `null`, isn't reported. Built apps render
the precompiled templates and don't check.

## Related pages

- [Mail](mail.md): emails rendered from the same templates
- [Files](files.md): forms with uploads
- [Accounts and sessions](../security/accounts.md): cookie sessions and their CSRF token
- [Controllers](../overview/controllers.md): routes and what they return
