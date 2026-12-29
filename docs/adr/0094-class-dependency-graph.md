# 0094. A graph of which classes use which

**Status:** Proposed, after launch · **Date:** 2026-12-29 · **Builds on:** [0002](0002-readable-compile-time-wiring.md), [0057](0057-global-modules.md), [0089](0089-in-process-events.md)

## Context
`marlin graph` draws the modules as a tree: each module under the one that imports it, with its
providers, controllers and exports as rows. That answers "what does this module hold", but not
"what does this class use". Who injects `PaymentsService`? Does `OrdersModule` export something
nobody takes? Do two modules lean on each other more and more until one more constructor
parameter closes a cycle?

The processor already knows the answers. It reads every provider's and controller's constructor
to order the wiring, and it fails the build on a module import cycle or a dependency cycle,
naming the path. It doesn't write those edges down, so the CLI and the Dev UI can't show them.
An app with a cycle never builds, so a cycle is never on screen. The graph's job is to show
the dependencies of an app that builds, and to warn before a cycle forms.

## Decision

### CG1. The edges in the metadata
`marlin-metadata.json` gains `dependencies`: one entry per provider and controller, with its
module and what its constructor takes, each marked by where it comes from:

```json
{"class": "shop.orders.OrdersService", "module": "shop.orders.OrdersModule",
 "takes": [
   {"type": "shop.orders.OrdersRepository", "from": "own"},
   {"type": "shop.payments.PaymentsService", "from": "import",
    "module": "shop.payments.PaymentsModule"},
   {"type": "dev.blackmarlin.data.Db", "from": "global", "module": "shop.DatabaseModule"},
   {"type": "dev.blackmarlin.core.config.Config", "from": "framework"}]}
```

`from` is `own`, `import`, `global` or `framework`, the four ways the wiring finds a
dependency. `cli/src/metadata.rs` reads it, as AGENTS.md requires. The OpenAPI builder is
unchanged, since none of this is an API.

### CG2. `marlin graph` at class level
- `marlin graph --classes` draws each module's classes, each with what it takes. A dependency
  on another module's class names that module, so the exports that carry the most weight
  stand out.
- `marlin graph OrdersService` draws one class: what it takes, down to the framework, and what
  takes it, up to the controllers.
- `--format mermaid` draws the same as a flowchart, with one subgraph per module.
- In a workspace, as for modules, each app's graph.
- `-L n` (`--level n`) stops the tree `n` levels down, as `tree -L` does, for the module graph
  as well as the class graph. In a workspace, `marlin graph -L 1` lists the apps, `-L 2` adds
  their root modules, and each level after that goes one import deeper. A node with more below
  the cut says how much, such as `KafkaModule (1 module, 2 rows below)`, so nothing is hidden
  without a sign.
- Like `tree`, the graph ends with a count: `6 apps, 23 modules, 41 providers, 9 controllers`.

### CG3. What the graph warns about
- **Unused exports:** an export no other module's class takes. Exporting it is harmless, but
  it widens the module's surface for nothing.
- **Modules that lean on each other:** A takes something from B and B from A through other
  paths, such as events or a shared library. That's legal, and it's often where the next cycle
  comes from.
- **Wide classes:** a class that takes more than a set number of dependencies (8 by default),
  often one doing several jobs.

Warnings print below the graph and never fail the build. `marlin graph --check` exits non-zero
when there are any, for CI.

### CG4. The Dev UI
The Modules section gains a class view: the same graph, with each class's dependencies and
dependents a click away.

## Not doing
- Edges from method bodies, such as a static call or a `new`. Only constructor injection is
  wiring; following code would mean a source analyser, not the processor.
- Failing the build on a warning. Cycles fail already; the rest are judgement calls.
- Package-level or file-level graphs that ignore modules. Modules are where Marlin draws its
  lines, so the graph keeps them.

## Consequences
- Coupling between modules becomes visible before it becomes a cycle.
- The metadata grows by one entry per provider and controller.
- The warnings' thresholds are opinions, so they're settings with defaults rather than rules.
