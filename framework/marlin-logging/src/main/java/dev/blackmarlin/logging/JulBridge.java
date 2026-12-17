package dev.blackmarlin.logging;

import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

/** A java.util.logging handler that hands records to {@link Logging}. */
final class JulBridge extends Handler {

    /** Only used for {@code formatMessage}, which fills in {@code {0}} parameters and bundles. */
    private static final SimpleFormatter MESSAGES = new SimpleFormatter();

    @Override
    public void publish(LogRecord record) {
        if (record == null) {
            return;
        }
        Level level = Level.of(record.getLevel());
        String logger = record.getLoggerName() == null ? "jul" : record.getLoggerName();
        if (level == Level.OFF || !Logging.settings().levelFor(logger).shows(level)) {
            return;
        }
        Logging.log(level, logger, MESSAGES.formatMessage(record), record.getThrown(), List.of());
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }
}
