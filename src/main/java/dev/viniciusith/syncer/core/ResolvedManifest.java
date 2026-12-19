package dev.viniciusith.syncer.core;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * A manifest plus the local file paths that back each content SHA-256.
 */
public record ResolvedManifest(SyncManifest manifest, Map<String, Path> filesBySha256) {
    public ResolvedManifest {
        Validation.requireNonNull(manifest, "manifest");
        Validation.requireNonNull(filesBySha256, "filesBySha256");
        Map<String, Path> validated = new TreeMap<>();
        for (Map.Entry<String, Path> entry : filesBySha256.entrySet()) {
            String sha256 = entry.getKey();
            Validation.requireSha256(sha256, "filesBySha256 key");
            Path path = entry.getValue();
            if (path == null) {
                throw new IllegalArgumentException("filesBySha256." + sha256 + " path must not be null");
            }
            if (!path.isAbsolute()) {
                throw new IllegalArgumentException("filesBySha256." + sha256 + " path must be absolute: " + path);
            }
            if (!path.equals(path.normalize())) {
                throw new IllegalArgumentException(
                        "filesBySha256." + sha256 + " path must be normalized: " + path);
            }
            validated.put(sha256, path);
        }
        filesBySha256 = Collections.unmodifiableMap(new LinkedHashMap<>(validated));
    }
}
