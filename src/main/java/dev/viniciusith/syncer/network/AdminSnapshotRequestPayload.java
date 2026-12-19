package dev.viniciusith.syncer.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Client-to-server request for the current Syncer admin snapshot.
 */
public record AdminSnapshotRequestPayload() implements CustomPacketPayload {
    public static final Type<AdminSnapshotRequestPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath("syncer", "admin_snapshot_request"));

    public static final StreamCodec<FriendlyByteBuf, AdminSnapshotRequestPayload> STREAM_CODEC =
            StreamCodec.unit(new AdminSnapshotRequestPayload());

    @Override
    public Type<AdminSnapshotRequestPayload> type() {
        return TYPE;
    }
}
