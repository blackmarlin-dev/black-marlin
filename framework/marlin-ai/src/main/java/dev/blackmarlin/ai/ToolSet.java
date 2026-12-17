package dev.blackmarlin.ai;

import java.util.List;

/**
 * A group of tools from one provider. Implement it by hand for now; the processor will generate
 * it for classes whose methods use {@code @AgentTool}.
 */
public interface ToolSet {
    List<Tool> tools();
}
