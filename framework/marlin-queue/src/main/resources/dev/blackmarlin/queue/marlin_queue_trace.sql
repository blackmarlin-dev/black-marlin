-- The trace a job was added in, so its worker continues it (ADR 0076): traceparent, then a
-- space and the tracestate when there is one. Jobs added before it run in a new trace.
alter table marlin_queue_jobs add column if not exists trace text;
