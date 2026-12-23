package dev.blackmarlin.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** @NoCompression (ADR 0052): the call it generates, and where it may go. */
class CompressionTest {

    private static final String IMPORTS = """
        package shop;

        import dev.blackmarlin.annotations.*;
        import dev.blackmarlin.annotations.Module;
        """;

    private static Compilation compile(String... namesAndCode) {
        Map<String, String> sources = new LinkedHashMap<>();
        for (int i = 0; i < namesAndCode.length; i += 2) {
            sources.put("shop." + namesAndCode[i], IMPORTS + namesAndCode[i + 1]);
        }
        return Compilation.compile(sources);
    }

    @Test
    void aRouteOrAControllerSendsItsResponsesUncompressed() {
        Compilation c = compile(
            "Account", "@Public @Controller(\"/account\")\npublic class Account {\n"
                + "@Get @NoCompression public String page(@Query String q) { return q; }\n"
                + "@Get(\"/plain\") public String plain() { return \"\"; }\n}",
            "Tokens", "@Public @NoCompression @Controller(\"/tokens\")\npublic class Tokens {\n"
                + "@Get public String token() { return \"\"; }\n}",
            "AppModule", "@Module(controllers = {Account.class, Tokens.class})\npublic final class AppModule {}");
        c.assertSucceeded();
        String wiring = c.generatedSource("shop.AppModule_Wiring");
        assertEquals(2, wiring.split("\\.noCompression\\(\\);", -1).length - 1, "the method and the controller's route: " + wiring);
        int plain = wiring.indexOf("GET /account/plain");
        assertTrue(plain > 0 && !wiring.substring(plain, wiring.indexOf("}, ", plain)).contains("noCompression"), wiring);
    }

    @Test
    void noCompressionGoesOnARouteMethod() {
        compile("Helper", "public class Helper {\n@NoCompression public String help() { return \"\"; }\n}")
            .assertError("@NoCompression goes on a route method or a @Controller. Add @Get, @Post, @Put, @Patch or @Delete to"
                + " help, or remove @NoCompression.");
    }

    @Test
    void noCompressionOnAClassGoesOnAController() {
        compile("Helper", "@NoCompression\npublic class Helper {}")
            .assertError("@NoCompression on a class goes on a @Controller, where it covers each route. Add @Controller to"
                + " Helper, or put @NoCompression on its route methods.");
    }
}
