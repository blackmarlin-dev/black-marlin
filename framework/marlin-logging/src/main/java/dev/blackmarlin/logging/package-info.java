/**
 * Readable console logs. Write logs with SLF4J ({@code LoggerFactory.getLogger(MyService.class)});
 * this module is the SLF4J backend, and it also takes over {@link java.lang.System.Logger} and
 * java.util.logging, so the framework, the JDK and libraries all print one format.
 *
 * <p>Settings, from application.yml or as environment variables:
 * <ul>
 *   <li>{@code marlin.log.level}: trace, debug, info (default), warn, error or off</li>
 *   <li>{@code marlin.log.levels.<logger prefix>}: a level for some loggers, for example
 *       {@code marlin.log.levels.com.zaxxer.hikari: warn}</li>
 *   <li>{@code marlin.log.color}: auto (default: colour on a terminal, honouring
 *       {@code NO_COLOR} and {@code FORCE_COLOR}), always or never</li>
 *   <li>{@code marlin.log.frames}: yours (default: library stack frames folded) or all</li>
 * </ul>
 */
package dev.blackmarlin.logging;
