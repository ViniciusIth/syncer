package dev.viniciusith.syncer.core;

import java.util.Map;

/**
 * One config file advertised in the sync manifest.
 */
public record ConfigEntry(String path, String sha256, long size) {
    public ConfigEntry {
        SyncPaths.validateRelativePath(path);
        if (SyncPaths.isProtectedConfigPath(path)) {
            throw new IllegalArgumentException("Protected config path must not be synced: " + path);
        }
        Validation.requireSha256(sha256, "sha256");
        Validation.requireSize(size, SyncProtocol.MAX_CONFIG_BYTES, "size");
    }

    public String toJson() {
        return SyncJson.stringify(toJsonObject());
    }

    Map<String, Object> toJsonObject() {
        return SyncJson.object(
                "path", path,
                "sha256", sha256,
                "size", size);
    }

    public static ConfigEntry fromJson(String json) {
        Map<String, Object> object = SyncJson.asObject(SyncJson.parse(json), "ConfigEntry");
        return fromJsonObject(object);
    }

    static ConfigEntry fromJsonObject(Map<String, Object> object) {
        String path = SyncJson.requiredString(object, "path", "ConfigEntry");
        String sha256 = SyncJson.requiredString(object, "sha256", "ConfigEntry");
        long size = SyncJson.requiredLong(object, "size", "ConfigEntry");
        return new ConfigEntry(path, sha256, size);
    }
}
