package dev.viniciusith.syncer.mixin;

import com.mojang.datafixers.kinds.App;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.viniciusith.syncer.core.ServerAdvertisement;
import dev.viniciusith.syncer.status.ServerStatusExtension;
import dev.viniciusith.syncer.status.SyncerStatusHook;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.protocol.status.ServerStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Optional;
import java.util.function.Function;

@Mixin(ServerStatus.class)
public abstract class ServerStatusMixin implements ServerStatusExtension {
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

    @Redirect(
            method = "<clinit>",
            at = @At(
                    value = "INVOKE",
                    target = "Lcom/mojang/serialization/codecs/RecordCodecBuilder;create(Ljava/util/function/Function;)Lcom/mojang/serialization/Codec;"
            )
    )
    private static Codec<ServerStatus> syncer$extendCodec(
            Function<RecordCodecBuilder.Instance<ServerStatus>,
                    ? extends App<RecordCodecBuilder.Mu<ServerStatus>, ServerStatus>> original
    ) {
        return syncer$buildCodec();
    }

    @Unique
    private static Codec<ServerStatus> syncer$buildCodec() {
        Codec<ServerAdvertisement> advertisementCodec = RecordCodecBuilder.create(instance -> instance.group(
                Codec.intRange(0, Integer.MAX_VALUE).fieldOf("protocol")
                        .forGetter(ServerAdvertisement::protocol),
                Codec.intRange(0, 65535).fieldOf("port")
                        .forGetter(ServerAdvertisement::port)
        ).apply(instance, ServerAdvertisement::new));

        return RecordCodecBuilder.create(instance -> instance.group(
                ComponentSerialization.CODEC.lenientOptionalFieldOf("description", CommonComponents.EMPTY)
                        .forGetter(ServerStatus::description),
                ServerStatus.Players.CODEC.lenientOptionalFieldOf("players")
                        .forGetter(ServerStatus::players),
                ServerStatus.Version.CODEC.lenientOptionalFieldOf("version")
                        .forGetter(ServerStatus::version),
                ServerStatus.Favicon.CODEC.lenientOptionalFieldOf("favicon")
                        .forGetter(ServerStatus::favicon),
                Codec.BOOL.optionalFieldOf("enforcesSecureChat", Boolean.FALSE)
                        .forGetter(ServerStatus::enforcesSecureChat),
                Codec.BOOL.optionalFieldOf("isModded", Boolean.FALSE)
                        .forGetter(ServerStatus::isModded),
                advertisementCodec.lenientOptionalFieldOf("syncer")
                        .forGetter(status -> syncer$advertisementForEncoding(status))
        ).apply(instance, (description, players, version, favicon, enforcesSecureChat, isModded, advertisement) -> {
            ServerStatus status = new ServerStatus(
                    description, players, version, favicon, enforcesSecureChat, isModded);
            ((ServerStatusExtension) (Object) status).syncer$setAdvertisement(advertisement.orElse(null));
            return status;
        }));
    }

    @Unique
    private static Optional<ServerAdvertisement> syncer$advertisementForEncoding(ServerStatus status) {
        ServerAdvertisement advertisement =
                ((ServerStatusExtension) (Object) status).syncer$getAdvertisement();
        if (advertisement != null) {
            return Optional.of(advertisement);
        }
        return SyncerStatusHook.currentAdvertisement();
    }
}
