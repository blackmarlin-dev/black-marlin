package dev.blackmarlin.client.app;

import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.client.HttpClient;
import dev.blackmarlin.core.async.Promise;
import java.util.List;
import java.util.Optional;

@HttpClient("github")
public interface GitHub {

    record Repo(String name, int stars) {
    }

    @Get("/repos/{owner}/{repo}")
    Repo repo(@Param String owner, @Param String repo);

    @Get("/repos/{owner}/{repo}")
    Optional<Repo> find(@Param String owner, @Param String repo);

    @Get("/users/{user}/repos")
    Promise<List<Repo>> repos(@Param String user, @Query("per_page") int perPage);
}
