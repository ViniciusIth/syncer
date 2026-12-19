package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Applies a {@link SyncPlan}: stages and verifies downloads, backs up existing
 * files, moves files into place with rollback on failure, and persists state.
 */
public final class SyncInstaller {
    private static final System.Logger LOG = System.getLogger(SyncInstaller.class.getName());
    private static final int MAX_BACKUPS = 10;
    private static final DateTimeFormatter BACKUP_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    /** Alias for {@link dev.viniciusith.syncer.core.FileDownloader}. */
    @FunctionalInterface
    public interface FileDownloader extends dev.viniciusith.syncer.core.FileDownloader {
    }

    /** Alias for {@link dev.viniciusith.syncer.core.ProgressListener}. */
    public interface ProgressListener extends dev.viniciusith.syncer.core.ProgressListener {
        ProgressListener NOOP = new ProgressListener() {
        };
    }

    private final Path localModsDir;
    private final Path localConfigDir;
    private final Path syncerDataDir;
    private final InstallStateStore stateStore;

    public SyncInstaller(Path localModsDir, Path localConfigDir, Path syncerDataDir,
                         InstallStateStore stateStore) {
        Validation.requireNonNull(localModsDir, "localModsDir");
        Validation.requireNonNull(localConfigDir, "localConfigDir");
        Validation.requireNonNull(syncerDataDir, "syncerDataDir");
        Validation.requireNonNull(stateStore, "stateStore");
        this.localModsDir = localModsDir.toAbsolutePath().normalize();
        this.localConfigDir = localConfigDir.toAbsolutePath().normalize();
        this.syncerDataDir = syncerDataDir.toAbsolutePath().normalize();
        this.stateStore = stateStore;
    }

