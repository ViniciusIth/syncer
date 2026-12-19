package dev.viniciusith.syncer.status;

import dev.viniciusith.syncer.core.ServerAdvertisement;

/**
 * Implemented by the mixin targeting {@code ServerStatus} so the Syncer
 * advertisement can be attached to a status instance and read back from it.
 */
public interface ServerStatusExtension {
    ServerAdvertisement syncer$getAdvertisement();

    void syncer$setAdvertisement(ServerAdvertisement advertisement);
}
