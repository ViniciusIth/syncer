package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstallStateStoreTest {
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "0123456789abcdef".repeat(4);

    @Test
    void emptyStateFactoryAndRoundTrip() {
        InstallState empty = InstallState.empty("server-1");
        assertEquals("server-1", empty.serverId());
        assertEquals("", empty.revision());
        assertTrue(empty.files().isEmpty());

        Map<String, String> files = new LinkedHashMap<>();
        files.put("config/nested/mod.toml", SHA_B);
        files.put("mods/mod.jar", SHA_A);
        InstallState state = new InstallState(InstallState.FILE_VERSION, "server-1", "rev-1", files);

        String json = state.toJson();
        assertTrue(json.contains("\"version\""));
        assertTrue(json.contains("\"serverId\""));
        assertTrue(json.contains("\"revision\""));
        assertTrue(json.contains("\"files\""));
        InstallState parsed = InstallState.fromJson(json);
        assertEquals(state, parsed);
        assertEquals(Map.of("config/nested/mod.toml", SHA_B, "mods/mod.jar", SHA_A), parsed.files());
        assertThrows(UnsupportedOperationException.class,
                () -> parsed.files().put("mods/other.jar", SHA_A));
    }

    @Test
    void rejectsInvalidStateContents() {
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(2, "server", "rev", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "../evil", "rev", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "a/b", "rev", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "..", "rev", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "", "rev", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "server", null, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "server", "rev", Map.of("evil/file.jar", SHA_A)));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "server", "rev", Map.of("mods/../evil.jar", SHA_A)));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "server", "rev", Map.of("mods/file.txt", SHA_A)));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "server", "rev", Map.of("config/syncer-common.toml", SHA_A)));
        assertThrows(IllegalArgumentException.class,
                () -> new InstallState(1, "server", "rev", Map.of("mods/mod.jar", "not-a-sha")));
        assertThrows(IllegalArgumentException.class, () -> InstallState.fromJson("not json"));
        assertThrows(IllegalArgumentException.class, () -> InstallState.fromJson("{}"));
    }

    @Test
    void savesAndLoadsAtomicallyWithoutTempFiles(@TempDir Path tempDir) throws Exception {
        Path stateDir = tempDir.resolve("state");
        InstallStateStore store = new InstallStateStore(stateDir);
        InstallState state = new InstallState(InstallState.FILE_VERSION, "server_uuid-1",
                "rev-2", Map.of("mods/a.jar", SHA_A, "config/b.toml", SHA_B));

        store.save(state);

        Path stateFile = stateDir.resolve("server_uuid-1.json");
        assertTrue(Files.isRegularFile(stateFile));
        try (var stream = Files.list(stateDir)) {
            assertEquals(List.of("server_uuid-1.json"),
                    stream.map(p -> p.getFileName().toString()).sorted().toList());
        }
        InstallState loaded = new InstallStateStore(stateDir).load("server_uuid-1");
        assertEquals(state, loaded);
    }

    @Test
    void missingOrCorruptStateLoadsEmpty(@TempDir Path tempDir) throws Exception {
        Path stateDir = tempDir.resolve("state");
        InstallStateStore store = new InstallStateStore(stateDir);
        assertTrue(store.load("missing").files().isEmpty());
        assertEquals("missing", store.load("missing").serverId());

        Files.createDirectories(stateDir);
        for (String content : List.of(
                "not json",
                "{}",
                "{\"version\":2,\"serverId\":\"s\",\"revision\":\"r\",\"files\":{}}",
                "{\"version\":1,\"serverId\":\"other\",\"revision\":\"r\",\"files\":{}}",
                "{\"version\":1,\"serverId\":\"s\",\"revision\":\"r\",\"files\":{\"../x\":\"" + SHA_A + "\"}}")) {
            Files.writeString(stateDir.resolve("s.json"), content, StandardCharsets.UTF_8);
            InstallState loaded = store.load("s");
            assertTrue(loaded.files().isEmpty());
            assertEquals("s", loaded.serverId());
        }

        // The store remains usable and can overwrite a corrupt file.
        InstallState fresh = new InstallState(InstallState.FILE_VERSION, "s", "r", Map.of("mods/a.jar", SHA_A));
        store.save(fresh);
        assertEquals(fresh, store.load("s"));
    }

    @Test
    void rejectsInvalidServerIdsInStore(@TempDir Path tempDir) {
        InstallStateStore store = new InstallStateStore(tempDir.resolve("state"));
        assertThrows(IllegalArgumentException.class, () -> store.load("../escape"));
        assertThrows(IllegalArgumentException.class, () -> store.load(""));
        assertThrows(IllegalArgumentException.class, () -> store.load("a/b"));
        assertThrows(IllegalArgumentException.class, () -> store.load(null));
        assertFalse(Files.exists(tempDir.resolve("state")));
    }
}
