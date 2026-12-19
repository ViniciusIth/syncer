package dev.viniciusith.syncer.core;

import java.util.List;
import java.util.Optional;

/**
 * Helpers for client-relative target paths ({@code mods/...} and {@code config/...})
 * and for recognizing Syncer's own jar.
 */
public final class SyncTargets {
    static final String MODS_PREFIX = "mods/";
    static final String CONFIG_PREFIX = "config/";

    private SyncTargets() {
    }

    static String modTarget(String fileName) {
        SyncPaths.validateJarFileName(fileName);
        return MODS_PREFIX + fileName;
    }

    static String configTarget(String relativePath) {
        SyncPaths.validateRelativePath(relativePath);
        if (SyncPaths.isProtectedConfigPath(relativePath)) {
            throw new IllegalArgumentException("Protected config path must not be synced: " + relativePath);
        }
        return CONFIG_PREFIX + relativePath;
    }

    static void validateTargetPath(FileKind kind, String targetPath) {
        if (kind == null) {
            throw new IllegalArgumentException("kind must not be null");
        }
        if (targetPath == null) {
            throw new IllegalArgumentException("targetPath must not be null");
        }
        switch (kind) {
            case MOD -> {
                if (!targetPath.startsWith(MODS_PREFIX)) {
                    throw new IllegalArgumentException("Mod target path must be under mods/: " + targetPath);
                }
                SyncPaths.validateJarFileName(targetPath.substring(MODS_PREFIX.length()));
            }
            case CONFIG -> {
                if (!targetPath.startsWith(CONFIG_PREFIX)) {
                    throw new IllegalArgumentException("Config target path must be under config/: " + targetPath);
                }
                String relative = targetPath.substring(CONFIG_PREFIX.length());
                SyncPaths.validateRelativePath(relative);
                if (SyncPaths.isProtectedConfigPath(relative)) {
                    throw new IllegalArgumentException("Protected config target must not be synced: " + targetPath);
                }
            }
        }
    }

    /** Extracts the path relative to the mods/config root from a validated target path. */
    static String relativePath(FileKind kind, String targetPath) {
        validateTargetPath(kind, targetPath);
        return kind == FileKind.MOD
                ? targetPath.substring(MODS_PREFIX.length())
                : targetPath.substring(CONFIG_PREFIX.length());
    }

    /**
     * Returns true only for Syncer's actual artifact file name pattern:
     * {@code syncer.jar} or {@code syncer-<digit...>.jar}. Arbitrary names such
     * as {@code syncer-addon.jar} are not treated as Syncer.
     */
    public static boolean isSyncerJarName(String fileName) {
        if (fileName == null) {
            return false;
        }
        String lower = fileName.toLowerCase(java.util.Locale.ROOT);
        if (lower.equals("syncer.jar")) {
            return true;
        }
        String prefix = "syncer-";
        if (!lower.startsWith(prefix) || !lower.endsWith(".jar")
                || lower.length() <= prefix.length() + ".jar".length()) {
            return false;
        }
        char first = lower.charAt(prefix.length());
        return first >= '0' && first <= '9';
    }

    public static boolean hasSyncerModId(List<String> modIds) {
        if (modIds == null) {
            return false;
        }
        for (String modId : modIds) {
            if (modId != null && modId.equalsIgnoreCase(SyncProtocol.MOD_ID)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Identifies Syncer primarily by parsed mod id. The tight artifact file name
     * fallback is used only when no parsed mod metadata is available.
     */
    public static boolean isSyncerIdentity(String fileName, List<String> modIds) {
        if (modIds != null && !modIds.isEmpty()) {
            return hasSyncerModId(modIds);
        }
        return isSyncerJarName(fileName);
    }

    static boolean isSyncerJar(String fileName, Optional<ModJarMetadata> metadata) {
        if (metadata != null && metadata.isPresent()) {
            return isSyncerIdentity(fileName, metadata.get().modIds());
        }
        return isSyncerIdentity(fileName, null);
    }

    static boolean overlapsModIds(List<String> left, List<String> right) {
        if (left == null || right == null || left.isEmpty() || right.isEmpty()) {
            return false;
        }
        for (String a : left) {
            for (String b : right) {
                if (a.equalsIgnoreCase(b)) {
                    return true;
                }
            }
        }
        return false;
    }
}
