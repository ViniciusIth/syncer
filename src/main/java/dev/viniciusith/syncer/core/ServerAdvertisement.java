package dev.viniciusith.syncer.core;

import java.util.Map;

/**
 * Small payload advertised to clients through the server-list ping.
 */
public record ServerAdvertisement(int protocol, int port) {
    public ServerAdvertisement {
        if (protocol < 0) {
            throw new IllegalArgumentException("protocol must not be negative: " + protocol);
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port must be between 0 and 65535: " + port);
        }
    }

    public String toJson() {
        return SyncJson.stringify(SyncJson.object(
                "protocol", protocol,
                "port", port));
    }

    public static ServerAdvertisement fromJson(String json) {
        Map<String, Object> object = SyncJson.asObject(SyncJson.parse(json), "ServerAdvertisement");
        int protocol = SyncJson.requiredInt(object, "protocol", "ServerAdvertisement");
        int port = SyncJson.requiredInt(object, "port", "ServerAdvertisement");
        return new ServerAdvertisement(protocol, port);
    }
}
