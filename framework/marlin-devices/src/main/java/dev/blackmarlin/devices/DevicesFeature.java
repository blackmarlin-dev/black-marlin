package dev.blackmarlin.devices;

import dev.blackmarlin.accounts.Accounts;
import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.client.DeviceContext;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.spi.Feature;
import dev.blackmarlin.security.Sessions;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Connects the app's {@link Devices} as it starts (ADR 0059): to {@link Accounts}, so sign-in
 * applies the new-device rules and trusted devices; to {@link Sessions} and Accounts, so signing a
 * device out ends its sign-ins; to {@link DeviceContext}; and, with marlin-mail, to an email for
 * new devices; and around every route, to keep each device's last-seen time current.
 */
public final class DevicesFeature implements Feature {

    @Override
    public String name() {
        return "devices";
    }

    @Override
    public void install(MarlinApp app) {
        List<Devices> found = provided(app, Devices.class);
        if (found.isEmpty()) {
            return;
        }
        if (found.size() > 1) {
            throw new IllegalStateException("An app keeps one list of devices, but " + found.size() + " Devices are provided."
                + " Keep one provider.");
        }
        Devices devices = found.getFirst();
        List<Accounts> accounts = provided(app, Accounts.class);
        if (accounts.isEmpty()) {
            throw new IllegalStateException("Devices belong to accounts, but the app provides no Accounts. Add them with"
                + " `marlin add accounts`, or remove Devices.");
        }
        accounts.forEach(a -> a.devices(devices));
        List<Sessions> sessions = provided(app, Sessions.class);
        devices.connect(accounts.getFirst(), sessions.isEmpty() ? null : sessions.getFirst(), app.container().get(DeviceContext.class));
        app.container().get(DeviceContext.class).connect(devices::resolve);
        app.useInterceptor(invocation -> {
            try {
                return invocation.proceed();
            } finally {
                devices.afterRequest(invocation.context());
            }
        });
        provided(app, NewDeviceNotice.class).stream().findFirst().ifPresent(devices::noticeIfUnset);
        if (mailPresent()) {
            MailNotice.from(app).ifPresent(devices::noticeIfUnset);
        }
        if (app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            // The Dev UI's Devices section; never outside dev.
            app.internalRoute(HttpMethod.GET, "/_marlin/api/devices", ctx -> ctx.json(devices.devStatus(50)), "marlin-devices#dev-ui");
        }
    }

    private static boolean mailPresent() {
        try {
            Class.forName("dev.blackmarlin.mail.Mailer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    static <T> List<T> provided(MarlinApp app, Class<T> type) {
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        return app.container().all().values().stream().filter(type::isInstance).filter(seen::add).map(type::cast).toList();
    }
}
