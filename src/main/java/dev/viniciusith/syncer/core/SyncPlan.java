package dev.viniciusith.syncer.core;

import java.util.List;

/**
 * Deterministic list of actions required to reconcile local files with a manifest.
 */
public record SyncPlan(
        SyncManifest manifest,
        List<PlannedAction> actions,
        long totalDownloadBytes,
        int downloadCount,
        int removeCount
) {
    public SyncPlan {
        Validation.requireNonNull(manifest, "manifest");
        Validation.requireNonNull(actions, "actions");
        for (PlannedAction action : actions) {
            Validation.requireNonNull(action, "actions entry");
        }
        actions = List.copyOf(actions);
    }

    public boolean isEmpty() {
        return actions.isEmpty();
    }

    public boolean requiresRestart() {
        return !isEmpty();
    }
}
