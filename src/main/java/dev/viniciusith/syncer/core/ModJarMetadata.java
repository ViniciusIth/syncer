package dev.viniciusith.syncer.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Metadata read from a mod jar's {@code META-INF/neoforge.mods.toml} (or legacy
 * {@code META-INF/mods.toml}) without loading any jar code.
 */
public record ModJarMetadata(List<String> modIds, String displayName, String version) {
    public ModJarMetadata {
        Validation.requireNonNull(modIds, "modIds");
        if (modIds.isEmpty()) {
            throw new IllegalArgumentException("modIds must not be empty");
        }
        List<String> ids = new ArrayList<>(modIds.size());
        for (String modId : modIds) {
            Validation.requireNonBlank(modId, "modId");
            ids.add(modId);
        }
        modIds = List.copyOf(ids);
        if (displayName == null || displayName.isBlank()) {
            displayName = modIds.get(0);
        }
        if (version == null) {
            version = "";
        }
    }
}
