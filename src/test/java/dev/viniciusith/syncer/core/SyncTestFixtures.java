package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class SyncTestFixtures {
    private SyncTestFixtures() {
    }

    static byte[] jarBytes(Path scratchDir, String modId, String version) throws IOException {
        Files.createDirectories(scratchDir);
        String name = modId + "-" + version + ".jar";
        Path jar = TestJars.writeModJar(scratchDir, name, modId, version, "Mod " + modId);
        try {
            return Files.readAllBytes(jar);
        } finally {
            Files.deleteIfExists(jar);
        }
    }

    static ModEntry modEntry(String fileName, String modId, byte[] content, boolean clientOnly) {
        return new ModEntry(fileName, List.of(modId), "Mod " + modId, "1.0",
                Hashing.sha256Hex(content), content.length, clientOnly);
    }

    static ConfigEntry configEntry(String path, byte[] content) {
        return new ConfigEntry(path, Hashing.sha256Hex(content), content.length);
    }

    static SyncManifest manifest(String serverId, String revision,
                                 List<ModEntry> mods, List<ConfigEntry> configs) {
        return new SyncManifest(SyncProtocol.PROTOCOL_VERSION, serverId, revision, mods, configs);
    }

    static Path write(Path path, byte[] content) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        return Files.write(path, content);
    }

    static FileDownloader downloader(Map<String, byte[]> filesBySha) {
        Map<String, byte[]> copy = new LinkedHashMap<>(filesBySha);
        return (sha256, expectedSize, destination) -> {
            byte[] data = copy.get(sha256);
            if (data == null) {
                throw new IOException("No fake download content for " + sha256);
            }
            if (destination.getParent() != null) {
                Files.createDirectories(destination.getParent());
            }
            Files.write(destination, data);
        };
    }
}
