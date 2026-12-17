package dev.blackmarlin.ai;

import java.util.Map;

/** Runs a tool. Return a String, or any value Json can write; throw to report an error to the model. */
@FunctionalInterface
public interface ToolHandler {
    Object call(Map<String, Object> arguments) throws Exception;
}
