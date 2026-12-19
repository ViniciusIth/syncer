package dev.viniciusith.syncer.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;

/**
 * Defensive client-side view of the JSON admin snapshot produced by the
 * server. All fields have safe defaults so malformed or older payloads never
 * crash the UI; parse failures are surfaced as a clear error message.
 */
public record SyncerAdminSnapshot(
        boolean authorized,
        String message,
        String error,
        String revision,
        boolean httpRunning,
        int syncPort,
        List<ServerMod> serverMods,
        List<ClientMod> clientMods,
        List<String> configFiles,
        int configCount,
        List<String> warnings) {

    public record ServerMod(
            String fileName,
            String displayName,
            String version,
            List<String> modIds,
            boolean synced) {
        public ServerMod {
            fileName = fileName == null ? "" : fileName;
            displayName = displayName == null ? "" : displayName;
            version = version == null ? "" : version;
            modIds = modIds == null ? List.of() : List.copyOf(modIds);
        }
    }

    public record ClientMod(String fileName, String displayName, String version) {
        public ClientMod {
            fileName = fileName == null ? "" : fileName;
            displayName = displayName == null ? "" : displayName;
            version = version == null ? "" : version;
        }
    }

    public SyncerAdminSnapshot {
        message = message == null ? "" : message;
        error = error == null ? "" : error;
        revision = revision == null ? "" : revision;
        serverMods = serverMods == null ? List.of() : List.copyOf(serverMods);
        clientMods = clientMods == null ? List.of() : List.copyOf(clientMods);
        configFiles = configFiles == null ? List.of() : List.copyOf(configFiles);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    /**
     * Parses a snapshot JSON document.
     *
     * @throws IllegalArgumentException when the input is empty, not valid JSON,
     *                                  or not a JSON object.
     */
    public static SyncerAdminSnapshot parse(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("empty JSON");
        }
        JsonElement element;
        try {
            element = JsonParser.parseString(json);
        } catch (JsonParseException e) {
            String detail = e.getMessage();
            throw new IllegalArgumentException(
                    detail == null || detail.isBlank() ? "invalid JSON" : detail, e);
        }
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException("expected a JSON object");
        }
        JsonObject root = element.getAsJsonObject();

        boolean authorized = readBoolean(root, "authorized", false);
        String message = readString(root, "message", "");
        String error = readString(root, "error", "");
        String revision = readString(root, "revision", "");
        boolean httpRunning = readBoolean(root, "httpRunning", false);
        int syncPort = readInt(root, "syncPort", 0);

        List<ServerMod> serverMods = new ArrayList<>();
        for (JsonElement entry : readArray(root, "serverMods")) {
            if (entry == null || !entry.isJsonObject()) {
                continue;
            }
            JsonObject object = entry.getAsJsonObject();
            String fileName = readString(object, "fileName", "");
            if (fileName.isBlank()) {
                continue;
            }
            String displayName = readString(object, "displayName", "");
            String version = readString(object, "version", "");
            List<String> modIds = readStringList(object, "modIds");
            String mode = readString(object, "mode", "");
            serverMods.add(new ServerMod(
                    fileName,
                    displayName,
                    version,
                    modIds,
                    "sync".equalsIgnoreCase(mode)));
        }

        List<ClientMod> clientMods = new ArrayList<>();
        for (JsonElement entry : readArray(root, "clientMods")) {
            if (entry == null || !entry.isJsonObject()) {
                continue;
            }
            JsonObject object = entry.getAsJsonObject();
            String fileName = readString(object, "fileName", "");
            if (fileName.isBlank()) {
                continue;
            }
            clientMods.add(new ClientMod(
                    fileName,
                    readString(object, "displayName", ""),
                    readString(object, "version", "")));
        }

        List<String> configFiles = readStringList(root, "configFiles");
        int configCount = readInt(root, "configCount", configFiles.size());
        if (configCount < 0) {
            configCount = configFiles.size();
        }
        List<String> warnings = readStringList(root, "warnings");

        return new SyncerAdminSnapshot(
                authorized,
                message,
                error,
                revision,
                httpRunning,
                syncPort,
                serverMods,
                clientMods,
                configFiles,
                configCount,
                warnings);
    }

    private static JsonArray readArray(JsonObject object, String name) {
        JsonElement element = object.get(name);
        if (element != null && element.isJsonArray()) {
            return element.getAsJsonArray();
        }
        return new JsonArray();
    }

    private static List<String> readStringList(JsonObject object, String name) {
        List<String> values = new ArrayList<>();
        for (JsonElement element : readArray(object, name)) {
            if (element != null && element.isJsonPrimitive()) {
                String value = element.getAsString();
                if (value != null) {
                    values.add(value);
                }
            }
        }
        return List.copyOf(values);
    }

    private static String readString(JsonObject object, String name, String fallback) {
        JsonElement element = object.get(name);
        if (element != null && element.isJsonPrimitive()) {
            try {
                String value = element.getAsString();
                return value == null ? fallback : value;
            } catch (RuntimeException e) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean readBoolean(JsonObject object, String name, boolean fallback) {
        JsonElement element = object.get(name);
        if (element != null && element.isJsonPrimitive()) {
            try {
                return element.getAsBoolean();
            } catch (RuntimeException e) {
                return fallback;
            }
        }
        return fallback;
    }

    private static int readInt(JsonObject object, String name, int fallback) {
        JsonElement element = object.get(name);
        if (element != null && element.isJsonPrimitive()) {
            try {
                return element.getAsInt();
            } catch (RuntimeException e) {
                return fallback;
            }
        }
        return fallback;
    }
}
