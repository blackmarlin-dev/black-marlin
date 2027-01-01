package dev.blackmarlin.notifications.app;

import dev.blackmarlin.notifications.Channel;
import dev.blackmarlin.notifications.Content;
import dev.blackmarlin.notifications.Notifiable;
import dev.blackmarlin.notifications.Notification;
import java.util.Locale;

@Notification(type = "order.shipped", description = "When an order leaves the warehouse",
              channels = {Channel.PUSH, Channel.EMAIL})
public record OrderShipped(String orderNumber, String carrier) implements Notifiable {

    @Override
    public Content content(Locale locale) {
        return Content.of("Your order " + orderNumber + " is on its way").body("Sent with " + carrier + ".")
            .link("/orders/" + orderNumber);
    }
}
