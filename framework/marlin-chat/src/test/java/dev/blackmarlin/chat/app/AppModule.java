package dev.blackmarlin.chat.app;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.chat.Chat;
import dev.blackmarlin.chat.MessageFilter;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.storage.Storage;

/** What ChatModule, DatabaseModule and StorageModule give an app made with `marlin add chat`. */
@Module(controllers = {ChatSocket.class, ChatController.class}, exports = {Chat.class, Storage.class})
public final class AppModule {

    /** Tests move it forward to pass the edit window. */
    public static final TestClock CLOCK = new TestClock();

    /** What chat asked to push to members who aren't connected. */
    public static final RecordingPush PUSH = new RecordingPush();

    @Provides
    static Db db(Config config) {
        return Db.builder().fromConfig(config, "db").build();
    }

    @Provides
    static Storage storage(Config config) {
        return Storage.fromConfig(config, "files");
    }

    @Provides
    static Chat chat(Db db, Sockets sockets, Storage storage, AppEvents events, Config config) {
        return Chat.builder(db, sockets).storage(storage).events(events).clock(CLOCK).fromConfig(config)
            .filter(AppModule::filter).push(PUSH).build();
    }

    /** Refuses one link and masks one word, for the filter test. */
    static MessageFilter.Verdict filter(MessageFilter.Draft draft) {
        if (draft.text().contains("spam-link.example")) {
            return MessageFilter.reject("Links to spam-link.example aren't allowed here. Remove the link and send"
                + " again.");
        }
        return draft.text().contains("darn") ? MessageFilter.replace(draft.text().replace("darn", "d**n"))
            : MessageFilter.accept();
    }
}
