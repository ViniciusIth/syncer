package dev.viniciusith.syncer.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One mod jar advertised in the sync manifest.
 */
public record ModEntry(
        String fileName,
        List<String> modIds,
        String displayName,
        String version,
        String sha256,
        long size,
        boolean clientOnly
) {
    public ModEntry {
        SyncPaths.validateJarFileName(fileName);
        Validation.requireNonNull(modIds, "modIds");
        if (modIds.isEmpty()) {
            throw new IllegalArgumentException("modIds must not be empty for " + fileName);
        }
        List<String> ids = new ArrayList<>(modIds.size());
        for (String modId : modIds) {
            Validation.requireNonBlank(modId, "modId");
            ids.add(modId);
        }
        modIds = List.copyOf(ids);
        Validation.requireNonBlank(displayName, "displayName");
        Validation.requireNonNull(version, "version");
        Validation.requireSha256(sha256, "sha256");
        Validation.requireSize(size, SyncProtocol.MAX_MOD_JAR_BYTES, "size");
    }

    public String toJson() {
        return SyncJson.stringify(toJsonObject());
    }

    Map<String, Object> toJsonObject() {
        return SyncJson.object(
                "fileName", fileName,
                "modIds", modIds,
                "displayName", displayName,
                "version", version,
                "sha256", sha256,
                "size", size,
                "clientOnly", clientOnly);
    }

    public static ModEntry fromJson(String json) {
        Map<String, Object> object = SyncJson.asObject(SyncJson.parse(json), "ModEntry");
        return fromJsonObject(object);
    }

    static ModEntry fromJsonObject(Map<String, Object> object) {
        String fileName = SyncJson.requiredString(object, "fileName", "ModEntry");
        List<Object> rawIds = SyncJson.requiredArray(object, "modIds", "ModEntry");
        List<String> modIds = new ArrayList<>(rawIds.size());
        for (int i = 0; i < rawIds.size(); i++) {
            modIds.add(SyncJson.asString(rawIds.get(i), "ModEntry.modIds[" + i + "]"));
        }
        String displayName = SyncJson.requiredString(object, "displayName", "ModEntry");
        String version = SyncJson.requiredString(object, "version", "ModEntry");
        String sha256 = SyncJson.requiredString(object, "sha256", "ModEntry");
        long size = SyncJson.requiredLong(object, "size", "ModEntry");
        boolean clientOnly = SyncJson.requiredBoolean(object, "clientOnly", "ModEntry");
        return new ModEntry(fileName, modIds, displayName, version, sha256, size, clientOnly);
    }
}
