package dev.viniciusith.syncer.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Tracks the files Syncer installed for one server, keyed by client-relative
 * target path ({@code mods/<file>.jar} or {@code config/<relative path>}).
 */
public record InstallState(int version, String serverId, String revision, Map<String, String> files) {
    public static final int FILE_VERSION = 1;

    public InstallState {
        if (version != FILE_VERSION) {
            throw new IllegalArgumentException("Unsupported install state version: " + version);
        }
        SyncPaths.validateServerId(serverId);
        Validation.requireNonNull(revision, "revision");
        Validation.requireNonNull(files, "files");
        Map<String, String> validated = new TreeMap<>();
        for (Map.Entry<String, String> entry : files.entrySet()) {
            String targetPath = entry.getKey();
            String sha256 = entry.getValue();
            FileKind kind = kindOfTarget(targetPath);
            SyncTargets.validateTargetPath(kind, targetPath);
            Validation.requireSha256(sha256, "files." + targetPath);
            validated.put(targetPath, sha256);
        }
        files = Collections.unmodifiableMap(new LinkedHashMap<>(validated));
    }

    public static InstallState empty(String serverId) {
        return new InstallState(FILE_VERSION, serverId, "", Map.of());
    }

    public String toJson() {
        return SyncJson.stringify(toJsonObject());
    }

    Map<String, Object> toJsonObject() {
        Map<String, Object> filesObject = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : files.entrySet()) {
            filesObject.put(entry.getKey(), entry.getValue());
        }
        return SyncJson.object(
                "version", version,
                "serverId", serverId,
                "revision", revision,
                "files", filesObject);
    }

    public static InstallState fromJson(String json) {
        if (json == null) {
            throw new IllegalArgumentException("InstallState JSON must not be null");
        }
        Map<String, Object> object = SyncJson.asObject(SyncJson.parse(json), "InstallState");
        int version = SyncJson.requiredInt(object, "version", "InstallState");
        String serverId = SyncJson.requiredString(object, "serverId", "InstallState");
        String revision = SyncJson.requiredString(object, "revision", "InstallState");
        Map<String, Object> filesObject = SyncJson.requiredObject(object, "files", "InstallState");
        Map<String, String> files = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : filesObject.entrySet()) {
            files.put(entry.getKey(), SyncJson.asString(entry.getValue(), "InstallState.files." + entry.getKey()));
        }
        return new InstallState(version, serverId, revision, files);
    }

    private static FileKind kindOfTarget(String targetPath) {
        if (targetPath == null) {
            throw new IllegalArgumentException("Target path must not be null");
        }
        if (targetPath.startsWith(SyncTargets.MODS_PREFIX)) {
            return FileKind.MOD;
        }
        if (targetPath.startsWith(SyncTargets.CONFIG_PREFIX)) {
            return FileKind.CONFIG;
        }
        throw new IllegalArgumentException("Target path must be under mods/ or config/: " + targetPath);
    }
}
