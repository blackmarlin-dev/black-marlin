# 0006. Agentic in two directions

**Status:** Built · **Date:** 2026-12-17, amended 2026-12-28 (the MCP server denies by default)

## Decision
1. **Agents inside apps** (`marlin-ai`): `ChatModel` with an Anthropic provider first, tools,
   an `Agent` builder running the tool-use loop on virtual threads, memory, an MCP server any app
   can mount, and `FakeChatModel` for deterministic tests. Model names are configuration, never
   hard-coded. `marlin add ai` writes the module that provides the `ChatModel`.
3. **The MCP server denies by default, like a route** (amended 2026-12-28): `mount(app, path)`
   needs a signed-in caller and `mount(app, path, rule)` takes an `AccessRule`, both through the
   app's Authenticators; `mountPublic(app, path, guards...)` is the explicit opening, like
   `@Public`. Before this, `mount` registered the route without the access check, so a server
   mounted without a guard was open to anyone.
2. **Agents driving the framework**: `marlin mcp` serves the CLI's inspection and generation
   commands over MCP; every inspection command has `--json`; `marlin new` writes `AGENTS.md` and
   generators keep its module list current.

## Consequences
- `@AgentTool` is declared now; generating `ToolSet` adapters from it is processor work for
  Phase 2. Until then tools are registered with `Tool.builder()`.
- An MCP client, SSE streaming and a JDBC memory store come later.
- An app with a mounted MCP server and no Authenticator doesn't start, as for any route that
  needs a signed-in caller; the error names `marlin add security` and `mountPublic`.
