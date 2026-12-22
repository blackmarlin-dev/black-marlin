package dev.blackmarlin.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The JDK engine in the prod profile is called out at startup unless the app says it's on purpose (ADR 0044). */
class JdkInProductionTest {

    @Test
    void onlyTheJdkEngineInProdWithoutTheSettingWarns() {
        assertTrue(MarlinApp.jdkInProductionWarning("jdk", true, false));
        assertFalse(MarlinApp.jdkInProductionWarning("jdk", true, true), "marlin.server.jdk-in-production: true silences it");
        assertFalse(MarlinApp.jdkInProductionWarning("jdk", false, false), "dev and test run on the JDK engine freely");
        assertFalse(MarlinApp.jdkInProductionWarning("helidon", true, false));
    }
}
