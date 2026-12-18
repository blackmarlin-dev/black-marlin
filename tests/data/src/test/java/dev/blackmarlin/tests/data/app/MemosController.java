package dev.blackmarlin.tests.data.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Put;
import dev.blackmarlin.annotations.Status;
import java.util.UUID;

@Authenticated
@Controller("/memos")
public class MemosController {

    private final Memos memos;

    public MemosController(Memos memos) {
        this.memos = memos;
    }

    @Post
    @Status(201)
    public Memo create(@Body Memo memo) {
        return memos.insert(memo);
    }

    @Put("/{id}")
    public Memo edit(@Param UUID id, @Body Memo memo) {
        return memos.update(new Memo(id, memo.body(), memo.createdBy(), memo.updatedBy(), null));
    }

    @Delete("/{id}")
    @Status(204)
    public void remove(@Param UUID id) {
        memos.deleteById(id);
    }
}
