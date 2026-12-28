package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * Compiles in-memory sources with {@link MarlinProcessor}, the same way javac does in a real build,
 * and keeps the diagnostics and generated files for assertions.
 */
final class Compilation {

    private final boolean success;
    private final List<Diagnostic<? extends JavaFileObject>> diagnostics;
    private final Path sourceOutput;
    private final Path classOutput;
    /** Classes compiled earlier that this compilation was compiled against, such as a library's. */
    private final List<Path> libraries;
    /** One loader per compilation, so classes loaded separately still see each other. */
    private ClassLoader loader;

    private Compilation(boolean success, List<Diagnostic<? extends JavaFileObject>> diagnostics,
                        Path sourceOutput, Path classOutput, List<Path> libraries) {
        this.success = success;
        this.diagnostics = diagnostics;
        this.sourceOutput = sourceOutput;
        this.classOutput = classOutput;
        this.libraries = libraries;
    }

    /** Compiles {@code sources}, keyed by fully qualified class name. */
    static Compilation compile(Map<String, String> sources) {
        return compile(sources, List.of());
    }

    /** Compiles {@code sources} with extra javac options, such as {@code -Amarlin.schema=...}. */
    static Compilation compile(Map<String, String> sources, List<String> extraOptions) {
        return compile(sources, extraOptions, List.of());
    }

    /**
     * Compiles {@code sources} with {@code library}'s classes on the classpath, as an app is
     * compiled against a library jar; the library's sources aren't part of this compilation.
     */
    static Compilation compileAgainst(Compilation library, Map<String, String> sources) {
        library.assertSucceeded();
        List<Path> libraries = new ArrayList<>(library.libraries);
        libraries.add(library.classOutput);
        return compile(sources, List.of(), libraries);
    }

    /**
     * Like {@link #compileAgainst}, with {@code library}'s classes and those it was compiled against
     * packed into jars first, as a published library arrives in a build.
     */
    static Compilation compileAgainstJars(Compilation library, Map<String, String> sources) {
        library.assertSucceeded();
        List<Path> folders = new ArrayList<>(library.libraries);
        folders.add(library.classOutput);
        List<Path> jars = new ArrayList<>();
        for (Path folder : folders) {
            jars.add(folder.toString().endsWith(".jar") ? folder : jar(folder));
        }
        return compile(sources, List.of(), jars);
    }

