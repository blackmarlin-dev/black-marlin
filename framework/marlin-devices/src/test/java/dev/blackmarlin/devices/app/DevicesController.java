package dev.blackmarlin.devices.app;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Delete;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Patch;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.client.Device;
import dev.blackmarlin.core.client.DeviceContext;
import dev.blackmarlin.devices.AccountDevice;
import dev.blackmarlin.devices.Devices;
import java.util.List;

/** The routes `marlin add devices` generates, plus one that shows DeviceContext. */
@Authenticated
@Controller("/me/devices")
public class DevicesController {

    public record Rename(String name) {
    }

    public record SignedOut(int devices) {
    }

    private final Devices devices;
    private final DeviceContext device;

    public DevicesController(Devices devices, DeviceContext device) {
        this.devices = devices;
        this.device = device;
    }

    @Get
    public List<AccountDevice> list(@CurrentUser Principal caller) {
        return devices.list(caller.subject());
    }

    @Patch("/{id}")
    public AccountDevice rename(@CurrentUser Principal caller, @Param String id, @Body Rename request) {
        return devices.rename(caller.subject(), id, request.name());
    }

    @Delete("/{id}")
    public AccountDevice signOut(@CurrentUser Principal caller, @Param String id) {
        return devices.signOut(caller.subject(), id);
    }

    @Post("/sign-out-others")
    public SignedOut signOutOthers(@CurrentUser Principal caller) {
        return new SignedOut(devices.signOutOthers(caller.subject()));
    }

    @Post("/current/trust")
    public AccountDevice trust(@CurrentUser Principal caller) {
        return devices.trustCurrent(caller.subject());
    }

    @Get("/context")
    public Device context() {
        return device.current();
    }
}
