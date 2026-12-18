package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Binds an HTML form or a multipart upload to a record. The request must be
 * {@code multipart/form-data} or {@code application/x-www-form-urlencoded}.
 *
 * <pre>{@code
 * public record NewAvatar(
 *     @NotBlank String caption,
 *     @NotNull @MaxSize("5MB") @ContentType("image/*") Upload image) {
 * }
 *
 * @Post("/avatars")
 * public Avatar upload(@Form NewAvatar form) { ... }
 * }</pre>
 *
 * <p>Each component reads the field with its name.
 * <ul>
 *   <li>Text fields convert to {@code String}, numbers, {@code boolean}, {@code UUID}, enums,
 *       {@code BigDecimal}, or the {@code java.time} types that HTML date inputs send. A
 *       {@code List} of these reads a field that repeats.</li>
 *   <li>A component of type {@code Upload}, or {@code List<Upload>}, takes the uploaded
 *       files.</li>
 *   <li>Validation annotations apply as they do for {@link Body}.</li>
 * </ul>
 *
 * <p>Unlike {@link Body}, which accepts only JSON, a form can be posted by a page on another
 * site. With cookie sessions, protect the route with the session's CSRF token.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.PARAMETER)
public @interface Form {}
