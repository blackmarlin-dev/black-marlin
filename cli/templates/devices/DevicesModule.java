package {{basePkg}}.devices;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.devices.DatabaseDeviceStore;
import dev.blackmarlin.devices.Devices;
{{dbModuleImport}}
/**
 * The devices signed in to each account (ADR 0059): DevicesController lists them, renames them
 * and signs them out; sign-in applies marlin.devices.new-device and skips the second factor on
 * trusted devices; inject DeviceContext for the caller's device in business logic. The TypeScript
 * client sends the device's key and details. Added by `marlin add devices`.
 */
@Module(imports = {{dbModule}}.class, controllers = DevicesController.class, exports = Devices.class)
public final class DevicesModule {

    /** To tell owners about new devices some other way than email, add .notice((account, device, ip) -> ...). */
    @Provides
    static Devices devices(Db db, Config config) {
        return Devices.builder(new DatabaseDeviceStore(db)).fromConfig(config).build();
    }
}
