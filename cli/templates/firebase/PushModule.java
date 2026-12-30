package {{basePkg}}.firebase;

{{imports}}
import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.firebase.DatabasePushTokens;
import dev.blackmarlin.firebase.Push;

/**
 * Push messages through Firebase Cloud Messaging (ADR 0063): inject Push and call
 * push.sendToAccount(accountId, message) to reach every device the account registered with
 * PushTokensController, or push.queueToAccount(...) to send from the marlin.push queue with
 * retries. Tokens FCM says are gone are deleted. Sending needs FIREBASE_CREDENTIALS, or Google
 * Cloud's own. Added by `marlin add firebase`.
 */
@Module({{moduleImports}}controllers = PushTokensController.class, exports = Push.class)
public final class PushModule {

    @Provides
    static Push push({{params}}) {
        return Push.builder().fromConfig(config)
            .tokens(new DatabasePushTokens(db)){{calls}}
            .build();
    }
}
