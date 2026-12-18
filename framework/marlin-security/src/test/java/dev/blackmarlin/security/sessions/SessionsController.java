package dev.blackmarlin.security.sessions;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Form;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Roles;
import dev.blackmarlin.annotations.Status;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.security.Sessions;

@Controller
public class SessionsController {

    public record SignIn(String user) {
    }

    private final Sessions sessions;

    public SessionsController(Sessions sessions) {
        this.sessions = sessions;
    }

    @Post("/session")
    @Public
    public Sessions.Started signIn(@Body SignIn request, Context ctx) {
        return sessions.start(ctx, Principal.of(request.user(), "EDITOR"));
    }

    @Delete("/session")
    @Authenticated
    @Status(204)
    public void signOut(Context ctx) {
        sessions.end(ctx);
    }

    @Get("/me")
    @Authenticated
    public String me(@CurrentUser Principal caller) {
        return caller.subject() + " " + caller.roles();
    }

    @Post("/notes")
    @Roles("EDITOR")
    @Status(201)
    public String note(@CurrentUser Principal caller) {
        return "saved by " + caller.subject();
    }

    public record NoteForm(String text) {
    }

    @Post("/notes/form")
    @Roles("EDITOR")
    @Status(201)
    public String noteFromForm(@Form NoteForm form, @CurrentUser Principal caller) {
        return form.text() + " by " + caller.subject();
    }

    @Get("/view-globals")
    @Public
    public Object viewGlobals(Context ctx) {
        return sessions.globals(ctx);
    }
}
