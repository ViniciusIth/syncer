package dev.viniciusith.syncer.mixin.client;

import dev.viniciusith.syncer.client.SyncerServerData;
import dev.viniciusith.syncer.client.SyncerServerDataAccess;
import dev.viniciusith.syncer.core.ServerAdvertisement;
import dev.viniciusith.syncer.status.ServerStatusExtension;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.protocol.status.ClientboundStatusResponsePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.client.multiplayer.ServerStatusPinger$1")
public abstract class ServerStatusListenerMixin {
    @Inject(method = "handleStatusResponse", at = @At("HEAD"))
    private void syncer$captureAdvertisement(ClientboundStatusResponsePacket packet, CallbackInfo ci) {
        ServerData serverData = SyncerServerDataAccess.findServerData(this);
        if (serverData == null) {
            return;
        }
        ServerAdvertisement advertisement =
                ((ServerStatusExtension) (Object) packet.status()).syncer$getAdvertisement();
        ((SyncerServerData) (Object) serverData).syncer$setAdvertisement(advertisement);
    }
}
