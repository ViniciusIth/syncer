package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;

/**
 * Persists sparse per-jar mode overrides in {@code syncer/selection.json}.
 */
public final class SelectionStore {
    public static final int FILE_VERSION = 1;

    private static final Logger LOGGER = Logger.getLogger(SelectionStore.class.getName());

    private final Path selectionFile;
    private final ModMode defaultMode;
    private Map<String, ModMode> modes = new TreeMap<>();

    public SelectionStore(Path selectionFile, ModMode defaultMode) {
        if (selectionFile == null) {
            throw new IllegalArgumentException("selectionFile must not be null");
        }
        if (defaultMode == null) {
            throw new IllegalArgumentException("defaultMode must not be null");
        }
        this.selectionFile = selectionFile.toAbsolutePath().normalize();
        this.defaultMode = defaultMode;
        reload();
    }

    public synchronized ModMode defaultMode() {
        return defaultMode;
    }

    public synchronized ModMode modeFor(String fileName) {
        SyncPaths.validateJarFileName(fileName);
        return modes.getOrDefault(fileName, defaultMode);
    }

    public synchronized void setMode(String fileName, ModMode mode) {
        SyncPaths.validateJarFileName(fileName);
        if (mode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        Map<String, ModMode> updated = new TreeMap<>(modes);
        if (mode == defaultMode) {
            updated.remove(fileName);
        } else {
            updated.put(fileName, mode);
        }
        save(updated);
        this.modes = updated;
    }

    /** Returns an immutable snapshot of the stored sparse overrides. */
    public synchronized Map<String, ModMode> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(modes));
    }

    public synchronized void reload() {
        Map<String, ModMode> loaded = new TreeMap<>();
        if (!Files.exists(selectionFile)) {
            this.modes = loaded;
            return;
        }
        try {
            if (!Files.isRegularFile(selectionFile)) {
                throw new IOException("Not a regular file");
            }
            String content = Files.readString(selectionFile, StandardCharsets.UTF_8);
            Map<String, Object> root = SyncJson.asObject(SyncJson.parse(content), "selection");
            long version = SyncJson.requiredLong(root, "version", "selection");
            if (version != FILE_VERSION) {
                throw new IllegalArgumentException("Unsupported selection file version: " + version);
            }
            Map<String, Object> modesObject = SyncJson.requiredObject(root, "modes", "selection");
            for (Map.Entry<String, Object> entry : modesObject.entrySet()) {
                String fileName = entry.getKey();
                SyncPaths.validateJarFileName(fileName);
                String modeValue = SyncJson.asString(entry.getValue(), "selection.modes." + fileName);
                ModMode mode = ModMode.parse(modeValue);
                if (mode != defaultMode) {
                    loaded.put(fileName, mode);
                }
            }
            this.modes = loaded;
        } catch (Exception e) {
            LOGGER.warning("Could not read selection file " + selectionFile
                    + "; starting with no overrides: " + e.getMessage());
            this.modes = new TreeMap<>();
        }
    }

    private void save(Map<String, ModMode> modesToSave) {
        Map<String, Object> modesObject = new LinkedHashMap<>();
        for (Map.Entry<String, ModMode> entry : modesToSave.entrySet()) {
            modesObject.put(entry.getKey(), entry.getValue().jsonName());
        }
        String json = SyncJson.stringify(SyncJson.object(
                "version", FILE_VERSION,
                "modes", modesObject));

        Path parent = selectionFile.getParent();
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tempDir = parent != null ? parent : selectionFile.getFileSystem().getPath(".").toAbsolutePath();
            Path tempFile = Files.createTempFile(tempDir, "selection-", ".tmp");
            boolean moved = false;
            try {
                Files.writeString(tempFile, json, StandardCharsets.UTF_8);
                try {
                    Files.move(tempFile, selectionFile, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tempFile, selectionFile, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } finally {
                if (!moved) {
                    Files.deleteIfExists(tempFile);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to save selection file " + selectionFile, e);
        }
    }
}
