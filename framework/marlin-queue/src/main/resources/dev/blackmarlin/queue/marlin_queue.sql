-- Jobs of marlin-queue's DatabaseQueueStore. A job waits until run_at, is claimed with
-- FOR UPDATE SKIP LOCKED, and holds a lease (locked_until) while a worker runs it.
create table marlin_queue_jobs (
    queue        text                     not null,
    id           text                     not null,
    payload      text                     not null,
    state        text                     not null,
    priority     integer                  not null,
    attempts     integer                  not null,
    max_attempts integer                  not null,
    backoff      text                     not null,
    run_at       timestamp with time zone not null,
    added_at     timestamp with time zone not null,
    locked_until timestamp with time zone,
    locked_by    text,
    finished_at  timestamp with time zone,
    error        text,
    primary key (queue, id)
);

create index marlin_queue_jobs_next on marlin_queue_jobs (queue, state, priority desc, run_at);
create index marlin_queue_jobs_finished on marlin_queue_jobs (queue, state, finished_at);
