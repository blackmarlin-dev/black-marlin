# 0097. AI services and retrieval: typed calls to a model, answers from your documents

**Status:** Proposed, after launch · **Date:** 2026-12-30 · **Builds on:** [0006](0006-agentic-in-two-directions.md), [0015](0015-security-deny-by-default.md), [0025](0025-encrypted-columns-and-masked-values.md), [0041](0041-indexes-unique-and-many-to-many.md), [0064](0064-server-sent-events.md), [0076](0076-trace-context.md), [0081](0081-generated-json-codecs.md), [0085](0085-typed-query-builder.md)

## Context
marlin-ai (ADR 0006) has a `ChatModel` (Anthropic), tools, an `Agent` that runs the tool loop,
conversation `Memory` and MCP servers. Apps that use models also keep writing the same things
around them:
- a prompt template, a call, and code that turns the answer into a record and checks it;
- a second provider, often an OpenAI-compatible API or a local model through Ollama;
- answers streamed to the browser token by token;
- answers grounded in the app's own documents: retrieval-augmented generation (RAG), with
  embeddings, a vector index and ingestion;
- counting tokens, and seeing what was sent when an answer is wrong.

LangChain4j covers these, and Quarkus wraps it in a build-time extension, which is the workshop
users point to. Its AI services are interfaces implemented at runtime with proxies and
reflection, which Marlin's wiring rules out (AGENTS.md). Spring AI has `ChatClient` with
`entity(...)`, advisors for RAG, and vector store starters.

## Decision

### AI1. An `@AiService` is an interface the build implements
```java
@AiService
public interface SupportAssistant {

    @SystemPrompt("You answer questions about Shelf. Be brief.")
    @Prompt("Classify this message: {{text}}")
    Triage triage(String text);

    @Prompt("{{question}}")
    @Retrieve(from = "help-articles", top = 5)
    Answer ask(@ConversationId String conversation, String question);
}
```
- The processor writes `SupportAssistant_AiService`, a plain class that fills the template,
  calls the `ChatModel` and reads the answer. It's injected like any provider.
- Each `{{name}}` must be a parameter, and each parameter must be used: the build checks both.
- `@ConversationId` keeps the turns in `Memory`. Memory stores are in-memory (default),
  Postgres (`marlin_ai_messages`) or Redis.
- The model is configuration, as always: `marlin.ai.model`, or
  `marlin.ai.services.support-assistant.model` for one service.

### AI2. Typed answers
- A method returns `String`, a record, an enum, a `List` of records or `boolean`. For anything
  but `String`, the build writes the JSON Schema from the record and its constraints, and asks
  the model for structured output.
- The answer is read with the generated codecs (ADR 0081) and validated like a request body.
  An invalid answer is sent back once with the errors; a second invalid answer throws
  `AiAnswerException`, naming the fields.

### AI3. Tools from methods
`@AiService(tools = OrderTools.class)` gives the model the `@AgentTool` methods of a provider.
`@AgentTool` is declared already (ADR 0006); this is the processor work it was waiting for. The
build writes each `ToolSpec` from the method's parameters, so `Agent` can use the same
`ToolSet`. Tools run as the caller, so the method's access rules (ADR 0015) apply: a model
can't do through a tool what the user couldn't do through a route.

### AI4. Streaming
A method returning `AiStream` gives chunks as they arrive, on a virtual thread.
`stream.to(eventStream)` sends them to a browser as server-sent events (ADR 0064) and
`stream.to(session)` over a socket, each as `token` messages followed by `done`, with the
usage.

### AI5. Providers
- marlin-ai gains `OpenAiCompatibleChatModel`, which covers OpenAI, Azure OpenAI, Ollama, vLLM,
  LM Studio and the other servers that speak that API, and a Gemini model.
  `marlin.ai.provider` chooses; keys come from secrets, never from the YAML.
- `marlin-ai-langchain4j` is an optional bridge: any LangChain4j chat or embedding model, which
  are plain objects, becomes a Marlin `ChatModel` or `EmbeddingModel`. Apps get its providers
  without Marlin depending on it.

### AI6. Retrieval on Postgres
- `EmbeddingModel` turns text into vectors (the OpenAI-compatible API, Ollama, or the bridge).
- marlin-data gains vector columns on pgvector: `@Vector(dimensions = 1024) float[]`, checked
  against the schema snapshot like other columns, with `@Index(using = "hnsw")`. The query
  builder gets nearest-neighbour ordering:
  ```java
  articles.select().orderBy(ARTICLE.embedding.distanceTo(question)).limit(5).list();
  ```
- `Documents` ingests text into a collection: it splits it (by headings for Markdown, then by
  size with overlap), embeds the chunks in batches on the queue, and stores them in
  `marlin_ai_chunks` with their source, metadata and a content hash. Unchanged chunks aren't
  embedded again.
- `@Retrieve(from = "help-articles", top = 5)` adds the closest chunks to the prompt with their
  sources. An answer record with a `List<Source>` component gets the sources it used.
- **Retrieval respects tenants and owners.** Chunks carry the tenant and an owner when the
  source has them, and the tenant filter applies, so one customer's documents can't reach
  another's answer.

### AI7. Guardrails
- Input checks before the call: a size limit (`marlin.ai.max-input`), and masking with the same
  rules as JSON responses (ADR 0025), so a `@Mask` field never goes to a model.
- Output checks after it: the record validation in AI2, and `@Guardrail` classes for the app's
  own rules, which can reject an answer or ask for another.
- Prompt injection can't be prevented by a framework. Marlin limits what it can do: tools run
  with the caller's access, and the docs say so plainly.

### AI8. Seeing what happened
- Spans for each model and tool call (ADR 0076), and `ai.tokens` and `ai.calls` metrics by
  service and model.
- A Dev UI section with recent calls: the prompt (masked), the answer, tools called, retrieved
  chunks, tokens and time. Prompts aren't logged outside dev.
- `FakeChatModel` scripts answers per service in tests, as it does for agents now. Evaluation,
  scoring answers against a file of expected ones, comes later.

## Alternatives considered
- **LangChain4j as the base.** It has the most providers and stores, but its AI services need
  runtime proxies, and its APIs change often. The bridge (AI5) gives the providers.
- **A vector database module first**, such as Qdrant or Weaviate. Most apps here already run
  Postgres, and pgvector keeps documents, tenants and transactions in one place. Other stores
  can come later as `EmbeddingStore`s.

## Not doing
- Chains or graphs of prompts as a DSL. Several steps that must all happen are a durable
  workflow (ADR 0055); a loop with tools is an `Agent`.
- Hosting or fine-tuning models.
- Working out costs in money: tokens are measured, and prices change too often.

## Phases
1. AI1 to AI3 with Postgres and Redis memory, and `OpenAiCompatibleChatModel`.
2. AI4 streaming, and AI6: `EmbeddingModel`, vector columns, `Documents` and `@Retrieve`.
3. AI7 guardrails, AI8's Dev UI section and metrics, the Gemini model and the LangChain4j
   bridge.

## Consequences
- Calling a model looks like calling a service: an injected interface with typed answers,
  checked when the app builds.
- RAG works on the database the app already has, with its tenants.
- Each provider is code Marlin maintains, so the list stays short; the bridge covers the rest.
- `@AiService` methods block on the model. They're on virtual threads, but a slow model still
  makes a slow route, so streaming (AI4) is the way for long answers.