    public synchronized InstallOutcome apply(SyncManifest manifest, SyncPlan plan, InstallState previousState,
                                             dev.viniciusith.syncer.core.FileDownloader downloader,
                                             dev.viniciusith.syncer.core.ProgressListener listener) throws IOException {
        Validation.requireNonNull(manifest, "manifest");
        Validation.requireNonNull(plan, "plan");
        Validation.requireNonNull(previousState, "previousState");
        Validation.requireNonNull(downloader, "downloader");
        if (listener == null) {
            listener = dev.viniciusith.syncer.core.ProgressListener.NOOP;
        }
        if (!plan.manifest().equals(manifest)) {
            throw new IllegalArgumentException("Plan does not match the supplied manifest");
        }
        String serverId = SyncPaths.validateServerId(manifest.serverId());
        if (!previousState.serverId().equals(serverId)) {
            throw new IllegalArgumentException(
                    "Previous state belongs to server " + previousState.serverId() + ", not " + serverId);
        }
        for (ModEntry mod : manifest.mods()) {
            if (SyncTargets.isSyncerIdentity(mod.fileName(), mod.modIds())) {
                throw new IOException("Manifest must not include Syncer itself: " + mod.fileName());
            }
        }

        Map<String, ManifestFile> manifestFiles = new HashMap<>();
        for (ModEntry mod : manifest.mods()) {
            String target = SyncTargets.modTarget(mod.fileName());
            manifestFiles.put(target, new ManifestFile(FileKind.MOD, mod.sha256(), mod.size()));
        }
        for (ConfigEntry config : manifest.configs()) {
            if (SyncPaths.isProtectedConfigPath(config.path())) {
                throw new IOException("Protected config path must not be synced: " + config.path());
            }
            String target = SyncTargets.configTarget(config.path());
            manifestFiles.put(target, new ManifestFile(FileKind.CONFIG, config.sha256(), config.size()));
        }

        Set<String> seenTargets = new HashSet<>();
        for (PlannedAction action : plan.actions()) {
            if (action == null) {
                throw new IOException("Sync plan contains a null action");
            }
            if (!seenTargets.add(action.targetPath())) {
                throw new IOException("Sync plan contains duplicate target: " + action.targetPath());
            }
            try {
                SyncTargets.validateTargetPath(action.kind(), action.targetPath());
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid action target path: " + action.targetPath(), e);
            }
            if (action.type() == ActionType.REMOVE) {
                continue;
            }
            ManifestFile expected = manifestFiles.get(action.targetPath());
            if (expected == null
                    || expected.kind() != action.kind()
                    || !expected.sha256().equals(action.sourceSha256())
                    || expected.size() != action.size()) {
                throw new IOException("Plan action does not match manifest entry: " + action.targetPath());
            }
        }

        if (plan.isEmpty()) {
            return new InstallOutcome(previousState, null, plan);
        }

        // Resolve and validate every target before touching any files.
        Map<String, Path> targets = new HashMap<>();
        for (PlannedAction action : plan.actions()) {
            Path root = action.kind() == FileKind.MOD ? localModsDir : localConfigDir;
            if (Files.isSymbolicLink(root)) {
                throw new IOException("Refusing symbolic link directory: " + root);
            }
            String relative = SyncTargets.relativePath(action.kind(), action.targetPath());
            Path resolved;
            try {
                resolved = SyncPaths.resolveUnder(root, relative);
            } catch (IllegalArgumentException e) {
                throw new IOException("Unsafe target path: " + action.targetPath(), e);
            }
            if (Files.isSymbolicLink(resolved)) {
                throw new IOException("Refusing symbolic link target: " + resolved);
            }
            targets.put(action.targetPath(), resolved);
        }

        Path stagingRoot = syncerDataDir.resolve("staging").resolve(serverId).normalize();
        if (!stagingRoot.startsWith(syncerDataDir)) {
            throw new IOException("Staging path escapes data directory: " + stagingRoot);
        }
        verifyDataDirectoryChain(stagingRoot, "staging");
        deleteRecursively(stagingRoot);

        List<PlannedAction> downloads = new ArrayList<>();
        for (PlannedAction action : plan.actions()) {
            if (action.type() != ActionType.REMOVE) {
                downloads.add(action);
            }
        }

        Map<String, Path> stagedByTarget = new HashMap<>();
        int completedDownloads = 0;
        try {
            for (PlannedAction action : downloads) {
                Path staged;
                try {
                    staged = SyncPaths.resolveUnder(stagingRoot, action.targetPath());
                } catch (IllegalArgumentException e) {
                    throw new IOException("Unsafe staging path for " + action.targetPath(), e);
                }
                Path parent = staged.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (Files.isSymbolicLink(parent)) {
                    throw new IOException("Refusing symbolic link in staging path: " + parent);
                }
                downloader.download(action.sourceSha256(), action.size(), staged);
                if (Files.isSymbolicLink(staged)
                        || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Downloaded file is not a regular file: " + action.targetPath());
                }
                long actualSize = Files.size(staged);
                if (actualSize != action.size()) {
                    throw new IOException("Downloaded size mismatch for " + action.targetPath()
                            + ": expected " + action.size() + " but got " + actualSize);
                }
                String actualSha = Hashing.sha256Hex(staged);
                if (!actualSha.equals(action.sourceSha256())) {
                    throw new IOException("Downloaded SHA-256 mismatch for " + action.targetPath());
                }
                stagedByTarget.put(action.targetPath(), staged);
                completedDownloads++;
                listener.onDownload(completedDownloads, downloads.size(), action.targetPath());
            }
        } catch (Exception e) {
            deleteRecursivelyQuiet(stagingRoot);
            if (e instanceof IOException io) {
                throw io;
            }
            throw new IOException("Failed to stage downloads", e);
        }

        Path backupsRoot = syncerDataDir.resolve("backups").resolve(serverId).normalize();
        if (!backupsRoot.startsWith(syncerDataDir)) {
            deleteRecursivelyQuiet(stagingRoot);
            throw new IOException("Backup path escapes data directory: " + backupsRoot);
        }
        Path backupDir;
        try {
            verifyDataDirectoryChain(backupsRoot, "backup");
            backupDir = createUniqueBackupDir(backupsRoot);
        } catch (IOException e) {
            deleteRecursivelyQuiet(stagingRoot);
            throw e;
        }

        List<PlannedAction> applyOrder = new ArrayList<>(plan.actions().size());
        for (PlannedAction action : plan.actions()) {
            if (action.type() == ActionType.REMOVE) {
                applyOrder.add(action);
            }
        }
        for (PlannedAction action : plan.actions()) {
            if (action.type() != ActionType.REMOVE) {
                applyOrder.add(action);
            }
        }

        List<Path> placed = new ArrayList<>();
        List<BackupMove> moved = new ArrayList<>();
        int applied = 0;
        try {
            for (PlannedAction action : applyOrder) {
                Path target = targets.get(action.targetPath());
                Path backupPath;
                try {
                    backupPath = SyncPaths.resolveUnder(backupDir, action.targetPath());
                } catch (IllegalArgumentException e) {
                    throw new IOException("Unsafe backup path for " + action.targetPath(), e);
                }
                boolean exists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
                if (exists) {
                    if (Files.isSymbolicLink(target)) {
                        throw new IOException("Refusing symbolic link target: " + target);
                    }
                    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Target exists and is not a regular file: " + target);
                    }
                    if (action.kind() == FileKind.MOD) {
                        ensureNotSyncerJar(target, action.targetPath());
                    }
                }

                if (action.type() == ActionType.REMOVE) {
                    if (exists) {
                        moveFile(target, backupPath);
                        moved.add(new BackupMove(backupPath, target));
                    }
                } else {
                    Path staged = stagedByTarget.get(action.targetPath());
                    if (staged == null
                            || Files.isSymbolicLink(staged)
                            || !Files.isRegularFile(staged, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("Staged file is missing for " + action.targetPath());
                    }
                    if (exists) {
                        moveFile(target, backupPath);
                        moved.add(new BackupMove(backupPath, target));
                    }
                    Path parent = target.getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    placed.add(target);
                    moveFile(staged, target);
                }
                applied++;
                listener.onApply(applied, applyOrder.size(), action.targetPath());
            }
        } catch (Exception e) {
            boolean rollbackComplete = rollback(placed, moved);
            if (!rollbackComplete) {
                LOG.log(System.Logger.Level.WARNING,
                        "Rollback incomplete during apply; preserved backup directory: " + backupDir);
            }
            deleteRecursivelyQuiet(stagingRoot);
            if (e instanceof IOException io) {
                if (!rollbackComplete) {
                    throw new IOException(io.getMessage()
                            + " (rollback incomplete; backups preserved at " + backupDir + ")", io);
                }
                throw io;
            }
            if (!rollbackComplete) {
                throw new IOException("Failed to apply sync plan (rollback incomplete; backups preserved at "
                        + backupDir + ")", e);
            }
            throw new IOException("Failed to apply sync plan", e);
        }

        deleteRecursivelyQuiet(stagingRoot);

        Map<String, String> newFiles = new TreeMap<>();
        for (ModEntry mod : manifest.mods()) {
            newFiles.put(SyncTargets.modTarget(mod.fileName()), mod.sha256());
        }
        for (ConfigEntry config : manifest.configs()) {
            newFiles.put(SyncTargets.configTarget(config.path()), config.sha256());
        }
        InstallState newState = new InstallState(
                InstallState.FILE_VERSION, manifest.serverId(), manifest.revision(), newFiles);
        try {
            stateStore.save(newState);
        } catch (Exception e) {
            boolean rollbackComplete = rollback(placed, moved);
            if (rollbackComplete) {
                deleteRecursivelyQuiet(backupDir);
            } else {
                LOG.log(System.Logger.Level.WARNING,
                        "Rollback incomplete during state save; preserved backup directory: " + backupDir);
            }
            deleteRecursivelyQuiet(stagingRoot);
            if (e instanceof IOException io) {
                if (!rollbackComplete) {
                    throw new IOException(io.getMessage()
                            + " (rollback incomplete; backups preserved at " + backupDir + ")", io);
                }
                throw io;
            }
            if (!rollbackComplete) {
                throw new IOException("Failed to persist install state (rollback incomplete; backups preserved at "
                        + backupDir + ")", e);
            }
            throw new IOException("Failed to persist install state", e);
        }
        pruneBackups(backupsRoot);
        return new InstallOutcome(newState, backupDir, plan);
    }

