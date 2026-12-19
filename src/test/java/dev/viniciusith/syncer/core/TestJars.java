package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class TestJars {
    static final String NEOFORGE_TOML = "META-INF/neoforge.mods.toml";
    static final String LEGACY_TOML = "META-INF/mods.toml";

    private TestJars() {
    }

    static Path writeModJar(Path dir, String fileName, String modId, String version, String displayName)
            throws IOException {
        return writeJar(dir.resolve(fileName), Map.of(NEOFORGE_TOML,
                singleModToml(modId, version, displayName)));
    }

    static Path writeJar(Path path, Map<String, String> entries) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(path))) {
            for (Map.Entry<String, String> entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return path;
    }

    static Path writeJarWithEntry(Path path, String metadataPath, String toml,
                                  String extraEntry, String extraContent) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        if (metadataPath != null) {
            entries.put(metadataPath, toml);
        }
        if (extraEntry != null) {
            entries.put(extraEntry, extraContent);
        }
        return writeJar(path, entries);
    }

    static String singleModToml(String modId, String version, String displayName) {
        StringBuilder toml = new StringBuilder();
        toml.append("modLoader=\"javafml\"\n");
        toml.append("loaderVersion=\"[4,)\"\n");
        toml.append("license=\"MIT\"\n\n");
        toml.append("[[mods]]\n");
        toml.append("modId=\"").append(escape(modId)).append("\"\n");
        if (version != null) {
            toml.append("version=\"").append(escape(version)).append("\"\n");
        }
        if (displayName != null) {
            toml.append("displayName=\"").append(escape(displayName)).append("\"\n");
        }
        return toml.toString();
    }

    static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
