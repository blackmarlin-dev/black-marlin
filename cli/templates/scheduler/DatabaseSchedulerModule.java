package {{basePkg}}.scheduler;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.scheduler.DatabaseJobLock;
{{dbModuleImport}}

/**
 * Makes each scheduled run of a @Cron or @Every job happen on one instance only: the first instance
 * to insert the run into marlin_job_runs runs it, the others skip it. Without a lock every instance
 * runs every job. Added by `marlin add scheduler`.
 */
@Module(imports = {{dbModule}}.class)
public final class SchedulerModule {

    @Provides
    static DatabaseJobLock jobLock(Db db) {
        return new DatabaseJobLock(db);
    }
}
