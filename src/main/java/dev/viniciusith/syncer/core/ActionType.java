package dev.viniciusith.syncer.core;

/**
 * The kind of filesystem change a {@link PlannedAction} performs.
 */
public enum ActionType {
    INSTALL,
    REPLACE,
    REMOVE
}
