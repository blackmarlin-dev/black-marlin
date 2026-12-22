package dev.blackmarlin.grpc.errors;

import dev.blackmarlin.annotations.Module;

@Module(providers = PaymentErrors.class, controllers = {OrdersController.class, FailingGreeter.class})
public final class ErrorsModule {
}
