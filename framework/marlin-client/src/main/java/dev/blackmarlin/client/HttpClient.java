package dev.blackmarlin.client;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * An interface whose methods call another service over HTTP. Black Marlin generates the
 * implementation, {@code <Interface>_Client}, at compile time; list the interface in a module's
 * providers and inject it.
 *
 * <pre>{@code
 * @HttpClient("github")
 * public interface GitHub {
 *
 *     @Get("/repos/{owner}/{repo}")
 *     Repo repo(@Param String owner, @Param String repo);
 *
 *     @Post("/repos/{owner}/{repo}/issues")
 *     Issue open(@Param String owner, @Param String repo, @Body NewIssue issue);
 * }
 * }</pre>
 *
 * <p>Settings come from {@code marlin.clients.<name>}: {@code url} (required), {@code timeout},
 * {@code connect-timeout}, {@code retries}, {@code token}, {@code username}/{@code password},
 * {@code forward-authorization} and {@code headers.<Name>}. See {@link Http.Builder#fromConfig}.
 *
 * <p>Methods use {@code @Get}, {@code @Post}, {@code @Put}, {@code @Patch} or {@code @Delete}, and
 * each parameter is a {@code @Param} (path), {@code @Query}, {@code @Header} or the {@code @Body}.
 * A method returns the decoded JSON body, {@code void}, {@code String}, {@code byte[]},
 * {@code InputStream}, {@link Response}, {@code Optional<T>} (empty on 404) or {@code Promise<T>}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface HttpClient {

    /** The client's name, such as {@code github}: its settings are under {@code marlin.clients.github}. */
    String value();
}
