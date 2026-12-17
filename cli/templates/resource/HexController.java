package {{pkg}};

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Status;
import java.util.List;
import java.util.UUID;

// Who may call these routes: @Public, @Authenticated, @Roles(...) or @Permission(...).
{{access}}
@Controller("/{{path}}")
public class {{Plural}}Controller {

    private final {{Plural}}Service service;

    public {{Plural}}Controller({{Plural}}Service service) {
        this.service = service;
    }

    @Get
    public List<{{Singular}}> findAll() {
        return service.findAll();
    }

    @Get("/{id}")
    public {{Singular}} findOne(@Param UUID id) {
        return service.findById(id);
    }

    @Post
    @Status(201)
    public {{Singular}} create(@Body Create{{Singular}}Request request) {
        return service.create(request.name());
    }

    @Put("/{id}")
    public {{Singular}} update(@Param UUID id, @Body Update{{Singular}}Request request) {
        return service.update(id, request.name());
    }

    @Delete("/{id}")
    @Status(204)
    public void delete(@Param UUID id) {
        service.delete(id);
    }
}
