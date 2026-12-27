# 0080. Batch processing in marlin-batch

**Status:** proposed, after launch · **Date:** 2026-12-27 · **Builds on:** [0019](0019-scheduler-from-annotations-with-optional-locks.md), [0020](0020-queue-with-postgres-redis-and-memory-stores.md), [0054](0054-locks-and-leader-election.md), [0055](0055-durable-workflows.md)

## Context
Apps regularly process large sets: import a 2-million-row CSV, recompute balances overnight,
re-index a table, export a month of orders, send a monthly statement to every customer. Today a
developer writes a scheduled job that loops, and finds out the hard way that it:
- can't resume after a crash or a deploy halfway through;
- one bad row stops it, or is silently skipped;
- runs on one instance while the others idle;
- shows no progress.

Spring Batch solves this with a large model (jobs, steps, readers, processors, writers, a job
repository of nine tables). Marlin needs the useful core of it, readable and on its own tables.
Durable workflows (ADR 0055) are for long processes with few steps; batch is for many items
with the same steps.

## Decision

### A batch is a reader, a processor and a writer, in chunks
```java
@Batch("monthly-statements")
public class MonthlyStatements implements BatchJob<Account, Statement> {
    public Chunks<Account> read(BatchContext ctx) {
        return accounts.pageAfter(ctx.checkpoint(), 500);     // keyset paging
    }
    public Statement process(Account account, BatchContext ctx) {
        return statements.build(account, ctx.param("month"));
    }
    public void write(List<Statement> chunk) {
        statements.saveAll(chunk);
    }
}
```
- Items are read and processed one by one and written a chunk at a time
  (`marlin.batch.<name>.chunk`, default 500), each chunk in one transaction with its checkpoint,
  so a restart resumes after the last committed chunk and never writes a chunk twice.
- The checkpoint is a value the reader chooses (the last id, a file offset), stored as JSON.
  Readers for the common sources come built in: keyset pages from a repository, CSV and JSON
  lines from storage (marlin-storage), and a list.

### Failures
- `@Retry(on = TimeoutException.class, attempts = 3)` retries an item's processing.
- `skip` (`marlin.batch.<name>.skip-limit`, with the exception types it applies to) records a
  bad item in `marlin_batch_skips` with its error and goes on; passing the limit fails the run.
- A failed run can be restarted from its checkpoint, from the Dev UI or `batches.restart(id)`.

### Running
- Started by `batches.start("monthly-statements", params)`, by `@Every`/`@Cron` on the class
  (ADR 0019), or from the CLI with `marlin batch run monthly-statements month=2027-01`.
- One run of a batch at a time by default, through ADR 0054's locks.
- **Partitioning.** `partitions(BatchContext)` splits the input into ranges (by id range or
  file), and each partition runs as a marlin-queue job, so every instance's workers share the
  load and each partition has its own checkpoint.
- Virtual threads process items in a chunk in parallel when `concurrency` is set; the writer
  still sees whole chunks.

### Seeing it
- `marlin_batch_runs` holds each run: params, status, counts (read, written, skipped), the
  checkpoint and timings. History is kept 30 days by default.
- The Dev UI's Batches section shows running batches with live progress, past runs, skips with
  their errors, and Start, Stop (at the next chunk) and Restart. Metrics record items per second
  and failures; health reports a run that hasn't committed a chunk for a configured time.
- `marlin add batch` writes the module, tables and an example; `marlin g batch Name` writes a
  batch class and its test, which runs it against the memory queue and a test database.

## Not doing
- Spring Batch's XML or its job repository schema.
- Distributed processing across clusters (Spark-style); this is for one app's database and
  workers.

## Consequences
- Long jobs become restartable, partitioned and visible without leaving Marlin's model.
- Batch builds on the queue, scheduler and locks, adding three tables and no new
  infrastructure.
