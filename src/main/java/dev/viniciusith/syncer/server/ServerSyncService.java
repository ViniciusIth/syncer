package dev.viniciusith.syncer.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import dev.viniciusith.syncer.SyncerConfig;
import dev.viniciusith.syncer.core.BuildResult;
import dev.viniciusith.syncer.core.ConfigEntry;
import dev.viniciusith.syncer.core.ManifestBuilder;
import dev.viniciusith.syncer.core.ModEntry;
import dev.viniciusith.syncer.core.ModJarMetadata;
import dev.viniciusith.syncer.core.ModJarMetadataReader;
import dev.viniciusith.syncer.core.ModMode;
import dev.viniciusith.syncer.core.ResolvedManifest;
import dev.viniciusith.syncer.core.SelectionStore;
import dev.viniciusith.syncer.core.ServerAdvertisement;
import dev.viniciusith.syncer.core.SyncHttpServer;
import dev.viniciusith.syncer.core.SyncManifest;
import dev.viniciusith.syncer.core.SyncPaths;
import dev.viniciusith.syncer.core.SyncProtocol;
import dev.viniciusith.syncer.core.SyncTargets;
import dev.viniciusith.syncer.status.SyncerStatusHook;
import net.neoforged.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Server-side Syncer service: owns the sync layout, manifest cache, HTTP
 * server and advertised port.
 */
public final class ServerSyncService {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final AtomicReference<ServerSyncService> CURRENT = new AtomicReference<>();
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Comparator<String> FILE_NAME_ORDER =
            Comparator.comparing((String name) -> name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Comparator.naturalOrder());
    private static final int MAX_CONFIG_FILES_IN_SNAPSHOT = 200;
    private static final int MAX_SNAPSHOT_JSON_BYTES = 900 * 1024;
    private static final int MAX_WARNINGS_IN_SUMMARY = 50;
    private static final long FINGERPRINT_REVALIDATE_NANOS = 1_000_000_000L;

    private final Path gameDir;
    private final Path modsDir;
    private final Path syncerDir;
    private final Path clientModsDir;
    private final Path configOverlayDir;
    private final Path selectionFile;
    private final Path serverIdFile;

    private final Object manifestLock = new Object();

    private volatile String serverId;
    private volatile ModMode defaultMode;
    private volatile SelectionStore selection;
    private volatile ManifestBuilder manifestBuilder;
    private volatile String bindAddress;
    private volatile int requestedSyncPort;
    private volatile int publicSyncPort;

    private volatile SyncHttpServer httpServer;
    private volatile boolean httpRunning;
    private volatile String httpError;
    private volatile int boundPort = -1;
    private volatile int advertisedPort;
    private volatile boolean started;

    private ResolvedManifest cachedManifest;
    private String cachedFingerprint;
    private List<String> cachedWarnings = List.of();
    private long lastFingerprintCheckNanos;
    private boolean fingerprintDirty = true;

    public ServerSyncService(Path gameDir) {
        if (gameDir == null) {
            throw new IllegalArgumentException("gameDir must not be null");
        }
        this.gameDir = gameDir.toAbsolutePath().normalize();
        this.modsDir = this.gameDir.resolve("mods");
        this.syncerDir = this.gameDir.resolve("syncer");
        this.clientModsDir = this.syncerDir.resolve("client-mods");
        this.configOverlayDir = this.syncerDir.resolve("config");
        this.selectionFile = this.syncerDir.resolve("selection.json");
        this.serverIdFile = this.syncerDir.resolve("server-id.txt");
    }

    /** Starts a fresh service for the current game directory. */
    public static synchronized void start() {
        stop();
        Path gameDir;
        try {
            gameDir = FMLPaths.GAMEDIR.get();
        } catch (Throwable t) {
            LOGGER.error("Could not determine the Minecraft game directory; Syncer server service will not start: {}",
                    t.toString());
            SyncerStatusHook.clearAdvertisement();
            return;
        }
        ServerSyncService service = null;
        try {
            service = new ServerSyncService(gameDir);
            service.startInternal();
            CURRENT.set(service);
        } catch (Throwable t) {
            if (service != null) {
                try {
                    service.stopInternal();
                } catch (Throwable ignored) {
                    // Best-effort cleanup.
                }
            }
            LOGGER.error("Failed to start Syncer server service; continuing without server sync: {}",
                    t.getMessage(), t);
            SyncerStatusHook.clearAdvertisement();
        }
    }

