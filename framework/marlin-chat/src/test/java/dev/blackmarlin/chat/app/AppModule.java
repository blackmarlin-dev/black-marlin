package dev.blackmarlin.chat.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.chat.Chat;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.storage.Storage;

/** What ChatModule, DatabaseModule and StorageModule give an app made with `marlin add chat`. */
@Module(controllers = {ChatSocket.class, ChatController.class}, exports = {Chat.class, Storage.class})
public final class AppModule {

    /** Tests move it forward to pass the edit window. */
    public static final TestClock CLOCK = new TestClock();

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    @Provides
    static Storage storage(Config config) {
        return Storage.fromConfig(config, "files");
    }

    @Provides
    static Chat chat(Db db, Sockets sockets, Storage storage, Config config) {
        return Chat.builder(db, sockets).storage(storage).clock(CLOCK).fromConfig(config).build();
    }
}
