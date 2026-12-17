/**
 * Validation constraints for request bodies and parameters, checked by code the processor
 * generates at compile time. No reflection or runtime scanning is involved.
 *
 * <pre>{@code
 * public record CreateUserRequest(
 *     @NotBlank @Size(max = 100) String name,
 *     @NotNull @Email String email,
 *     @Min(13) int age) {}
 * }</pre>
 *
 * <p>Nested records and lists of records are validated too; field paths in errors look like
 * {@code lines[2].quantity}.
 */
package dev.blackmarlin.validation;
