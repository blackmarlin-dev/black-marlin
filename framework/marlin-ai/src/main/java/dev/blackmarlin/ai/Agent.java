package dev.blackmarlin.ai;

import dev.blackmarlin.core.json.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Runs the tool-use loop: send the conversation to the model, run any tools it asks for (in
 * parallel, on virtual threads), send the results back, and repeat until it answers or the step
 * limit is reached.
 *
 * <pre>{@code
 * Agent agent = Agent.builder()
 *     .model(model)
 *     .system("You help customers with their orders.")
 *     .tools(orderTools)
 *     .maxSteps(8)
 *     .build();
 * AgentResult result = agent.run("Where is order 42?");
 * }</pre>
 */
public final class Agent {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.ai");

    private final ChatModel model;
    private final String system;
    private final Map<String, Tool> tools;
    private final Memory memory;
    private final int maxSteps;
    private final int maxTokens;

    private Agent(Builder b) {
        this.model = b.model;
        this.system = b.system;
        this.tools = Map.copyOf(b.tools);
        this.memory = b.memory;
        this.maxSteps = b.maxSteps;
        this.maxTokens = b.maxTokens;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Runs a one-off conversation. Nothing is remembered. */
    public AgentResult run(String input) {
        return run(null, input);
    }

    /** Continues the conversation with the given ID, loading and saving it through the memory. */
    public AgentResult run(String conversationId, String input) {
        List<Message> transcript = new ArrayList<>();
        if (conversationId != null) {
            transcript.addAll(memory.load(conversationId));
        }
        transcript.add(Message.user(input));
        List<ToolSpec> specs = tools.values().stream().map(Tool::spec).toList();
        List<Part.ToolCall> calls = new ArrayList<>();
        Usage usage = Usage.NONE;

        for (int step = 1; step <= maxSteps; step++) {
            ChatResponse response = model.chat(new ChatRequest(system, transcript, specs, maxTokens));
            usage = usage.plus(response.usage() == null ? Usage.NONE : response.usage());
            transcript.add(response.message());
            List<Part.ToolCall> requested = response.message().toolCalls();

            if (response.stopReason() != StopReason.TOOL_USE || requested.isEmpty()) {
                if (conversationId != null) {
                    memory.save(conversationId, transcript);
                }
                return new AgentResult(response.message().text(), step, List.copyOf(calls), usage, List.copyOf(transcript));
            }
            calls.addAll(requested);
            transcript.add(new Message(Role.USER, runTools(requested)));
        }
        throw new AiException("The agent stopped after " + maxSteps + " steps without a final answer."
            + " Raise maxSteps or simplify the task.");
    }

    private List<Part> runTools(List<Part.ToolCall> requested) {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Part>> futures = new ArrayList<>();
            for (Part.ToolCall call : requested) {
                futures.add(executor.submit(() -> runTool(call)));
            }
            List<Part> results = new ArrayList<>();
            for (Future<Part> future : futures) {
                results.add(future.get());
            }
            return results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiException("Interrupted while running tools", e);
        } catch (ExecutionException e) {
            throw new AiException("A tool failed unexpectedly", e.getCause());
        }
    }

    private Part runTool(Part.ToolCall call) {
        Tool tool = tools.get(call.name());
        if (tool == null) {
            return new Part.ToolResult(call.id(), "Unknown tool '" + call.name() + "'. Available: " + tools.keySet(), true);
        }
        long start = System.nanoTime();
        try {
            Object value = tool.handler().call(call.arguments());
            String content = value instanceof String s ? s : Json.writeOutgoing(value);
            LOG.log(System.Logger.Level.DEBUG, "Tool {0} ran in {1} ms", call.name(), (System.nanoTime() - start) / 1_000_000);
            return new Part.ToolResult(call.id(), content, false);
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Tool " + call.name() + " failed", e);
            return new Part.ToolResult(call.id(), "Error: " + e.getMessage(), true);
        }
    }

    /** Fluent builder. {@link #build()} checks the settings. */
    public static final class Builder {
        private ChatModel model;
        private String system;
        private final Map<String, Tool> tools = new LinkedHashMap<>();
        private Memory memory = new InMemoryMemory();
        private int maxSteps = 8;
        private int maxTokens = 1024;

        public Builder model(ChatModel chatModel) {
            this.model = chatModel;
            return this;
        }

        public Builder system(String systemPrompt) {
            this.system = systemPrompt;
            return this;
        }

        public Builder tools(Tool... add) {
            for (Tool tool : add) {
                if (tools.putIfAbsent(tool.name(), tool) != null) {
                    throw new IllegalStateException("Two tools are named " + tool.name()
                            + ". Rename one of them; tool names must be unique.");
                }
            }
            return this;
        }

        public Builder tools(ToolSet set) {
            return tools(set.tools().toArray(Tool[]::new));
        }

        public Builder memory(Memory store) {
            this.memory = store;
            return this;
        }

        public Builder maxSteps(int steps) {
            this.maxSteps = steps;
            return this;
        }

        public Builder maxTokens(int tokens) {
            this.maxTokens = tokens;
            return this;
        }

        public Agent build() {
            if (model == null) {
                throw new IllegalStateException("Agent needs a model(...)");
            }
            if (maxSteps < 1) {
                throw new IllegalStateException("maxSteps must be at least 1; call maxSteps(1) or more, "
                        + "or leave it unset for the default.");
            }
            return new Agent(this);
        }
    }
}
