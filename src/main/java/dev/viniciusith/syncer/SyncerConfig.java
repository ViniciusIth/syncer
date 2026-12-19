package dev.viniciusith.syncer;

import net.neoforged.neoforge.common.ModConfigSpec;

// Common configuration for server-driven mod and config synchronization.
public class SyncerConfig
{
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    public static final ModConfigSpec.IntValue SYNC_PORT = BUILDER
            .comment("TCP port used by the sync server and clients.")
            .defineInRange("syncPort", 25566, 1024, 65535);

    public static final ModConfigSpec.ConfigValue<String> BIND_ADDRESS = BUILDER
            .comment("Address the sync server binds to.")
            .define("bindAddress", "0.0.0.0");

    public static final ModConfigSpec.IntValue PUBLIC_SYNC_PORT = BUILDER
            .comment("Public port advertised to clients. Use 0 to advertise syncPort.")
            .defineInRange("publicSyncPort", 0, 0, 65535);

    public static final ModConfigSpec.ConfigValue<String> DEFAULT_MOD_MODE = BUILDER
            .comment("Default handling for mods not explicitly configured. Allowed values: \"sync\" or \"server_only\". Invalid values fall back to \"sync\".")
            .define("defaultModMode", "sync");

    public static final ModConfigSpec.IntValue ADMIN_PERMISSION_LEVEL = BUILDER
            .comment("Required operator permission level for administrative sync commands.")
            .defineInRange("adminPermissionLevel", 2, 0, 4);

    public static final ModConfigSpec SPEC = BUILDER.build();
}
