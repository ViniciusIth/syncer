package dev.viniciusith.syncer.core;

import java.nio.file.Path;

/**
 * Result of applying a {@link SyncPlan}.
 */
public record InstallOutcome(InstallState state, Path backupDir, SyncPlan plan) {
    public InstallOutcome {
        Validation.requireNonNull(state, "state");
        Validation.requireNonNull(plan, "plan");
        if (backupDir == null && !plan.isEmpty()) {
            throw new IllegalArgumentException("backupDir must not be null for a non-empty plan");
        }
    }
}
