package dev.viniciusith.syncer.core;

import java.util.Set;

/**
 * Shared constants for the Syncer HTTP protocol and sync layout.
 */
public final class SyncProtocol {
    public static final int PROTOCOL_VERSION = 1;

    public static final String MOD_ID = "syncer";

    public static final String MANIFEST_PATH = "/syncer/v1/manifest";
    public static final String FILE_PATH_PREFIX = "/syncer/v1/file/";

    /** Maximum accepted size of a manifest JSON document (4 MiB). */
    public static final long MAX_MANIFEST_BYTES = 4L * 1024L * 1024L;
    /** Maximum accepted size of a mod jar (512 MiB). */
    public static final long MAX_MOD_JAR_BYTES = 512L * 1024L * 1024L;
    /** Maximum accepted size of a config file (64 MiB). */
    public static final long MAX_CONFIG_BYTES = 64L * 1024L * 1024L;

    public static final int MAX_MODS = 2048;
    public static final int MAX_CONFIG_FILES = 4096;

    /** Lower-case relative config paths that must never be synced from the overlay. */
    public static final Set<String> PROTECTED_CONFIG_PATHS = Set.of(
            "syncer-common.toml",
            "syncer-client.toml"
    );

    private SyncProtocol() {
    }
}
