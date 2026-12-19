package dev.viniciusith.syncer.core;

import java.util.List;

/**
 * Result of building a manifest, including non-fatal warnings about skipped entries.
 */
public record BuildResult(SyncManifest manifest, List<String> warnings) {
    public BuildResult {
        if (manifest == null) {
            throw new IllegalArgumentException("manifest must not be null");
        }
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
