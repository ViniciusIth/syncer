package dev.viniciusith.syncer.mixin.client;

import dev.viniciusith.syncer.client.SyncerServerData;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerStatusPinger;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerStatusPinger.class)
public abstract class ServerStatusPingerMixin {
    @Inject(
            method = "onPingFailed(Lnet/minecraft/network/chat/Component;"
                    + "Lnet/minecraft/client/multiplayer/ServerData;)V",
            at = @At("HEAD"))
    private void syncer$clearAdvertisementOnPingFailure(Component reason, ServerData serverData,
                                                        CallbackInfo ci) {
        if (serverData != null) {
            ((SyncerServerData) (Object) serverData).syncer$setAdvertisement(null);
        }
    }

    @Inject(
            method = "pingServer(Lnet/minecraft/client/multiplayer/ServerData;"
                    + "Ljava/lang/Runnable;Ljava/lang/Runnable;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;"
                            + "Ljava/lang/Object;)V"))
    private void syncer$clearAdvertisementOnPingSetupFailure(ServerData serverData,
                                                              Runnable onPingSuccess,
                                                              Runnable onPingFailure,
                                                              CallbackInfo ci) {
        if (serverData != null) {
            ((SyncerServerData) (Object) serverData).syncer$setAdvertisement(null);
        }
    }
}
