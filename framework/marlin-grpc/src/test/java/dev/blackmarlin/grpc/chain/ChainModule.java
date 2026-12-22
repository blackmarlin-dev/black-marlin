package dev.blackmarlin.grpc.chain;

import dev.blackmarlin.annotations.Module;

@Module(providers = {OpenHours.class, Shout.class}, controllers = GuardedGreeter.class)
public final class ChainModule {
}
