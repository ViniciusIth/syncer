package dev.viniciusith.syncer.core;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Streams the file identified by {@code sha256} and {@code expectedSize} to
 * {@code destination}.
 */
@FunctionalInterface
public interface FileDownloader {
    void download(String sha256, long expectedSize, Path destination) throws IOException;
}
