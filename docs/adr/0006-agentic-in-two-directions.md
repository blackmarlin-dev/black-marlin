# 0006. Agentic in two directions

**Status:** accepted · **Date:** 2026-12-17

## Decision
1. **Agents inside apps** (`marlin-ai`): `ChatModel` with an Anthropic provider first, tools,
   an `Agent` builder running the tool-use loop on virtual threads, memory, an MCP server any app
   can mount, and `FakeChatModel` for deterministic tests. Model names are configuration, never
   hard-coded.
2. **Agents driving the framework**: `marlin mcp` serves the CLI's inspection and generation
   commands over MCP; every inspection command has `--json`; `marlin new` writes `AGENTS.md` and
   generators keep its module list current.

## Consequences
- `@AgentTool` is declared now; generating `ToolSet` adapters from it is processor work for
  Phase 2. Until then tools are registered with `Tool.builder()`.
- An MCP client, SSE streaming and a JDBC memory store come later.
