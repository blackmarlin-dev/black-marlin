package dev.blackmarlin.devices.app;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.accounts.DatabaseAccountStore;
import dev.blackmarlin.otp.DatabaseOneTimeCodeStore;
import dev.blackmarlin.accounts.DatabaseRefreshTokenStore;
import dev.blackmarlin.accounts.DatabaseSecondFactorStore;
import dev.blackmarlin.accounts.DatabaseSessionStore;
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.devices.DatabaseDeviceStore;
import dev.blackmarlin.devices.Devices;
import dev.blackmarlin.security.JwtAuthenticator;
import dev.blackmarlin.otp.OneTimeCodes;
import dev.blackmarlin.security.Sessions;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Accounts with emailed codes, and devices, on an in-memory database. */
@Module(controllers = {AuthController.class, DevicesController.class})
public final class DevicesTestModule {

    @Provides
    static Db db() {
        Db db = Db.builder().url("jdbc:h2:mem:devices-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1")
            .encryption(dev.blackmarlin.data.Encryption.random()).build();
        run(db, Accounts.class, "marlin_accounts.sql");
        run(db, Accounts.class, "marlin_sessions.sql");
        run(db, Accounts.class, "marlin_mfa.sql");
        run(db, dev.blackmarlin.otp.OneTimeCodes.class, "marlin_one_time_codes.sql");
        run(db, Devices.class, "marlin_devices.sql");
        return db;
    }

    private static void run(Db db, Class<?> owner, String file) {
        try (InputStream in = owner.getResourceAsStream(file)) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^\\s*--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Provides
    static Sessions sessions(Db db, Config config) {
        return Sessions.builder(new DatabaseSessionStore(db)).fromConfig(config).build();
    }

    @Provides
    static SentCodes sentCodes() {
        return new SentCodes();
    }

    @Provides
    static Notices notices() {
        return new Notices();
    }

    @Provides
    static Accounts accounts(Db db, Config config, Sessions sessions, SentCodes sent) {
        OneTimeCodes codes = OneTimeCodes.builder(new DatabaseOneTimeCodeStore(db)).fromConfig(config).build();
        return Accounts.builder(new DatabaseAccountStore(db), new DatabaseRefreshTokenStore(db)).fromConfig(config)
            .sessions(sessions)
            .secondFactors(new DatabaseSecondFactorStore(db), codes)
            .codeSender(sent)
            .build();
    }

    @Provides
    static Devices devices(Db db, Config config) {
        return Devices.builder(new DatabaseDeviceStore(db)).fromConfig(config).build();
    }

    @Provides
    static JwtAuthenticator jwt(Config config) {
        return JwtAuthenticator.builder().fromConfig(config, "auth").build();
    }
}
