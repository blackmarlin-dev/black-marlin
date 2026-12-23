package {{basePkg}}.network;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.network.DatabaseSightingStore;
import dev.blackmarlin.network.Networks;
{{dbModuleImport}}
/**
 * The networks callers come from (ADR 0059): inject NetworkContext for the caller's ISP, country,
 * Tor exit and isNewForAccount() in business logic. The ASN and country come from the IP database
 * files in marlin.network.asn-database and city-database; Tor from the public exit list, downloaded
 * daily. Signed-in requests are recorded once per account, device and address in
 * marlin_network_sightings. Added by `marlin add network`.
 */
@Module(imports = {{dbModule}}.class, exports = Networks.class)
public final class NetworkModule {

    /** To say which addresses are VPNs, proxies or data centres, provide a NetworkIntelligence too. */
    @Provides
    static Networks networks(Db db, Config config) {
        return Networks.builder(new DatabaseSightingStore(db)).fromConfig(config).build();
    }
}
