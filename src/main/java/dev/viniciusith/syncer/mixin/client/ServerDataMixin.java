package dev.viniciusith.syncer.mixin.client;

import dev.viniciusith.syncer.client.SyncerServerData;
import dev.viniciusith.syncer.core.ServerAdvertisement;
import net.minecraft.client.multiplayer.ServerData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ServerData.class)
public abstract class ServerDataMixin implements SyncerServerData {
    @Unique
    private volatile ServerAdvertisement syncer$advertisement;

    @Override
    public ServerAdvertisement syncer$getAdvertisement() {
        return this.syncer$advertisement;
    }

    @Override
    public void syncer$setAdvertisement(ServerAdvertisement advertisement) {
        this.syncer$advertisement = advertisement;
    }
}
