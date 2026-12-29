package {{basePkg}}.chat;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.chat.Chat;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.sockets.Sockets;
import dev.blackmarlin.storage.Storage;
{{dbModuleImport}}
/**
 * Chat (ADR 0099): direct and group conversations in the chat_* tables, ChatSocket at /chat for
 * live messages, receipts, typing and presence, and ChatController under /chat for conversations,
 * history and sync. Files sent in messages go to the app's storage, under chat/. Inject Chat to
 * send from the app's own code. Added by `marlin add chat`.
 */
@Module(imports = {{{dbModule}}.class, StorageModule.class}, controllers = {ChatSocket.class, ChatController.class}, exports = Chat.class)
public final class ChatModule {

    /**
     * marlin.chat.* sets its limits: message length, group size, edit window, files, rate and
     * retention. Add .filter(...) to check messages before they're stored; ChatEvents reach the
     * app's @OnEvent methods.
     */
    @Provides
    static Chat chat(Db db, Sockets sockets, Storage storage, AppEvents events, Config config) {
        return Chat.builder(db, sockets).storage(storage).events(events).fromConfig(config).build();
    }
}
