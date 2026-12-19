package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncManifestJsonTest {
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "0123456789abcdef".repeat(4);

    @Test
    void manifestJsonRoundTrips() {
        ModEntry mod = new ModEntry("mod.jar", List.of("mod", "extra"), "Mod", "1.2.3", SHA_A, 1234, false);
        ModEntry clientMod = new ModEntry("client.jar", List.of("clientmod"), "Client", "2.0", SHA_B, 4096, true);
        ConfigEntry config = new ConfigEntry("nested/mod.toml", SHA_B, 42);
        SyncManifest manifest = new SyncManifest(1, "server-id", SHA_A, List.of(mod, clientMod), List.of(config));

        String json = manifest.toJson();
        assertTrue(json.contains("\"fileName\""));
        assertTrue(json.contains("\"modIds\""));
        assertTrue(json.contains("\"displayName\""));
        assertTrue(json.contains("\"version\""));
        assertTrue(json.contains("\"sha256\""));
        assertTrue(json.contains("\"size\""));
        assertTrue(json.contains("\"clientOnly\""));
        assertTrue(json.contains("\"protocol\""));
        assertTrue(json.contains("\"serverId\""));
        assertTrue(json.contains("\"revision\""));
        assertTrue(json.contains("\"mods\""));
        assertTrue(json.contains("\"configs\""));
        assertTrue(json.contains("\"path\""));

        SyncManifest parsed = SyncManifest.fromJson(json);
        assertEquals(manifest, parsed);
        assertEquals(mod, ModEntry.fromJson(mod.toJson()));
        assertEquals(config, ConfigEntry.fromJson(config.toJson()));
    }

    @Test
    void serverAdvertisementRoundTrips() {
        ServerAdvertisement advertisement = new ServerAdvertisement(1, 25566);
        assertEquals(advertisement, ServerAdvertisement.fromJson(advertisement.toJson()));
        assertTrue(advertisement.toJson().contains("\"port\":25566"));
    }

    @Test
    void acceptsFutureProtocolsAndBoundaryPorts() {
        ServerAdvertisement future = new ServerAdvertisement(2, 0);
        assertEquals(future, ServerAdvertisement.fromJson(future.toJson()));
        ServerAdvertisement maxPort = new ServerAdvertisement(0, 65535);
        assertEquals(maxPort, ServerAdvertisement.fromJson(maxPort.toJson()));
    }

    @Test
    void rejectsMalformedServerAdvertisements() {
        assertThrows(IllegalArgumentException.class, () -> new ServerAdvertisement(-1, 25566));
        assertThrows(IllegalArgumentException.class, () -> new ServerAdvertisement(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new ServerAdvertisement(1, 65536));
        assertThrows(IllegalArgumentException.class, () -> ServerAdvertisement.fromJson("{\"protocol\":1}"));
        assertThrows(IllegalArgumentException.class, () -> ServerAdvertisement.fromJson("not json"));
        assertThrows(IllegalArgumentException.class,
                () -> ServerAdvertisement.fromJson("{\"protocol\":-1,\"port\":25566}"));
        assertThrows(IllegalArgumentException.class,
                () -> ServerAdvertisement.fromJson("{\"protocol\":1,\"port\":-1}"));
        assertThrows(IllegalArgumentException.class,
                () -> ServerAdvertisement.fromJson("{\"protocol\":1,\"port\":70000}"));
    }

    @Test
    void rejectsMalformedManifestJson() {
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson(null));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("not json"));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("[]"));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("null"));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("{}"));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("""
                {"protocol":2,"serverId":"s","revision":"r","mods":[],"configs":[]}
                """));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("""
                {"protocol":1,"serverId":"","revision":"r","mods":[],"configs":[]}
                """));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("""
                {"protocol":1,"serverId":"s","revision":"","mods":[],"configs":[]}
                """));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson("""
                {"protocol":1,"serverId":"s","revision":"r"}
                """));
    }

    @Test
    void rejectsMalformedEntries() {
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("bad.txt", List.of("a"), "A", "", SHA_A, 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("../bad.jar", List.of("a"), "A", "", SHA_A, 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("a.jar", List.of(), "A", "", SHA_A, 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("a.jar", List.of("  "), "A", "", SHA_A, 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("a.jar", List.of("a"), " ", "", SHA_A, 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("a.jar", List.of("a"), "A", null, SHA_A, 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("a.jar", List.of("a"), "A", "", SHA_A.toUpperCase(), 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("a.jar", List.of("a"), "A", "", "abc", 1, false));
        assertThrows(IllegalArgumentException.class, () -> new ModEntry("a.jar", List.of("a"), "A", "", SHA_A, -1, false));
        assertThrows(IllegalArgumentException.class,
                () -> new ModEntry("a.jar", List.of("a"), "A", "", SHA_A, SyncProtocol.MAX_MOD_JAR_BYTES + 1, false));

        assertThrows(IllegalArgumentException.class, () -> new ConfigEntry("../evil.toml", SHA_A, 1));
        assertThrows(IllegalArgumentException.class, () -> new ConfigEntry("/abs.toml", SHA_A, 1));
        assertThrows(IllegalArgumentException.class, () -> new ConfigEntry("a\\b.toml", SHA_A, 1));
        assertThrows(IllegalArgumentException.class, () -> new ConfigEntry("syncer-common.toml", SHA_A, 1));
        assertThrows(IllegalArgumentException.class, () -> new ConfigEntry("SYNCER-CLIENT.TOML", SHA_A, 1));
        assertThrows(IllegalArgumentException.class, () -> new ConfigEntry("a.toml", SHA_A.toUpperCase(), 1));
        assertThrows(IllegalArgumentException.class, () -> new ConfigEntry("a.toml", SHA_A, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new ConfigEntry("a.toml", SHA_A, SyncProtocol.MAX_CONFIG_BYTES + 1));
    }

    @Test
    void acceptsBoundarySizes() {
        ModEntry maxMod = new ModEntry("a.jar", List.of("a"), "A", "", SHA_A,
                SyncProtocol.MAX_MOD_JAR_BYTES, false);
        ConfigEntry maxConfig = new ConfigEntry("a.toml", SHA_A, SyncProtocol.MAX_CONFIG_BYTES);
        assertEquals(SyncProtocol.MAX_MOD_JAR_BYTES, maxMod.size());
        assertEquals(SyncProtocol.MAX_CONFIG_BYTES, maxConfig.size());
    }

    @Test
    void rejectsDuplicateNamesAndPathsAndLimits() {
        ModEntry modA = new ModEntry("A.jar", List.of("a"), "A", "", SHA_A, 1, false);
        ModEntry modA2 = new ModEntry("a.jar", List.of("b"), "B", "", SHA_A, 1, false);
        assertThrows(IllegalArgumentException.class,
                () -> new SyncManifest(1, "s", "r", List.of(modA, modA2), List.of()));

        ConfigEntry configA = new ConfigEntry("a.toml", SHA_A, 1);
        ConfigEntry configA2 = new ConfigEntry("A.toml", SHA_A, 1);
        assertThrows(IllegalArgumentException.class,
                () -> new SyncManifest(1, "s", "r", List.of(), List.of(configA, configA2)));

        List<ModEntry> tooManyMods = new ArrayList<>();
        for (int i = 0; i <= SyncProtocol.MAX_MODS; i++) {
            tooManyMods.add(new ModEntry("mod" + i + ".jar", List.of("mod" + i), "Mod " + i, "", SHA_A, 1, false));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new SyncManifest(1, "s", "r", tooManyMods, List.of()));

        List<ConfigEntry> tooManyConfigs = new ArrayList<>();
        for (int i = 0; i <= SyncProtocol.MAX_CONFIG_FILES; i++) {
            tooManyConfigs.add(new ConfigEntry("config" + i + ".toml", SHA_A, 1));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new SyncManifest(1, "s", "r", List.of(), tooManyConfigs));
    }

    @Test
    void rejectsOversizedManifestJson() {
        String prefix = " ".repeat((int) SyncProtocol.MAX_MANIFEST_BYTES);
        String json = prefix + "{\"protocol\":1}";
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> SyncManifest.fromJson(json));
        assertTrue(error.getMessage().contains("maximum size"));
    }

    @Test
    void rejectsMalformedManifestEntryJson() {
        String badSha = """
                {"protocol":1,"serverId":"s","revision":"r","mods":[
                  {"fileName":"a.jar","modIds":["a"],"displayName":"A","version":"1","sha256":"%s","size":1,"clientOnly":false}
                ],"configs":[]}
                """.formatted("A".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson(badSha));

        String badConfigPath = """
                {"protocol":1,"serverId":"s","revision":"r","mods":[],"configs":[
                  {"path":"../escape.toml","sha256":"%s","size":1}
                ]}
                """.formatted(SHA_A);
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson(badConfigPath));

        String protectedConfig = """
                {"protocol":1,"serverId":"s","revision":"r","mods":[],"configs":[
                  {"path":"syncer-common.toml","sha256":"%s","size":1}
                ]}
                """.formatted(SHA_A);
        assertThrows(IllegalArgumentException.class, () -> SyncManifest.fromJson(protectedConfig));
    }

    @Test
    void protocolConstantsAreStable() {
        assertEquals(1, SyncProtocol.PROTOCOL_VERSION);
        assertEquals("/syncer/v1/manifest", SyncProtocol.MANIFEST_PATH);
        assertEquals("/syncer/v1/file/", SyncProtocol.FILE_PATH_PREFIX);
        assertEquals(4L * 1024 * 1024, SyncProtocol.MAX_MANIFEST_BYTES);
        assertEquals(512L * 1024 * 1024, SyncProtocol.MAX_MOD_JAR_BYTES);
        assertEquals(64L * 1024 * 1024, SyncProtocol.MAX_CONFIG_BYTES);
        assertEquals(2048, SyncProtocol.MAX_MODS);
        assertEquals(4096, SyncProtocol.MAX_CONFIG_FILES);
        assertEquals("syncer", SyncProtocol.MOD_ID);
        assertTrue(SyncProtocol.PROTECTED_CONFIG_PATHS.contains("syncer-common.toml"));
        assertTrue(SyncProtocol.PROTECTED_CONFIG_PATHS.contains("syncer-client.toml"));
    }
}