    /** Stops the current service. Safe to call multiple times. */
    public static synchronized void stop() {
        ServerSyncService service = CURRENT.getAndSet(null);
        if (service != null) {
            try {
                service.stopInternal();
            } catch (Throwable t) {
                LOGGER.warn("Error while stopping Syncer server service: {}", t.toString());
                SyncerStatusHook.clearAdvertisement();
            }
        } else {
            SyncerStatusHook.clearAdvertisement();
        }
    }

    public static Optional<ServerSyncService> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /** Reads the configured admin permission level with a safe fallback. */
    public static int adminPermissionLevel() {
        int level = readConfig("adminPermissionLevel", () -> SyncerConfig.ADMIN_PERMISSION_LEVEL.get(), 2);
        if (level < 0 || level > 4) {
            LOGGER.warn("Invalid Syncer adminPermissionLevel {}; using 2", level);
            return 2;
        }
        return level;
    }

    private synchronized void startInternal() throws IOException {
        if (started) {
            return;
        }

        bindAddress = readConfig("bindAddress", () -> SyncerConfig.BIND_ADDRESS.get(), "0.0.0.0");
        if (bindAddress == null || bindAddress.isBlank()) {
            LOGGER.warn("Invalid Syncer bindAddress; falling back to 0.0.0.0");
            bindAddress = "0.0.0.0";
        }
        requestedSyncPort = readConfig("syncPort", () -> SyncerConfig.SYNC_PORT.get(), 25566);
        if (requestedSyncPort < 0 || requestedSyncPort > 65535) {
            LOGGER.warn("Invalid Syncer syncPort {}; falling back to 25566", requestedSyncPort);
            requestedSyncPort = 25566;
        }
        publicSyncPort = readConfig("publicSyncPort", () -> SyncerConfig.PUBLIC_SYNC_PORT.get(), 0);
        if (publicSyncPort < 0 || publicSyncPort > 65535) {
            LOGGER.warn("Invalid Syncer publicSyncPort {}; falling back to 0", publicSyncPort);
            publicSyncPort = 0;
        }
        String defaultModeValue = readConfig("defaultModMode", () -> SyncerConfig.DEFAULT_MOD_MODE.get(), "sync");
        ModMode parsedDefaultMode;
        if (defaultModeValue == null || defaultModeValue.isBlank()) {
            LOGGER.warn("Missing or blank Syncer defaultModMode; falling back to sync");
            parsedDefaultMode = ModMode.SYNC;
        } else {
            try {
                parsedDefaultMode = ModMode.parse(defaultModeValue);
            } catch (IllegalArgumentException e) {
                LOGGER.warn("Invalid Syncer defaultModMode '{}'; falling back to sync", defaultModeValue);
                parsedDefaultMode = ModMode.SYNC;
            }
        }
        defaultMode = parsedDefaultMode;

        try {
            Files.createDirectories(syncerDir);
            Files.createDirectories(configOverlayDir);
            Files.createDirectories(clientModsDir);
        } catch (IOException e) {
            throw new IOException("Failed to create Syncer directories under " + syncerDir
                    + ": " + e.getMessage(), e);
        }

        serverId = loadOrCreateServerId();
        selection = new SelectionStore(selectionFile, defaultMode);
        manifestBuilder = new ManifestBuilder(modsDir, clientModsDir, configOverlayDir, selection, defaultMode);

        try {
            refreshManifest();
        } catch (RuntimeException e) {
            LOGGER.error("Failed to build the initial Syncer manifest; it will be retried on demand: {}",
                    e.getMessage(), e);
        }

        started = true;

        SyncHttpServer server = null;
        try {
            server = new SyncHttpServer(bindAddress, requestedSyncPort, this::resolvedManifest);
            server.start();
            httpServer = server;
            httpRunning = true;
            httpError = null;
            boundPort = server.port();
            int advertised = publicSyncPort > 0 ? publicSyncPort : boundPort;
            if (advertised < 1 || advertised > 65535) {
                throw new IOException("Advertised sync port is out of range: " + advertised);
            }
            advertisedPort = advertised;
            SyncerStatusHook.setAdvertisement(
                    new ServerAdvertisement(SyncProtocol.PROTOCOL_VERSION, advertisedPort));
            LOGGER.info("Syncer sync HTTP server listening on {}:{} (advertised port {})",
                    bindAddress, boundPort, advertisedPort);
        } catch (IOException | RuntimeException e) {
            LOGGER.error("Failed to start Syncer sync HTTP server on {}:{}; admin commands and selection remain "
                            + "available but no sync port will be advertised: {}",
                    bindAddress, requestedSyncPort, e.getMessage(), e);
            httpRunning = false;
            httpError = errorMessage(e);
            boundPort = -1;
            advertisedPort = 0;
            if (server != null) {
                try {
                    server.stop();
                } catch (Throwable ignored) {
                    // Best-effort cleanup.
                }
            }
            SyncerStatusHook.clearAdvertisement();
        }
    }

