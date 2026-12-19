package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Scans the server's mod, client-mod and config-overlay directories and builds a
 * deterministic {@link SyncManifest}.
 */
public final class ManifestBuilder {
    private static final Comparator<String> FILE_NAME_ORDER =
            Comparator.comparing((String name) -> name, String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(Comparator.naturalOrder());

    private final Path modsDir;
    private final Path clientModsDir;
    private final Path configOverlayDir;
    private final SelectionStore selection;
    private final ModMode defaultMode;

    public ManifestBuilder(Path modsDir, Path clientModsDir, Path configOverlayDir,
                           SelectionStore selection, ModMode defaultMode) {
        if (modsDir == null) {
            throw new IllegalArgumentException("modsDir must not be null");
        }
        if (clientModsDir == null) {
            throw new IllegalArgumentException("clientModsDir must not be null");
        }
        if (configOverlayDir == null) {
            throw new IllegalArgumentException("configOverlayDir must not be null");
        }
        if (selection == null) {
            throw new IllegalArgumentException("selection must not be null");
        }
        if (defaultMode == null) {
            throw new IllegalArgumentException("defaultMode must not be null");
        }
        this.modsDir = modsDir;
        this.clientModsDir = clientModsDir;
        this.configOverlayDir = configOverlayDir;
        this.selection = selection;
        this.defaultMode = defaultMode;
    }

    public BuildResult build(String serverId) {
        Validation.requireNonBlank(serverId, "serverId");

        List<String> warnings = new ArrayList<>();
        Map<String, ModMode> overrides = selection.snapshot();
        List<ModEntry> mods = new ArrayList<>();
        Set<String> includedModIds = new HashSet<>();
        Set<String> serverModIds = new HashSet<>();
        Set<String> serverJarNames = new HashSet<>();
        Set<String> seenClientFileNames = new HashSet<>();

        // Server mods.
        for (Path jar : listTopLevelJars(modsDir, "mods", warnings)) {
            String fileName = jar.getFileName().toString();
            serverJarNames.add(fileName.toLowerCase(Locale.ROOT));

            if (exceedsLimit(jar, SyncProtocol.MAX_MOD_JAR_BYTES, "mods/" + fileName, warnings)) {
                continue;
            }
            Optional<ModJarMetadata> metadataOpt = ModJarMetadataReader.read(jar);
            if (metadataOpt.isEmpty()) {
                if (SyncTargets.isSyncerJar(fileName, metadataOpt)) {
                    warnings.add("Skipping Syncer jar in mods: " + fileName);
                } else {
                    warnings.add("Skipping unreadable or invalid mod jar in mods: " + fileName);
                }
                continue;
            }
            ModJarMetadata metadata = metadataOpt.get();
            if (SyncTargets.isSyncerJar(fileName, metadataOpt)) {
                warnings.add("Skipping jar containing Syncer mod id in mods: " + fileName);
                continue;
            }
            addNormalizedModIds(serverModIds, metadata.modIds());

            ModMode mode = overrides.getOrDefault(fileName, defaultMode);
            if (mode != ModMode.SYNC) {
                continue;
            }

            if (mods.size() >= SyncProtocol.MAX_MODS) {
                warnings.add("Skipping mod jar because maximum mod count reached: " + fileName);
                continue;
            }
            HashedFile hashed = hashFile(
                    jar, "mods/" + fileName, SyncProtocol.MAX_MOD_JAR_BYTES, warnings);
            if (hashed == null) {
                continue;
            }
            ModEntry modEntry;
            try {
                modEntry = new ModEntry(fileName, metadata.modIds(), metadata.displayName(), metadata.version(),
                        hashed.sha256(), hashed.size(), false);
            } catch (IllegalArgumentException e) {
                warnings.add("Skipping mods/" + fileName + " because it is invalid: " + e.getMessage());
                continue;
            }
            mods.add(modEntry);
            addNormalizedModIds(includedModIds, metadata.modIds());
        }

        // Client-only mods.
        for (Path jar : listTopLevelJars(clientModsDir, "client-mods", warnings)) {
            String fileName = jar.getFileName().toString();
            String lowerName = fileName.toLowerCase(Locale.ROOT);
            if (serverJarNames.contains(lowerName)) {
                warnings.add("Skipping client-mod jar because its file name collides with a server mod: " + fileName);
                continue;
            }
            if (!seenClientFileNames.add(lowerName)) {
                warnings.add("Skipping client-mod jar because its file name collides with another client mod: "
                        + fileName);
                continue;
            }
            if (exceedsLimit(jar, SyncProtocol.MAX_MOD_JAR_BYTES, "client-mods/" + fileName, warnings)) {
                continue;
            }
            Optional<ModJarMetadata> metadataOpt = ModJarMetadataReader.read(jar);
            if (metadataOpt.isEmpty()) {
                if (SyncTargets.isSyncerJar(fileName, metadataOpt)) {
                    warnings.add("Skipping Syncer jar in client-mods: " + fileName);
                } else {
                    warnings.add("Skipping unreadable or invalid mod jar in client-mods: " + fileName);
                }
                continue;
            }
            ModJarMetadata metadata = metadataOpt.get();
            if (SyncTargets.isSyncerJar(fileName, metadataOpt)) {
                warnings.add("Skipping jar containing Syncer mod id in client-mods: " + fileName);
                continue;
            }
            if (overlapsModIds(includedModIds, metadata.modIds())) {
                warnings.add("Skipping client-mod jar because its mod id overlaps an included jar: " + fileName);
                continue;
            }
            if (overlapsModIds(serverModIds, metadata.modIds())) {
                warnings.add("Skipping client-mod jar because its mod id overlaps a server mod: " + fileName);
                continue;
            }
            if (mods.size() >= SyncProtocol.MAX_MODS) {
                warnings.add("Skipping client-mod jar because maximum mod count reached: " + fileName);
                continue;
            }
            HashedFile hashed = hashFile(
                    jar, "client-mods/" + fileName, SyncProtocol.MAX_MOD_JAR_BYTES, warnings);
            if (hashed == null) {
                continue;
            }
            ModEntry modEntry;
            try {
                modEntry = new ModEntry(fileName, metadata.modIds(), metadata.displayName(), metadata.version(),
                        hashed.sha256(), hashed.size(), true);
            } catch (IllegalArgumentException e) {
                warnings.add("Skipping client-mods/" + fileName + " because it is invalid: " + e.getMessage());
                continue;
            }
            mods.add(modEntry);
            addNormalizedModIds(includedModIds, metadata.modIds());
        }

        // Config overlay.
        List<ConfigEntry> configs = new ArrayList<>();
        Set<String> seenConfigPaths = new HashSet<>();
        if (Files.exists(configOverlayDir)) {
            if (Files.isSymbolicLink(configOverlayDir) || !Files.isDirectory(configOverlayDir, LinkOption.NOFOLLOW_LINKS)) {
                warnings.add("Skipping config overlay because it is not a regular directory: " + configOverlayDir);
            } else {
                scanConfigDirectory(configOverlayDir, configOverlayDir, configs, seenConfigPaths, warnings);
            }
        }

        mods.sort(Comparator.comparing(ModEntry::fileName, FILE_NAME_ORDER));
        configs.sort(Comparator.comparing(ConfigEntry::path));

        String revision = computeRevision(mods, configs);
        SyncManifest manifest = new SyncManifest(
                SyncProtocol.PROTOCOL_VERSION, serverId, revision, mods, configs);
        return new BuildResult(manifest, warnings);
    }

    private List<Path> listTopLevelJars(Path dir, String label, List<String> warnings) {
        List<Path> jars = new ArrayList<>();
        if (!Files.exists(dir)) {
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

    private void scanConfigDirectory(Path root, Path dir, List<ConfigEntry> configs,
                                     Set<String> seenConfigPaths, List<String> warnings) {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                entries.add(entry);
            }
        } catch (IOException e) {
            warnings.add("Failed to list config directory " + dir + ": " + e.getMessage());
            return;
        }
        entries.sort(Comparator.comparing((Path path) -> path.getFileName().toString(), FILE_NAME_ORDER));

        for (Path entry : entries) {
            String relative = toRelativeForwardSlash(root, entry);
            if (Files.isSymbolicLink(entry)) {
                warnings.add("Skipping symbolic link in config overlay: " + relative);
                continue;
            }
            if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                scanConfigDirectory(root, entry, configs, seenConfigPaths, warnings);
                continue;
            }
            if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                warnings.add("Skipping non-regular entry in config overlay: " + relative);
                continue;
            }
            String validPath;
            try {
                validPath = SyncPaths.validateRelativePath(relative);
            } catch (IllegalArgumentException e) {
                warnings.add("Skipping invalid config path '" + relative + "': " + e.getMessage());
                continue;
            }
            if (SyncPaths.isProtectedConfigPath(validPath)) {
                warnings.add("Skipping protected config path: " + validPath);
                continue;
            }
            if (configs.size() >= SyncProtocol.MAX_CONFIG_FILES) {
                warnings.add("Skipping config file because maximum config count reached: " + validPath);
                continue;
            }
            String key = validPath.toLowerCase(Locale.ROOT);
            if (seenConfigPaths.contains(key)) {
                warnings.add("Skipping duplicate config path: " + validPath);
                continue;
            }
            HashedFile hashed = hashFile(
                    entry, "config/" + validPath, SyncProtocol.MAX_CONFIG_BYTES, warnings);
            if (hashed == null) {
                continue;
            }
            ConfigEntry configEntry;
            try {
                configEntry = new ConfigEntry(validPath, hashed.sha256(), hashed.size());
            } catch (IllegalArgumentException e) {
                warnings.add("Skipping config/" + validPath + " because it is invalid: " + e.getMessage());
                continue;
            }
            seenConfigPaths.add(key);
            configs.add(configEntry);
        }
    }

    private static String toRelativeForwardSlash(Path root, Path path) {
        Path relative = root.relativize(path);
        StringBuilder builder = new StringBuilder();
        for (Path part : relative) {
            if (builder.length() > 0) {
                builder.append('/');
            }
            builder.append(part.toString());
        }
        return builder.toString();
    }

    private static boolean exceedsLimit(Path file, long maxBytes, String displayName,
                                        List<String> warnings) {
        try {
            if (Files.size(file) > maxBytes) {
                warnings.add("Skipping " + displayName
                        + " because it exceeds maximum allowed size of " + maxBytes + " bytes");
                return true;
            }
            return false;
        } catch (IOException e) {
            warnings.add("Skipping " + displayName + " because it could not be read: " + e.getMessage());
            return true;
        }
    }

    private static HashedFile hashFile(Path file, String displayName, long maxBytes,
                                       List<String> warnings) {
        try {
            long size = Files.size(file);
            if (size > maxBytes) {
                warnings.add("Skipping " + displayName
                        + " because it exceeds maximum allowed size of " + maxBytes + " bytes");
                return null;
            }
            String sha256 = Hashing.sha256Hex(file);
            return new HashedFile(sha256, size);
        } catch (IOException e) {
            warnings.add("Skipping " + displayName + " because it could not be read: " + e.getMessage());
            return null;
        }
    }

    private static String computeRevision(List<ModEntry> mods, List<ConfigEntry> configs) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
        for (ModEntry mod : mods) {
            String line = "mods/" + mod.fileName() + "\0" + mod.sha256() + "\n";
            digest.update(line.getBytes(StandardCharsets.UTF_8));
        }
        for (ConfigEntry config : configs) {
            String line = "config/" + config.path() + "\0" + config.sha256() + "\n";
            digest.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static boolean overlapsModIds(Set<String> included, List<String> candidate) {
        for (String modId : candidate) {
            if (included.contains(modId.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static void addNormalizedModIds(Set<String> included, List<String> modIds) {
        for (String modId : modIds) {
            included.add(modId.toLowerCase(Locale.ROOT));
        }
    }

    private record HashedFile(String sha256, long size) {
    }
}
