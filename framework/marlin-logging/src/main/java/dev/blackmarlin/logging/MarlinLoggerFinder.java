package dev.blackmarlin.logging;

import dev.blackmarlin.core.log.RequestLog;
import dev.blackmarlin.core.log.StartupBanner;
import java.text.MessageFormat;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.ResourceBundle;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Routes {@link System.Logger} to Marlin's console, so Black Marlin's own logs and the JDK's
 * (such as its HTTP server) share one format. The JDK finds it with {@link java.util.ServiceLoader}.
 */
public final class MarlinLoggerFinder extends System.LoggerFinder {

    private final Map<String, System.Logger> loggers = new ConcurrentHashMap<>();

    /** Called by the JDK through {@link java.util.ServiceLoader}. */
    public MarlinLoggerFinder() {
    }

    @Override
    public System.Logger getLogger(String name, Module module) {
        return loggers.computeIfAbsent(name, SystemLogger::new);
    }

    private static final class SystemLogger implements System.Logger {

        private final String name;
        private final LevelCache levels;

        SystemLogger(String name) {
            this.name = name;
            this.levels = new LevelCache(name);
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public boolean isLoggable(System.Logger.Level level) {
            dev.blackmarlin.logging.Level ours = dev.blackmarlin.logging.Level.of(level);
            return ours != dev.blackmarlin.logging.Level.OFF && levels.shows(ours);
        }

        /** Core logs requests, the banner and audit events as objects, so they can be laid out here. */
        @Override
        public void log(System.Logger.Level level, Object obj) {
            if (!isLoggable(level)) {
                return;
            }
            switch (obj) {
                case RequestLog request -> Logging.request(dev.blackmarlin.logging.Level.of(level), request);
                case StartupBanner banner -> Logging.banner(banner);
                // The summary is the action and outcome, so the console doesn't repeat them as fields.
                case dev.blackmarlin.core.audit.AuditEvent audit ->
                    Logging.log(dev.blackmarlin.logging.Level.of(level), name, audit.summary(), null, audit.fields(), 2);
                case null, default ->
                    Logging.log(dev.blackmarlin.logging.Level.of(level), name, String.valueOf(obj), null, List.of());
            }
        }

        @Override
        public void log(System.Logger.Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            if (isLoggable(level)) {
                Logging.log(dev.blackmarlin.logging.Level.of(level), name, localize(bundle, msg), thrown, List.of());
            }
        }

        @Override
        public void log(System.Logger.Level level, ResourceBundle bundle, String format, Object... params) {
            if (!isLoggable(level)) {
                return;
            }
            String pattern = localize(bundle, format);
            String text = pattern;
            if (params != null && params.length > 0) {
                try {
                    text = MessageFormat.format(pattern, params);
                } catch (IllegalArgumentException e) {
                    text = pattern + " " + Arrays.toString(params);
                }
            }
            Logging.log(dev.blackmarlin.logging.Level.of(level), name, text, null, List.of());
        }

        private static String localize(ResourceBundle bundle, String key) {
            if (bundle == null || key == null) {
                return key;
            }
            try {
                return bundle.getString(key);
            } catch (MissingResourceException e) {
                return key;
            }
        }
    }
}