    /** Stops the service. Idempotent. */
    private synchronized void stopInternal() {
        boolean wasStarted = started;
        started = false;
        SyncerStatusHook.clearAdvertisement();
        SyncHttpServer server = httpServer;
        httpServer = null;
        httpRunning = false;
        boundPort = -1;
        advertisedPort = 0;
        if (server != null) {
            try {
                server.stop();
            } catch (Throwable t) {
                LOGGER.warn("Error while stopping Syncer HTTP server: {}", t.toString());
            }
        }
        if (wasStarted) {
            LOGGER.info("Syncer server service stopped");
        }
    }

    public String serverId() {
        return serverId;
    }

    public ModMode modeFor(String fileName) {
        SelectionStore store = selection;
        if (store == null) {
            throw new IllegalStateException("Syncer service is not initialized");
        }
        return store.modeFor(fileName);
    }

    /** Valid non-Syncer server mod jar file names in {@code mods/}, sorted. */
    public List<String> serverModFileNames() {
        Set<String> warnings = new LinkedHashSet<>();
        List<ScannedJar> jars = scanJars(modsDir, "mods", warnings);
        List<String> names = new ArrayList<>(jars.size());
        for (ScannedJar jar : jars) {
            names.add(jar.fileName());
        }
        return names;
    }

    public SelectionStore selection() {
        return selection;
    }

    public Path selectionFile() {
        return selectionFile;
    }

    public Path configOverlayDir() {
        return configOverlayDir;
    }

    public Path clientModsDir() {
        return clientModsDir;
    }

    public Path modsDir() {
        return modsDir;
    }

    public int advertisedPort() {
        return advertisedPort;
    }

    public boolean httpRunning() {
        return httpRunning;
    }

    public String httpError() {
        return httpError;
    }

    /**
     * Revalidates the cached manifest against the current filesystem state and
     * rebuilds it if needed. Safe to call from HTTP worker and server threads.
     */
    public ResolvedManifest resolvedManifest() {
        synchronized (manifestLock) {
            if (manifestBuilder == null) {
                throw new IllegalStateException("Syncer service is not initialized");
            }
            long now = System.nanoTime();
            boolean revalidate = cachedManifest == null
                    || fingerprintDirty
                    || now - lastFingerprintCheckNanos >= FINGERPRINT_REVALIDATE_NANOS;
            if (revalidate) {
                String fingerprint = computeFingerprint();
                lastFingerprintCheckNanos = now;
                if (cachedManifest == null || !fingerprint.equals(cachedFingerprint)) {
                    try {
                        rebuildLocked(fingerprint);
                        fingerprintDirty = false;
                    } catch (RuntimeException e) {
                        // Keep the cache dirty so the next call retries immediately instead
                        // of waiting for the TTL; this is important when a persisted selection
                        // change failed to rebuild while an older manifest is still cached.
                        fingerprintDirty = true;
                        LOGGER.error("Failed to rebuild Syncer manifest: {}", e.getMessage(), e);
                        if (cachedManifest == null) {
                            throw e;
                        }
                    }
                } else {
                    fingerprintDirty = false;
                }
            }
            return cachedManifest;
        }
    }

