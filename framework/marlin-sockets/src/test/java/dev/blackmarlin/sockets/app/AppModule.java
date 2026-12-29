package dev.blackmarlin.sockets.app;

import dev.blackmarlin.annotations.Module;

@Module(controllers = {ChatSocket.class, EchoSocket.class, FloodSocket.class, RoomSocket.class})
public final class AppModule {
}
