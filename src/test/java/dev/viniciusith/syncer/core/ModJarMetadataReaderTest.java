package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModJarMetadataReaderTest {
    @Test
    void readsNeoForgeMetadataWithMultipleMods(@TempDir Path tempDir) throws Exception {
        String toml = """
                modLoader="javafml"
                loaderVersion="[4,)"
                license="MIT"

                [[mods]]
                modId="alpha"
                version="1.2.3"
                displayName="Alpha Mod"

                [[mods]]
                modId="beta"
                version="2.0"
                displayName="Beta"
                """;
        Path jar = TestJars.writeJarWithEntry(tempDir.resolve("multi.jar"),
                TestJars.NEOFORGE_TOML, toml, "data.txt", "hello");

        Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(jar);

        assertTrue(metadata.isPresent());
        assertEquals(List.of("alpha", "beta"), metadata.get().modIds());
        assertEquals("Alpha Mod", metadata.get().displayName());
        assertEquals("1.2.3", metadata.get().version());
    }

    @Test
    void fallsBackToLegacyModsTomlAndDisplayName(@TempDir Path tempDir) throws Exception {
        String toml = """
                modLoader="javafml"
                loaderVersion="[4,)"
                license="MIT"

                [[mods]]
                modId="legacy"
                version="0.9.0"
                """;
        Path jar = TestJars.writeJarWithEntry(tempDir.resolve("legacy.jar"),
                TestJars.LEGACY_TOML, toml, null, null);

        Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(jar);

        assertTrue(metadata.isPresent());
        assertEquals(List.of("legacy"), metadata.get().modIds());
        assertEquals("legacy", metadata.get().displayName());
        assertEquals("0.9.0", metadata.get().version());
    }

    @Test
    void prefersNeoForgeMetadataOverLegacy(@TempDir Path tempDir) throws Exception {
        Map<String, String> entries = Map.of(
                TestJars.NEOFORGE_TOML, TestJars.singleModToml("modern", "2.0.0", "Modern"),
                TestJars.LEGACY_TOML, TestJars.singleModToml("old", "1.0.0", "Old")
        );
        Path jar = TestJars.writeJar(tempDir.resolve("both.jar"), entries);

        Optional<ModJarMetadata> metadata = ModJarMetadataReader.read(jar);

        assertTrue(metadata.isPresent());
        assertEquals(List.of("modern"), metadata.get().modIds());
        assertEquals("Modern", metadata.get().displayName());
        assertEquals("2.0.0", metadata.get().version());
    }

    @Test
    void returnsEmptyForInvalidJar(@TempDir Path tempDir) throws Exception {
        Path jar = tempDir.resolve("corrupt.jar");
        Files.writeString(jar, "this is not a zip file", StandardCharsets.UTF_8);

        assertTrue(ModJarMetadataReader.read(jar).isEmpty());
    }

    @Test
    void returnsEmptyForJarWithoutMetadata(@TempDir Path tempDir) throws Exception {
        Path jar = TestJars.writeJarWithEntry(tempDir.resolve("plain.jar"),
                null, null, "some/file.txt", "content");

        assertTrue(ModJarMetadataReader.read(jar).isEmpty());
    }

    @Test
    void returnsEmptyForJarWithoutModIds(@TempDir Path tempDir) throws Exception {
        String toml = """
                modLoader="javafml"
                loaderVersion="[4,)"
                license="MIT"
                """;
        Path jar = TestJars.writeJarWithEntry(tempDir.resolve("nomods.jar"),
                TestJars.NEOFORGE_TOML, toml, null, null);

        assertTrue(ModJarMetadataReader.read(jar).isEmpty());
    }

    @Test
    void returnsEmptyForMalformedToml(@TempDir Path tempDir) throws Exception {
        Path jar = TestJars.writeJarWithEntry(tempDir.resolve("badjson.jar"),
                TestJars.NEOFORGE_TOML, "[[mods]\nmodId = ", null, null);

        assertTrue(ModJarMetadataReader.read(jar).isEmpty());
    }

    @Test
    void returnsEmptyForMissingFile(@TempDir Path tempDir) {
        assertFalse(ModJarMetadataReader.read(tempDir.resolve("missing.jar")).isPresent());
        assertTrue(ModJarMetadataReader.read(null).isEmpty());
    }
}
