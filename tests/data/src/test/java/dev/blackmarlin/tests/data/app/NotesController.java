package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Status;
import java.util.List;

@Authenticated
@Controller("/notes")
public class NotesController {

    private final Notes notes;

    public NotesController(Notes notes) {
        this.notes = notes;
    }

    @Get
    public List<Note> list() {
        return notes.findAll();
    }

    @Post
    @Status(201)
    public Note create(@Body Note note) {
        return notes.insert(note);
    }
}
