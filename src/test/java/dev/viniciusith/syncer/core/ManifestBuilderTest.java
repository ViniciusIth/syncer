package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManifestBuilderTest {
    @Test
    void buildsManifestWithDefaultsOverridesClientModsAndConfigs(@TempDir Path tempDir) throws Exception {
        Path modsDir = tempDir.resolve("server/mods");
        Path clientModsDir = tempDir.resolve("server/syncer/client-mods");
        Path configDir = tempDir.resolve("server/syncer/config");
        Files.createDirectories(modsDir);
        Files.createDirectories(clientModsDir);
        Files.createDirectories(configDir.resolve("nested"));

        // Server mods: default SYNC.
        Path alphaJar = TestJars.writeModJar(modsDir, "alpha.jar", "alpha", "1.0.0", "Alpha");
        Path zetaJar = TestJars.writeModJar(modsDir, "zeta.jar", "zeta", "2.0.0", "Zeta");
        TestJars.writeModJar(modsDir, "server-only.jar", "srvonly", "3.0.0", "Server Only");
        TestJars.writeModJar(modsDir, "syncer-0.0.1.jar", "syncer", "0.0.1", "Server Sync");
        // Ignored entries.
        Files.writeString(modsDir.resolve("readme.txt"), "ignored");
        Files.createDirectories(modsDir.resolve("subdir"));
        TestJars.writeModJar(modsDir.resolve("subdir"), "inner.jar", "inner", "1.0", "Inner");
        Files.writeString(modsDir.resolve("corrupt.jar"), "not a zip", StandardCharsets.UTF_8);
        // A jar that legitimately contains the Syncer mod id under a different filename.
        TestJars.writeModJar(modsDir, "sneaky.jar", "syncer", "9.9.9", "Sneaky Syncer");

        // Client-only mods.
        TestJars.writeModJar(clientModsDir, "client-a.jar", "clienta", "1.0", "Client A");
        TestJars.writeModJar(clientModsDir, "alpha.jar", "alpha-collision", "1.0", "Collision by file name");
        TestJars.writeModJar(clientModsDir, "dup-id.jar", "alpha", "1.0", "Collision by mod id");
        TestJars.writeModJar(clientModsDir, "Case.jar", "caseone", "1.0", "Case One");
        TestJars.writeModJar(clientModsDir, "case.jar", "casetwo", "1.0", "Case Two");
        Files.writeString(clientModsDir.resolve("bad-client.jar"), "broken", StandardCharsets.UTF_8);
        TestJars.writeModJar(clientModsDir, "syncer-client-extra.jar", "syncerclient", "1.0", "Third-party client mod");

        // Config overlay.
        Path configA = writeConfig(configDir, "a.toml", "a=1");
        Path configB = writeConfig(configDir.resolve("nested"), "b.cfg", "b=2");
        writeConfig(configDir, "syncer-common.toml", "protected=1");
        writeConfig(configDir, "syncer-client.toml", "protected=2");
        writeConfig(configDir, "SYNCER-CLIENT.TOML", "protected=3");
        Files.createSymbolicLink(configDir.resolve("link.toml"), configA);

        SelectionStore selection = new SelectionStore(tempDir.resolve("server/syncer/selection.json"), ModMode.SYNC);
        selection.setMode("server-only.jar", ModMode.SERVER_ONLY);

        ManifestBuilder builder = new ManifestBuilder(modsDir, clientModsDir, configDir, selection, ModMode.SYNC);
        BuildResult result = builder.build("server-123");

        SyncManifest manifest = result.manifest();
        assertEquals(1, manifest.protocol());
        assertEquals("server-123", manifest.serverId());
        assertTrue(manifest.revision().matches("[0-9a-f]{64}"));

        List<ModEntry> mods = manifest.mods();
        assertEquals(List.of("alpha.jar", "Case.jar", "client-a.jar", "syncer-client-extra.jar", "zeta.jar"),
                mods.stream().map(ModEntry::fileName).toList());
        assertFalse(mods.get(0).clientOnly());
        assertTrue(mods.get(1).clientOnly());
        assertTrue(mods.get(2).clientOnly());
        assertTrue(mods.get(3).clientOnly());
        assertFalse(mods.get(4).clientOnly());
        assertEquals(List.of("alpha"), mods.get(0).modIds());
        assertEquals("Alpha", mods.get(0).displayName());
        assertEquals("1.0.0", mods.get(0).version());
        assertEquals(Hashing.sha256Hex(alphaJar), mods.get(0).sha256());
        assertEquals(Files.size(alphaJar), mods.get(0).size());
        assertEquals(Hashing.sha256Hex(zetaJar), mods.get(4).sha256());

        List<ConfigEntry> configs = manifest.configs();
        assertEquals(List.of("a.toml", "nested/b.cfg"), configs.stream().map(ConfigEntry::path).toList());
        assertEquals(Hashing.sha256Hex(configA), configs.get(0).sha256());
        assertEquals(Files.size(configA), configs.get(0).size());
        assertEquals(Hashing.sha256Hex(configB), configs.get(1).sha256());
        assertEquals(Files.size(configB), configs.get(1).size());

        List<String> warnings = result.warnings();
        assertFalse(warnings.stream().anyMatch(w -> w.contains("server-only.jar")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("corrupt.jar")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("syncer-0.0.1.jar")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("sneaky.jar")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("symbolic link") && w.contains("link.toml")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("protected config path")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("collides with a server mod")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("overlaps an included jar")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("collides with another client mod")));
    }

    @Test
    void defaultServerOnlyExcludesServerModsButKeepsClientMods(@TempDir Path tempDir) throws Exception {
        Path modsDir = tempDir.resolve("mods");
        Path clientModsDir = tempDir.resolve("client-mods");
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(modsDir);
        Files.createDirectories(clientModsDir);

        TestJars.writeModJar(modsDir, "server.jar", "servermod", "1.0", "Server");
        TestJars.writeModJar(clientModsDir, "client.jar", "clientmod", "1.0", "Client");

        Path selectionFile = tempDir.resolve("selection.json");
        SelectionStore selection = new SelectionStore(selectionFile, ModMode.SERVER_ONLY);
        selection.setMode("server.jar", ModMode.SYNC);
        // Remove the override again to test the pure SERVER_ONLY default.
        selection.setMode("server.jar", ModMode.SERVER_ONLY);

        ManifestBuilder builder = new ManifestBuilder(modsDir, clientModsDir, configDir, selection, ModMode.SERVER_ONLY);
        BuildResult result = builder.build("srv");

        assertEquals(List.of("client.jar"), result.manifest().mods().stream().map(ModEntry::fileName).toList());
        assertTrue(result.manifest().mods().get(0).clientOnly());

        // A SYNC override brings the server mod back even when the default is SERVER_ONLY.
        selection.setMode("server.jar", ModMode.SYNC);
        BuildResult overridden = builder.build("srv");
        assertEquals(List.of("client.jar", "server.jar"),
                overridden.manifest().mods().stream().map(ModEntry::fileName).toList());
        assertFalse(overridden.manifest().mods().get(1).clientOnly());
    }

    @Test
    void revisionChangesWhenFilesChange(@TempDir Path tempDir) throws Exception {
        Path modsDir = tempDir.resolve("mods");
        Path clientModsDir = tempDir.resolve("client-mods");
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(modsDir);
        Files.createDirectories(clientModsDir);
        Files.createDirectories(configDir);

        Path modJar = TestJars.writeJarWithEntry(modsDir.resolve("mod.jar"),
                TestJars.NEOFORGE_TOML, TestJars.singleModToml("mymod", "1.0", "My Mod"),
                "data.txt", "v1");
        Path configFile = writeConfig(configDir, "mod.toml", "value=1");

        SelectionStore selection = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);
        ManifestBuilder builder = new ManifestBuilder(modsDir, clientModsDir, configDir, selection, ModMode.SYNC);

        String rev1 = builder.build("srv").manifest().revision();
        String rev1Again = builder.build("srv").manifest().revision();
        assertEquals(rev1, rev1Again);

        Files.writeString(configFile, "value=2", StandardCharsets.UTF_8);
        String rev2 = builder.build("srv").manifest().revision();
        assertNotEquals(rev1, rev2);

        TestJars.writeJarWithEntry(modJar, TestJars.NEOFORGE_TOML,
                TestJars.singleModToml("mymod", "1.0", "My Mod"), "data.txt", "v2");
        String rev3 = builder.build("srv").manifest().revision();
        assertNotEquals(rev2, rev3);

        TestJars.writeModJar(clientModsDir, "client.jar", "clientmod", "1.0", "Client");
        String rev4 = builder.build("srv").manifest().revision();
        assertNotEquals(rev3, rev4);

        Files.delete(modJar);
        String rev5 = builder.build("srv").manifest().revision();
        assertNotEquals(rev4, rev5);
    }

    @Test
    void missingOrEmptyDirectoriesProduceEmptyManifest(@TempDir Path tempDir) {
        SelectionStore selection = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);
        ManifestBuilder builder = new ManifestBuilder(
                tempDir.resolve("missing-mods"),
                tempDir.resolve("missing-client-mods"),
                tempDir.resolve("missing-config"),
                selection,
                ModMode.SYNC);

        BuildResult result = builder.build("empty-server");

        assertTrue(result.manifest().mods().isEmpty());
        assertTrue(result.manifest().configs().isEmpty());
        assertTrue(result.warnings().isEmpty());
        assertEquals(Hashing.sha256Hex(new byte[0]), result.manifest().revision());
    }

    @Test
    void skipsOversizedConfigAndModEntriesWithWarnings(@TempDir Path tempDir) throws Exception {
        Path modsDir = tempDir.resolve("mods");
        Path clientModsDir = tempDir.resolve("client-mods");
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(modsDir);
        Files.createDirectories(clientModsDir);
        Files.createDirectories(configDir);

        TestJars.writeModJar(modsDir, "normal.jar", "normal", "1.0", "Normal");
        Path hugeJar = TestJars.writeModJar(modsDir, "huge.jar", "huge", "1.0", "Huge");
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(hugeJar.toFile(), "rw")) {
            file.setLength(SyncProtocol.MAX_MOD_JAR_BYTES + 1);
        }
        writeConfig(configDir, "normal.toml", "value=1");
        Path hugeConfig = configDir.resolve("huge.toml");
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(hugeConfig.toFile(), "rw")) {
            file.setLength(SyncProtocol.MAX_CONFIG_BYTES + 1);
        }

        SelectionStore selection = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);
        ManifestBuilder builder = new ManifestBuilder(modsDir, clientModsDir, configDir, selection, ModMode.SYNC);
        BuildResult result = builder.build("srv");

        assertEquals(List.of("normal.jar"),
                result.manifest().mods().stream().map(ModEntry::fileName).toList());
        assertEquals(List.of("normal.toml"),
                result.manifest().configs().stream().map(ConfigEntry::path).toList());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("huge.jar") && w.contains("maximum allowed size")));
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("huge.toml") && w.contains("maximum allowed size")));
    }

    @Test
    void thirdPartySyncerAddonIsNotExcludedButActualSyncerJarIs(@TempDir Path tempDir) throws Exception {
        Path modsDir = tempDir.resolve("mods");
        Path clientModsDir = tempDir.resolve("client-mods");
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(modsDir);
        Files.createDirectories(clientModsDir);

        TestJars.writeModJar(modsDir, "syncer-addon.jar", "addon", "1.0", "Addon");
        TestJars.writeModJar(modsDir, "syncer-0.0.1.jar", "syncer", "0.0.1", "Syncer");
        TestJars.writeModJar(modsDir, "sneaky.jar", "syncer", "9.9.9", "Sneaky Syncer");
        Files.writeString(modsDir.resolve("syncer-2.0.0.jar"), "not a zip", StandardCharsets.UTF_8);
        Files.writeString(modsDir.resolve("syncer-foo.jar"), "not a zip either", StandardCharsets.UTF_8);
        TestJars.writeModJar(clientModsDir, "syncer-client-addon.jar", "clientaddon", "1.0", "Client Addon");

        SelectionStore selection = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);
        ManifestBuilder builder = new ManifestBuilder(modsDir, clientModsDir, configDir, selection, ModMode.SYNC);
        BuildResult result = builder.build("srv");

        assertEquals(List.of("syncer-addon.jar", "syncer-client-addon.jar"),
                result.manifest().mods().stream().map(ModEntry::fileName).toList());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("syncer-0.0.1.jar")));
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("sneaky.jar")));
        assertTrue(result.warnings().stream().anyMatch(w ->
                w.contains("Skipping Syncer jar in mods: syncer-2.0.0.jar")));
        assertTrue(result.warnings().stream().anyMatch(w ->
                w.contains("unreadable or invalid") && w.contains("syncer-foo.jar")));
        assertFalse(result.warnings().stream().anyMatch(w -> w.contains("syncer-addon.jar")));
        assertFalse(result.warnings().stream().anyMatch(w -> w.contains("syncer-client-addon.jar")));
    }

    @Test
    void serverOnlyModIdsBlockClientModOverlap(@TempDir Path tempDir) throws Exception {
        Path modsDir = tempDir.resolve("mods");
        Path clientModsDir = tempDir.resolve("client-mods");
        Path configDir = tempDir.resolve("config");
        Files.createDirectories(modsDir);
        Files.createDirectories(clientModsDir);

        TestJars.writeModJar(modsDir, "server-only.jar", "foo", "1.0", "Foo Server");
        TestJars.writeModJar(clientModsDir, "client-foo.jar", "foo", "1.0", "Foo Client");

        SelectionStore selection = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);
        selection.setMode("server-only.jar", ModMode.SERVER_ONLY);
        ManifestBuilder builder = new ManifestBuilder(modsDir, clientModsDir, configDir, selection, ModMode.SYNC);
        BuildResult result = builder.build("srv");

        assertTrue(result.manifest().mods().isEmpty());
        assertTrue(result.warnings().stream().anyMatch(w ->
                w.contains("client-foo.jar") && w.contains("overlaps a server mod")));
    }

    @Test
    void rejectsNullOrBlankServerId(@TempDir Path tempDir) {
        SelectionStore selection = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);
        ManifestBuilder builder = new ManifestBuilder(
                tempDir.resolve("mods"), tempDir.resolve("client-mods"), tempDir.resolve("config"),
                selection, ModMode.SYNC);

        assertThrows(IllegalArgumentException.class, () -> builder.build(null));
        assertThrows(IllegalArgumentException.class, () -> builder.build("  "));
    }

    private static Path writeConfig(Path parent, String name, String content) throws Exception {
        Path file = parent.resolve(name);
        Files.createDirectories(parent);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }
}
