/**
 * Native images of Black Marlin apps (ADR 0046, phase 3).
 *
 * <p>This module has no code an app calls. {@code marlin add native} puts it on the native-image
 * classpath ({@code nativeImageCompileOnly}), so {@code marlin build --native} finds what the
 * libraries Marlin builds on need at image build time, such as Helidon's GraalVM extension. It
 * never ships in the app's distribution or its JVM image.
 *
 * <p>The rest comes with the modules themselves: each Marlin module carries its own
 * {@code META-INF/native-image} settings, and the annotation processor writes the reflection
 * Jackson needs for the app's records, enums and sealed types.
 */
package dev.blackmarlin.nativeimage;
