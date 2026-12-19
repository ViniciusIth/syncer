package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SelectionStoreTest {
    @Test
    void missingFileStartsEmpty(@TempDir Path tempDir) {
        Path file = tempDir.resolve("syncer/selection.json");
        SelectionStore store = new SelectionStore(file, ModMode.SYNC);

        assertEquals(ModMode.SYNC, store.modeFor("a.jar"));
        assertTrue(store.snapshot().isEmpty());
        assertFalse(Files.exists(file));
    }

    @Test
    void persistsOverridesAndOmitsDefaults(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("syncer/selection.json");
        SelectionStore store = new SelectionStore(file, ModMode.SYNC);

        store.setMode("a.jar", ModMode.SERVER_ONLY);

        assertTrue(Files.isRegularFile(file));
        assertEquals(Map.of("a.jar", ModMode.SERVER_ONLY), store.snapshot());
        String json = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"version\""));
        assertTrue(json.contains("\"a.jar\""));
        assertTrue(json.contains("\"server_only\""));

        SelectionStore reloaded = new SelectionStore(file, ModMode.SYNC);
        assertEquals(ModMode.SERVER_ONLY, reloaded.modeFor("a.jar"));
        assertEquals(ModMode.SYNC, reloaded.modeFor("b.jar"));

        store.setMode("a.jar", ModMode.SYNC);
        assertTrue(store.snapshot().isEmpty());
        assertEquals(ModMode.SYNC, new SelectionStore(file, ModMode.SYNC).modeFor("a.jar"));

        // No leftover temporary file after atomic saves.
        try (var stream = Files.list(file.getParent())) {
            List<String> names = stream.map(p -> p.getFileName().toString()).toList();
            assertEquals(List.of("selection.json"), names);
        }
    }

    @Test
    void defaultServerOnlyCanBeOverriddenBySync(@TempDir Path tempDir) {
        Path file = tempDir.resolve("selection.json");
        SelectionStore store = new SelectionStore(file, ModMode.SERVER_ONLY);

        assertEquals(ModMode.SERVER_ONLY, store.modeFor("a.jar"));
        store.setMode("a.jar", ModMode.SERVER_ONLY);
        assertTrue(store.snapshot().isEmpty());

        store.setMode("a.jar", ModMode.SYNC);
        assertEquals(Map.of("a.jar", ModMode.SYNC), store.snapshot());
        assertEquals(ModMode.SYNC, new SelectionStore(file, ModMode.SERVER_ONLY).modeFor("a.jar"));
    }

    @Test
    void reloadPicksUpExternalChanges(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("selection.json");
        SelectionStore store = new SelectionStore(file, ModMode.SYNC);
        store.setMode("a.jar", ModMode.SERVER_ONLY);

        Files.writeString(file, """
                {"version":1,"modes":{"b.jar":"server_only"}}
                """, StandardCharsets.UTF_8);
        store.reload();

        assertEquals(ModMode.SYNC, store.modeFor("a.jar"));
        assertEquals(ModMode.SERVER_ONLY, store.modeFor("b.jar"));
        assertEquals(Map.of("b.jar", ModMode.SERVER_ONLY), store.snapshot());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "not json",
            "[]",
            "{}",
            "{\"version\":2,\"modes\":{}}",
            "{\"version\":\"1\",\"modes\":{}}",
            "{\"version\":1,\"modes\":[]}",
            "{\"version\":1,\"modes\":{\"a.jar\":\"unknown\"}}",
            "{\"version\":1,\"modes\":{\"../evil.jar\":\"sync\"}}",
            "{\"version\":1,\"modes\":{\"a.jar\":5}}"
    })
    void corruptFileStartsEmptyWithoutCrashing(String content, @TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("selection.json");
        Files.writeString(file, content, StandardCharsets.UTF_8);

        SelectionStore store = new SelectionStore(file, ModMode.SYNC);

        assertTrue(store.snapshot().isEmpty());
        assertEquals(ModMode.SYNC, store.modeFor("a.jar"));

        // The store remains usable and can overwrite the corrupt file.
        store.setMode("a.jar", ModMode.SERVER_ONLY);
        assertEquals(ModMode.SERVER_ONLY, new SelectionStore(file, ModMode.SYNC).modeFor("a.jar"));
    }

    @Test
    void rejectsInvalidFileNamesAndModes(@TempDir Path tempDir) {
        SelectionStore store = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);

        assertThrows(IllegalArgumentException.class, () -> store.setMode("bad.txt", ModMode.SERVER_ONLY));
        assertThrows(IllegalArgumentException.class, () -> store.setMode("../bad.jar", ModMode.SERVER_ONLY));
        assertThrows(IllegalArgumentException.class, () -> store.setMode("a.jar", null));
        assertThrows(IllegalArgumentException.class, () -> store.modeFor("bad.txt"));
    }

    @Test
    void snapshotIsImmutable(@TempDir Path tempDir) {
        SelectionStore store = new SelectionStore(tempDir.resolve("selection.json"), ModMode.SYNC);
        store.setMode("a.jar", ModMode.SERVER_ONLY);

        Map<String, ModMode> snapshot = store.snapshot();
        assertThrows(UnsupportedOperationException.class, () -> snapshot.put("b.jar", ModMode.SERVER_ONLY));
    }

    @Test
    void parsesModModesStrictly() {
        assertEquals(ModMode.SYNC, ModMode.parse("sync"));
        assertEquals(ModMode.SERVER_ONLY, ModMode.parse("server_only"));
        assertEquals("sync", ModMode.SYNC.jsonName());
        assertEquals("server_only", ModMode.SERVER_ONLY.jsonName());

        assertThrows(IllegalArgumentException.class, () -> ModMode.parse(null));
        assertThrows(IllegalArgumentException.class, () -> ModMode.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ModMode.parse("SYNC"));
        assertThrows(IllegalArgumentException.class, () -> ModMode.parse(" server_only"));
        assertThrows(IllegalArgumentException.class, () -> ModMode.parse("other"));
    }
}
