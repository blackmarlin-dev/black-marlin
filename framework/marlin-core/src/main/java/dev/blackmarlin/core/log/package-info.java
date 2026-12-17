/**
 * Events core logs as objects instead of strings, so a logging backend can lay them out. Core
 * logs through {@link java.lang.System.Logger}; marlin-logging renders these events in colour,
 * and any other backend prints their {@code toString()}.
 */
package dev.blackmarlin.core.log;
