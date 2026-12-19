package dev.viniciusith.syncer.client;

import dev.viniciusith.syncer.core.ServerAdvertisement;

/**
 * Implemented by the mixin targeting {@code ServerData} to retain the Syncer
 * advertisement captured from the server-list ping.
 */
public interface SyncerServerData {
    ServerAdvertisement syncer$getAdvertisement();

    void syncer$setAdvertisement(ServerAdvertisement advertisement);
}
