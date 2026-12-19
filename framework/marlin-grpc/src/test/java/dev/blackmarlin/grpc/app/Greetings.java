package dev.blackmarlin.grpc.app;

import java.util.concurrent.CountDownLatch;

/** A service the gRPC service uses, to show injection works; it also notes when a slow call is interrupted. */
public class Greetings {

    public final CountDownLatch interrupted = new CountDownLatch(1);

    public String greet(String name) {
        return "Hello " + name;
    }
}
