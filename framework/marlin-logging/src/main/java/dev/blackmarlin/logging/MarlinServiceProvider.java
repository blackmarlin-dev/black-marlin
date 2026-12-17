package dev.blackmarlin.logging;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.ILoggerFactory;
import org.slf4j.IMarkerFactory;
import org.slf4j.Marker;
import org.slf4j.event.KeyValuePair;
import org.slf4j.event.LoggingEvent;
import org.slf4j.helpers.BasicMDCAdapter;
import org.slf4j.helpers.BasicMarkerFactory;
import org.slf4j.helpers.LegacyAbstractLogger;
import org.slf4j.helpers.MessageFormatter;
import org.slf4j.spi.LoggingEventAware;
import org.slf4j.spi.MDCAdapter;
import org.slf4j.spi.SLF4JServiceProvider;

/**
 * Makes Marlin the SLF4J backend, so {@code LoggerFactory.getLogger(...)} in your code and in
 * libraries such as HikariCP and Flyway writes Marlin's console format. SLF4J finds it with
 * {@link java.util.ServiceLoader}; don't add Logback or another SLF4J backend next to it.
 */
public final class MarlinServiceProvider implements SLF4JServiceProvider {

    private ILoggerFactory loggerFactory;
    private IMarkerFactory markerFactory;
    private MDCAdapter mdcAdapter;

    /** Called by SLF4J through {@link java.util.ServiceLoader}. */
    public MarlinServiceProvider() {
    }

    @Override
    public ILoggerFactory getLoggerFactory() {
        return loggerFactory;
    }

    @Override
    public IMarkerFactory getMarkerFactory() {
        return markerFactory;
    }

    @Override
    public MDCAdapter getMDCAdapter() {
        return mdcAdapter;
    }

    @Override
    public String getRequestedApiVersion() {
        return "2.0.99";
    }

    @Override
    public void initialize() {
        Map<String, Slf4jLogger> loggers = new ConcurrentHashMap<>();
        loggerFactory = name -> loggers.computeIfAbsent(name, Slf4jLogger::new);
        markerFactory = new BasicMarkerFactory();
        mdcAdapter = new BasicMDCAdapter();
        Logging.bridgeJul();
    }

    /** One SLF4J logger. The fluent API's key-value pairs are shown after the message. */
    static final class Slf4jLogger extends LegacyAbstractLogger implements LoggingEventAware {

        private final transient LevelCache levels;

        Slf4jLogger(String name) {
            this.name = name;
            this.levels = new LevelCache(name);
        }

        @Override
        public boolean isTraceEnabled() {
            return levels.shows(Level.TRACE);
        }

        @Override
        public boolean isDebugEnabled() {
            return levels.shows(Level.DEBUG);
        }

        @Override
        public boolean isInfoEnabled() {
            return levels.shows(Level.INFO);
        }

        @Override
        public boolean isWarnEnabled() {
            return levels.shows(Level.WARN);
        }

        @Override
        public boolean isErrorEnabled() {
            return levels.shows(Level.ERROR);
        }

        @Override
        protected String getFullyQualifiedCallerName() {
            return null;
        }

        @Override
        protected void handleNormalizedLoggingCall(org.slf4j.event.Level level, Marker marker, String pattern,
                                                   Object[] arguments, Throwable throwable) {
            Logging.log(of(level), name, MessageFormatter.basicArrayFormat(pattern, arguments), throwable, List.of());
        }

        @Override
        public void log(LoggingEvent event) {
            Level level = of(event.getLevel());
            if (!levels.shows(level)) {
                return;
            }
            Object[] arguments = event.getArgumentArray();
            Throwable error = event.getThrowable();
            if (error == null) {
                error = MessageFormatter.getThrowableCandidate(arguments);
                if (error != null) {
                    arguments = MessageFormatter.trimmedCopy(arguments);
                }
            }
            List<Map.Entry<String, Object>> keyValues = new ArrayList<>();
            if (event.getKeyValuePairs() != null) {
                for (KeyValuePair pair : event.getKeyValuePairs()) {
                    keyValues.add(new AbstractMap.SimpleImmutableEntry<>(pair.key, pair.value));
                }
            }
            String message = MessageFormatter.basicArrayFormat(event.getMessage(), arguments);
            Logging.log(level, name, message, error, keyValues);
        }

        private static Level of(org.slf4j.event.Level level) {
            return switch (level) {
                case TRACE -> Level.TRACE;
                case DEBUG -> Level.DEBUG;
                case INFO -> Level.INFO;
                case WARN -> Level.WARN;
                case ERROR -> Level.ERROR;
            };
        }
    }
}
