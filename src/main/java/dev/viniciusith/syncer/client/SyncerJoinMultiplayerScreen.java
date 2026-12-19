package dev.viniciusith.syncer.client;

import net.minecraft.client.multiplayer.ServerData;

/**
 * Implemented by the mixin targeting {@code JoinMultiplayerScreen} to expose a
 * controlled way to invoke the vanilla join path without re-running Syncer's
 * pre-join interception.
 */
public interface SyncerJoinMultiplayerScreen {
    void syncer$joinBypassingSync(ServerData serverData);
}
