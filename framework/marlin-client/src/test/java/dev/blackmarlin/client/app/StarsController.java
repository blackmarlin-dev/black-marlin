package dev.blackmarlin.client.app;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.async.Async;
import dev.blackmarlin.core.http.HttpStatusException;
import java.util.List;
import java.util.Map;

@Controller("/stars")
@Public
public final class StarsController {

    private final GitHub github;
    private final Internal internal;

    public StarsController(GitHub github, Internal internal) {
        this.github = github;
        this.internal = internal;
    }

    @Get("/{owner}/{repo}")
    public Map<String, Object> stars(@Param String owner, @Param String repo) {
        GitHub.Repo found = github.find(owner, repo)
            .orElseThrow(() -> HttpStatusException.notFound("No repository " + owner + "/" + repo + "."));
        return Map.of("repo", found.name(), "stars", found.stars());
    }

    @Get("/strict/{owner}/{repo}")
    public GitHub.Repo strict(@Param String owner, @Param String repo) {
        return github.repo(owner, repo);
    }

    @Get("/totals/{user}")
    public Map<String, Object> total(@Param String user) {
        List<GitHub.Repo> repos = Async.await(github.repos(user, 100));
        return Map.of("repos", repos.size(), "stars", repos.stream().mapToInt(GitHub.Repo::stars).sum());
    }

    @Get("/whoami")
    public String whoami() {
        return internal.whoami();
    }
}
