---
title: Templates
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

## Adding templates

`marlin add template` adds jte; `marlin add handlebars` adds Handlebars. An app uses one engine.
Either one writes:

- `template/TemplateModule`, which provides `Templates` from `marlin.template.*`;
- a `layout` and a `welcome` page to start from;
- for jte, the jte Gradle plugin, which compiles the templates during the build.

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

```java
@Controller("/orders")
@Authenticated
public class OrdersController {

    private final Orders orders;   // the orders repository

    public OrdersController(Orders orders) {
        this.orders = orders;
    }

    @Get
    public View list() {
        return View.of("orders/list").with("orders", orders.findAll());
    }

    @Get("/{id}")
    public View show(@Param UUID id) {
        return View.of("orders/show", Map.of("order", orders.get(id)));
    }
}
```

- `View.of("orders/list")` is `src/main/jte/orders/list.jte`, or
  `src/main/resources/templates/orders/list.hbs`.
- The page is sent as `text/html; charset=utf-8`. In OpenAPI the route answers `text/html`.
- `.status(422)` answers with another status, such as a form shown again with its errors.
- `ctx.render(view)` does the same from a handler that takes the `Context`.
- To render text outside a request, inject `Templates` and call
  `templates.render("emails/welcome", Map.of("name", name))`. For emails,
  [marlin-mail](mail.md) does this for you: `Email.to(...).template("emails/welcome", model)`.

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
            <li><a href="/orders/${order.id()}">${order.number()}</a>: ${order.total()}</li>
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
  missing method, or uses a value as the wrong type, fails `./gradlew build`, with the template
  named in the error.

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

With [cookie sessions](../security/overview.md), requests that change things must carry the session's CSRF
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
