---
title: Native images and the AOT cache
---

# Native images and the AOT cache

Two ways to start faster. The AOT cache keeps the JVM and makes its start quicker; it comes with
the Dockerfile. A native image compiles the app ahead of time into one executable, with
`marlin add native`.

## Faster starts with the AOT cache

While the image builds, the Dockerfile runs the app once in training mode and saves
[Java's AOT cache](https://openjdk.org/jeps/483) to `/app/app.aot`. Containers start with the
classes it recorded already loaded and linked, so a new replica answers sooner. The cache belongs to
the image: it's made with the image's JDK and your jars, so it's rebuilt with every image.

```dockerfile
# After COPY, before USER, so the build can write /app/app.aot:
RUN MARLIN_PROFILE=prod JAVA_OPTS="-XX:AOTCacheOutput=/app/app.aot" \
    /app/bin/my-api --marlin.aot.train=true
# And in the ENV line:
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError \
    -XX:AOTCache=/app/app.aot"
```

Training (`--marlin.aot.train=true`, or `MARLIN_AOT_TRAIN=true`) wires the app, starts it on a
free local port, sends it a few hundred requests to `/health/live`, and exits. It runs no
migrations, no `onStart` and no one-off command, and the build has none of production's
settings, so a `${VAR}` that isn't set reads as empty. A feature that still can't install is left
out. If wiring still fails, training keeps the classes loaded up to that point and trains a bare app
on the same engine instead. Training always exits 0, so the image still builds.

If you set `JAVA_OPTS` yourself (in Kubernetes, say), keep `-XX:AOTCache=/app/app.aot` in it. If a
cache doesn't match the JVM or the jars, Java warns and starts without it.

## Native images

A native image compiles the app ahead of time into one executable, with no JVM to start. It
starts sooner and uses less memory than the JVM, at the cost of a longer build and an executable
for one operating system and CPU.

```bash
marlin add native            # the GraalVM plugin and marlin-native
marlin build --native        # writes build/native/nativeCompile/<name>
```

The build needs [GraalVM](https://www.graalvm.org) for JDK 25, in `GRAALVM_HOME` (or `JAVA_HOME`):
for example `sdk install java 25.0.1-graalce`. `marlin build --native` says so when it can't find
`native-image`.

A native image keeps only the classes, reflection and resources it can see being used. Black
Marlin lists what it needs, so you don't:

- The annotation processor registers every record, enum and sealed type your routes, services,
  clients, Kafka events and queue jobs send or receive as JSON. It writes them to
  `META-INF/native-image/marlin/<package>/reachability-metadata.json` at compile time.
- Each Marlin module lists what it reads itself, such as `application-<profile>.yml` and the Dev UI's
  files.
- `marlin-native` brings Helidon's GraalVM extension. It's on the native-image classpath only, so
  the JVM build and its Docker image don't carry it.

A library you add that reads classes by reflection may need its own metadata. If the native app
reports a missing class, record what the JVM build uses with GraalVM's tracing agent and keep the
result in `src/main/resources/META-INF/native-image/`. The agent comes with GraalVM, so run the app
on GraalVM's Java, use the part that failed, and stop it:

```bash
dir=src/main/resources/META-INF/native-image/app
JAVA_HOME="$GRAALVM_HOME" \
JAVA_OPTS="-agentlib:native-image-agent=config-output-dir=$dir" \
  build/install/my-api/bin/my-api
```

The Dockerfile `marlin add docker` writes runs the JVM build with its AOT cache. The executable
`marlin build --native` writes on a Mac is a macOS program, so for a Linux container build it on
Linux: in CI, or in GraalVM's `native-image` container image.

## Testing

Run the executable with the settings the app needs, and ask it whether it's ready:

```bash
marlin build --native
MARLIN_PROFILE=dev build/native/nativeCompile/my-api &
curl -s localhost:6275/health/ready
```

Then use the parts of the app a native image is most likely to miss: each JSON body, and each
library that reads classes by reflection. A missing class shows up when the code that needs it
runs, so a clean start alone doesn't prove the image complete.

## Coming from Spring Boot

| Spring Boot | Black Marlin |
| --- | --- |
| Class Data Sharing or the AOT cache, set up by hand | The AOT cache, trained while the image builds |
| `nativeCompile` with Spring AOT, which generates hints at build time | `marlin build --native`; the processor writes the metadata as it compiles |
| `RuntimeHints` for a library that reads classes by reflection | Reachability metadata from GraalVM's tracing agent |

## When it fails

**No GraalVM:**

```text
error: native builds need GraalVM for JDK 25, and native-image wasn't found in
GRAALVM_HOME, JAVA_HOME or PATH. Install it (`sdk install java
25.0.1-graalce`, or from graalvm.org) and set GRAALVM_HOME to it.
```

**A class is missing at runtime** in the native app but not the JVM one: record it with the
tracing agent ([above](#native-images)) and keep the result.

**Java warns about the AOT cache** at startup: the cache was made with another JDK or other jars,
such as after `JAVA_OPTS` pointed at an old file. Java starts without it; rebuild the image.

## Related pages

- [Docker](docker.md): the image that trains the AOT cache
- [Kubernetes](kubernetes.md): running either in a cluster
- [Health checks and graceful shutdown](../fundamentals/health-and-shutdown.md)
