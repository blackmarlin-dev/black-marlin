package {{pkg}};

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Patch;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.SecondFactor;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.devices.AccountDevice;
import dev.blackmarlin.devices.Devices;
import java.util.List;

/** The signed-in account's devices: the list, renaming, signing out and trusting. Added by `marlin add devices`. */
@Authenticated
@Controller("/me/devices")
public class DevicesController {

    /** A device's new name, such as "Work laptop": up to 100 characters. */
    public record RenameDevice(String name) {
    }

    /** How many devices were signed out. */
    public record SignedOut(int devices) {
    }

    private final Devices devices;

    public DevicesController(Devices devices) {
        this.devices = devices;
    }

    /** The account's devices, most recently used first; the one calling is marked current. */
    @Get
    public List<AccountDevice> list(@CurrentUser Principal caller) {
        return devices.list(caller.subject());
    }

    @Patch("/{id}")
    public AccountDevice rename(@CurrentUser Principal caller, @Param String id, @Body RenameDevice request) {
        return devices.rename(caller.subject(), id, request.name());
    }

    /** Signs the device out: its refresh tokens and sessions stop working. Signing in on it again brings it back. */
    @Delete("/{id}")
    public AccountDevice signOut(@CurrentUser Principal caller, @Param String id) {
        return devices.signOut(caller.subject(), id);
    }

    /** Signs out every other device, such as after a lost phone. */
    @Post("/sign-out-others")
    @SecondFactor(within = "PT10M")
    public SignedOut signOutOthers(@CurrentUser Principal caller) {
        return new SignedOut(devices.signOutOthers(caller.subject()));
    }

    /** "Remember this device": signing in on it skips the second factor for marlin.devices.trust-for. */
    @Post("/current/trust")
    @SecondFactor(within = "PT10M")
    public AccountDevice trust(@CurrentUser Principal caller) {
        return devices.trustCurrent(caller.subject());
    }

    @Delete("/{id}/trust")
    public AccountDevice untrust(@CurrentUser Principal caller, @Param String id) {
        return devices.untrust(caller.subject(), id);
    }
}
