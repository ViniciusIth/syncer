package dev.viniciusith.syncer.status;

import dev.viniciusith.syncer.core.ServerAdvertisement;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe holder for the advertisement exposed to clients through the
 * server-list ping. The server sync service sets/clears this value and the
 * status mixin reads it without depending on the rest of the mod.
 */
public final class SyncerStatusHook {
    private static final AtomicReference<ServerAdvertisement> ADVERTISEMENT = new AtomicReference<>();

    private SyncerStatusHook() {
    }

    public static void setAdvertisement(ServerAdvertisement advertisement) {
        ADVERTISEMENT.set(advertisement);
    }

    public static void clearAdvertisement() {
        ADVERTISEMENT.set(null);
    }

    public static Optional<ServerAdvertisement> currentAdvertisement() {
        return Optional.ofNullable(ADVERTISEMENT.get());
    }
}
