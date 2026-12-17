# Engineering docs

The blueprint for Black Marlin. User-facing documentation lives in [`../docs-site`](../docs-site).

| Document | What it establishes | Status |
| --- | --- | --- |
| [01. Vision](01-vision.md) | Identity, principles, programming model, CLI, runtime, v1 scope, non-goals, roadmap | Written |
| 02. Feature matrix | Features borrowed, improved and new, by framework | To write |
| 03. Technical architecture | Runtime, compile-time engine, module boundaries, SPIs | Partly in ADRs 0002–0004 |
| 04. Core API design | Annotations, interfaces, conventions | Partly in the code (0.1) |
| 05. CLI specification | Commands, generators, path rules, MCP tools | Partly in the vision and `cli/` |
| 06. Integration architecture | Database, messaging, security, external libraries | To write |
| 07. Performance strategy | Benchmarks, memory, concurrency | Outline in the vision |
| 08. Development roadmap | Milestones and gates | Outline in the vision |

Decisions: [`adr/`](adr). Brand: [`brand/`](brand).
