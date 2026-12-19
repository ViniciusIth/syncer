package dev.viniciusith.syncer.mixin.client;

import dev.viniciusith.syncer.client.SyncerJoinMultiplayerScreen;
import dev.viniciusith.syncer.client.SyncerPreJoin;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(JoinMultiplayerScreen.class)
public abstract class JoinMultiplayerScreenMixin implements SyncerJoinMultiplayerScreen {
    @Unique
    private boolean syncer$bypassNextJoin;

    @Inject(method = "join(Lnet/minecraft/client/multiplayer/ServerData;)V", at = @At("HEAD"), cancellable = true)
    private void syncer$interceptJoin(ServerData serverData, CallbackInfo ci) {
        if (this.syncer$bypassNextJoin) {
            this.syncer$bypassNextJoin = false;
            return;
        }
        if (SyncerPreJoin.interceptJoin((JoinMultiplayerScreen) (Object) this, serverData)) {
            ci.cancel();
        }
    }

    @Override
    public void syncer$joinBypassingSync(ServerData serverData) {
        this.syncer$bypassNextJoin = true;
        try {
            this.syncer$invokeJoin(serverData);
        } finally {
            this.syncer$bypassNextJoin = false;
        }
    }

    @Invoker("join")
    public abstract void syncer$invokeJoin(ServerData serverData);
}