    /** Forces a manifest rebuild and returns the new manifest. */
    public SyncManifest refreshManifest() {
        synchronized (manifestLock) {
            if (manifestBuilder == null) {
                throw new IllegalStateException("Syncer service is not initialized");
            }
            fingerprintDirty = true;
            String fingerprint = computeFingerprint();
            rebuildLocked(fingerprint);
            lastFingerprintCheckNanos = System.nanoTime();
            fingerprintDirty = false;
            return cachedManifest.manifest();
        }
    }

    /**
     * Changes the effective mode of a current non-Syncer server mod jar and
     * immediately rebuilds the manifest.
     *
     * @throws IOException if persisting the selection fails
     */
    public void setModMode(String fileName, ModMode mode) throws IOException {
        if (mode == null) {
            throw new IllegalArgumentException("Mod mode must not be null");
        }
        SyncPaths.validateJarFileName(fileName);
        if (SyncTargets.isSyncerJarName(fileName)) {
            throw new IllegalArgumentException("Cannot change the mode of the Syncer jar: " + fileName);
        }
        Path jar = modsDir.resolve(fileName).toAbsolutePath().normalize();
        if (!modsDir.equals(jar.getParent())) {
            throw new IllegalArgumentException("Invalid server mod file name: " + fileName);
        }
        if (Files.isSymbolicLink(jar) || !Files.isRegularFile(jar, LinkOption.NOFOLLOW_LINKS)) {
            Path clientJar = clientModsDir.resolve(fileName);
            if (Files.isRegularFile(clientJar, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(
                        "Client-only mods in syncer/client-mods cannot be toggled: " + fileName);
            }
            throw new IllegalArgumentException("No such server mod jar in mods/: " + fileName);
        }
        Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(jar);
        if (metadata.isEmpty()) {
            throw new IllegalArgumentException("Unreadable or invalid server mod jar: " + fileName);
        }
        if (SyncTargets.hasSyncerModId(metadata.get().modIds())) {
            throw new IllegalArgumentException("Cannot change the mode of a jar containing the Syncer mod id: "
                    + fileName);
        }
        SelectionStore store = selection;
        if (store == null) {
            throw new IllegalStateException("Syncer service is not initialized");
        }
        try {
            store.setMode(fileName, mode);
        } catch (UncheckedIOException e) {
            IOException cause = e.getCause();
            throw cause != null ? cause : new IOException(e.getMessage(), e);
        }
        try {
            refreshManifest();
        } catch (RuntimeException e) {
            throw new IOException("Selection was saved, but refreshing the manifest failed: "
                    + errorMessage(e), e);
        }
    }

    /** Reloads the selection file from disk and rebuilds the manifest. */
    public void reload() {
        SelectionStore store = selection;
        if (store == null) {
            throw new IllegalStateException("Syncer service is not initialized");
        }
        store.reload();
        refreshManifest();
    }

    /** Builds the JSON snapshot consumed by the admin UI. */
    public String adminSnapshotJson() {
        ResolvedManifest resolved = resolvedManifest();
        SyncManifest manifest = resolved.manifest();

        Set<String> warningSet = new LinkedHashSet<>(lastWarnings());
        List<ServerModEntry> serverMods = scanServerMods(warningSet);
        List<ScannedJar> clientMods = scanJars(clientModsDir, "client-mods", warningSet);

        JsonObject root = new JsonObject();
        root.addProperty("authorized", true);
        root.addProperty("message", "Syncer admin snapshot ready.");
        root.addProperty("revision", manifest.revision());
        root.addProperty("httpRunning", httpRunning());
        root.addProperty("syncPort", advertisedPort);

        JsonArray serverModsArray = new JsonArray();
        for (ServerModEntry entry : serverMods) {
            JsonObject object = new JsonObject();
            object.addProperty("fileName", entry.fileName());
            object.addProperty("displayName", entry.metadata().displayName());
            object.addProperty("version", entry.metadata().version());
            JsonArray modIds = new JsonArray();
            for (String modId : entry.metadata().modIds()) {
                modIds.add(modId);
            }
            object.add("modIds", modIds);
            object.addProperty("mode", entry.mode().jsonName());
            serverModsArray.add(object);
        }
        root.add("serverMods", serverModsArray);

        JsonArray clientModsArray = new JsonArray();
        for (ScannedJar jar : clientMods) {
            JsonObject object = new JsonObject();
            object.addProperty("fileName", jar.fileName());
            object.addProperty("displayName", jar.metadata().displayName());
            object.addProperty("version", jar.metadata().version());
            clientModsArray.add(object);
        }
        root.add("clientMods", clientModsArray);

        List<ConfigEntry> configs = manifest.configs();
        JsonArray configFiles = new JsonArray();
        int limit = Math.min(configs.size(), MAX_CONFIG_FILES_IN_SNAPSHOT);
        for (int i = 0; i < limit; i++) {
            configFiles.add(configs.get(i).path());
        }
        root.add("configFiles", configFiles);
        root.addProperty("configCount", configs.size());

        JsonArray warningsArray = new JsonArray();
        for (String warning : warningSet) {
            warningsArray.add(warning);
        }
        root.add("warnings", warningsArray);

        String json = GSON.toJson(root);
        int byteLength = json.getBytes(StandardCharsets.UTF_8).length;
        if (byteLength > MAX_SNAPSHOT_JSON_BYTES) {
            JsonObject error = new JsonObject();
            error.addProperty("authorized", true);
            error.addProperty("message", "Syncer admin snapshot is too large to send ("
                    + byteLength + " bytes; limit " + MAX_SNAPSHOT_JSON_BYTES + " bytes).");
            error.addProperty("error", "snapshot_too_large");
            return GSON.toJson(error);
        }
        return json;
    }

    /** Human-readable multi-line summary for {@code /syncer status}. */
    public String statusSummary() {
        StringBuilder builder = new StringBuilder();
        builder.append("Syncer status\n");
        if (httpRunning) {
            builder.append("  HTTP: running (bind ").append(bindAddress).append(":")
                    .append(boundPort).append(", advertised port ").append(advertisedPort).append(")\n");
        } else {
            builder.append("  HTTP: not running (advertised port ").append(advertisedPort).append(")");
            if (httpError != null && !httpError.isBlank()) {
                builder.append(" - ").append(httpError);
            }
            builder.append('\n');
        }
        builder.append("  Server ID: ").append(serverId).append('\n');

        Set<String> warningSet = new LinkedHashSet<>(lastWarnings());
        try {
            SyncManifest manifest = resolvedManifest().manifest();
            List<ServerModEntry> serverMods = scanServerMods(warningSet);
            long syncedMods = manifest.mods().stream().filter(mod -> !mod.clientOnly()).count();
            long clientOnlyMods = manifest.mods().stream().filter(ModEntry::clientOnly).count();
            long serverOnlyMods = serverMods.stream().filter(entry -> entry.mode() != ModMode.SYNC).count();
            builder.append("  Revision: ").append(manifest.revision()).append('\n');
            builder.append("  Mods: ").append(syncedMods).append(" synced, ")
                    .append(serverOnlyMods).append(" server-only, ")
                    .append(clientOnlyMods).append(" client-only\n");
            builder.append("  Config files: ").append(manifest.configs().size()).append('\n');
        } catch (RuntimeException e) {
            builder.append("  Revision: unavailable (").append(errorMessage(e)).append(")\n");
        }

        builder.append("  Directories:\n");
        builder.append("    mods: ").append(modsDir).append('\n');
        builder.append("    syncer: ").append(syncerDir).append('\n');
        builder.append("    client-mods: ").append(clientModsDir).append('\n');
        builder.append("    config overlay: ").append(configOverlayDir).append('\n');
        builder.append("    selection: ").append(selectionFile).append('\n');

        if (httpError != null && !httpError.isBlank()) {
            builder.append("  HTTP error: ").append(httpError).append('\n');
        }
        builder.append("  Warnings: ").append(warningSet.size()).append('\n');
        int shown = 0;
        for (String warning : warningSet) {
            if (shown >= MAX_WARNINGS_IN_SUMMARY) {
                builder.append("    ... and ").append(warningSet.size() - shown).append(" more\n");
                break;
            }
            builder.append("    - ").append(warning).append('\n');
            shown++;
        }
        return builder.toString();
    }

    private void rebuildLocked(String fingerprint) {
        BuildResult result = manifestBuilder.build(serverId);
        SyncManifest manifest = result.manifest();
        Map<String, Path> filesBySha256 = new TreeMap<>();
        for (ModEntry mod : manifest.mods()) {
            Path dir = mod.clientOnly() ? clientModsDir : modsDir;
            Path path = dir.resolve(mod.fileName()).toAbsolutePath().normalize();
            filesBySha256.putIfAbsent(mod.sha256(), path);
        }
        for (ConfigEntry config : manifest.configs()) {
            try {
                Path path = SyncPaths.resolveUnder(configOverlayDir, config.path()).toAbsolutePath().normalize();
                filesBySha256.putIfAbsent(config.sha256(), path);
            } catch (IllegalArgumentException e) {
                LOGGER.warn("Skipping config file that could not be resolved safely: {}", config.path());
            }
        }
        List<String> warnings = result.warnings();
        for (String warning : warnings) {
            LOGGER.warn("Syncer manifest warning: {}", warning);
        }
        cachedManifest = new ResolvedManifest(manifest, filesBySha256);
        cachedFingerprint = fingerprint;
        cachedWarnings = List.copyOf(warnings);
    }

    private List<String> lastWarnings() {
        synchronized (manifestLock) {
            return cachedWarnings;
        }
    }

    private String computeFingerprint() {
        StringBuilder builder = new StringBuilder();
        appendTreeFingerprint(builder, "mods", modsDir);
        appendTreeFingerprint(builder, "client-mods", clientModsDir);
        appendTreeFingerprint(builder, "config", configOverlayDir);
        builder.append("[selection]\n");
        SelectionStore store = selection;
        if (store == null) {
            builder.append("<missing>\n");
        } else {
            ModMode fallbackMode = defaultMode;
            builder.append("default=").append(fallbackMode == null ? "<null>" : fallbackMode.jsonName())
                    .append('\n');
            Map<String, ModMode> modes = new TreeMap<>(store.snapshot());
            for (Map.Entry<String, ModMode> entry : modes.entrySet()) {
                builder.append(entry.getKey()).append('=').append(entry.getValue().jsonName()).append('\n');
            }
        }
        return builder.toString();
    }

    private static void appendTreeFingerprint(StringBuilder builder, String label, Path root) {
        List<String> entries = new ArrayList<>();
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            entries.add("<missing>");
        } else if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            entries.add("<not-a-directory>");
        } else {
            try {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (!dir.equals(root)) {
                            entries.add(relativeForwardSlash(root, dir) + "|d");
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        entries.add(relativeForwardSlash(root, file) + "|"
                                + (attrs.isSymbolicLink() ? "l" : "f") + "|"
                                + attrs.size() + "|" + attrs.lastModifiedTime().toMillis());
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        entries.add(relativeForwardSlash(root, file) + "|err");
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                entries.add("<error:" + e.getMessage() + ">");
            }
        }
        Collections.sort(entries);
        builder.append('[').append(label).append("]\n");
        for (String entry : entries) {
            builder.append(entry).append('\n');
        }
    }

