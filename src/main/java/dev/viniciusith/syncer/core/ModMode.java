package dev.viniciusith.syncer.core;

/**
 * How the server treats a mod jar located in the server's {@code mods/} directory.
 */
public enum ModMode {
    SYNC("sync"),
    SERVER_ONLY("server_only");

    private final String jsonName;

    ModMode(String jsonName) {
        this.jsonName = jsonName;
    }

    /** The canonical JSON/config string for this mode. */
    public String jsonName() {
        return jsonName;
    }

    /**
     * Strictly parses a config/JSON mode string. Only {@code "sync"} and
     * {@code "server_only"} are accepted.
     */
    public static ModMode parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Mod mode must not be null");
        }
        return switch (value) {
            case "sync" -> SYNC;
            case "server_only" -> SERVER_ONLY;
            default -> throw new IllegalArgumentException("Unsupported mod mode: '" + value + "'");
        };
    }
}
