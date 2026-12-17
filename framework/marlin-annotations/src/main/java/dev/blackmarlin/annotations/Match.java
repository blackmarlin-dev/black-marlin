package dev.blackmarlin.annotations;

/** Whether a caller needs any of the listed roles or permissions, or all of them. */
public enum Match {
    /** One of the names is enough. The default. */
    ANY,
    /** Every name is needed. */
    ALL
}