    private static String relativeForwardSlash(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

    private String loadOrCreateServerId() throws IOException {
        String existing = null;
        boolean writeNeeded = false;
        if (Files.exists(serverIdFile)) {
            if (Files.isSymbolicLink(serverIdFile)
                    || !Files.isRegularFile(serverIdFile, LinkOption.NOFOLLOW_LINKS)) {
                LOGGER.warn("Syncer server id path is not a regular file; generating a new server id: {}",
                        serverIdFile);
                writeNeeded = true;
            } else {
                try {
                    existing = Files.readString(serverIdFile, StandardCharsets.UTF_8).trim();
                    SyncPaths.validateServerId(existing);
                } catch (Exception e) {
                    LOGGER.warn("Invalid Syncer server id in {} ({}); generating a new server id",
                            serverIdFile, e.getMessage());
                    existing = null;
                    writeNeeded = true;
                }
            }
        } else {
            writeNeeded = true;
        }

        if (existing != null && !writeNeeded) {
            return existing;
        }

        String generated = SyncPaths.validateServerId(UUID.randomUUID().toString());
        writeServerIdAtomic(generated);
        LOGGER.info("Generated new Syncer server id {}", generated);
        return generated;
    }

    private void writeServerIdAtomic(String id) throws IOException {
        Path tempFile = Files.createTempFile(syncerDir, "server-id-", ".tmp");
        boolean moved = false;
        try {
            Files.writeString(tempFile, id + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(tempFile, serverIdFile, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, serverIdFile, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(tempFile);
            }
        }
    }

    private List<ServerModEntry> scanServerMods(Set<String> warnings) {
        List<ScannedJar> jars = scanJars(modsDir, "mods", warnings);
        List<ServerModEntry> entries = new ArrayList<>(jars.size());
        for (ScannedJar jar : jars) {
            ModMode mode;
            try {
                mode = selection.modeFor(jar.fileName());
            } catch (RuntimeException e) {
                mode = defaultMode;
            }
            entries.add(new ServerModEntry(jar.fileName(), jar.metadata(), mode));
        }
        return entries;
    }

    private List<ScannedJar> scanJars(Path dir, String label, Set<String> warnings) {
        List<ScannedJar> result = new ArrayList<>();
        for (Path jar : listTopLevelJars(dir, label, warnings)) {
            String fileName = jar.getFileName().toString();
            Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(jar);
            if (metadata.isEmpty()) {
                if (SyncTargets.isSyncerJarName(fileName)) {
                    warnings.add("Skipping Syncer jar in " + label + ": " + fileName);
                } else {
                    warnings.add("Skipping unreadable or invalid mod jar in " + label + ": " + fileName);
                }
                continue;
            }
            if (SyncTargets.isSyncerIdentity(fileName, metadata.get().modIds())) {
                warnings.add("Skipping jar containing Syncer mod id in " + label + ": " + fileName);
                continue;
            }
            result.add(new ScannedJar(fileName, metadata.get()));
        }
        return result;
    }

    private List<Path> listTopLevelJars(Path dir, String label, Set<String> warnings) {
        List<Path> jars = new ArrayList<>();
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return jars;
        }
        if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            warnings.add("Skipping " + label + " directory because it is not a regular directory: " + dir);
            return jars;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                boolean jarName = name.endsWith(".jar");
                if (Files.isSymbolicLink(entry)) {
                    if (jarName) {
                        warnings.add("Skipping symbolic link in " + label + ": " + name);
                    }
                    continue;
                }
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                if (!jarName) {
                    continue;
                }
                try {
                    SyncPaths.validateJarFileName(name);
                } catch (IllegalArgumentException e) {
                    warnings.add("Skipping invalid jar file name in " + label + ": " + name);
                    continue;
                }
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    warnings.add("Skipping non-regular file in " + label + ": " + name);
                    continue;
                }
                jars.add(entry);
            }
        } catch (IOException e) {
            warnings.add("Failed to list " + label + " directory: " + e.getMessage());
        }
        jars.sort(Comparator.comparing((Path path) -> path.getFileName().toString(), FILE_NAME_ORDER));
        return jars;
    }

    private static <T> T readConfig(String name, Supplier<T> getter, T fallback) {
        try {
            T value = getter.get();
            return value != null ? value : fallback;
        } catch (RuntimeException e) {
            LOGGER.error("Could not read Syncer config value '{}'; using default '{}': {}",
                    name, fallback, e.getMessage());
            return fallback;
        }
    }

    private static String errorMessage(Throwable t) {
        String message = t.getMessage();
        if (message == null || message.isBlank()) {
            return t.getClass().getSimpleName();
        }
        return message;
    }

    private record ScannedJar(String fileName, ModJarMetadata metadata) {
    }

    private record ServerModEntry(String fileName, ModJarMetadata metadata, ModMode mode) {
    }
}
