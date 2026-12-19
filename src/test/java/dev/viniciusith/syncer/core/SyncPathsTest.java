package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncPathsTest {
    @Test
    void acceptsValidRelativePaths() {
        assertEquals("file.toml", SyncPaths.validateRelativePath("file.toml"));
        assertEquals("a/b/c.cfg", SyncPaths.validateRelativePath("a/b/c.cfg"));
        assertEquals("dir/file with spaces.json", SyncPaths.validateRelativePath("dir/file with spaces.json"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "/absolute",
            "../escape",
            "a/../b",
            "./a",
            "a/./b",
            "a\\b",
            "a\u0000b",
            "a\nb",
            "C:/foo",
            "C:foo",
            "a//b",
            "a/",
            "/",
            "..",
            ".",
            "a/b\u007f",
            "dir/C:file"
    })
    void rejectsUnsafeRelativePaths(String path) {
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateRelativePath(path));
    }

    @Test
    void rejectsNullOverlongAndOverlongSegments() {
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateRelativePath(null));
        assertThrows(IllegalArgumentException.class,
                () -> SyncPaths.validateRelativePath("a".repeat(SyncPaths.MAX_RELATIVE_PATH_LENGTH + 1)));
        assertThrows(IllegalArgumentException.class,
                () -> SyncPaths.validateRelativePath("a".repeat(SyncPaths.MAX_SEGMENT_LENGTH + 1)));
        assertThrows(IllegalArgumentException.class,
                () -> SyncPaths.validateRelativePath("ok/" + "b".repeat(SyncPaths.MAX_SEGMENT_LENGTH + 1)));
    }

    @Test
    void protectsSyncerConfigPaths() {
        assertTrue(SyncPaths.isProtectedConfigPath("syncer-common.toml"));
        assertTrue(SyncPaths.isProtectedConfigPath("syncer-client.toml"));
        assertTrue(SyncPaths.isProtectedConfigPath("SYNCER-COMMON.TOML"));
        assertFalse(SyncPaths.isProtectedConfigPath("other.toml"));
        assertFalse(SyncPaths.isProtectedConfigPath("nested/syncer-common.toml"));
        assertFalse(SyncPaths.isProtectedConfigPath("../syncer-common.toml"));
        assertFalse(SyncPaths.isProtectedConfigPath(null));
    }

    @Test
    void validatesJarFileNames() {
        assertEquals("mod.jar", SyncPaths.validateJarFileName("mod.jar"));
        assertEquals("syncer-0.0.1.jar", SyncPaths.validateJarFileName("syncer-0.0.1.jar"));

        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName(null));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName(""));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName(".jar"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName("mod.zip"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName("mod.JAR"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName("dir/mod.jar"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName("a\\mod.jar"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName("C:mod.jar"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName("bad\u0000.jar"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.validateJarFileName("..jar"));
        assertThrows(IllegalArgumentException.class,
                () -> SyncPaths.validateJarFileName("a".repeat(SyncPaths.MAX_JAR_FILE_NAME_LENGTH) + ".jar"));
    }

    @Test
    void resolvesUnderRoot(@TempDir Path tempDir) throws Exception {
        Path root = tempDir.resolve("root");
        Files.createDirectories(root.resolve("nested"));
        Files.writeString(root.resolve("nested/file.toml"), "x");

        Path resolved = SyncPaths.resolveUnder(root, "nested/file.toml");

        assertEquals(root.toAbsolutePath().normalize().resolve("nested/file.toml"), resolved);
    }

    @Test
    void rejectsTraversalAndSymlinksWhenResolving(@TempDir Path tempDir) throws Exception {
        Path root = tempDir.resolve("root");
        Path outside = tempDir.resolve("outside");
        Files.createDirectories(root);
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "secret");
        Files.createSymbolicLink(root.resolve("linkdir"), outside);
        Files.createSymbolicLink(root.resolve("linkfile.toml"), outside.resolve("secret.txt"));

        assertThrows(IllegalArgumentException.class, () -> SyncPaths.resolveUnder(root, "../outside/secret.txt"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.resolveUnder(root, "linkdir/secret.txt"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.resolveUnder(root, "linkfile.toml"));
        assertThrows(IllegalArgumentException.class, () -> SyncPaths.resolveUnder(null, "file.toml"));
    }
}
