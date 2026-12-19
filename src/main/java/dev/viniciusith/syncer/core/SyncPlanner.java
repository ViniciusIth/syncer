package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Computes a deterministic {@link SyncPlan} from a manifest and the current client
 * directories. Planning is read-only: it never modifies any file.
 */
public final class SyncPlanner {
    private static final Comparator<String> FILE_NAME_ORDER =
            Comparator.comparing((String name) -> name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Comparator.naturalOrder());

    private SyncPlanner() {
    }

    public static SyncPlan plan(SyncManifest manifest, Path localModsDir, Path localConfigDir,
                                InstallState previousState) throws IOException {
        Validation.requireNonNull(manifest, "manifest");
        Validation.requireNonNull(localModsDir, "localModsDir");
        Validation.requireNonNull(localConfigDir, "localConfigDir");
        Validation.requireNonNull(previousState, "previousState");
        if (!previousState.serverId().equals(manifest.serverId())) {
            throw new IllegalArgumentException(
                    "Previous state belongs to server " + previousState.serverId()
                            + ", not " + manifest.serverId());
        }

        for (ModEntry mod : manifest.mods()) {
            if (SyncTargets.isSyncerIdentity(mod.fileName(), mod.modIds())) {
                throw new IllegalArgumentException("Manifest must not include Syncer itself: " + mod.fileName());
            }
        }

        List<LocalJar> localJars = scanLocalJars(localModsDir);
        Map<String, PlannedAction> actions = new TreeMap<>();
        Set<String> manifestTargets = new HashSet<>();
        Set<String> manifestModFileNames = new HashSet<>();
        for (ModEntry mod : manifest.mods()) {
            manifestModFileNames.add(mod.fileName());
        }

        for (ModEntry mod : manifest.mods()) {
            String targetPath = SyncTargets.modTarget(mod.fileName());
            manifestTargets.add(targetPath);

            LocalJar sameName = null;
            for (LocalJar local : localJars) {
                if (local.fileName().equals(mod.fileName())) {
                    sameName = local;
                    break;
                }
            }

            if (sameName != null && sameName.sha256().equals(mod.sha256())) {
                // Up-to-date; any conflicting extra local jars are handled below.
            } else if (sameName != null) {
                if (sameName.syncer()) {
                    throw new IllegalArgumentException("Refusing to replace Syncer jar: " + sameName.fileName());
                }
                actions.put(targetPath, new PlannedAction(
                        FileKind.MOD, ActionType.REPLACE, targetPath,
                        mod.sha256(), mod.size(), mod.displayName()));
            } else {
                actions.put(targetPath, new PlannedAction(
                        FileKind.MOD, ActionType.INSTALL, targetPath,
                        mod.sha256(), mod.size(), mod.displayName()));
            }

            // Remove every other local jar whose modIds overlap this manifest mod.
            for (LocalJar local : localJars) {
                if (local.fileName().equals(mod.fileName())) {
                    continue;
                }
                if (manifestModFileNames.contains(local.fileName())) {
                    // Another manifest entry owns this local file name.
                    continue;
                }
                if (local.syncer()) {
                    continue;
                }
                if (!SyncTargets.overlapsModIds(local.modIds(), mod.modIds())) {
                    continue;
                }
                String removeTarget;
                try {
                    removeTarget = SyncTargets.modTarget(local.fileName());
                } catch (IllegalArgumentException e) {
                    continue;
                }
                actions.putIfAbsent(removeTarget, new PlannedAction(
                        FileKind.MOD, ActionType.REMOVE, removeTarget,
                        null, 0, local.fileName()));
            }
        }

        for (ConfigEntry config : manifest.configs()) {
            SyncPaths.validateRelativePath(config.path());
            if (SyncPaths.isProtectedConfigPath(config.path())) {
                throw new IllegalArgumentException("Protected config path must not be synced: " + config.path());
            }
            String targetPath = SyncTargets.configTarget(config.path());
            manifestTargets.add(targetPath);
            Path local = SyncPaths.resolveUnder(localConfigDir, config.path());
            if (Files.exists(local, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(local) || !Files.isRegularFile(local)) {
                    throw new IOException("Local config path is not a regular file: " + config.path());
                }
                String localSha = Hashing.sha256Hex(local);
                if (!localSha.equals(config.sha256())) {
                    actions.put(targetPath, new PlannedAction(
                            FileKind.CONFIG, ActionType.REPLACE, targetPath,
                            config.sha256(), config.size(), config.path()));
                }
            } else {
                actions.put(targetPath, new PlannedAction(
                        FileKind.CONFIG, ActionType.INSTALL, targetPath,
                        config.sha256(), config.size(), config.path()));
            }
        }

        // Handle previously installed targets that are no longer in the manifest.
        for (Map.Entry<String, String> entry : previousState.files().entrySet()) {
            String targetPath = entry.getKey();
            if (manifestTargets.contains(targetPath)) {
                continue;
            }
            String previousSha = entry.getValue();
            FileKind kind = kindOf(targetPath);
            String relative = SyncTargets.relativePath(kind, targetPath);
            Path root = kind == FileKind.MOD ? localModsDir : localConfigDir;
            Path local;
            try {
                local = SyncPaths.resolveUnder(root, relative);
            } catch (IllegalArgumentException e) {
                // Unsafe or linked path: leave it untouched.
                continue;
            }
            if (!Files.exists(local, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (Files.isSymbolicLink(local) || !Files.isRegularFile(local)) {
                continue;
            }
            if (kind == FileKind.MOD && isSyncerJarFile(local, relative)) {
                continue;
            }
            String currentSha = Hashing.sha256Hex(local);
            if (!currentSha.equals(previousSha)) {
                // User modified the file: leave it in place and stop managing it.
                continue;
            }
            actions.putIfAbsent(targetPath, new PlannedAction(
                    kind, ActionType.REMOVE, targetPath,
                    null, 0, local.getFileName().toString()));
        }

        List<PlannedAction> sorted = new ArrayList<>(actions.values());
        sorted.sort(Comparator.comparing(PlannedAction::targetPath));
        long totalBytes = 0;
        int downloads = 0;
        int removes = 0;
        for (PlannedAction action : sorted) {
            if (action.type() == ActionType.REMOVE) {
                removes++;
            } else {
                downloads++;
                totalBytes += action.size();
            }
        }
        return new SyncPlan(manifest, sorted, totalBytes, downloads, removes);
    }

    private static List<LocalJar> scanLocalJars(Path localModsDir) throws IOException {
        List<LocalJar> result = new ArrayList<>();
        if (!Files.isDirectory(localModsDir) || Files.isSymbolicLink(localModsDir)) {
            return result;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(localModsDir)) {
            for (Path entry : stream) {
                if (Files.isSymbolicLink(entry)) {
                    continue;
                }
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String fileName = entry.getFileName().toString();
                if (!fileName.endsWith(".jar")) {
                    continue;
                }
                Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(entry);
                List<String> modIds = metadata.map(ModJarMetadata::modIds).orElse(List.of());
                boolean syncer = SyncTargets.isSyncerJar(fileName, metadata);
                result.add(new LocalJar(entry, fileName, modIds, syncer));
            }
        }
        result.sort(Comparator.comparing(LocalJar::fileName, FILE_NAME_ORDER));
        return result;
    }

    private static boolean isSyncerJarFile(Path file, String fileName) {
        Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(file);
        return SyncTargets.isSyncerJar(fileName, metadata);
    }

    private static FileKind kindOf(String targetPath) {
        if (targetPath.startsWith(SyncTargets.MODS_PREFIX)) {
            return FileKind.MOD;
        }
        if (targetPath.startsWith(SyncTargets.CONFIG_PREFIX)) {
            return FileKind.CONFIG;
        }
        throw new IllegalArgumentException("Target path must be under mods/ or config/: " + targetPath);
    }

    private static final class LocalJar {
        private final Path path;
        private final String fileName;
        private final List<String> modIds;
        private final boolean syncer;
        private String sha256;

        private LocalJar(Path path, String fileName, List<String> modIds, boolean syncer) {
            this.path = path;
            this.fileName = fileName;
            this.modIds = modIds;
            this.syncer = syncer;
        }

        String fileName() {
            return fileName;
        }

        List<String> modIds() {
            return modIds;
        }

        boolean syncer() {
            return syncer;
        }

        String sha256() throws IOException {
            if (sha256 == null) {
                sha256 = Hashing.sha256Hex(path);
            }
            return sha256;
        }
    }
}
