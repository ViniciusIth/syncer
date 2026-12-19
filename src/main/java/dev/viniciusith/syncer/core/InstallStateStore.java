package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Persists one {@link InstallState} JSON file per server below a state directory.
 */
public final class InstallStateStore {
    private static final System.Logger LOG = System.getLogger(InstallStateStore.class.getName());

    private final Path stateDir;

    public InstallStateStore(Path stateDir) {
        if (stateDir == null) {
            throw new IllegalArgumentException("stateDir must not be null");
        }
        this.stateDir = stateDir.toAbsolutePath().normalize();
    }

    /**
     * Loads the state for {@code serverId}. Missing, unreadable or corrupt files
     * yield an empty state and a logged warning.
     */
    public synchronized InstallState load(String serverId) {
        SyncPaths.validateServerId(serverId);
        Path file = stateDir.resolve(serverId + ".json").normalize();
        if (!stateDir.equals(file.getParent())) {
            throw new IllegalStateException("Resolved state path escapes state directory: " + file);
        }
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return InstallState.empty(serverId);
        }
        try {
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Not a regular file");
            }
            String json = Files.readString(file, StandardCharsets.UTF_8);
            InstallState loaded = InstallState.fromJson(json);
            if (!loaded.serverId().equals(serverId)) {
                throw new IllegalArgumentException(
                        "State serverId " + loaded.serverId() + " does not match requested " + serverId);
            }
            return loaded;
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING,
                    "Could not read install state file " + file + "; starting with empty state: " + e.getMessage());
            return InstallState.empty(serverId);
        }
    }

    /**
     * Atomically writes the state as {@code <serverId>.json} in the state directory.
     */
    public synchronized void save(InstallState state) throws IOException {
        if (state == null) {
            throw new IllegalArgumentException("state must not be null");
        }
        String serverId = SyncPaths.validateServerId(state.serverId());
        Files.createDirectories(stateDir);
        Path target = stateDir.resolve(serverId + ".json").normalize();
        if (!stateDir.equals(target.getParent())) {
            throw new IOException("Resolved state path escapes state directory: " + target);
        }
        String json = state.toJson();
        Path temp = Files.createTempFile(stateDir, serverId + "-", ".tmp");
        boolean moved = false;
        try {
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // Best-effort cleanup of the temporary file.
                }
            }
        }
    }
}
