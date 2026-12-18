-- One row per run of a scheduled job: the instance that inserts it runs the job.
-- DatabaseJobLock deletes rows older than a week.
create table marlin_job_runs (
    job        text                     not null,
    tick       timestamp with time zone not null,
    instance   text                     not null,
    claimed_at timestamp with time zone not null,
    primary key (job, tick)
);
