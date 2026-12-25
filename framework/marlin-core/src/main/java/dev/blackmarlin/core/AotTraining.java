package dev.blackmarlin.core;

import dev.blackmarlin.core.config.Config;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.function.IntConsumer;

/**
 * The training run for Java's AOT cache (ADR 0046, phase 3), {@code --marlin.aot.train=true} or
 * {@code MARLIN_AOT_TRAIN=true}. Started with {@code -XX:AOTCacheOutput=app.aot}, the app wires its
 * modules, installs features, starts the server on a free local port, answers
 * {@code GET /health/live} a few hundred times, and exits 0. The JVM then writes the classes that
 * run loaded and linked, with the methods' profiles, to the cache, and an app started with
 * {@code -XX:AOTCache=app.aot} begins with them.
 *
 * <p>Training runs no startup tasks (migrations), no {@code onStart} and no one-off command, so it
 * needs no database or broker, and a {@code ${VAR}} that isn't set reads as empty. A feature that
 * still can't install is left out; wiring that still fails leaves the app's classes loaded so far
 * and trains a bare app instead. Training always exits 0, so the image builds.
 */
final class AotTraining {

    /** Where training ends; tests replace it. */
    static IntConsumer exit = System::exit;

    /** Requests answered: enough for the JIT to profile the request path, quick enough for a build. */
    static final int REQUESTS = 300;

    private AotTraining() {
    }

    static boolean requested(String[] args) {
        for (String arg : args) {
            if (arg.equalsIgnoreCase("--marlin.aot.train=true")) {
                return true;
            }
        }
        return "true".equalsIgnoreCase(System.getenv("MARLIN_AOT_TRAIN"));
    }

    static boolean requested(Config config) {
        return config.lookup("marlin.aot.train").map("true"::equalsIgnoreCase).orElse(false);
    }

    /** Sends the requests to the app listening on {@code port}, one connection each, as clients do. */
    static void exercise(int port) {
        byte[] request = "GET /health/live HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < REQUESTS; i++) {
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                socket.setSoTimeout(5_000);
                OutputStream out = socket.getOutputStream();
                out.write(request);
                out.flush();
                InputStream in = socket.getInputStream();
                in.readAllBytes();
            } catch (IOException e) {
                throw new IllegalStateException("the app didn't answer GET /health/live: " + e.getMessage(), e);
            }
        }
    }

    /** Training got through startup and the requests. */
    static void done() {
        System.out.println("AOT training done: the app started and answered " + REQUESTS + " requests.");
        System.out.flush();
        exit.accept(0);
    }

    /** In training, a feature that can't install without production's settings is left out. */
    static void install(dev.blackmarlin.core.spi.Feature feature, MarlinApp app) {
        try {
            feature.install(app);
        } catch (RuntimeException e) {
            System.out.println("AOT training left out " + feature.getClass().getName() + ": " + firstLine(e));
        }
    }

    private static boolean fallingBack;

    /**
     * Training stopped at {@code e}, usually wiring that needs production's settings. The app's
     * classes loaded so far stay in the cache, and training goes on with a bare app (no modules)
     * so the engine, router and JSON are still trained.
     */
    static void stopped(Throwable e) {
        if (fallingBack) {
            return;
        }
        fallingBack = true;
        try {
            System.out.println("AOT training couldn't start the app, so it trains on the framework alone: " + firstLine(e));
            Config config = Config.load(Path.of("."), new String[] {"--marlin.aot.train=true"}, System.getenv(),
                AotTraining.class.getClassLoader());
            new MarlinApp(config).listen();
        } catch (RuntimeException | Error again) {
            System.out.println("AOT training stopped early, so the cache holds what loaded until then: " + firstLine(again));
            System.out.flush();
            exit.accept(0);
        } finally {
            fallingBack = false;
        }
    }

    private static String firstLine(Throwable e) {
        return e.getMessage() == null ? e.toString() : e.getMessage().lines().findFirst().orElse("");
    }
}
