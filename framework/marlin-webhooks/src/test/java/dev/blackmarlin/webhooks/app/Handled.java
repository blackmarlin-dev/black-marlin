package dev.blackmarlin.webhooks.app;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** The webhooks the routes handled, in order. */
public class Handled {

    public final List<String> routes = new CopyOnWriteArrayList<>();

    Map<String, Object> add(String route, IncomingController.Event event) {
        routes.add(route);
        return Map.of("handled", route);
    }
}
