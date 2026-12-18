package {{basePkg}}.mail;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.mail.Mailer;
{{imports}}
/**
 * Sends the app's emails, configured under marlin.mail: an SMTP server (SMTP_HOST and the rest in
 * .env), or memory in the dev and test profiles, where the Dev UI shows them (/_marlin#mail) and
 * tests read them with mailer.memory(). Import this module to inject Mailer. Added by
 * `marlin add mail`.
 */
@Module({{moduleImports}}exports = Mailer.class)
public final class MailModule {

    @Provides
    static Mailer mailer({{params}}) {
        return Mailer.builder().fromConfig(config){{calls}}.build();
    }
}
