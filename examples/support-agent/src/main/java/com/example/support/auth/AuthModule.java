package com.example.support.auth;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.security.ApiKeyAuthenticator;

/**
 * Signs in MCP clients by their X-Api-Key, as the AGENT role. The app keeps only the key's hash
 * (support.mcp-key-hash); make a key and its hash with ApiKeys.generate("mcp_").
 */
@Module
public final class AuthModule {

    @Provides
    static ApiKeyAuthenticator apiKeys(Config config) {
        return ApiKeyAuthenticator.builder()
            .key(config.require("support.mcp-key-hash"), Principal.of("mcp-client", "AGENT"))
            .build();
    }
}
