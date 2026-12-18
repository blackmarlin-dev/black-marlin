package {{basePkg}}.template;

import dev.blackmarlin.annotations.Module;
import dev.blackmarlin.annotations.Provides;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.template.Templates;

/**
 * Renders the pages routes return, such as View.of("welcome").with("name", name), and text such as
 * emails, with the engine set in marlin.template.engine. In the dev profile templates are read
 * from their folder on each render, so a refresh shows an edit. Import this module to inject
 * Templates. Added by `marlin add template` or `marlin add handlebars`.
 */
@Module(exports = Templates.class)
public final class TemplateModule {

    @Provides
    static Templates templates(Config config) {
        return Templates.fromConfig(config);
    }
}