    private void verifyDataDirectoryChain(Path target, String label) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        if (!normalized.startsWith(syncerDataDir)) {
            throw new IOException(label + " path escapes data directory: " + normalized);
        }
        checkExistingDirectory(syncerDataDir, label);
        Path relative = syncerDataDir.relativize(normalized);
        Path current = syncerDataDir;
        for (Path part : relative) {
            current = current.resolve(part);
            checkExistingDirectory(current, label);
        }
    }

    private static void checkExistingDirectory(Path path, String label) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(path)) {
            throw new IOException("Refusing symbolic link in " + label + " path: " + path);
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Refusing non-directory in " + label + " path: " + path);
        }
    }

    private static void ensureNotSyncerJar(Path existingTarget, String targetPath) throws IOException {
        String fileName = targetPath.substring(targetPath.lastIndexOf('/') + 1);
        Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(existingTarget);
        if (SyncTargets.isSyncerJar(fileName, metadata)) {
            if (metadata.isPresent()) {
                throw new IOException("Refusing to modify jar containing Syncer mod id: " + fileName);
            }
            throw new IOException("Refusing to modify Syncer jar: " + fileName);
        }
    }

    private static Path createUniqueBackupDir(Path backupsRoot) throws IOException {
        Files.createDirectories(backupsRoot);
        String base = BACKUP_TIMESTAMP.format(Instant.now());
        Path candidate = backupsRoot.resolve(base).normalize();
        int suffix = 1;
        while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            candidate = backupsRoot.resolve(base + "-" + suffix).normalize();
            suffix++;
        }
        if (!backupsRoot.equals(candidate.getParent())) {
            throw new IOException("Backup directory escapes backup root: " + candidate);
        }
        Files.createDirectory(candidate);
        return candidate;
    }

    private static void moveFile(Path source, Path destination) throws IOException {
        Path parent = destination.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (AtomicMoveNotSupportedException | UnsupportedOperationException e) {
            // Fall through to non-atomic move.
        } catch (IOException atomicFailure) {
            try {
                Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException moveFailure) {
                moveFailure.addSuppressed(atomicFailure);
                copyAndDelete(source, destination, moveFailure);
                return;
            }
        }
        try {
            Files.move(source, destination, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveFailure) {
            copyAndDelete(source, destination, moveFailure);
        }
    }

    private static void copyAndDelete(Path source, Path destination, IOException previousFailure)
            throws IOException {
        try {
            Files.copy(source, destination, StandardCopyOption.REPLACE_EXISTING);
            Files.delete(source);
        } catch (IOException copyFailure) {
            copyFailure.addSuppressed(previousFailure);
            throw copyFailure;
        }
    }

    private static boolean rollback(List<Path> placed, List<BackupMove> moved) {
        boolean complete = true;
        for (int i = placed.size() - 1; i >= 0; i--) {
            Path path = placed.get(i);
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                complete = false;
                LOG.log(System.Logger.Level.WARNING, "Rollback could not delete " + path + ": " + e.getMessage());
            }
        }
        for (int i = moved.size() - 1; i >= 0; i--) {
            BackupMove move = moved.get(i);
            try {
                if (!Files.exists(move.backup(), LinkOption.NOFOLLOW_LINKS)) {
                    complete = false;
                    LOG.log(System.Logger.Level.WARNING,
                            "Rollback backup is missing for " + move.original() + ": " + move.backup());
                    continue;
                }
                moveFile(move.backup(), move.original());
            } catch (IOException e) {
                complete = false;
                LOG.log(System.Logger.Level.WARNING,
                        "Rollback could not restore " + move.original() + ": " + e.getMessage());
            }
        }
        return complete;
    }

    private static void pruneBackups(Path backupsRoot) {
        if (!Files.isDirectory(backupsRoot) || Files.isSymbolicLink(backupsRoot)) {
            return;
        }
        List<Path> dirs = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(backupsRoot)) {
            for (Path path : stream) {
                if (Files.isSymbolicLink(path)) {
                    continue;
                }
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    dirs.add(path);
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not list backups in " + backupsRoot + ": " + e.getMessage());
            return;
        }
        dirs.sort(Comparator.comparing((Path p) -> p.getFileName().toString()).reversed());
        for (int i = MAX_BACKUPS; i < dirs.size(); i++) {
            deleteRecursivelyQuiet(dirs.get(i));
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteRecursivelyQuiet(Path root) {
        try {
            deleteRecursively(root);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "Could not delete staging directory " + root + ": " + e.getMessage());
        }
    }

    private record ManifestFile(FileKind kind, String sha256, long size) {
    }

    private record BackupMove(Path backup, Path original) {
    }
}
