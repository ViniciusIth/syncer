package dev.viniciusith.syncer.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ByteFormatTest {
    @Test
    void formatsBytesBelowOneKilobyteAsWholeBytes() {
        assertEquals("0 B", ByteFormat.formatBytes(0));
        assertEquals("1 B", ByteFormat.formatBytes(1));
        assertEquals("1023 B", ByteFormat.formatBytes(1023));
    }

    @Test
    void formatsLargerSizesWithBinaryUnits() {
        assertEquals("1.0 KB", ByteFormat.formatBytes(1024));
        assertEquals("1.5 KB", ByteFormat.formatBytes(1536));
        assertEquals("1.0 MB", ByteFormat.formatBytes(1024L * 1024L));
        assertEquals("1.0 GB", ByteFormat.formatBytes(1024L * 1024L * 1024L));
        assertEquals("2.5 GB", ByteFormat.formatBytes(5L * 1024L * 1024L * 1024L / 2L));
        assertEquals("1.0 TB", ByteFormat.formatBytes(1024L * 1024L * 1024L * 1024L));
    }

    @Test
    void promotesRoundingBoundaryToNextUnit() {
        assertEquals("1.0 MB", ByteFormat.formatBytes(1024L * 1024L - 1L));
    }

    @Test
    void rejectsNegativeValues() {
        assertThrows(IllegalArgumentException.class, () -> ByteFormat.formatBytes(-1));
    }
}