    private static Path jar(Path folder) {
        try {
            Path jar = Files.createTempFile("marlin-library", ".jar");
            try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar)); Stream<Path> files = Files.walk(folder)) {
                for (Path file : files.filter(Files::isRegularFile).toList()) {
                    out.putNextEntry(new java.util.jar.JarEntry(folder.relativize(file).toString().replace('\\', '/')));
                    Files.copy(file, out);
                    out.closeEntry();
                }
            }
            return jar;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Compilation compile(Map<String, String> sources, List<String> extraOptions, List<Path> libraries) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> collector = new DiagnosticCollector<>();
        try {
            Path root = Files.createTempDirectory("marlin-processor-test");
            Path generated = Files.createDirectories(root.resolve("generated"));
            Path classes = Files.createDirectories(root.resolve("classes"));
            List<JavaFileObject> units = new ArrayList<>();
            sources.forEach((name, code) -> units.add(new Source(name, code)));
            StringBuilder classpath = new StringBuilder(System.getProperty("java.class.path"));
            libraries.forEach(l -> classpath.append(java.io.File.pathSeparator).append(l));
            List<String> options = new ArrayList<>(List.of(
                "-classpath", classpath.toString(),
                "-d", classes.toString(),
                "-s", generated.toString(),
                "-Xlint:-options",
                // The query checks (QueryChecks), as generated apps' compileJava runs them.
                "-Xplugin:Marlin"));
            options.addAll(extraOptions);
            JavaCompiler.CompilationTask task = compiler.getTask(null, null, collector, options, null, units);
            // Setting the processor explicitly turns off service discovery, so it runs exactly once.
            task.setProcessors(List.of(new MarlinProcessor()));
            boolean ok = task.call();
            return new Compilation(ok, collector.getDiagnostics(), generated, classes, libraries);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Compilation compile(String name, String code) {
        return compile(Map.of(name, code));
    }

    boolean succeeded() {
        return success;
    }

    List<String> errors() {
        return messages(Diagnostic.Kind.ERROR);
    }

    List<String> warnings() {
        return messages(Diagnostic.Kind.WARNING);
    }

    /** Fails unless an error contains every fragment; returns that error. */
    String assertError(String... fragments) {
        if (success) {
            fail("Expected the build to fail, but it compiled. Warnings: " + warnings());
        }
        return find(errors(), fragments)
            .orElseGet(() -> fail("No error contains " + List.of(fragments) + ". Errors: " + errors()));
    }

    String assertWarning(String... fragments) {
        return find(warnings(), fragments)
            .orElseGet(() -> fail("No warning contains " + List.of(fragments) + ". Warnings: " + warnings()));
    }

    void assertSucceeded() {
        if (!success) {
            fail("Expected the build to succeed. Errors: " + errors());
        }
    }

    String generatedSource(String qualifiedName) {
        return read(sourceOutput.resolve(qualifiedName.replace('.', '/') + ".java"));
    }

    Path classOutputPath() {
        return classOutput;
    }

    String resource(String path) {
        return read(classOutput.resolve(path));
    }

    boolean hasClass(String qualifiedName) {
        return Files.exists(classOutput.resolve(qualifiedName.replace('.', '/') + ".class"));
    }

    /** Loads a compiled class, so a test can run generated code. */
    Class<?> load(String qualifiedName) {
        assertSucceeded();
        try {
            if (loader == null) {
                List<java.net.URL> urls = new ArrayList<>(List.of(classOutput.toUri().toURL()));
                for (Path library : libraries) {
                    urls.add(library.toUri().toURL());
                }
                loader = new java.net.URLClassLoader(urls.toArray(java.net.URL[]::new), Compilation.class.getClassLoader());
            }
            return loader.loadClass(qualifiedName);
        } catch (IOException | ClassNotFoundException e) {
            throw new IllegalStateException("Cannot load " + qualifiedName, e);
        }
    }

    boolean generatedAnything() {
        try (Stream<Path> files = Files.walk(sourceOutput)) {
            return files.anyMatch(Files::isRegularFile);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The source line of the first error containing {@code fragment}, or -1 when it has no position. */
    long errorLine(String fragment) {
        return line(Diagnostic.Kind.ERROR, fragment);
    }

    /** The source line of the first warning containing {@code fragment}, or -1 when it has no position. */
    long warningLine(String fragment) {
        return line(Diagnostic.Kind.WARNING, fragment);
    }

    private long line(Diagnostic.Kind kind, String fragment) {
        return diagnostics.stream()
            .filter(d -> d.getKind() == kind && d.getMessage(Locale.ROOT).contains(fragment))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no " + kind + " containing " + fragment + ": " + messages(kind)))
            .getLineNumber();
    }

    private List<String> messages(Diagnostic.Kind kind) {
        return diagnostics.stream()
            .filter(d -> d.getKind() == kind)
            .map(d -> d.getMessage(Locale.ROOT))
            .toList();
    }

    private static Optional<String> find(List<String> messages, String... fragments) {
        return messages.stream()
            .filter(m -> Stream.of(fragments).allMatch(m::contains))
            .findFirst();
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException("Not generated: " + path, e);
        }
    }

    private static final class Source extends SimpleJavaFileObject {
        private final String code;

        Source(String qualifiedName, String code) {
            super(URI.create("string:///" + qualifiedName.replace('.', '/') + Kind.SOURCE.extension), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }
}
