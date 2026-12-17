package dev.blackmarlin.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Exposes a provider method as an AI agent tool. Planned: the processor generates the JSON schema and a reflection-free adapter. Until then, implement {@code ToolSet} by hand.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface AgentTool {

    /** Description the model reads to decide when to call the tool. */
    String value();

    /** Tool name. Empty means the method name in snake_case. */
    String name() default "";
}
