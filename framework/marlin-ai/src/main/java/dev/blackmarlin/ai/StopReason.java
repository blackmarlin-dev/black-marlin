package dev.blackmarlin.ai;

/** Why the model stopped. {@link #TOOL_USE} means it wants tool results before it continues. */
public enum StopReason {
    END_TURN, TOOL_USE, MAX_TOKENS, OTHER
}
