---
title: Coding agents, the Marlin skill and MCP server
---

# Coding agents, the Marlin skill and MCP server

Coding agents such as Claude Code, Codex and Cursor work better on a Black Marlin project than on
most, because the build already knows what they need to ask: every route and who may call it,
the module graph, the config and the contracts between services. Black Marlin hands that to them
four ways:

- **`AGENTS.md`**, which `marlin new` writes into every app: the commands, and the conventions an
  agent must keep, such as never marking a route `@Public` to make an error go away.
- **`marlin mcp`**, an MCP server over stdio that serves the CLI's inspection and generation
  commands as tools, with structured results read from `marlin-metadata.json`.
- **`--json`** on every inspection command, for agents and scripts that run commands instead.
- **The `marlin` skill**, a Claude Code plugin with the same conventions for any project, which
  also connects `marlin mcp`.

To run agents inside your app, see [AI agents, tool calling and MCP servers](agentic.md).

## Quick start

In Claude Code, install the `marlin` plugin. It brings the skill, which loads when you work on a
Black Marlin app or ask about one, and connects `marlin mcp` in each project:

```bash
claude plugin marketplace add blackmarlin-dev/skills
claude plugin install marlin@blackmarlin
```

The skill covers the commands, the rules the build enforces, which battery to add for a need,
data, security and tests, with Spring Boot and NestJS equivalents. It describes the release it's
versioned with; the app's own `AGENTS.md` wins where the two differ. Agents that read skill
folders, such as Codex and Cursor, can use the skill from
[blackmarlin-dev/skills](https://github.com/blackmarlin-dev/skills) too.

To register only the server, for Claude Code:

```bash
claude mcp add marlin -- marlin mcp
```

Most other agents read a JSON file, such as `.mcp.json` at the project's root (Claude Code) or
`.cursor/mcp.json` (Cursor):

```json
{
  "mcpServers": {
    "marlin": { "command": "marlin", "args": ["mcp"] }
  }
}
```

The server works on the project in the folder it starts in. When the agent starts it somewhere
else, add `"--project", "/path/to/app"` before `"mcp"`.

## The tools

| Tool | What it does |
| --- | --- |
| `marlin_routes` | Every route with its method, path, access, handler and guards |
| `marlin_graph` | The module graph: each module's imports, providers, controllers and exports |
| `marlin_explain` | One module: what it owns, exports, imports and serves, and who imports it |
| `marlin_topics` | Kafka topics: each one's `@Event` type, key and consumers with their groups |
| `marlin_doctor` | The JDK, build, config, `.env` safety and whether the metadata is current |
| `marlin_config` | The effective config for profiles, with each value's source; secrets masked |
| `marlin_config_check` | A profile's config against the app's `@Config` records |
| `marlin_contract_check` | This app's client calls against the services it calls, and the reverse |
| `marlin_services` | The services in a folder, their dev ports and what each calls |
| `marlin_ts_client` | Writes the TypeScript client into a frontend folder |
| `marlin_generate` | Generates code and registers it in the nearest module, as `marlin g` does |
| `marlin_remove_code` | Removes code `marlin g` wrote, with its module entries; refused while other code uses it |
| `marlin_package` | Renames the base package; needs a clean git tree, and `dryRun` lists the changes first |

Results are the commands' `--json` output, so an agent reads fields instead of parsing text.
`marlin_generate` and `marlin_remove_code` work in a tree with uncommitted changes, since an
agent's work is reviewed as a whole; `marlin_remove_code` still stops while other code uses
what it would remove.

## AGENTS.md

The file has four parts: the commands (dev, test, build, inspect, generate, remove), the
conventions (modules, constructor injection, access rules, sign-in, data, errors, tests), the
layout of folders, and the app's modules. Agents that read `AGENTS.md` pick it up on their own;
for one that reads another file, such as `CLAUDE.md`, point that file at it.

Edit it as the app grows. `marlin g` keeps the module list between its `marlin` markers
current; the rest is yours.

## Trying it

The server speaks JSON-RPC on stdin and stdout, so a shell can call it:

```bash
echo '{"jsonrpc":"2.0","id":1,"method":"tools/call",'\
'"params":{"name":"marlin_routes","arguments":{}}}' | marlin mcp
```

The answer's `text` is the same JSON as `marlin routes --json`.

## Coming from Spring Boot or NestJS

Neither ships an MCP server for coding agents, so an agent reads the source to find the routes,
the beans or providers, and the security rules, and guesses where the source can't say. Here it
asks the build, which already checked all of them.

## When it fails

**The server started outside a project.** Each tool answers with an error naming the fix:

```text
no marlin.yml found in /home/me or any folder above it. Run this inside a Black
Marlin project, pass --project <dir>, or create one with `marlin new`.
```

Add `--project` to the server's arguments, as in the [quick start](#quick-start).

**Results are stale** after changes the agent made: the tools read `marlin-metadata.json`, which
the build writes. `marlin_doctor` says when it's out of date; `marlin build` refreshes it.

## Related pages

- [CLI](../cli/overview.md): the commands behind the tools
- [AI agents, tool calling and MCP servers](agentic.md): agents inside your app
- [Access rules](../security/access-rules.md): what `marlin_routes` reports for each route
