package dev.blackmarlin.chat.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.chat.Chat;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.sockets.Sockets;

/** What ChatModule and DatabaseModule give an app made with `marlin add chat`. */
@Module(controllers = {ChatSocket.class, ChatController.class}, exports = Chat.class)
public final class AppModule {

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    @Provides
    static Chat chat(Db db, Sockets sockets, Config config) {
        return Chat.builder(db, sockets).fromConfig(config).build();
    }
}
