package dev.viniciusith.syncer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class HashingTest {
    private static final String ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    @Test
    void hashesBytesAndStreams() throws Exception {
        byte[] data = "abc".getBytes(StandardCharsets.UTF_8);
        assertEquals(ABC_SHA256, Hashing.sha256Hex(data));
        assertEquals(ABC_SHA256, Hashing.sha256Hex(new ByteArrayInputStream(data)));
    }

    @Test
    void hashesPaths(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("file.bin");
        Files.writeString(file, "abc", StandardCharsets.UTF_8);
        assertEquals(ABC_SHA256, Hashing.sha256Hex(file));
    }

    @Test
    void rejectsNullInputs() {
        assertThrows(IllegalArgumentException.class, () -> Hashing.sha256Hex((Path) null));
        assertThrows(IllegalArgumentException.class, () -> Hashing.sha256Hex((byte[]) null));
        assertThrows(IllegalArgumentException.class, () -> Hashing.sha256Hex((java.io.InputStream) null));
    }
}
