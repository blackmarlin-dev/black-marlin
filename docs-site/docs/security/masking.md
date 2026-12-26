---
title: Masking values in responses
---

# Masking values in responses

`@Mask` hides a value in the JSON a caller receives, while the app keeps the real one:

```java
public record CustomerView(UUID id, String name,
                           @Mask(keepLast = 2) String taxId,                       // "******56"
                           @Mask(style = Mask.Style.EMAIL) String email,           // "a******@example.com"
                           @Mask(unless = "customers.read-pii") String iban) {     // "******", or the IBAN
}
```

- Styles: `FULL` (`******`, the default), `keepFirst` and `keepLast` characters, `EMAIL` (first
  letter and domain) and `PHONE` (country code and last two digits). A mask is always six stars,
  so it doesn't give away the value's length.
- `unless` names a permission. A signed-in caller who holds it sees the value; everyone else, and
  anything outside a request, sees the mask.
- It applies to HTTP responses and to tool results that [AI agents and MCP clients](../ai/agentic.md)
  read. Values Marlin stores and reads back (`@Json` columns, queue payloads, sessions) keep the
  real value.
- It works on fields, getters and record components, in DTOs and entities alike, and in nested
  records and lists.
- It doesn't change `toString()`, logs or [audit events](audit-events.md): log ids, not records.
  A value that must never be printed is a `Secret` ([configuration](../overview/configuration.md#secrets)).

To keep a value encrypted in the database too, see [encrypted columns](../data/encrypted-columns.md).

## Coming from Spring Boot or NestJS

| Spring Boot (Jackson) | NestJS | Black Marlin |
| --- | --- | --- |
| A custom `JsonSerializer` on the field | `class-transformer`'s `@Transform` or `@Exclude` | `@Mask` |
| Logic that checks the caller in the serializer | Groups with `@Expose({ groups })` | `@Mask(unless = "customers.read-pii")` |

## Related pages

- [Encrypted columns](../data/encrypted-columns.md): keeping the value encrypted at rest
- [Authorization](access-rules.md): the permissions `unless` names
- [Hashing and encryption](hashing-and-encryption.md): passwords and values the app must not read back
