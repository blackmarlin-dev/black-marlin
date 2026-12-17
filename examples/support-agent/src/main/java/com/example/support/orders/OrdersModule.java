package com.example.support.orders;

import dev.blackmarlin.annotations.Module;

@Module(providers = OrdersService.class, exports = OrdersService.class)
public final class OrdersModule {
}
