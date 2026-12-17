package {{pkg}};

import dev.blackmarlin.annotations.Injectable;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.Guard;

/** Use with @UseGuards({{Name}}Guard.class) on a controller or route. Return false for 403. */
@Injectable
public class {{Name}}Guard implements Guard {

    @Override
    public boolean canActivate(Context ctx) {
        return true;
    }
}
