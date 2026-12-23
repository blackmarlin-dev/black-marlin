package dev.blackmarlin.network.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.network.DatabaseSightingStore;
import dev.blackmarlin.network.IpDatabase;
import dev.blackmarlin.network.NetworkIntelligence;
import dev.blackmarlin.network.Networks;
import dev.blackmarlin.network.TestFiles;
import dev.blackmarlin.network.TorExits;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Networks on an in-memory database, with test IP files, a fixed Tor list and a VPN provider. */
@Module(controllers = NetworkController.class)
public final class NetworkTestModule {

    @Provides
    static Db db() {
        Db db = Db.builder().url("jdbc:h2:mem:network-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1").build();
        try (InputStream in = Networks.class.getResourceAsStream("marlin_network.sql")) {
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("(?m)^\\s*--.*$", "");
            for (String statement : sql.split(";")) {
                if (!statement.isBlank()) {
                    db.update(statement);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return db;
    }

    @Provides
    static TestClock clock() {
        return new TestClock();
    }

    /** Says 102.89.0.0/16 is a VPN, as a paid list might. */
    @Provides
    static NetworkIntelligence intelligence() {
        return ip -> ip.startsWith("102.89.") ? new NetworkIntelligence.Verdict(true, false, null) : NetworkIntelligence.Verdict.UNKNOWN;
    }

    @Provides
    static Networks networks(Db db, Config config, TestClock clock) {
        return Networks.builder(new DatabaseSightingStore(db)).fromConfig(config)
            .asnDatabase(IpDatabase.of(TestFiles.asn()))
            .cityDatabase(IpDatabase.of(TestFiles.city()))
            .tor(TorExits.of(List.of("185.220.101.1")))
            .clock(clock)
            .writer(Runnable::run)
            .build();
    }
}
