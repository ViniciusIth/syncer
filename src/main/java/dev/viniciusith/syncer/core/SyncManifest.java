package dev.viniciusith.syncer.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The full manifest advertised by a Syncer server.
 */
public record SyncManifest(
        int protocol,
        String serverId,
        String revision,
        List<ModEntry> mods,
        List<ConfigEntry> configs
) {
    public SyncManifest {
        Validation.requireProtocol(protocol);
        Validation.requireNonBlank(serverId, "serverId");
        Validation.requireNonBlank(revision, "revision");
        Validation.requireNonNull(mods, "mods");
        Validation.requireNonNull(configs, "configs");
        if (mods.size() > SyncProtocol.MAX_MODS) {
            throw new IllegalArgumentException(
                    "mods exceeds maximum count of " + SyncProtocol.MAX_MODS + ": " + mods.size());
        }
        if (configs.size() > SyncProtocol.MAX_CONFIG_FILES) {
            throw new IllegalArgumentException(
                    "configs exceeds maximum count of " + SyncProtocol.MAX_CONFIG_FILES + ": " + configs.size());
        }

        Set<String> modNames = new HashSet<>();
        List<ModEntry> modsCopy = new ArrayList<>(mods.size());
        for (ModEntry mod : mods) {
            Validation.requireNonNull(mod, "mods entry");
            String key = mod.fileName().toLowerCase(Locale.ROOT);
            if (!modNames.add(key)) {
                throw new IllegalArgumentException("Duplicate mod fileName: " + mod.fileName());
            }
            modsCopy.add(mod);
        }

        Set<String> configPaths = new HashSet<>();
        List<ConfigEntry> configsCopy = new ArrayList<>(configs.size());
        for (ConfigEntry config : configs) {
            Validation.requireNonNull(config, "configs entry");
            String key = config.path().toLowerCase(Locale.ROOT);
            if (!configPaths.add(key)) {
                throw new IllegalArgumentException("Duplicate config path: " + config.path());
            }
            configsCopy.add(config);
        }

        mods = List.copyOf(modsCopy);
        configs = List.copyOf(configsCopy);
    }

    public String toJson() {
        List<Object> modObjects = new ArrayList<>(mods.size());
        for (ModEntry mod : mods) {
            modObjects.add(mod.toJsonObject());
        }
        List<Object> configObjects = new ArrayList<>(configs.size());
        for (ConfigEntry config : configs) {
            configObjects.add(config.toJsonObject());
        }
        return SyncJson.stringify(SyncJson.object(
                "protocol", protocol,
                "serverId", serverId,
                "revision", revision,
                "mods", modObjects,
                "configs", configObjects));
    }

    public static SyncManifest fromJson(String json) {
        if (json == null) {
            throw new IllegalArgumentException("SyncManifest JSON must not be null");
        }
        if (json.getBytes(StandardCharsets.UTF_8).length > SyncProtocol.MAX_MANIFEST_BYTES) {
            throw new IllegalArgumentException(
                    "SyncManifest JSON exceeds maximum size of " + SyncProtocol.MAX_MANIFEST_BYTES + " bytes");
        }
        Map<String, Object> object = SyncJson.asObject(SyncJson.parse(json), "SyncManifest");
        int protocol = SyncJson.requiredInt(object, "protocol", "SyncManifest");
        String serverId = SyncJson.requiredString(object, "serverId", "SyncManifest");
        String revision = SyncJson.requiredString(object, "revision", "SyncManifest");

        List<Object> rawMods = SyncJson.requiredArray(object, "mods", "SyncManifest");
        List<ModEntry> mods = new ArrayList<>(rawMods.size());
        for (int i = 0; i < rawMods.size(); i++) {
            Map<String, Object> modObject = SyncJson.asObject(rawMods.get(i), "SyncManifest.mods[" + i + "]");
            mods.add(ModEntry.fromJsonObject(modObject));
        }

        List<Object> rawConfigs = SyncJson.requiredArray(object, "configs", "SyncManifest");
        List<ConfigEntry> configs = new ArrayList<>(rawConfigs.size());
        for (int i = 0; i < rawConfigs.size(); i++) {
            Map<String, Object> configObject = SyncJson.asObject(
                    rawConfigs.get(i), "SyncManifest.configs[" + i + "]");
            configs.add(ConfigEntry.fromJsonObject(configObject));
        }

        return new SyncManifest(protocol, serverId, revision, mods, configs);
    }
}
