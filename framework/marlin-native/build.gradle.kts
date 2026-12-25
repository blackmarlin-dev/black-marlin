description = "What a native image of a Black Marlin app needs at build time: added with `marlin add native` to the native-image classpath only, never to the app."

dependencies {
    // Registers Helidon's service registry (its descriptors and META-INF/helidon files) for native-image.
    api(libs.helidon.graal.extension)
}

// No classes to document (see package-info.java); the javadoc jar stays, empty, as Maven Central asks.
tasks.javadoc {
    enabled = false
}
